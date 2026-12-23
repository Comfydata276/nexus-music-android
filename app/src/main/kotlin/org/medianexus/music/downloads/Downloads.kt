package org.medianexus.music.downloads

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.VersionTable
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.offline.DownloaderFactory
import androidx.media3.exoplayer.scheduler.Requirements
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.medianexus.music.Reach
import org.medianexus.music.net.NetworkNow
import org.medianexus.music.net.NetworkWatch
import org.medianexus.music.net.Song
import org.medianexus.music.net.Subsonic
import org.medianexus.music.playback.songUri
import org.medianexus.music.store.CoverStore
import org.medianexus.music.store.Settings

/** Where one song stands among the downloads. */
sealed interface SongState {
    data object None : SongState
    data object Waiting : SongState
    /** On its way: `fraction` of it has arrived (0 to 1; -1 when its size isn't known). */
    data class Fetching(val fraction: Float) : SongState
    data object Done : SongState
    data class Failed(val reason: String) : SongState
}

/** A song waiting to be fetched, or being fetched now. */
data class Active(val song: Song, val state: SongState)

/** Why downloads that are waiting aren't moving. */
enum class Held {
    NOTHING, WIFI, NETWORK, OFFLINE, SERVER,

    /** Android has stopped the job the downloads were running under: they wait until it
     *  runs it again (or the app is opened). */
    ANDROID,
}

/** The files, transfers and collection wishes affected by a download action. */
internal data class DownloadImpact(
    val songs: Int = 0,
    val bytes: Long = 0,
    val pending: Int = 0,
    val collections: Set<String> = emptySet(),
    val otherFiles: Boolean = false,
)

/**
 * Everything about one account's downloads, at one moment, for the screens and the car: what
 * is downloaded, what is on its way and how far it has got, what failed and why, the lists
 * downloaded whole, and how the current batch is going.
 */
data class DownloadsState(
    val downloaded: Map<String, Downloaded> = emptyMap(),
    /** On their way, in the order they'll arrive. */
    val active: List<Active> = emptyList(),
    val failed: List<Failed> = emptyList(),
    /** Songs that were in [failed] and that the app is trying again by itself. */
    val secondTries: List<Failed> = emptyList(),
    /** Every song under way is one of [secondTries]: nothing the person asked for is arriving,
     *  so it isn't shown as a download (see [downloading] and [couldntBe]). */
    val onlySecondTries: Boolean = false,
    val collections: List<DownloadedList> = emptyList(),
    val held: Held = Held.NOTHING,
    /** This batch: how many songs it has, and how many of them are done or failed (Windows'
     *  `batch_total`, `batch_done`, `batch_failed`). */
    val batchTotal: Int = 0,
    val batchDone: Int = 0,
    val batchFailed: Int = 0,
    /** Of this batch, those the app tried again by itself that failed again: not counted in
     *  [batchFailed], which the message at its end says, but done with. */
    val batchFailedQuietly: Int = 0,
    /** Media3's manager has read what was waiting from its list: until then "nothing on its
     *  way" only means "not read yet". */
    val settled: Boolean = false,
    /** Everything the downloads take up on the phone, in bytes, as last measured: the songs,
     *  and also what is part-way, the covers kept with them, and anything left lying. -1
     *  until it has been measured. */
    val occupied: Long = -1,
    /** Media3 can be idle while a failure is still being recorded. */
    val recordingFailures: Boolean = false,
    /** Whether the last measurement found data besides the catalogue's permanent files. */
    val hasRemovableFiles: Boolean = false,
    /** Bulk removal waits for the queue and its writers before changing the catalogue. */
    val removing: Boolean = false,
    val overview: DownloadOverview? = null,
    /** A playlist or album removal that leaves the Downloads page available. */
    val removingGroup: String? = null,
) {
    private val activeById by lazy { active.associateBy { it.song.id } }
    private val failedById by lazy { failed.associateBy { it.song.id } }

    private fun activeFor(id: String): Active? =
        if (active is ActiveRows) active.forId(id) else activeById[id]

    @Suppress("UNCHECKED_CAST")
    private fun failureFor(id: String): Failed? =
        if (failed is SongRows<*>) (failed as SongRows<Failed>).forId(id) else failedById[id]

    /** A download that needs a fresh copy (see [Downloaded.stale]) is not Done: it is shown
     *  as on its way again, or with why its fresh copy couldn't be had. */
    fun stateOf(id: String): SongState {
        val entry = downloaded[id]
        if (entry != null && !entry.stale) return SongState.Done
        return activeFor(id)?.state ?: failureFor(id)?.let { SongState.Failed(it.reason) }
            ?: if (entry != null) SongState.Failed(NEEDS_A_FRESH_COPY) else SongState.None
    }

    val busy: Boolean get() = active.isNotEmpty()

    /** Whether the person is shown a download with its count: something is under way that is
     *  not only the app trying again, by itself, what is already listed as failed. */
    val downloading: Boolean get() = busy && !onlySecondTries

    /** The songs shown as the ones that couldn't be downloaded. One the app is trying again by
     *  itself stays among them, unless it is shown as part of a download the person asked for. */
    val couldntBe: List<Failed> by lazy { if (downloading || secondTries.isEmpty()) failed else secondTries + failed }
    val batchInProgress: Boolean get() = busy || recordingFailures

    /** How many of the batch's songs are done with, however each ended. */
    val batchSettled: Int get() = batchDone + batchFailed + batchFailedQuietly

    /** How far the whole batch has got, from 0 to 1, counting songs part-way (Windows'
     *  `batch_progress`). */
    val progress: Float
        get() {
            val partial = (active as? ActiveRows)?.partial ?: active.sumOf { ((it.state as? SongState.Fetching)?.fraction?.coerceAtLeast(0f) ?: 0f).toDouble() }
            return ((batchSettled + partial) / batchTotal.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
        }

    /** "Downloading 3 of 12" (Windows' sidebar line): the number of the song now arriving. */
    val at: Int get() = (batchSettled + 1).coerceAtMost(batchTotal.coerceAtLeast(1))

    /** The room the downloads take on the phone, as the person is told it: everything in
     *  their folder (see [occupied]); until that has been measured, the downloaded songs. */
    val bytes: Long get() = if (occupied >= 0) occupied else overview?.songBytes ?: downloaded.values.sumOf { it.bytes }

    companion object {
        /** A download that failed when it was played, with nothing fetching it again now. */
        const val NEEDS_A_FRESH_COPY = "It wouldn't play, and needs downloading again."
    }
}

/** What became of asking for songs to be downloaded, for the screens to say. */
sealed interface Asked {
    data class Started(val count: Int, val first: Song) : Asked
    data object AlreadyDownloaded : Asked
    data object ListNotSaved : Asked
    data object RemovalPending : Asked
    data object QueueUnavailable : Asked
    /** Not enough room: `needed` and `free` in bytes (half a gigabyte is always left). */
    data class NoRoom(val needed: Long, val free: Long) : Asked
    data object Offline : Asked
}

/** What a song's download is asked for with, kept in Media3's list of downloads. */
@Serializable
internal data class Ask(val song: Song, val bitrate: Int, val suffix: String)

/**
 * One account's downloads (Windows' `Downloads` and the controller's side of it, in
 * src/downloads.rs).
 *
 * **The frame is Media3's download manager**: it keeps the list of what is waiting in its own
 * database (in a table of this account's), runs a few at a time, waits for the network the
 * settings ask for (any, or Wi-Fi only) and stops what is under way when that goes, tries a
 * failing download again a few times, and carries on with what was waiting after the app or
 * the phone has been stopped. **The downloading is our own** ([SongFetch]): Media3's own
 * downloader writes into a cache, a piece at a time, which is no way to tell a whole song
 * from part of one. Ours writes the song to a file of its own, whole or not at all, and the
 * [Catalogue] entry it makes at the end is the mark that it is.
 *
 * What keeps the app running while downloads are under way, and brings it back to finish
 * them, is [DownloadKeeper]'s.
 *
 * Its own methods are called on the main thread, where Media3's manager must be used.
 */
@OptIn(UnstableApi::class)
class Downloads(
    private val context: Context,
    val catalogue: Catalogue,
    private val api: Subsonic,
    private val http: OkHttpClient,
    private val database: DatabaseProvider,
    /** The account's key: the name of its table in Media3's database. */
    private val accountKey: String,
    private val settings: StateFlow<Settings>,
    private val reach: StateFlow<Reach>,
    private val covers: CoverStore,
    /** Tells the keeper whether there is work, and on which network it may be done. */
    private val keeper: (busy: Boolean, wifiOnly: Boolean) -> Unit,
    private val scope: CoroutineScope,
    /** Room always left spare on the phone (smaller in a test build, to see the refusal). */
    private val spare: () -> Long = { SPARE },
    private val note: (String) -> Unit = {},
    /** The phone's network, as it changes (see [NetworkWatch]): downloads run when there is
     *  one, and it is unmetered if Wi-Fi only is on. */
    private val network: StateFlow<NetworkNow> = MutableStateFlow(NetworkNow()),
    /** What says whether a file that has arrived is the song (a stand-in, in tests whose
     *  songs are not audio). */
    private val check: AudioCheck = Media3AudioCheck.forPhone(context),
    /** Where the catalogue is written from the main thread's side, and the start-up sweep of
     *  the folder runs: one thing at a time, in the order asked, never on the main thread.
     *  (A test's own, to hold it.) */
    private val disk: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    /** The unmetered network transfers are bound to while Wi-Fi only is on (see
     *  [org.medianexus.music.net.UnmeteredNetwork]). Given none (a test of something else),
     *  the default route while the system reports it unmetered. */
    unmeteredRoutes: org.medianexus.music.net.UnmeteredRoutes? = null,
    private val removeLyricsExcept: suspend (Set<String>) -> Boolean = { true },
    private val downloadedLyricsBytes: () -> Long = { 0L },
    private val removeSelectedLyrics: (Set<String>) -> Boolean = { true },
    private val refreshListAfter: (String, Long) -> Unit = { _, _ -> },
    /** The storage survey runs off main without taking a catalogue writer's turn. */
    private val storageIo: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) {
    private val unmetered: org.medianexus.music.net.UnmeteredRoutes =
        unmeteredRoutes ?: org.medianexus.music.net.DefaultRouteWhileUnmetered(network, http, scope)

    private val main = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val now = MutableStateFlow(DownloadsState())

    /** The latest engine snapshot. The job, batch completion and car browse read this. */
    val state: StateFlow<DownloadsState> = now.asStateFlow()

    private val shownNow = MutableStateFlow(DownloadsState())
    private val browseNow = MutableStateFlow(0L)

    /**
     * The same, for what is drawn (the screens, the notification, the car's Downloads tab):
     * the first change at once, then at most one every [SHOWN_EVERY_MILLIS] while changes keep
     * coming, always ending on the latest (P42). A burst of songs arriving (twenty a second on
     * a fast line) would otherwise redraw every page that shows downloads twenty times a
     * second. What a person does here (Download, Remove, Cancel, Offline) is shown at once.
     */
    val shown: StateFlow<DownloadsState> = shownNow.asStateFlow()

    /** Paced catalogue invalidations, including changes that were subsequently reverted. */
    val browseChanges: StateFlow<Long> = browseNow.asStateFlow()

    private lateinit var manager: DownloadManager
    private var index = DefaultDownloadIndex(database, accountKey)
    // DefaultDownloadIndex is named by the account. Its manager reads and upgrades
    // this table before ready completes. Bulk removal changes rows in that same table.
    private val indexName = "${DatabaseProvider.TABLE_PREFIX}Downloads$accountKey"
    private val indexTable = "\"$indexName\""
    private var reopening: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Done once Media3's manager has read what was waiting and the start-up sweep of the
     *  folder has finished: until then no work is accepted (see [Catalogue.sweep]). */
    private val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
    // Fence new commands at once. The actual close takes its turn on the publisher's looper.
    private val releaseRequested = AtomicBoolean()
    private val closing get() = releaseRequested.get()
    private var released = false

    /** Songs on their way, by id, as they were asked for (and in what form). Known here the
     *  moment a song is asked for, before Media3's own list of downloads says so. */
    private val asks = HashMap<String, Ask>()
    /** The songs of this batch (Windows' `batch_total` counts them): what has become of
     *  each is read from the catalogue, not counted from Media3's events, which a song asked
     *  for again, or removed meanwhile, would throw out. */
    private val batch = DownloadBatch()
    private val secondTries = SecondTries()
    private val queue = DownloadQueue()
    private val changes = catalogue.observeChanges()
    private var recordingFailures = 0

    /** Songs removed or cancelled by hand since they were last asked for: a fetch of one
     *  that is in its last steps as that happens never marks it downloaded (see
     *  [SongFetch]'s `calledOff`). Read from the fetches' threads. */
    private val calledOff: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Main-thread record of live rows already passed to `manager.removeDownload` and not yet removed. */
    private val submittedForRemoval = HashSet<String>()
    private var ticking: Job? = null
    private var initialized = false

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /** Told when Media3's manager next has nothing under way (see [removeAll]). */
    private val whenIdle = ArrayList<kotlinx.coroutines.CompletableDeferred<Unit>>()

    /** Android has stopped the job the downloads were running under (see [stoppedByAndroid]). */
    private var stopped = false

    /** Until the start-up work is done (see `onInitialized`): an earlier engine's fetches
     *  into the same folder have unwound, and the folder has been swept. Nothing runs before. */
    private var opening = true

    /** Startup has committed the catalogue and still owes Media3 some withdrawals. */
    @Volatile private var startupWithdrawing = false
    @Volatile private var obsoleteStartupRows = emptySet<String>()
    private var startupCleanup: Job? = null

    /** The client transfers go out on: the app's own, or one bound to the network Android's
     *  job was given (see [useNetwork]). */
    @Volatile private var route: OkHttpClient = http

    /** The settings, the network and the server, as each changes. */
    private fun follow() {
        // Catalogue changes cause their own publication on the next main turn.
        scope.launch(Dispatchers.Main.immediate) {
            catalogue.state.collect {
                // (Not shown at once: in a burst this is every song arriving; see [shown].)
                publish(urgent = false)
                if (initialized) measure()
            }
        }
        // Wi-Fi only switched on or off, and the unmetered network coming, going, turning
        // metered or giving way to another: at once, and first of all every request under
        // way by a way that may no longer be used is cancelled (see [stopStrays]).
        scope.launch(Dispatchers.Main.immediate) {
            settings.map { it.downloadWifiOnly }.distinctUntilChanged().collect {
                stopStrays()
                gate()
            }
        }
        scope.launch(Dispatchers.Main.immediate) { network.collect { gate() } }
        scope.launch(Dispatchers.Main.immediate) {
            unmetered.now.collect {
                stopStrays()
                gate()
            }
        }
        scope.launch(Dispatchers.Main.immediate) { reach.map { it.offline }.distinctUntilChanged().collect { gate() } }
        // The last cover kept with the downloads done: the unmetered network may be let go.
        scope.launch(Dispatchers.Main.immediate) { pinning.collect { if (initialized && !closing) wantsUnmetered() } }
    }

    /**
     * Whether downloads may run now, decided here and nowhere else, at every change of
     * anything it rests on: not offline by hand; a network to use, **on which our own server
     * answers** (what is under way stops and is picked up again later, rather than failing
     * for want of a server); and not stopped by Android. What is under way is stopped at
     * once when it turns to no.
     *
     * **The network to use, and where the server is asked.** With Wi-Fi only off: any, as
     * the system reports the phone's network (never whether Android has validated it as
     * reaching the internet), and whether the server answers is what the app as a whole
     * knows of it (`reach`, asked on the phone's own route, which is the one these transfers
     * use). **With Wi-Fi only on: an unmetered network the system has given the app for the
     * purpose** ([unmetered]), which every transfer is bound to (see `SongDownloader`), **and
     * whether the server answers is asked on that network** ([askOn]): the phone's own route
     * can be mobile data while the Wi-Fi is up, and what the server says there says nothing
     * of the Wi-Fi. (It used to go by the phone's own route in both cases: downloads waited
     * for a server that the Wi-Fi reached perfectly well, or were thrown, song after song,
     * at a Wi-Fi the server wasn't on.)
     */
    private fun gate() {
        if (!::manager.isInitialized || closing || reopening != null) return
        val route = if (settings.value.downloadWifiOnly) unmetered.now.value else null
        if (route !== askedOn) askOn(route)
        if (opening || startupWithdrawing || clearing || holdsFor() != Held.NOTHING) manager.pauseDownloads() else manager.resumeDownloads()
        if (!clearing) publish()
    }

    /** Why downloads may not run now ([Held.NOTHING]: they may). */
    private fun holdsFor(): Held {
        val net = network.value
        val wifiOnly = settings.value.downloadWifiOnly
        val route = if (wifiOnly) unmetered.now.value else null
        return when {
            reach.value.manual -> Held.OFFLINE
            wifiOnly && route == null -> Held.WIFI
            // (Not yet answered on that network is not a yes.)
            wifiOnly && !(route != null && answersOn(route)) -> Held.SERVER
            !wifiOnly && reach.value.unreachable -> Held.SERVER
            !wifiOnly && !net.connected -> Held.NETWORK
            stopped -> Held.ANDROID
            else -> Held.NOTHING
        }
    }

    /** The unmetered network the server is being asked on (or was), and what it said there
     *  (null: it has not answered yet). */
    @Volatile private var askedOn: org.medianexus.music.net.BoundRoute? = null
    private val answersThere = MutableStateFlow<Boolean?>(null)
    private var askingThere: Job? = null

    /** Whether the server has answered on `route`, the network asked on now (from any
     *  thread). **Nothing is sent by an unmetered network before this**: not a song, not a
     *  cover (a worker or a cover fetch that began as the network changed used to go out on
     *  the new one at once). */
    private fun answersOn(route: org.medianexus.music.net.BoundRoute): Boolean = askedOn === route && answersThere.value == true

    /**
     * Asks our own server whether it is there, **on the unmetered network transfers are bound
     * to** (`route`; null: there is none, and nothing is asked). Until it has said yes there,
     * nothing is transferred on that network; while it says no it is asked again, less often
     * the longer it has been (as the app's own watch on the server does), for as long as that
     * network is the one in use. This is what a Wi-Fi with a sign-in page, or one the server
     * isn't on, comes to: one small question now and then, and no song thrown at it.
     */
    private fun askOn(route: org.medianexus.music.net.BoundRoute?) {
        askingThere?.cancel()
        // (In this order: whoever sees the new network asked on sees that it hasn't answered.)
        answersThere.value = null
        askedOn = route
        if (route == null) return
        askingThere = scope.launch(Dispatchers.Main.immediate) {
            val began = System.nanoTime()
            while (true) {
                val there = try {
                    api.over(route.client).ping()
                    true
                } catch (e: org.medianexus.music.net.ApiError) {
                    // (A sign-in it won't take is still the server answering: what follows
                    // from that is the app's own watch's to find, on its own route.)
                    e.signInRefused
                }
                if (askedOn !== route || closing) return@launch
                if (answersThere.value != there) {
                    answersThere.value = there
                    if (!there) note("downloads: the server didn't answer on the unmetered network; asked again there in a while (Wi-Fi only: nothing else is used)")
                    gate()
                }
                if (there) return@launch
                delay(org.medianexus.music.ServerWatch.againAfter((System.nanoTime() - began) / 1_000_000))
            }
        }
    }

    /** A transfer bound to `route` couldn't reach the server on it: asked again there before
     *  anything more is sent that way. */
    private fun lostOn(route: org.medianexus.music.net.BoundRoute) = onMain {
        if (closing || !answersOn(route)) return@onMain
        askOn(route)
        gate()
    }

    /** A request under way, the way it went out (the unmetered network it is bound to; null:
     *  the phone's own route, or the job's), and how to cancel it. */
    private class Out(val route: org.medianexus.music.net.BoundRoute?, val stop: () -> Unit, val cover: Boolean)

    private val out: MutableSet<Out> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Whether a request that went out by `route` may still take bytes: bound to the
     *  unmetered network, while that very route is still the one the system gives (the same
     *  network gone and come back, or turned metered and back, is another route); unbound,
     *  while Wi-Fi only is off. */
    private fun mayStill(route: org.medianexus.music.net.BoundRoute?): Boolean =
        if (route != null) unmetered.now.value === route else !settings.value.downloadWifiOnly

    /**
     * **Every request under way by a way that may no longer be used is cancelled, now**: a
     * song's or a cover's, on the thread the change is heard on. A transfer used to find out
     * at its next read, which on a link that has stalled is no time soon, and a cover's was
     * never told at all.
     */
    private fun stopStrays() {
        for (request in out) if (!mayStill(request.route)) request.stop()
    }

    /** Runs `request` as one going out by `route`, cancelled by `stop` the moment that way
     *  may no longer be used (also if that is already so). */
    private inline fun <T> going(route: org.medianexus.music.net.BoundRoute?, noinline stop: () -> Unit, cover: Boolean = false, request: () -> T): T {
        val under = Out(route, stop, cover)
        out += under
        try {
            if (!mayStill(route) || (cover && clearing)) stop()
            return request()
        } finally {
            out -= under
        }
    }

    /**
     * Android has stopped the job the downloads were running under (`true`: its time ran out,
     * the network it was given went, the phone needs the memory), or is running it again
     * (`false`). Stopped, the transfers stop too, here and now, and wait: the app must not go
     * on downloading in a process Android has told to stop, on whatever network happens to
     * be the default.
     */
    fun stoppedByAndroid(on: Boolean) = onMain {
        if (closing || stopped == on) return@onMain
        stopped = on
        gate()
    }

    /** The network Android gave the job (see [useNetwork]), to tell when it is not the one
     *  transfers are bound to. */
    @Volatile private var jobNetwork: android.net.Network? = null
    private var differingSaid: Pair<Any, Any>? = null

    /**
     * **With Wi-Fi only on, the unmetered network the app asked for governs, not the job's.**
     * Transfers are bound to the network `requestNetwork` gave ([unmetered]): the app is told
     * the instant that one goes or turns metered, and holds it only while something waits.
     * The network Android gave the job is Android's condition for running the job, nothing
     * more; when it goes Android stops the job, and the transfers with it. The two are
     * usually the same network. When they are not (two unmetered networks up at once), that
     * is written down, once for each pair, so that it is never so without our knowing.
     */
    private fun noteIfTheJobIsElsewhere(bound: org.medianexus.music.net.BoundRoute) {
        val job = jobNetwork ?: return
        if (job == bound.network) return
        val pair: Pair<Any, Any> = job to bound.network
        if (differingSaid == pair) return
        differingSaid = pair
        note("downloads: Android gave the job one unmetered network and the app another; transfers are bound to the app's, which is the one it is told about as it changes")
    }

    /**
     * The network Android gave the job the downloads run under, or null when there is none
     * (no job; or it has ended): transfers started from now on go out on it, not on whatever
     * the phone's default route is (a job asked for an unmetered network must not download
     * over mobile data because that is the default at that moment). If a transfer on it can't
     * reach the server at all, the phone's own route is gone back to (see `SongDownloader`):
     * a network that is "the job's" and has no way to the server must not stop every download.
     */
    fun useNetwork(given: android.net.Network?) = onMain {
        if (closing) return@onMain
        jobNetwork = given
        route = if (given == null) http else http.newBuilder()
            .socketFactory(given.socketFactory)
            .dns { host -> given.getAllByName(host).toList() }
            // Connections belong to the network they were made on: none are shared with the
            // app's own.
            .connectionPool(okhttp3.ConnectionPool(AT_ONCE, 1, java.util.concurrent.TimeUnit.MINUTES))
            .build()
    }

    // ---- Asking for downloads --------------------------------------------------------------

    /** One request at a time: each is decided on what the one before it left (what is queued,
     *  the room it will take), not on what stood before either began. */
    private val asking = Mutex()
    private val removals = Mutex()

    /** A deferred command (for example after a permission prompt) may hold an old engine. */
    private fun requireOpen() {
        if (closing) throw CancellationException("Downloads account closed")
    }

    private suspend fun awaitReady() {
        requireOpen()
        ready.await()
        reopening?.await()
        requireOpen()
    }

    /** Called with the request lock. Remove all can clear the pending work itself. */
    private suspend fun readyToChange(keep: (SavedPlaylistRemoval) -> Set<String> = { emptySet() }): Boolean {
        awaitReady()
        if (startupWithdrawing) return false
        if (!savedRemovalPending) return true
        return recoverSavedPlaylist(keep)
    }

    /** Commands can answer from the committed catalogue while startup clears its queue. */
    private suspend fun startupWithdrawalUnderway(): Boolean {
        awaitReady()
        return startupWithdrawing
    }

    /** A write to the catalogue from the main thread's side: done on [disk], in order. */
    private suspend fun <T> onDisk(write: () -> T): T {
        requireOpen()
        return withContext(disk) {
            requireOpen()
            write()
        }.also { requireOpen() }
    }

    /**
     * Downloads these songs. Ones already downloaded or on their way are passed over (asking
     * again for one on its way does not start it again). Nothing is started that would not
     * fit, with half a gigabyte to spare (as Windows checks), **counting the room that what is
     * already queued and arriving still needs**. `list` is the album, playlist or Liked songs
     * they are, downloaded whole: it stays downloaded, and songs it gains are fetched too.
     * `own`: the songs were asked for by themselves (a song's own Download), and keep their
     * files whatever becomes of any list they are in.
     */
    suspend fun download(wanted: List<Song>, list: DownloadedList? = null, own: Boolean = false): Asked {
        if (startupWithdrawalUnderway()) return Asked.RemovalPending
        while (true) {
            val wait = asking.withLock {
                val removal = reasked
                val proper = wanted.filter { it.radioUrl.isEmpty() && it.id.isNotEmpty() }
                if (removal == null || proper.none(::needsQueueRow)) return ask(wanted, list, own, byHand = true)
                // Keep existing copies and queue rows requested again while the removal is
                // still waiting. Reserve room for any new rows only after it has finished.
                proper.filterNot(::needsQueueRow).mapTo(removal.ids) { it.id }
                removal.finished
            }
            wait.await()
        }
    }

    /** Clears `calledOff` for requested live rows still in `asks` that were never submitted for removal. */
    private fun uncallRetained(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val removingNow = manager.currentDownloads.filter { it.state == Download.STATE_REMOVING }.mapTo(HashSet()) { it.request.id }
        val retained = ids.filterTo(HashSet()) { it in asks && it !in submittedForRemoval && it !in removingNow }
        if (retained.isNotEmpty()) calledOff.removeAll(retained)
    }

    private fun needsQueueRow(song: Song): Boolean =
        catalogue.entry(song.id)?.stale != false && song.id !in asks

    /** Automatic work decides what is still wanted under the request lock, after a clear. */
    private suspend fun <T> afterRemoval(request: suspend () -> T): T {
        while (true) {
            val wait = asking.withLock {
                requireOpen()
                reasked?.finished ?: return request()
            }
            wait.await()
        }
    }

    private suspend fun ask(
        wanted: List<Song>,
        list: DownloadedList?,
        own: Boolean,
        byHand: Boolean = false,
        stillCurrent: () -> Boolean = { true },
        /** Not counted among the batch's failures if it fails (the app's own retries). */
        quietly: Boolean = false,
        /** These alone, so (songs already listed as failed, met again in a list followed). */
        quietIds: Set<String> = emptySet(),
    ): Asked {
        if (!stillCurrent()) return Asked.ListNotSaved
        if (!readyToChange { wanted.mapTo(HashSet()) { it.id }.apply { addAll(list?.songs.orEmpty()) } }) {
            return Asked.RemovalPending
        }
        // (Whatever was being written to the catalogue has been, before it is read.)
        onDisk {}
        val quality = settings.value.downloadQuality
        val seen = HashSet<String>()
        val proper = wanted.filter { it.radioUrl.isEmpty() && it.id.isNotEmpty() && seen.add(it.id) }
        // (A download that needs a fresh copy is fetched like one that isn't there: what is
        // on the phone stays until the new one has taken its place.)
        val fresh = proper.filter(::needsQueueRow)
        val needed = fresh.sumOf { expectedBytes(it, quality) }
        if ((fresh.isNotEmpty() || proper.any { it.id in asks }) && !ensureQueueIndex()) return Asked.QueueUnavailable
        if (fresh.isNotEmpty()) {
            songTries.afresh()
            val owed = owed()
            val free = withContext(Dispatchers.IO) { catalogue.dir.usableSpace }
            requireOpen()
            if (needed + owed + spare() > free) return Asked.NoRoom(needed + owed, free)
        }
        var triedAgain = emptyList<Failed>()
        val recorded = onDisk {
            if (!stillCurrent()) return@onDisk false
            if (list != null && !catalogue.keep(list.copy(at = list.at.takeIf { it > 0 } ?: (System.currentTimeMillis() / 1000)))) return@onDisk false
            if (own && !catalogue.single(proper.map { it.id })) return@onDisk false
            if (fresh.isNotEmpty()) {
                val failed = catalogue.state.value.failed
                if (quietly || quietIds.isNotEmpty()) triedAgain = fresh.mapNotNull { song -> failed[song.id]?.takeIf { quietly || song.id in quietIds } }
                catalogue.clearFailures(fresh.map { it.id })
            }
            true
        }
        // The disk or room check could have yielded to a newer page. This is the
        // admission point for automatic additions, before changing the queue.
        if (!recorded || !stillCurrent()) return Asked.ListNotSaved
        if (byHand) reasked?.let { later ->
            proper.mapTo(later.ids) { it.id }
            if (list != null) {
                val at = System.nanoTime()
                later.lists[list.key] = at
                refreshListAfter(list.key, at)
            }
            if (own) proper.mapTo(later.singles) { it.id }
        }
        uncallRetained(proper.map { it.id })
        // The app was trying these again by itself, and now the person asks for them: from here
        // they are as any song asked for (counted, said, and with all their tries before them).
        val taken = if (byHand) proper.filter { it.id in asks && it.id in secondTries } else emptyList()
        if (taken.isNotEmpty()) {
            songTries.afresh()
            for (song in taken) {
                songTries.forget(song.id)
                secondTries.end(song.id)
            }
            batch.addAll(taken.map { it.id })
        }
        if (fresh.isEmpty() && taken.isNotEmpty()) {
            publish()
            list?.coverArt?.takeIf { it.isNotEmpty() }?.let { keepCover(it) }
            return if (reach.value.offline) Asked.Offline else Asked.Started(taken.size, taken.first())
        }
        if (fresh.isEmpty()) {
            if (list != null || own) {
                publish()
                list?.coverArt?.takeIf { it.isNotEmpty() }?.let { keepCover(it) }
            }
            return Asked.AlreadyDownloaded
        }
        if (asks.isEmpty()) batch.clear()
        val (quiet, said) = fresh.map { it.id }.partition { quietly || it in quietIds }
        batch.addAll(said)
        batch.addAll(quiet, quietly = true)
        secondTries.begin(triedAgain)
        val freshIds = fresh.mapTo(HashSet()) { it.id }
        calledOff.removeAll(freshIds)
        submittedForRemoval.removeAll(freshIds)
        for (song in fresh) {
            // (As the server converts it, if this phone is known not to play the file itself.)
            val form = savedForm(song, quality).let { if (!it.converted && catalogue.convertsFor(song)) convertedForm() else it }
            val ask = Ask(song.copy(queued = false), form.bitrate, form.suffix)
            asks[song.id] = ask
            val request = DownloadRequest.Builder(song.id, Uri.parse(songUri(song.id)))
                .setData(json.encodeToString(Ask.serializer(), ask).toByteArray())
                .build()
            manager.addDownload(request)
        }
        publish()
        // Covers for the lists, kept where the system won't clear them.
        list?.coverArt?.takeIf { it.isNotEmpty() }?.let { keepCover(it) }
        return if (reach.value.offline) Asked.Offline else Asked.Started(taken.size + fresh.size, (taken + fresh).first())
    }

    /** The room that what is queued or arriving still needs: what each is expected to come
     *  to, less what has arrived of it. */
    private fun owed(): Long {
        val arrived = manager.currentDownloads.associate { it.request.id to it.bytesDownloaded }
        return asks.values.sumOf { ask ->
            val whole = if (ask.bitrate > 0) ask.song.duration.toLong() * ask.bitrate * 125 else ask.song.size.coerceAtLeast(0)
            (whole - (arrived[ask.song.id] ?: 0)).coerceAtLeast(0)
        }
    }

    enum class ListIntent { DOWNLOAD, CANCEL, REMOVE }

    /**
     * The download button on an album, playlist or Liked songs (Windows' `toggle_page_download`):
     * applies the intent from the page to the live catalogue and queue.
     *
     * **Only this list's standing changes, and only songs nothing else wants are touched**
     * (see [withdraw], which every removal or cancelling of a group goes through). **What is
     * cancelled or removed is every member of the list** ([membersOf]), as from the Downloads
     * page, not only the songs the page was showing: a song a top-up has queued, which the
     * page has not caught up with, used to go on downloading after Cancel.
     */
    suspend fun toggle(list: DownloadedList, songs: List<Song>, intent: ListIntent): Toggled {
        val ids = songs.map { it.id }
        return when (intent) {
            ListIntent.DOWNLOAD -> Toggled.Asked(download(songs, list.copy(songs = ids)))
            ListIntent.CANCEL -> {
                if (startupWithdrawalUnderway()) return Toggled.RemovalPending
                asking.withLock {
                    if (!readyToChange()) return@withLock Toggled.Failed
                    if (onDisk { catalogue.collection(list.key) } == null) Toggled.NothingToCancel
                    else withdrawGroup(list.key, ids, cancelOnly = true)
                }
            }
            ListIntent.REMOVE -> removeGroup(list.key, ids)
        }
    }

    /**
     * A group as the Downloads page shows it (an album with anything downloaded, a playlist
     * or Liked songs downloaded whole: `key` is its list's, `shown` the songs the page
     * shows, which are the ones that have arrived), by its button there. **The action covers
     * every member of the group, arrived or not** ([membersOf]): removed, it is all removed
     * (what has arrived is deleted, what is on its way is stopped); with `cancelOnly`, which
     * is what the button offers while what it shows is itself on its way, everything on its
     * way is stopped and what has arrived stays. The same path as a list's own button, so
     * the same rule about who else wants each song.
     *
     * (The page used to pass the songs it showed, and those were all that was acted on: an
     * album removed with one of its ten songs arrived lost that one, and the other nine
     * went on arriving, for a list that had just been forgotten.)
     */
    suspend fun removeGroup(
        key: String,
        shown: List<String>,
        cancelOnly: Boolean = false,
        membersCaptured: Boolean = false,
        registeredAtConfirmation: Boolean = false,
    ): Toggled {
        val wasRegistered = registeredAtConfirmation || catalogue.state.value.collections.any { it.key == key }
        if (startupWithdrawalUnderway()) return Toggled.RemovalPending
        if (cancelOnly) return changeGroup(key, shown, true, membersCaptured)
        val removal = personRemoval(if (membersCaptured) shown else membersOf(key, shown))
        return removals.withLock {
            requireOpen()
            removingGroup = key
            try {
                publish()
                changeGroup(key, shown, false, membersCaptured, wasRegistered)
            } finally {
                removingGroup = null
                publish()
                removal.done()
            }
        }
    }

    private suspend fun changeGroup(
        key: String,
        shown: List<String>,
        cancelOnly: Boolean,
        membersCaptured: Boolean,
        wasRegistered: Boolean = false,
    ): Toggled = asking.withLock {
        val canChange = readyToChange()
        if (wasRegistered && catalogue.state.value.collections.none { it.key == key }) return@withLock Toggled.Removed
        if (!canChange) return@withLock if (cancelOnly) Toggled.Failed else Toggled.RemoveIncomplete
        onDisk {}
        // A question already expanded the group. Songs added since then were outside it.
        if (membersCaptured && !cancelOnly) withdraw(key, shown, files = true)
        else withdrawGroup(key, shown, cancelOnly)
    }

    /** [removeGroup], and a list's own button ([toggle]): under [asking]. */
    private suspend fun withdrawGroup(key: String, shown: List<String>, cancelOnly: Boolean): Toggled {
        val members = membersOf(key, shown)
        if (!cancelOnly) return withdraw(key, members, files = true)
        return withdraw(key, members.filter { it in asks }, files = false)
    }

    /**
     * Every song of the group `key`, arrived or not: a list downloaded whole is its songs as
     * recorded; an album that is no such list is every song of that album that is
     * downloaded or on its way; and whatever the page showed of it besides.
     */
    internal fun membersOf(key: String, shown: List<String>): List<String> {
        val out = LinkedHashSet<String>(shown)
        val snapshot = catalogue.state.value
        snapshot.collections.firstOrNull { it.key == key }?.let { out += it.songs }
        if (key.startsWith("album:")) {
            val album = key.removePrefix("album:")
            if (album.isNotEmpty()) {
                snapshot.songs.values.filter { it.song.albumId == album }.mapTo(out) { it.song.id }
                asks.values.filter { it.song.albumId == album }.mapTo(out) { it.song.id }
            }
        }
        return out.toList()
    }

    /**
     * **The one way a group is removed or cancelled**: the wish for the group is withdrawn,
     * and of `ids` only the songs nothing else wants are touched (deleted, with `files`;
     * otherwise only stopped on their way). A song another list downloaded whole holds stays
     * downloaded (or goes on arriving), and that list stays downloaded whole.
     *
     * What "the wish for the group" is: the list `key`, if it is downloaded whole; then a
     * song of it that was also asked for by itself keeps its file, as its own download. If
     * `key` is no list downloaded whole (an album on the Downloads page made of songs
     * downloaded one at a time, or its own page showing every song downloaded), the group
     * *is* those songs' own downloads, and it is those that are withdrawn: otherwise its
     * button could never remove anything.
     *
     * Cancel withdraws the wish before it stops requests. Remove stages the wish change
     * before touching files and commits the change only once those files have gone.
     */
    private suspend fun withdraw(key: String, ids: List<String>, files: Boolean): Toggled {
        if (files) {
            val snapshot = catalogue.state.value
            val kept = snapshot.collections.any { it.key == key }
            if (!kept && !key.startsWith("album:")) return Toggled.HeldElsewhere
            val members = ids.toSet()
            val going = groupFiles(snapshot, key, members, kept)
            return when (removeGroupFiles(key, members, going, kept)) {
                Catalogue.SelectedResult.DONE -> if (going.isEmpty()) Toggled.HeldElsewhere else Toggled.Removed
                Catalogue.SelectedResult.WISH_UNCHANGED -> Toggled.Failed
                Catalogue.SelectedResult.FILES_INCOMPLETE -> Toggled.RemoveIncomplete
            }
        }
        val (recorded, going) = onDisk {
            catalogue.withdrawPending(ids) { pending ->
                if (pending.isEmpty()) null else withdrawWishes(key, pending)
            }
        } ?: return Toggled.NothingToCancel
        if (!recorded) return Toggled.Failed
        stop(going)
        return Toggled.Cancelled
    }

    private fun withdrawWishes(key: String, ids: List<String>): Pair<Boolean, List<String>>? {
        val gone = when {
            catalogue.collection(key) != null -> forgetList(key)
            key.startsWith("album:") -> catalogue.unsingle(ids)
            else -> return null
        }
        if (!gone) return false to emptyList()
        val others = catalogue.wantedBesides(key)
        return true to ids.filter { it !in others }
    }

    sealed interface Toggled {
        data object Cancelled : Toggled
        data object NothingToCancel : Toggled
        data object Removed : Toggled
        data object RemoveIncomplete : Toggled
        data object RemovalPending : Toggled

        /** Asked to be removed, and all of its songs stay: other downloads hold them. */
        data object HeldElsewhere : Toggled

        /** Nothing was done: the phone would not record that it is no longer wanted. */
        data object Failed : Toggled
        data class Asked(val asked: org.medianexus.music.downloads.Asked) : Toggled
    }

    /**
     * Stops these songs' downloads, waiting or part-way, by hand, **and nothing puts them
     * back**: they are no longer wanted for themselves, and a list downloaded whole that one
     * of them belongs to is no longer kept whole (as removing a song by hand has always done:
     * otherwise the next look at the list, or the server coming back, would fetch them all
     * again, and the Cancel would have been for nothing). What had already arrived of such a
     * list stays downloaded.
     *
     * `told` hears, on the main thread, whether it was done: not if the phone would not
     * record that they are no longer wanted (then nothing is stopped, and the person is to
     * be told so, not that it was cancelled).
     */
    fun cancel(ids: Collection<String>, told: (Boolean) -> Unit = {}) = onMain {
        if (closing) return@onMain
        val asked = ids.toSet()
        // (The wish first, on the disk: only then are they stopped. See [withdraw]. In its
        // turn with every other asking, so that what is asked next finds it done.)
        scope.launch(Dispatchers.Main.immediate) {
            val done = !startupWithdrawalUnderway() && asking.withLock {
                if (!readyToChange()) return@withLock false
                val candidates = asked.filter { it in asks }
                val waiting = onDisk {
                    catalogue.withdrawPending(candidates) { pending ->
                        pending.takeIf { it.isEmpty() || unwanted(it.toSet()) }
                    }
                }
                if (!waiting.isNullOrEmpty()) stop(waiting)
                waiting != null
            }
            told(done)
        }
    }

    /** These songs are no longer wanted, by themselves or by any list downloaded whole that
     *  holds one of them: written, or (false) not, and then nothing is to be done to them.
     *  (Off the main thread.) */
    private fun unwanted(ids: Set<String>): Boolean {
        for (list in catalogue.state.value.collections) if (list.songs.any { it in ids } && !forgetList(list.key)) return false
        return catalogue.unsingle(ids)
    }

    /** Stops these songs' downloads, and nothing more. */
    private fun stop(ids: Collection<String>) = onMain {
        if (closing || !::manager.isInitialized) return@onMain
        calledOff += ids
        submittedForRemoval += ids
        for (id in ids) {
            manager.removeDownload(id)
            asks.remove(id)
            secondTries.end(id)
        }
        batch.removeAll(ids.filter { !catalogue.has(it) }.toSet())
        publish()
    }

    /** Main thread. Includes new asks and skips copies already committed to the catalogue. */
    internal fun pendingIds(): Set<String> {
        if (closing) return emptySet()
        val saved = catalogue.state.value.songs
        return asks.keys.filterTo(LinkedHashSet()) { saved[it]?.stale != false }
    }

    internal fun pendingCount(): Int = pendingIds().size

    internal fun allImpact(): DownloadImpact {
        val data = catalogue.state.value
        val pending = pendingIds()
        return DownloadImpact(data.songs.size, data.songs.values.sumOf { it.bytes }, pending.size,
            data.collections.mapTo(HashSet()) { it.key }, data.failed.isNotEmpty() || now.value.hasRemovableFiles)
    }

    internal fun selectionImpact(ids: Set<String>, files: Boolean): DownloadImpact {
        val data = catalogue.state.value
        val copies = if (files) ids.mapNotNull(data.songs::get) else emptyList()
        return DownloadImpact(copies.size, copies.sumOf { it.bytes }, pendingIds().count { it in ids },
            data.collections.filter { list -> list.songs.any { it in ids } }.mapTo(HashSet()) { it.key })
    }

    internal fun cancelAllImpact(captured: Set<String> = pendingIds()): DownloadImpact = selectionImpact(captured, files = false)

    internal fun groupRemovalImpact(key: String, captured: List<String>): DownloadImpact {
        val data = catalogue.state.value
        val kept = data.collections.any { it.key == key }
        val affected = groupFiles(data, key, captured.toSet(), kept)
        val copies = affected.mapNotNull(data.songs::get)
        return DownloadImpact(copies.size, copies.sumOf { it.bytes }, pendingIds().count { it in affected },
            if (kept) setOf(key) else emptySet())
    }

    /** The group owns just the members that wouldn't have another wish after withdrawal. */
    private fun groupFiles(data: Catalogue.Snapshot, key: String, members: Set<String>, kept: Boolean): Set<String> {
        if (!kept && !key.startsWith("album:")) return emptySet()
        val going = members.toMutableSet()
        if (kept) going.removeAll(data.singles)
        for (list in data.collections) if (list.key != key) going.removeAll(list.songs)
        return going
    }

    /** Stops everything on its way, waiting or part-way, as [cancel] does: the lists those
     *  songs were for are no longer kept whole, so nothing fetches them again. */
    fun cancelAll(captured: Set<String>? = null, told: (Boolean) -> Unit = {}) = onMain {
        if (!closing) cancel(captured ?: pendingIds(), told)
    }

    /** A tap carries the failures seen when asked. Reconnect rechecks for work in its turn.
     *  `onlyNetwork` is the app trying again by itself (the start, the server back, the sign-in
     *  renewed): quietly, a song already listed as failed that fails again keeps its row, its
     *  words and Retry, and is not said again (whichever of those comes first at a cold start). */
    suspend fun retryFailed(onlyNetwork: Boolean = false): Asked? {
        requireOpen()
        if (!onlyNetwork) {
            val snapshot = catalogue.state.value
            // (One the app is trying again by itself is still shown as failed, with Retry.)
            val songs = (secondTries.rows.asReversed().map { it.song } + snapshot.failed.values.map { it.song } +
                snapshot.songs.values.filter { it.stale }.map { it.song }).distinctBy { it.id }
            if (startupWithdrawalUnderway()) return Asked.RemovalPending
            return if (songs.isNotEmpty()) download(songs) else afterRemoval {
                if (readyToChange()) null else Asked.RemovalPending
            }
        }
        return afterRemoval {
            if (!readyToChange()) return@afterRemoval Asked.RemovalPending
            // Reconnect retries only the failures that survived the removal.
            onDisk {}
            val songs = catalogue.state.value.failed.values.filter { it.network }.map { it.song }
            if (songs.isEmpty()) null else ask(songs, null, own = false, quietly = true)
        }
    }

    /**
     * Deletes these songs' downloaded copies, by hand, and stops any still on their way. A
     * list downloaded whole that one of them belongs to is no longer kept whole (its other
     * songs stay downloaded): otherwise the next look at it would fetch the song straight
     * back. (Removing a *list* is [toggle]'s, and changes no other list.) `told`: whether
     * it was done, as for [cancel].
     */
    fun remove(ids: Collection<String>, told: (Boolean) -> Unit = {}) = onMain {
        if (closing) return@onMain
        val asked = ids.toSet()
        val removal = personRemoval(asked)
        scope.launch(Dispatchers.Main.immediate) {
            val done = !startupWithdrawalUnderway() && removals.withLock {
                asking.withLock {
                    readyToChange() && drop(asked) == Catalogue.SelectedResult.DONE
                }
            }
            removal.done()
            told(done)
        }
    }

    /** The person's actions for the yearly recap. */
    @Volatile var recap: org.medianexus.music.nexus.ActionRecorder = org.medianexus.music.nexus.ActionRecorder.NONE

    /**
     * A removal the person asked for, for the yearly recap: pressed when asked, and recorded
     * when done, as the songs that were downloaded then and are not now. (A list kept in step
     * with the server, a fresh copy, or the phone's own tidying is no person's removal and
     * comes through none of the ways that make one of these.)
     */
    private inner class PersonRemoval(private val press: org.medianexus.music.nexus.ActionPress?, private val had: List<String>) {
        fun done() {
            if (press == null) return
            val gone = had.filterNot(catalogue::has)
            recap.record(press, gone.map { org.medianexus.music.nexus.RecapAction.Download(false, it) })
        }
    }

    private fun personRemoval(ids: Collection<String>): PersonRemoval {
        val press = recap.press()
        return PersonRemoval(press, if (press == null) emptyList() else ids.filter(catalogue::has))
    }

    // Only selected live rows go through Media3. Bounded batches leave room for unrelated
    // transfers and keep the copied callback lists from accumulating in its application queue.
    private class SelectedRows(ids: List<String>, val waitForFinish: Boolean) {
        val waiting = ids.toMutableSet()
        val finished = kotlinx.coroutines.CompletableDeferred<Unit>()

        fun heard(id: String): Boolean {
            if (!waiting.remove(id)) return false
            if (waiting.isEmpty()) finished.complete(Unit)
            return true
        }
    }

    private var selectedRows: SelectedRows? = null
    private var removingGroup: String? = null
    private val savedRemovalRecord = File(catalogue.dir, SavedPlaylistRemoval.NAME)
    @Volatile private var savedRemovalPending = false
    private val selectedParts: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private suspend fun drop(ids: Set<String>): Catalogue.SelectedResult {
        val large = ids.size >= LARGE_REMOVAL
        val wishes = onDisk { catalogue.prepareSelected(null, ids) } ?: return Catalogue.SelectedResult.WISH_UNCHANGED
        val waiting = selectedLiveRows(ids)
        calledOff += ids
        try {
            if (large) {
                if (!stopSelected(waiting)) return Catalogue.SelectedResult.FILES_INCOMPLETE
            } else {
                // Cancel only these writers. Media3 removes their partials.
                submittedForRemoval += waiting
                waiting.forEach(manager::removeDownload)
                waiting.forEach(asks::remove)
                waiting.forEach(secondTries::end)
            }
            val result = try {
                onDisk {
                    val snapshot = catalogue.state.value
                    val pins = snapshot.collections.filter { list -> list.songs.any(ids::contains) }
                        .map { it.coverArt } + ids.mapNotNull { snapshot.songs[it]?.song?.coverArt }
                    val done = catalogue.removeSelected(
                        wishes, ids, compact = large,
                        removeIndex = {
                            val terminal = if (large) ids else ids - waiting
                            if (terminal.isNotEmpty()) deleteIndexIds(terminal)
                        },
                        removeLyrics = { removeSelectedLyrics(ids) },
                    )
                    unpin(pins)
                    done
                }
            } catch (_: android.database.SQLException) {
                note("downloads: selected removals could not be recorded in the index")
                Catalogue.SelectedResult.FILES_INCOMPLETE
            }
            if (result == Catalogue.SelectedResult.DONE) batch.removeAll(ids)
            return result
        } finally {
            if (wishes.replacement != null) withContext(kotlinx.coroutines.NonCancellable + disk) { wishes.discard() }
            publish()
            measure()
        }
    }

    private suspend fun removeGroupFiles(
        key: String, members: Set<String>, ids: Set<String>, registered: Boolean,
    ): Catalogue.SelectedResult {
        val large = ids.size >= LARGE_REMOVAL
        val busy = manager.currentDownloads.mapTo(HashSet()) { it.request.id } + asks.keys
        val entries = catalogue.state.value.songs
        // The all-saved fast path stages compaction before creating the record. It
        // can drop the intent if the new snapshot cannot be placed.
        val deferRecord = large && ids.none(busy::contains) && ids.all { entries[it]?.stale == false }
        InFlight.enter(catalogue.dir)
        try {
            val (removal, wishes) = try {
                onDisk {
                    catalogue.prepareGroup(accountKey, key, ids, members, registered, large) {
                        if (!deferRecord) recordGroup(it)
                    }
                } ?: return Catalogue.SelectedResult.WISH_UNCHANGED
            } catch (_: IOException) {
                note("downloads: the group's removal could not be recorded")
                return if (savedRemovalPending) Catalogue.SelectedResult.FILES_INCOMPLETE
                    else Catalogue.SelectedResult.WISH_UNCHANGED
            }
            try {
                val waiting = if (deferRecord) emptySet() else selectedLiveRows(removal.ids)
                if (!stopSelected(waiting, waitForFinish = large)) return Catalogue.SelectedResult.FILES_INCOMPLETE
                val begin: (() -> Unit)? = if (deferRecord) { { recordGroup(removal) } } else null
                // A small removal fences the writer, then waits only until Media3 has
                // entered removal. Delete its index row afterwards so a restart cannot
                // resume that request. Media3 also sweeps any part its writer leaves.
                val done = onDisk { finishSavedPlaylist(removal, begin, wishes, discardUnstarted = waiting.isEmpty()) }
                if (done == Catalogue.SelectedResult.DONE) batch.removeAll(removal.ids)
                return done
            } finally {
                if (wishes.replacement != null) withContext(kotlinx.coroutines.NonCancellable + disk) { wishes.discard() }
            }
        } finally {
            InFlight.leave(catalogue.dir)
            measure()
        }
    }

    private fun recordGroup(removal: SavedPlaylistRemoval) {
        try {
            removal.record(catalogue.dir)
        } finally {
            savedRemovalPending = savedRemovalRecord.exists()
        }
        calledOff += removal.ids
        CrashPoints.reached("playlist-removal-recorded")
    }

    private fun selectedLiveRows(ids: Set<String>): Set<String> {
        val waiting = manager.currentDownloads.mapNotNullTo(LinkedHashSet()) { it.request.id.takeIf(ids::contains) }
        return asks.keys.filterTo(waiting, ids::contains)
    }

    private suspend fun stopSelected(waiting: Set<String>, waitForFinish: Boolean = true): Boolean {
        if (waiting.isEmpty()) return true
        val alreadyRemoving = if (waitForFinish) emptySet() else manager.currentDownloads
            .filter { it.state == Download.STATE_REMOVING }.mapTo(HashSet()) { it.request.id }
        if (waitForFinish) selectedParts += waiting
        try {
            for (chunk in (waiting - alreadyRemoving).chunked(SELECTED_QUEUE_CHUNK)) {
                val removing = SelectedRows(chunk, waitForFinish)
                selectedRows = removing
                submittedForRemoval += chunk
                chunk.forEach(manager::removeDownload)
                val finished = kotlinx.coroutines.withTimeoutOrNull(LET_GO_MILLIS) {
                    removing.finished.await()
                    true
                } == true
                requireOpen()
                if (!finished) {
                    note(if (waitForFinish) "downloads: a selected writer had not stopped"
                         else "downloads: Media3 did not acknowledge the selected removal")
                    return false
                }
            }
            return true
        } finally {
            selectedRows = null
            if (waitForFinish) selectedParts.removeAll(waiting)
        }
    }

    private fun finishSavedPlaylist(
        removal: SavedPlaylistRemoval,
        begin: (() -> Unit)? = null,
        wishes: Catalogue.SelectedWishes? = null,
        keep: Set<String> = emptySet(),
        discardUnstarted: Boolean = false,
        deferredRows: Set<String> = emptySet(),
    ): Catalogue.SelectedResult = try {
        catalogue.removeSavedPlaylist(removal, begin, wishes, keep, discardUnstarted, deferredRows,
            removeIndex = { ids ->
                calledOff += ids
                if (ids.isNotEmpty()) try {
                    deleteIndexIds(ids)
                } catch (e: android.database.SQLException) {
                    throw IOException("The selected rows could not be removed from the index", e)
                }
            },
            removeLyrics = removeSelectedLyrics,
            removeCovers = { unpin(removal.covers) },
        )
    } finally {
        savedRemovalPending = savedRemovalRecord.exists()
        if (!savedRemovalPending) obsoleteStartupRows = emptySet()
    }

    /** A failed replay stays available on the next request, including after startup. */
    private suspend fun recoverSavedPlaylist(
        keep: (SavedPlaylistRemoval) -> Set<String> = { emptySet() },
        startupRows: Set<String> = emptySet(),
    ): Boolean = try {
        val removal = onDisk {
            try {
                SavedPlaylistRemoval.read(catalogue.dir, accountKey)
            } finally {
                savedRemovalPending = savedRemovalRecord.exists()
            }
        }
        if (removal == null) true else {
            val preserved = keep(removal)
            val ids = onDisk { catalogue.selectedBy(removal, preserved).also { calledOff += it } }
            val deferred = ids.intersect(startupRows)
            if (deferred.isNotEmpty()) {
                startupWithdrawing = true
                obsoleteStartupRows = deferred
                onDisk { finishSavedPlaylist(removal, keep = preserved, deferredRows = deferred) == Catalogue.SelectedResult.DONE }
            } else {
                val stopped = withContext(Dispatchers.Main.immediate) { uncallRetained(preserved); stopSelected(selectedLiveRows(ids)) }
                stopped && onDisk {
                    finishSavedPlaylist(removal, keep = preserved) == Catalogue.SelectedResult.DONE && !savedRemovalPending
                }
            }
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        note("downloads: the saved group removal could not be recovered (${e.javaClass.simpleName})")
        false
    }

    private fun deleteIndexIds(ids: Collection<String>) = editIndexForRemoval { db -> deleteIndexIds(db, ids) }

    private fun deleteIndexIds(db: android.database.sqlite.SQLiteDatabase, ids: Collection<String>) {
        for (chunk in ids.chunked(INDEX_DELETE_CHUNK)) {
            db.delete(indexTable, "id IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray())
        }
    }

    private enum class QueueIndex { Present, MissingTable, Unavailable }

    private fun databaseFileIsPresent(db: android.database.sqlite.SQLiteDatabase): Boolean =
        db.path == ":memory:" || File(db.path).isFile

    private fun hasIndexTable(db: android.database.sqlite.SQLiteDatabase): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(indexName))
            .use { it.moveToFirst() }

    /** Called under the request lock, before recording a wish that needs new queue rows. */
    private suspend fun ensureQueueIndex(): Boolean {
        val state = onDisk {
            try {
                val db = database.readableDatabase
                when {
                    !databaseFileIsPresent(db) -> QueueIndex.Unavailable
                    hasIndexTable(db) -> QueueIndex.Present
                    else -> QueueIndex.MissingTable
                }
            } catch (_: android.database.SQLException) {
                QueueIndex.Unavailable
            } catch (_: IllegalStateException) {
                QueueIndex.Unavailable
            }
        }
        if (state == QueueIndex.Present) return true
        if (state == QueueIndex.MissingTable && reopenMissingQueueIndex()) return true
        note("downloads: new requests could not be stored in the queue")
        return false
    }

    /** Rebuild only this account's missing table. The provider is shared with playback.
     * Parked requests still live in Media3 and must survive its replacement. */
    private suspend fun reopenMissingQueueIndex(): Boolean {
        val previous = manager
        if (previous.currentDownloads.any {
                it.state != Download.STATE_QUEUED && it.state != Download.STATE_STOPPED
            } || (previous.currentDownloads.isNotEmpty() && !previous.downloadsPaused)
        ) return false
        val reopened = kotlinx.coroutines.CompletableDeferred<Unit>()
        reopening = reopened
        try {
            if (!previous.isIdle) {
                val idle = kotlinx.coroutines.CompletableDeferred<Unit>()
                whenIdle += idle
                try {
                    if (kotlinx.coroutines.withTimeoutOrNull(LET_GO_MILLIS) { idle.await() } == null) return false
                } finally {
                    whenIdle -= idle
                }
            }
            requireOpen()
            val parked = previous.currentDownloads.toList()
            if (parked.any { it.state != Download.STATE_QUEUED && it.state != Download.STATE_STOPPED } ||
                (parked.isNotEmpty() && !previous.downloadsPaused)) return false
            val replacement = onDisk {
                rebuildMissingQueueIndex(parked)
            } ?: return false
            previous.release()
            index = replacement
            openManager(reopened)
            reopened.await()
            requireOpen()
            return onDisk { indexIsReadable() }
        } finally {
            if (reopening === reopened) reopening = null
            reopened.complete(Unit)
            gate()
        }
    }

    private fun rebuildMissingQueueIndex(parked: List<Download>): DefaultDownloadIndex? = try {
        val db = database.writableDatabase
        if (!databaseFileIsPresent(db)) null else {
            db.beginTransactionNonExclusive()
            try {
                val replacement = DefaultDownloadIndex(database, accountKey)
                if (!hasIndexTable(db)) {
                    // Otherwise Media3 trusts the current version and skips table creation.
                    VersionTable.removeVersion(db, VersionTable.FEATURE_OFFLINE, accountKey)
                }
                replacement.getDownloads().close()
                parked.forEach(replacement::putDownload)
                db.setTransactionSuccessful()
                replacement
            } finally {
                db.endTransaction()
            }
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        note("downloads: the missing index could not be rebuilt (${e.javaClass.simpleName})")
        null
    }

    /** SQLite may have discarded a damaged database while the manager still holds
     *  its initialized index. A missing or unreadable index has no rows to erase. */
    private fun indexIsReadable(): Boolean = try {
        val db = database.readableDatabase
        if (db.path != ":memory:" && !File(db.path).isFile) false else {
            db.rawQuery("SELECT id FROM $indexTable LIMIT 1", null).use { it.moveToFirst() }
            true
        }
    } catch (_: android.database.SQLException) {
        false
    }

    private fun editIndexForRemoval(change: (android.database.sqlite.SQLiteDatabase) -> Unit) {
        if (!indexIsReadable()) return
        try {
            val db = database.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                change(db)
                requireOpen()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (error: android.database.SQLException) {
            // If writes alone failed, the old rows still exist and the action failed.
            if (indexIsReadable()) throw error
        }
    }

    /**
     * Removes what was kept or queued when pressed. While writers wind down, another
     * request can keep its copy and its wish. The commit takes its turn with other requests.
     */
    suspend fun removeAll(): Boolean {
        val removal = personRemoval(catalogue.state.value.songs.keys)
        return try { removeEverything() } finally { removal.done() }
    }

    private suspend fun removeEverything(): Boolean = removals.withLock remove@{
        awaitReady()
        startupCleanup?.cancelAndJoin()
        val later = RemovalWishes()
        asking.withLock {
            awaitReady()
            reasked = later
            beginRemoval()
        }
        try {
            if (!quiescentForRemoval()) return@remove false
            asking.withLock commit@{
                if (!quiescentForRemoval()) return@commit false
                val pending = asks.keys.intersect(later.ids)
                val done = resetIndex({ it !in later.ids }, all = later.ids.isEmpty()) {
                    synchronized(coverWrites) {
                        try {
                            catalogue.clear(later.ids, later.lists.keys, later.singles, pending) { later.catalogueCleared = true }
                        } finally {
                            savedRemovalPending = savedRemovalRecord.exists()
                            if (!savedRemovalPending) obsoleteStartupRows = emptySet()
                        }
                    }
                }
                batch.retainAll(later.ids)
                demoted.retainAll(later.ids)
                lyricsRemovalIncomplete = !removeLyricsExcept(catalogue.state.value.ids)
                val (bytes, removable) = onDisk { spaceOnDisk() }
                occupied = bytes
                hasRemovableFiles = removable || lyricsRemovalIncomplete
                done && !lyricsRemovalIncomplete
            }
        } finally {
            if (later.catalogueCleared) {
                allRemovals++
                lastRekeptAt = later.lists
            }
            reasked = null
            finishRemoval()
            later.finished.complete(Unit)
        }
    }

    private class RemovalWishes {
        val finished = kotlinx.coroutines.CompletableDeferred<Unit>()
        @Volatile var catalogueCleared = false
        val ids = HashSet<String>()
        val lists = HashMap<String, Long>()
        val singles = HashSet<String>()
    }

    private var reasked: RemovalWishes? = null
    private var allRemovals = 0L
    private var lastRekeptAt = emptyMap<String, Long>()

    /** Bulk removal temporarily pauses work and waits for everything writing to the folder. */
    @Volatile private var clearing = false

    private fun beginRemoval() {
        clearing = true
        stopPinning()
        measuring?.cancel()
        measuring = null
        manager.pauseDownloads()
        publish(removalStarted = true)
    }

    private fun finishRemoval() {
        clearing = false
        if (closing) return
        gate()
        measure()
        coverBackfill = scope.launch(Dispatchers.Main.immediate) { backfillCovers() }
    }

    private suspend fun quiescentForRemoval(): Boolean {
        requireOpen()
        val quiet = kotlinx.coroutines.withTimeoutOrNull(LET_GO_MILLIS) {
            if (!manager.isIdle) {
                val idle = kotlinx.coroutines.CompletableDeferred<Unit>()
                whenIdle += idle
                try {
                    idle.await()
                } finally {
                    whenIdle -= idle
                }
            }
            InFlight.waitForNone(catalogue.dir)
            true
        } == true
        requireOpen()
        if (!quiet) note("downloads: removal did not run because a writer had not stopped")
        return quiet
    }

    /** Retire a paused manager if its live queue contains rows we are erasing. Terminal
     *  rows live only in its index. Media3's removal API copies the shrinking live queue
     *  per song, and its index API reads the entire request to get the row's id. */
    private suspend fun resetIndex(remove: (String) -> Boolean, all: Boolean = false, files: () -> Boolean): Boolean {
        val reopened = if (manager.currentDownloads.any { remove(it.request.id) }) {
            kotlinx.coroutines.CompletableDeferred<Unit>().also {
                reopening = it
                manager.release()
            }
        } else null
        try {
            return onDisk {
                editIndexForRemoval { db ->
                    if (all) {
                        db.delete(indexTable, null, null)
                    } else {
                        val ids = db.query(indexTable, arrayOf("id"), null, null, null, null, null).use { cursor ->
                            buildList {
                                while (cursor.moveToNext()) {
                                    val id = cursor.getString(0)
                                    if (remove(id)) add(id)
                                }
                            }
                        }
                        deleteIndexIds(db, ids)
                    }
                }
                // If interrupted here, the saved catalogue and its files still agree.
                // Startup removes abandoned parts whose index rows are gone.
                requireOpen()
                files()
            }
        } catch (_: IOException) {
            note("downloads: removal could not be recorded")
            return false
        } catch (error: RuntimeException) {
            if (error is CancellationException) throw error
            note("downloads: removal could not be recorded in the index (${error.javaClass.simpleName})")
            return false
        } finally {
            if (reopened != null && !closing) {
                openManager(reopened)
                reopened.await()
            }
        }
    }

    /** Covers being kept with the downloads at this moment (see [keepCover]). */
    private val pinning = MutableStateFlow(0)
    private var coverBackfill: Job? = null
    private val coverJobs = HashSet<Job>()
    private val coverWrites = Any()
    private val coverGeneration = java.util.concurrent.atomic.AtomicLong()

    private fun stopPinning() {
        coverGeneration.incrementAndGet()
        pinning.value = 0
        coverBackfill?.cancel()
        val retired = coverJobs.toList()
        coverJobs.clear()
        retired.forEach { it.cancel() }
        for (request in out) if (request.cover) request.stop()
    }

    /** The lists downloaded whole: fetches whatever they have gained (Windows'
     *  `sync_collections`). `fresh` gets a list as the server has it now, with its songs. */
    data class ListUpdate(
        val list: DownloadedList,
        val songs: List<Song>,
        val beganAtNanos: Long,
        val stillCurrent: () -> Boolean = { true },
    )

    suspend fun topUp(fresh: suspend (DownloadedList) -> ListUpdate?) {
        requireOpen()
        if (reach.value.offline) return
        for (list in catalogue.state.value.collections) {
            requireOpen()
            val (now, songs, beganAtNanos, stillCurrent) = try {
                fresh(list)
            } catch (_: org.medianexus.music.net.ApiError) {
                null
            } ?: continue
            follow(now, songs, beganAtNanos, stillCurrent)
        }
    }

    /**
     * A list downloaded whole, as it is now (a page of it has come from the server): its name,
     * cover and order are kept for browsing offline, and what it has gained is downloaded,
     * quietly. Nothing is taken out: a song gone from the list stays downloaded, as on
     * Windows. Does nothing for a list that isn't downloaded whole.
     */
    suspend fun follow(
        list: DownloadedList,
        songs: List<Song>,
        beganAtNanos: Long = System.nanoTime(),
        stillCurrent: () -> Boolean = { true },
    ) {
        val generation = allRemovals
        val rekeptDuringRemoval = reasked?.lists?.get(list.key)
        val rekept = rekeptDuringRemoval ?: lastRekeptAt[list.key]
        if (rekept != null && beganAtNanos <= rekept) return
        val wish = catalogue.state.value.collections.firstOrNull { it.key == list.key } ?: return
        // A page read from a later wish may cross that removal. An older request, or a
        // page that waited across a second removal, cannot reinstate a previous wish.
        onDisk {}
        afterRemoval {
            if (generation != allRemovals && (rekeptDuringRemoval == null || allRemovals != generation + 1)) return@afterRemoval
            val latestRekeep = lastRekeptAt[list.key]
            if (latestRekeep != null && beganAtNanos <= latestRekeep) return@afterRemoval
            if (!stillCurrent()) return@afterRemoval
            if (!readyToChange { removal ->
                    // A refresh of the group being removed cannot put back its own wish.
                    if (removal.playlist == list.key) emptySet()
                    else songs.mapTo(HashSet()) { it.id }.apply { addAll(list.songs) }
                }) return@afterRemoval
            val kept = onDisk {
                val was = catalogue.collection(list.key)
                if (was !== wish || !stillCurrent()) return@onDisk false
                val next = list.copy(songs = songs.map { it.id }, at = was.at)
                if (next != was && !catalogue.keep(next)) return@onDisk false
                if (list.key == "liked") catalogue.reliked(songs.mapNotNull { s -> s.starred?.takeIf { it.isNotEmpty() }?.let { s.id to it } }.toMap())
                true
            }
            if (kept && !reach.value.offline) {
                val missing = songs.filter { !catalogue.has(it.id) }
                // A song of it already listed as failed is tried again quietly: failing again,
                // it keeps its row, its words and Retry, and is not said again at every look at
                // the list. A song the list has gained is said, as any the person asked for.
                val failed = catalogue.state.value.failed.keys
                if (missing.isNotEmpty()) ask(missing, null, own = false, stillCurrent = stillCurrent,
                    quietIds = missing.mapNotNullTo(HashSet()) { it.id.takeIf(failed::contains) })
            }
        }
    }

    // ---- Covers -----------------------------------------------------------------------------

    /**
     * Keeps a cover with the downloads. With Wi-Fi only on, a cover that isn't on the phone
     * yet is fetched **by the unmetered network, as the songs are**, and not at all if there
     * is none just now (it is asked for again as later songs of the album arrive): the
     * covers of a hundred downloaded songs were two megabytes over mobile data, by the
     * phone's default route, with every song of them held to the Wi-Fi.
     */
    private fun keepCover(id: String) {
        if (closing || clearing) return
        // Own the job before it can wait for Wi-Fi, a server answer, or the pin write.
        val generation = coverGeneration.get()
        pinning.update { it + 1 }
        val job = scope.launch(Dispatchers.Main.immediate, start = kotlinx.coroutines.CoroutineStart.LAZY) { pin(id, generation) }
        coverJobs += job
        job.invokeOnCompletion {
            onMain {
                if (coverJobs.remove(job) && generation == coverGeneration.get()) pinning.update { it - 1 }
            }
        }
        job.start()
    }

    /** Repair earlier downloads on startup using the ordinary pinned-cover route.
     * The cover count can request Wi-Fi but never starts the download keeper. */
    private suspend fun backfillCovers() {
        awaitReady()
        val generation = coverGeneration.get()
        if (!mayPin(generation)) return
        val missing = withContext(disk) {
            val snapshot = catalogue.state.value
            (snapshot.songs.values.map { it.song.coverArt } +
                snapshot.collections.filter { list -> list.songs.any(snapshot.songs::containsKey) }.map { it.coverArt })
                .distinct().filter(covers::needsPin)
        }
        if (missing.isEmpty() || !mayPin(generation)) return
        pinning.update { it + 1 }
        try {
            val fetch = missing.filterNot { covers.pin(it, ::measureOnMain, place = coverPlacement(generation)) { null } }
            if (fetch.isEmpty()) {
                withContext(disk) { unpin(missing) }
                return
            }
            val routeAvailable = kotlinx.coroutines.withTimeoutOrNull(ANSWER_WAIT_MILLIS) {
                combine(unmetered.now, settings, reach) { bound, prefs, reach ->
                    reach.manual || !prefs.downloadWifiOnly || bound != null
                }.first { it }
            } == true
            if (routeAvailable && !reach.value.manual) {
                for (id in fetch) {
                    if (!mayPin(generation) || reach.value.manual) break
                    pin(id, generation)
                }
            }
            withContext(disk) { unpin(missing) }
        } finally {
            if (generation == coverGeneration.get()) pinning.update { it - 1 }
        }
    }

    private fun mayPin(generation: Long) = generation == coverGeneration.get() && !clearing && !closing

    // Only writes hold this monitor. DNS and HTTP can outlive cancellation but they
    // cannot place their bytes after the removal has retired their generation.
    private fun coverPlacement(generation: Long): (() -> Boolean) -> Boolean = { write ->
        synchronized(coverWrites) { if (mayPin(generation)) write() else false }
    }

    private suspend fun pin(id: String, generation: Long) {
        covers.pin(id, ::measureOnMain, place = coverPlacement(generation)) {
            if (!mayPin(generation) || reach.value.manual) return@pin null
            val wifiOnly = settings.value.downloadWifiOnly
            val bound = if (wifiOnly) unmetered.now.value ?: return@pin null else null
            // (No cover is asked of a server known to be out of reach, nor sent by an
            // unmetered network before the server has answered on it: waited for, a while.)
            if (!wifiOnly && reach.value.offline) return@pin null
            if (bound != null && kotlinx.coroutines.withTimeoutOrNull(ANSWER_WAIT_MILLIS) { answersThere.first { answersOn(bound) } } == null) return@pin null
            withContext(Dispatchers.IO) {
                if (!mayPin(generation)) return@withContext null
                val call = (bound?.client ?: route).newCall(okhttp3.Request.Builder().url(api.coverUrl(id, CoverStore.SIZE)).build())
                try {
                    // Cancelled, as a song's transfer is, the moment its way out may no
                    // longer be used.
                    going(bound, call::cancel, cover = true) {
                        call.execute().use { answer ->
                            val type = answer.header("Content-Type").orEmpty().lowercase()
                            if (!answer.isSuccessful || !type.startsWith("image/")) return@use null
                            val source = answer.body.source()
                            if (source.request(MOST_COVER_BYTES + 1)) null else source.buffer.readByteArray()
                        }
                    }
                } catch (_: IOException) {
                    null
                }
            }
        }
    }

    /** A list is no longer downloaded whole: forgotten, on the disk (false: it couldn't be
     *  written, and the list is still wanted), and its own cover (kept with the downloads
     *  when it was asked for) let go if nothing downloaded still uses it. (Off the main
     *  thread.) */
    private fun forgetList(key: String): Boolean {
        val cover = catalogue.collection(key)?.coverArt
        if (!catalogue.forget(key)) return false
        if (!cover.isNullOrEmpty()) unpin(listOf(cover))
        return true
    }

    /** Lets go of the covers nothing downloaded uses any more. (Off the main thread.) */
    private fun unpin(coverIds: Collection<String>): Boolean {
        if (coverIds.isEmpty()) return true
        val still = HashSet<String>()
        catalogue.state.value.songs.values.mapTo(still) { it.song.coverArt }
        catalogue.state.value.collections.mapTo(still) { it.coverArt }
        var changed = false
        var gone = true
        for (id in coverIds.filter { it.isNotEmpty() && it !in still }.distinct()) {
            val name = CoverStore.fileName(id) ?: continue
            if (covers.unpin(id)) changed = true
            else if (File(catalogue.dir, "covers/$name").exists()) gone = false
        }
        if (changed) measureOnMain()
        return gone
    }

    // ---- What Media3 says -------------------------------------------------------------------

    private fun finishOpening() {
        if (closing) return
        if (startupWithdrawing) {
            startupCleanup = scope.launch(Dispatchers.Main.immediate, CoroutineStart.LAZY) {
                asking.withLock { recoverSavedPlaylist() }
            }.also { cleanup ->
                cleanup.invokeOnCompletion {
                    onMain {
                        startupWithdrawing = false
                        gate()
                        measure()
                    }
                }
            }
        }
        opening = false
        gate()
        measure()
        ready.complete(Unit)
        startupCleanup?.start()
    }

    private inner class Listener(private val reopened: kotlinx.coroutines.CompletableDeferred<Unit>?) : DownloadManager.Listener {
        override fun onInitialized(downloadManager: DownloadManager) {
            if (closing) return
            // What was waiting when the app last stopped: its songs, from what they were asked
            // for with. And what a download cut short left in the folder (part files with no
            // download waiting) is cleared away.
            if (reopened != null) { asks.clear(); submittedForRemoval.clear() }
            for (download in downloadManager.currentDownloads) if (!download.isTerminalState && download.state != Download.STATE_REMOVING) ask(download)?.let { asks[it.song.id] = it }
            queue.reset(downloadManager.currentDownloads) { download -> asks[download.request.id]?.song ?: ask(download)?.song }
            if (reopened != null) {
                secondTries.keepOnly(asks.keys)
                reopening = null
                reopened.complete(Unit)
                return
            }
            if (batch.isEmpty()) batch.addAll(asks.keys)
            initialized = true
            gate()
            // What a download cut short left in the folder is cleared away, once, now: before
            // any work is accepted ([ready]), so nothing asked for from here on can have a
            // file of its own in the folder while the sweep looks.
            scope.launch(disk) {
                try {
                    // A quick sign-out and sign-in to the same account makes this engine while
                    // the last one's fetches are still unwinding (Media3 interrupts its tasks
                    // on release and doesn't wait for them), and the two would write the same
                    // part files. The old one's are waited for.
                    val protectSince = if (InFlight.awaitNone(catalogue.dir)) null else {
                        note("downloads: an earlier fetch had not let go of the folder after half a minute; carried on without waiting longer")
                        catalogue.opened
                    }
                    savedRemovalPending = savedRemovalRecord.exists()
                    val busy = withContext(Dispatchers.Main.immediate) {
                        downloadManager.currentDownloads.mapTo(HashSet()) { it.request.id } + asks.keys
                    }
                    if (savedRemovalPending && protectSince == null) recoverSavedPlaylist(startupRows = busy)
                    catalogue.sweep(busy, began = protectSince)
                    val lyricsRemoved = removeLyricsExcept(catalogue.state.value.ids)
                    withContext(Dispatchers.Main.immediate) { lyricsRemovalIncomplete = !lyricsRemoved }
                } finally {
                    main.post(::finishOpening)
                }
            }
            coverBackfill = scope.launch(Dispatchers.Main.immediate) { backfillCovers() }
            // Downloads whose files were found, at sign-in, to be missing or not the length
            // that was recorded: not downloads any more, and fetched again.
            // (Queued, or, if there is no room to queue them, listed as failed for want of
            // room: never dropped while this says they are being fetched.)
            val again = catalogue.wanting.map { it.song }.filter { !catalogue.has(it.id) }
            if (again.isNotEmpty()) note("downloads: ${again.size} marked whole were not (their files are missing or not the length recorded)")
            // And the downloads still waiting for a fresh copy, with none coming and none
            // already tried and failed (those wait to be asked for by hand).
            val snapshot = catalogue.state.value
            val stale = snapshot.songs.values.filter { it.stale && it.song.id !in asks && it.song.id !in snapshot.failed }.map { it.song }
            if (again.isNotEmpty() || stale.isNotEmpty()) {
                val generation = allRemovals
                scope.launch(Dispatchers.Main.immediate) {
                    awaitReady()
                    startupCleanup?.join()
                    afterRemoval {
                        if (!readyToChange()) return@afterRemoval
                        val missing = if (generation == allRemovals) again.filterNot { it.id in calledOff } else emptyList()
                        refetch(missing + stale.filter { catalogue.entry(it.id)?.stale == true })
                    }
                }
            }
            // Songs listed as failed on the network (the server out of reach, or one that
            // kept failing while it answered: PD-P2) are tried again once at each start, once
            // the server may be asked (not offline, by hand or for want of it), as when it
            // comes back. (Those that failed for any other reason wait for Retry.) Nothing new
            // is kept for it: the list of failures was already there.
            if (snapshot.failed.values.any { it.network }) {
                scope.launch(Dispatchers.Main.immediate) {
                    awaitReady()
                    startupCleanup?.join()
                    reach.first { !it.offline }
                    // (Quietly: a song still broken at the server fails again with its row,
                    // its words and Retry, and no toast at every start.)
                    if (!closing) retryFailed(onlyNetwork = true)
                }
            }
        }

        override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) {
            val id = download.request.id
            onPublicationRow?.invoke()
            val currentAsk = if (download.isTerminalState || download.state == Download.STATE_REMOVING) null
                else asks[id] ?: ask(download)
            queue.change(download, currentAsk?.song)
            when (download.state) {
                Download.STATE_COMPLETED -> {
                    asks.remove(id)
                    secondTries.end(id)
                    catalogue.entry(id)?.song?.coverArt?.takeIf { it.isNotEmpty() }?.let { cover ->
                        // Have the artwork kept too, for when the server can't be reached.
                        keepCover(cover)
                    }
                }
                Download.STATE_FAILED -> {
                    val song = asks.remove(id)?.song ?: ask(download)?.song
                    if (song == null) secondTries.end(id)
                    if (song != null) {
                        secondTries.failedAgain(id)
                        val failure = finalException?.let { generateSequence<Throwable>(it) { e -> e.cause }.firstNotNullOfOrNull { e -> e as? DownloadFailure } }
                        // Written off the main thread (and a write that fails, the phone
                        // being full, is said and not thrown: see Catalogue).
                        val failed = Failed(song, failure?.reason ?: "It couldn't be downloaded.", failure?.network ?: true)
                        recordingFailures++
                        scope.launch(Dispatchers.Main.immediate) {
                            try {
                                onDisk { catalogue.failed(failed) }
                            } finally {
                                recordingFailures--
                                secondTries.written(id)
                                publish(urgent = false)
                            }
                        }
                        note("downloads: one failed (${if (failure?.network == true) "the app tries it again by itself" else "see the Downloads list"})")
                    }
                }
                Download.STATE_REMOVING -> {
                    asks.remove(id)
                    secondTries.end(id)
                    selectedRows?.takeUnless { it.waitForFinish }?.heard(id)
                }
                else -> if (currentAsk != null && id !in asks) asks[id] = currentAsk
            }
            if (!clearing && id !in selectedParts) publish(urgent = false)
        }

        override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
            val id = download.request.id
            onPublicationRow?.invoke()
            queue.remove(id)
            asks.remove(id)
            secondTries.end(id)
            submittedForRemoval.remove(id)
            if (selectedRows?.heard(id) == true) return
            if (!clearing) publish()
            // (What had arrived of it has gone with it.)
            measure()
        }

        override fun onIdle(downloadManager: DownloadManager) {
            whenIdle.toList().forEach { it.complete(Unit) }
            if (!clearing) publish()
            measure()
        }


        override fun onDownloadsPausedChanged(downloadManager: DownloadManager, downloadsPaused: Boolean) {
            if (!clearing) publish()
        }
    }

    private fun ask(download: Download): Ask? = download.request.data.takeIf { it.isNotEmpty() }?.let {
        runCatching { json.decodeFromString(Ask.serializer(), String(it)) }.getOrNull()
    }

    /** A publish not urgent is waiting on the main thread (see [publish]). */
    private var publishPosted = false
    private val publishWork = Runnable { publishNow(urgent = false) }
    private var liveBrowseRevision = 0L
    private var nextShownAt = 0L
    private var shownPosted = false
    private val shownWork = Runnable { if (!closing) deliverShown() }

    /**
     * Works out the state from Media3's list and the catalogue, and tells the keeper.
     * `urgent`: at once, and shown at once ([shown]): what a person did. Not urgent (a song
     * arriving or getting further): once, on the main thread's next turn, for all that came
     * while it was busy (P42: with ten thousand songs on their way, working the state out once
     * per arrival and per Media3 event held the main thread for most of each second).
     */
    private fun publish(urgent: Boolean = true, removalStarted: Boolean = false) {
        if (closing) return
        if (Looper.myLooper() != main.looper) {
            main.post { publish(urgent, removalStarted) }
            return
        }
        if (!urgent) {
            if (publishPosted) return
            publishPosted = true
            main.post(publishWork)
            return
        }
        if (publishPosted) main.removeCallbacks(publishWork)
        publishNow(true, removalStarted)
    }

    private fun publishNow(urgent: Boolean, removalStarted: Boolean = false) {
        publishPosted = false
        if (closing || !::manager.isInitialized || reopening != null || (!urgent && clearing)) return
        val publication = if (removalStarted) null else catalogue.takeChanges(changes)
        val snapshot = publication?.snapshot
        val before = now.value
        // Starting the removal changes its progress label. Keep the queue already
        // published until the operation commits, when gate() reads the new contents.
        val next = if (publication == null) before.copy(removing = true) else readState(publication)
        val browseChanged = snapshot != null && liveBrowseRevision != snapshot.browseRevision
        if (snapshot != null) liveBrowseRevision = snapshot.browseRevision
        // (Under the updater's gate: its last look sees a download begin, or its commit came
        // first. Media3 may have begun the bytes a moment before this is told.)
        org.medianexus.music.update.InstallGate.app.locked { now.value = next }
        if (released) return
        if (urgent || now.value !== before || browseChanged) show(urgent)
        if (closing) return
        // Offline by hand, nothing is to be done until it is switched off.
        keeper(next.busy && !reach.value.manual, settings.value.downloadWifiOnly)
        wantsUnmetered(next.busy)
        if (!clearing && queue.hasTransfers) tick() else {
            ticking?.cancel()
            ticking = null
        }
    }

    /** Counts rows inspected by publication in the scale regression test. */
    internal var onPublicationRow: (() -> Unit)? = null

    private fun readState(publication: Catalogue.Publication): DownloadsState {
        val snapshot = publication.snapshot
        val active = queue.snapshot(onPublicationRow)
        batch.update(snapshot, publication.changed, onPublicationRow)
        val held = if (active.isEmpty()) Held.NOTHING else holdsFor()
        val failed = (snapshot.failed as? SongMap<Failed>)?.reversedValues ?: snapshot.failed.values.toList().asReversed()
        return DownloadsState(
            downloaded = snapshot.songs,
            active = active,
            failed = failed,
            secondTries = secondTries.besides(snapshot.failed),
            onlySecondTries = secondTries.areAll(asks.size),
            collections = snapshot.collections,
            held = held,
            batchTotal = batch.size,
            batchDone = batch.done,
            batchFailed = batch.failures,
            batchFailedQuietly = batch.quietFailures,
            settled = initialized,
            occupied = occupied,
            recordingFailures = recordingFailures > 0,
            hasRemovableFiles = hasRemovableFiles,
            removing = clearing,
            overview = snapshot.overview,
            removingGroup = removingGroup,
        )
    }

    private fun show(urgent: Boolean) {
        if (urgent || android.os.SystemClock.uptimeMillis() >= nextShownAt) {
            deliverShown()
        } else if (!shownPosted) {
            shownPosted = true
            main.postAtTime(shownWork, nextShownAt)
        }
    }

    /** The same delivery for both routes. The timer carries a deadline and reads live here. */
    private fun deliverShown() {
        if (shownPosted) main.removeCallbacks(shownWork)
        shownPosted = false
        if (released) return
        val live = now.value
        if (shownNow.value === live && browseNow.value == liveBrowseRevision) return
        nextShownAt = android.os.SystemClock.uptimeMillis() + SHOWN_EVERY_MILLIS
        shownNow.value = live
        if (!released) browseNow.value = liveBrowseRevision
    }

    /**
     * An unmetered network is asked of the system only while something waits for one: a
     * song (`songs`), or a cover kept with the downloads ([pinning]). (It used to be let go
     * as the last song arrived, while that song's cover still needed it.)
     */
    private fun wantsUnmetered(songs: Boolean = now.value.active.isNotEmpty()) {
        unmetered.want((songs || pinning.value > 0) && settings.value.downloadWifiOnly && !reach.value.manual && !closing)
    }

    /** While something is arriving, how far it has got is looked at twice a second. */
    private fun tick() {
        if (ticking?.isActive == true) return
        ticking = scope.launch(Dispatchers.Main.immediate) {
            var ticks = 0
            while (true) {
                delay(TICK_MILLIS)
                publish(urgent = false)
                // (What is part-way takes room too.)
                if (++ticks % MEASURE_EVERY_TICKS == 0) measure()
            }
        }
    }

    /** Everything in the downloads folder, as last added up (see [DownloadsState.occupied]). */
    private var occupied = -1L
    private var hasRemovableFiles = false
    private var lyricsRemovalIncomplete = false
    private var measuring: Job? = null
    private var measureAgain = false

    /**
     * Adds up what the downloads folder holds, off the main thread, one count at a time (a
     * change while one is out is counted after it): every file under it, whoever's it is.
     * What the person is told the downloads take must be what removing them would give back.
     */
    private var lastMeasured: Long? = null

    private fun measureOnMain() = onMain { measure() }

    internal fun offlineLyricsChanged() = measureOnMain()

    private fun spaceOnDisk(): Pair<Long, Boolean> {
        val total = runCatching { catalogue.dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(-1L)
        return (if (total >= 0L) total + downloadedLyricsBytes() else total) to catalogue.hasRemovableFiles()
    }

    private fun measure() {
        // Startup requests a survey after the sweep, once its results are safe to show.
        if (closing || clearing || opening) return
        if (measuring?.isActive == true) {
            measureAgain = true
            return
        }
        // (At most once every MEASURE_GAP_MILLIS: in a burst the folder changes with every song,
        // and walking thousands of files each time took a core of its own, P42.)
        val wait = lastMeasured?.let { (it + MEASURE_GAP_MILLIS - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0) } ?: 0L
        measuring = scope.launch(storageIo) {
            if (wait > 0) delay(wait)
            val (total, removable) = spaceOnDisk()
            withContext(Dispatchers.Main.immediate) {
                if (closing) return@withContext
                lastMeasured = android.os.SystemClock.uptimeMillis()
                measuring = null
                val left = removable || lyricsRemovalIncomplete
                if (total >= 0 && (total != occupied || left != hasRemovableFiles)) {
                    occupied = total
                    hasRemovableFiles = left
                    publish(urgent = false)
                }
                if (measureAgain) {
                    measureAgain = false
                    measure()
                }
            }
        }
    }

    private fun stopEverything() {
        for (request in out) request.stop()
    }

    /** The keeper's delayed retry reads this on main from the current account. */
    internal fun keeperNeed(): Pair<Boolean, Boolean>? {
        if (closing || !initialized) return null
        val waiting = if (reopening != null) now.value.busy
        else manager.currentDownloads.any { !it.isTerminalState && it.state != Download.STATE_REMOVING }
        return (!reach.value.manual && waiting) to settings.value.downloadWifiOnly
    }

    /** The catalogue changed (a song arrived, was removed): published. */
    fun refresh() = onMain { publish() }

    /** The account has gone: its downloads stop here (they carry on when it is back). */
    fun release() {
        if (!releaseRequested.compareAndSet(false, true)) return
        onMain {
            released = true
            catalogue.stopObserving(changes)
            main.removeCallbacks(publishWork)
            main.removeCallbacks(shownWork)
            publishPosted = false
            shownPosted = false
            askingThere?.cancel()
            stopPinning()
            measuring?.cancel()
            startupCleanup?.cancel()
            stopEverything()
            unmetered.want(false)
            ticking?.cancel()
            if (::manager.isInitialized) manager.release()
            reopening?.complete(Unit)
            whenIdle.toList().forEach { it.complete(Unit) }
            selectedRows?.finished?.complete(Unit)
            route = http
            ready.complete(Unit)
        }
    }

    // ---- The downloader ---------------------------------------------------------------------

    /** Makes our own downloader for each song (see the class). */
    private inner class Factory : DownloaderFactory {
        override fun createDownloader(request: DownloadRequest): Downloader {
            val ask = request.data.takeIf { it.isNotEmpty() }?.let { runCatching { json.decodeFromString(Ask.serializer(), String(it)) }.getOrNull() }
            return SongDownloader(request.id, ask)
        }
    }

    private inner class SongDownloader(private val id: String, private val ask: Ask?) : Downloader {
        /** The attempt under way, and whether Media3 has called this download off. */
        @Volatile private var fetch: SongFetch? = null

        /** The client the last attempt went out on (the server is asked by the same, see
         *  [answersBy]). */
        @Volatile private var lastClient: OkHttpClient = http
        private val called = java.util.concurrent.CountDownLatch(1)
        private val cancelled get() = called.count == 0L

        override fun download(progressListener: Downloader.ProgressListener?) {
            // A timed-out startup withdrawal can still have untouched queue rows.
            // They no longer own a wish and must not reach the server.
            if (id in obsoleteStartupRows) return
            val ask = ask ?: throw IllegalStateException("A download with nothing to say what it is")
            val form = SavedForm(ask.bitrate, ask.suffix)
            InFlight.enter(catalogue.dir)
            try {
                fetchUntilSettled(ask, form, progressListener)
            } finally {
                InFlight.leave(catalogue.dir)
            }
            main.post { publish(urgent = false) }
        }

        /**
         * The way one attempt goes out, decided **for each attempt, as it begins** (a
         * downloader that had been running kept the client it was made with, whatever had
         * changed since).
         *
         * With Wi-Fi only on: the unmetered network the system has given, and nothing else.
         * The attempt is bound to it, and stops when it is no longer that network (gone, or
         * turned metered), or Wi-Fi only was switched on after an unbound attempt began.
         * With Wi-Fi only off: the phone's own route, or the network Android gave the job.
         */
        private fun attempt(): SongFetch {
            val wifiOnly = settings.value.downloadWifiOnly
            val bound = if (wifiOnly) unmetered.now.value ?: throw RouteGone() else null
            // (Nothing by a network the server hasn't answered on yet: see [gate].)
            if (bound != null && !answersOn(bound)) throw NotAnswered()
            if (bound != null) noteIfTheJobIsElsewhere(bound)
            val client = bound?.client ?: route
            lastClient = client
            return SongFetch(
                client, catalogue, check,
                // (The one other thing a download may ask of the server, by the same way, and
                // cancelled as the transfer is.)
                refresh = { id -> asTheServerHasIt(client, bound, id) },
                mayRun = { mayStill(bound) },
                // Half of what is always kept spare: the estimate made when this was asked
                // for may be out, and other things fill a phone too.
                room = { catalogue.dir.usableSpace >= spare() / 2 },
                calledOff = { id in calledOff },
            ).also { it.bound = bound }
        }

        private fun fetchUntilSettled(ask: Ask, asked: SavedForm, progressListener: Downloader.ProgressListener?) {
            var tries = 0
            // A file this phone was found to have no decoder for is not fetched as it is
            // again: the server's conversion, as streaming asks for one it can't play.
            var form = if (!asked.converted && catalogue.convertsFor(ask.song)) convertedForm() else asked
            // What the last fetch brought, if it was a song with something wrong with it.
            var before: Flawed? = null
            while (true) {
                var now: SongFetch? = null
                /** The most of the song this try has had. */
                var reached = 0L
                try {
                    if (cancelled) throw Cancelled()
                    // Paced (PD-P2): a song whose last try failed waits its turn, here as in a
                    // task Media3 has started again since. Called off meanwhile: stopped.
                    val wait = songTries.waitFor(id)
                    if (wait > 0 && pacing.wait(wait, called)) throw Cancelled()
                    if (cancelled) throw Cancelled()
                    now = attempt()
                    fetch = now
                    if (cancelled) throw Cancelled()
                    val entry = going(now.bound as? org.medianexus.music.net.BoundRoute, now::routeGone) {
                        now.fetch(ask.song, form, api.streamUrl(ask.song.id, form.bitrate), before) { got, total ->
                            if (got > reached) reached = got
                            progressListener?.onProgress(total, got, if (total > 0) 100f * got / total else C.PERCENTAGE_UNSET.toFloat())
                        }
                    }
                    songTries.came(id)
                    // Kept knowing something is wrong with it: the same bytes came twice.
                    if (entry.flaw.isNotEmpty() && before != null) {
                        note("downloads: one came twice the same, with the same flaw (${wordsFor(before.fault)}): the server's own copy has it. It is kept as it is, and marked downloaded")
                    }
                    break
                } catch (e: NotAnswered) {
                    // The server hasn't answered yet on the network this would go by (it has
                    // only just come): [gate] holds the downloads until it has, and Media3
                    // stops this one; if the answer comes first, it goes on.
                    main.post { gate() }
                    if (called.await(STOP_WAIT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)) throw InterruptedException("Stopped")
                    continue
                } catch (e: Cancelled) {
                    // Stopped by Media3 (cancelled, the network went, offline): not a failure.
                    // (Only then: Media3 takes an interruption it didn't ask for as success.)
                    throw InterruptedException("Stopped")
                } catch (e: RouteGone) {
                    // The network this was bound to may no longer be used, or there is none
                    // to bind to. If the system has already given another (one unmetered
                    // network taking over from another), it is carried on with by that one,
                    // now. If not, [gate] has seen the same and is stopping everything, by
                    // Media3: waited for, so this ends as "stopped", which it is. If that
                    // doesn't come (the network was back at once), it is one more try.
                    main.post { gate() }
                    if (!cancelled && settings.value.downloadWifiOnly && unmetered.now.value.let { it != null && it !== now?.bound }) continue
                    if (called.await(STOP_WAIT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)) throw InterruptedException("Stopped")
                    throw DownloadFailure("Waiting for Wi-Fi.", network = true)
                } catch (e: DownloadFailure) {
                    // **The try didn't get the song by the network** (dropped, silent, an error
                    // answer, no way through). Is it the server, or this song? The server is
                    // asked, by the same way, at once (PD-P2):
                    // - It answers: it is this song that isn't coming. Nothing is held, and
                    //   the try counts towards its end ([SongTries]: listed as failed after
                    //   [ENOUGH_FAILURES] in a row). (It used to hold every download and ask
                    //   again: "Can't reach server" for a server that was there, and the song
                    //   started afresh by Media3, its count back at nought, for ever.)
                    // - It doesn't (or the music sign-in is being renewed): the server or the
                    //   network has gone. Everything waits for it, as before, and nothing
                    //   counts.
                    // Either way the next try is paced, here, by the downloader itself.
                    if (e.network) {
                        val bound = now?.bound as? org.medianexus.music.net.BoundRoute
                        val answered = e.reason != SongFetch.SIGN_IN_RENEWING && answersBy(lastClient, bound)
                        if (!answered) {
                            if (bound != null) {
                                // Bound to the unmetered network, and it didn't get there. Wi-Fi
                                // only: no other network is tried. The server is asked again on
                                // that one before anything more is sent by it (see [lostOn]).
                                lostOn(bound)
                            } else if (route !== http) {
                                // On the network the job was given, and it didn't get there: the
                                // next try goes by the phone's own route instead (each attempt
                                // takes the route as it then is).
                                route = http
                                note("downloads: the network Android gave the job didn't reach the server; the phone's own route is used")
                            }
                            // (The app's own watch on the server is told only of its own route.)
                            if (bound == null) reachedFailed()
                        }
                        val hurried = songTries.hurried
                        if (songTries.failed(id, answered, reached)) {
                            note(if (hurried) "downloads: one more failed after $ENOUGH_SONGS songs in a row had; listed as failed" else "downloads: one failed $ENOUGH_FAILURES times in a row while the server answered; listed as failed")
                            throw Final(DownloadFailure(endedWords(e.reason), network = true))
                        }
                        continue
                    }
                    // The file as it is arrived whole, and nothing on this phone decodes
                    // what is in it (an ALAC in an .m4a, say): never marked as a download.
                    // The server's conversion is downloaded in its place. Remembered only if
                    // the phone said so: a question that couldn't be put is a no for now.
                    if (e.undecodable && !form.converted) {
                        if (e.phoneSaid) catalogue.mustConvert(ask.song)
                        form = convertedForm()
                        before = null
                        note(if (e.phoneSaid) "downloads: the phone can't decode one as it is; the server's conversion is downloaded instead" else "downloads: the phone couldn't be asked whether it decodes one; the server's conversion is downloaded instead, this time")
                        continue
                    }
                    // What arrived was not the song, whole: fetched afresh, a few times, by
                    // itself (the server's next answer may be right). Anything else won't
                    // come right by asking again at once: final.
                    // (Once only, of a conversion broken off when song after song has been.)
                    if (e.again && ++tries < VERIFY_TRIES && !(e.unfinished && songTries.hurried)) {
                        before = e.flawed
                        note("downloads: one didn't pass its checks, and is fetched again")
                        continue
                    }
                    if (e.reason == SongFetch.NO_ROOM) note("downloads: one was stopped: the phone is nearly out of space")
                    if (e.unfinished) songTries.gaveUp(id) else songTries.forget(id)
                    // (The server never finished making it, and may yet: listed as one the app
                    // tries again by itself, at its next start or when the server is back.)
                    throw Final(if (e.unfinished) DownloadFailure(e.reason, network = true) else e)
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Final) {
                    throw e
                } catch (e: Exception) {
                    // Anything else (it shouldn't happen): final, in words of the app's own.
                    // Media3 writes a download's final failure to the system log with its
                    // message and causes, and an exception from the network's own code can
                    // name the server.
                    songTries.forget(id)
                    throw Final(DownloadFailure("It couldn't be downloaded (${e.javaClass.simpleName})."))
                }
            }
        }

        override fun cancel() {
            called.countDown()
            fetch?.cancel()
        }

        override fun remove() {
            // Removed or cancelled: whatever had arrived of it goes. (Not a copy already
            // downloaded: a download is unmarked and deleted only by [drop], which is not
            // what cancelling the fetch of a fresh copy of one asks for.) Asked for again,
            // it is tried at once.
            songTries.forget(id)
            if (id in selectedParts) return // The selected batch scans the folder once.
            val stem = SongFetch.stem(id)
            catalogue.dir.listFiles()?.forEach { if (SongFetch.stemOfPart(it.name) == stem) it.delete() }
        }
    }

    /** The form a song the phone can't play as it is is downloaded in (see [savedForm]). */
    private fun convertedForm(): SavedForm = settings.value.downloadQuality.let { SavedForm(if (it == 0) 320 else it, "mp3") }

    private fun wordsFor(fault: Fault): String = when (fault) {
        Fault.NO_DECODER -> "it holds what this phone can't decode"
        Fault.CUT_SHORT -> "it stops before the song's end"
        Fault.WRONG_LENGTH -> "it does not run as long as the library says the song does"
        Fault.DAMAGED -> "it can't be read through to its end"
        Fault.NOT_A_SONG -> "it is not a song"
    }

    // ---- Downloads that turn out not to play --------------------------------------------------

    /** Songs fetched again in this run of the app because their downloads didn't play: one
     *  whose fresh copy fails too is not fetched a third time. */
    private val demoted = HashSet<String>()

    /**
     * A downloaded file failed when it was played, for a reason that is the file's own (it
     * couldn't be read, or parsed, or holds what this phone can't decode): **it needs a fresh
     * copy**, and is fetched again as soon as the server can be reached. **Nothing is deleted
     * meanwhile.** The copy that failed stays a download, on the phone, played with no server
     * as far as it plays, and shown as on its way again; the new copy takes its place only
     * once it has arrived and been verified. (It used to be unmarked and deleted on the spot,
     * so a song that stumbled once in a dead spot was gone until there was a signal again.)
     *
     * Only that file: `file` and `modified` are the name and modification time of the copy
     * that failed (0: whatever the entry has), and a download that has been replaced since is
     * left alone. `beyondThePhone`: what failed was the phone's decoding of the file as it
     * is; that is remembered, on the disk, and the fresh copy is the server's conversion.
     * And only once in a run of the app: a fresh copy that fails too is listed as failed,
     * with the reason, not fetched over and over.
     *
     * Returns once that is on the disk: whether the download now stands as needing a fresh
     * copy (so that the player may turn to the server's).
     */
    suspend fun demote(id: String, file: String, modified: Long, why: String, beyondThePhone: Boolean = false): Boolean =
        withContext(Dispatchers.Main.immediate) {
            afterRemoval {
                if (!readyToChange()) return@afterRemoval false
                var already = false
                val entry = onDisk {
                    val was = catalogue.entry(id)?.takeIf { it.file == file && (modified == 0L || it.modified == 0L || it.modified == modified) }
                        ?: return@onDisk null
                    already = was.stale
                    if (beyondThePhone && was.bitrate == 0) catalogue.mustConvert(was.song)
                    catalogue.stale(was)
                } ?: return@afterRemoval false
                if (already) return@afterRemoval true
                note("downloads: one marked whole $why: it is kept, and a fresh copy is fetched to take its place")
                if (demoted.add(id)) refetch(listOf(entry.song))
                else onDisk { catalogue.failed(Failed(entry.song, "It was downloaded again and still wouldn't play.")) }
                true
            }
        }

    /**
     * The player found a download's file not to be the length recorded. Recheck when this
     * request gets its turn, then unmark and ask for it again in the same turn.
     */
    fun notWhole(id: String) {
        scope.launch(Dispatchers.Main.immediate) {
            afterRemoval {
                if (!readyToChange()) return@afterRemoval
                val was = onDisk { catalogue.dropIfNotWhole(id) } ?: return@afterRemoval
                manager.removeDownload(id)
                note("downloads: one marked whole was not (its file is not the length recorded): it is no longer a download")
                refetch(listOf(was.song))
            }
        }
    }

    /** Called under [asking] for downloads still wanted after any earlier removal. */
    private suspend fun refetch(songs: List<Song>) {
        if (songs.isEmpty()) return
        val asked = ask(songs, null, own = false)
        if (asked == Asked.RemovalPending || asked == Asked.QueueUnavailable) return
        if (asked is Asked.NoRoom) {
            note("downloads: ${songs.size} to be fetched again could not be queued: not enough room on the phone. They are listed as failed")
            onDisk { for (song in songs) if (catalogue.entry(song.id)?.stale != false) catalogue.failed(Failed(song, "Not enough room on the phone to download it again.")) }
        } else {
            note("downloads: ${songs.size} are fetched again")
        }
    }

    /** The song as the server's library has it now, for a download whose size or length isn't
     *  what was expected (see [SongFetch]). Null if the server has no such song. */
    private fun asTheServerHasIt(by: OkHttpClient, bound: org.medianexus.music.net.BoundRoute?, id: String): Song? = try {
        kotlinx.coroutines.runBlocking {
            val asking = coroutineContext[Job]!!
            // Cancelled, as the transfer is, the moment its way out may no longer be used.
            going(bound, { asking.cancel() }) { (if (by === http) api else api.over(by)).song(id) }.takeIf { it.id == id }
        }
    } catch (_: kotlinx.coroutines.CancellationException) {
        throw RouteGone()
    } catch (e: org.medianexus.music.net.ApiError) {
        // It is there and says no (the song has gone): nothing newer to go by. Anything else
        // is the server not being reachable to ask.
        if (e is org.medianexus.music.net.ApiError.Server && !e.signInRefused) null else throw IOException("The server couldn't be asked", java.net.ConnectException())
    }

    /**
     * Whether the server answers now, asked (a ping) by the way a try just failed on: `by`,
     * bound to `bound` if that is set (PD-P2). A sign-in it won't take is still the server
     * answering, as for [askOn]. Cancelled, as the transfer is, if that way may no longer be
     * used (no answer, then); called off by Media3, the thread's interruption ends it.
     */
    private fun answersBy(by: OkHttpClient, bound: org.medianexus.music.net.BoundRoute?): Boolean = try {
        kotlinx.coroutines.runBlocking {
            val asking = coroutineContext[Job]!!
            going(bound, { asking.cancel() }) { (if (by === http) api else api.over(by)).ping(quiet = true) }
        }
        true
    } catch (e: InterruptedException) {
        throw e
    } catch (_: kotlinx.coroutines.CancellationException) {
        false
    } catch (e: org.medianexus.music.net.ApiError) {
        e.signInRefused
    } catch (_: Exception) {
        // (Anything else is no answer: nothing counts, and nothing is made final by it.)
        false
    }

    /**
     * The words a song is listed with when it has failed [ENOUGH_FAILURES] times while the
     * server answered. Silent ("The server took too long to answer.") and an error answer ("The
     * server couldn't send it (HTTP …).") keep their own. A connection that ended before the
     * song was whole, before or after its first byte, is said plainly: [CUT_SHORT]. That is
     * what the fetch gives a reset connection ("Can't reach the server.", which the server
     * answering says it wasn't), and, by its catch-all, a connection OkHttp found ended early
     * ("It couldn't be saved (ProtocolException).", "(IOException)" for one ended before the
     * answer's head, "(StreamResetException)" over HTTP/2), which blames the phone and names
     * an exception.
     */
    private fun endedWords(reason: String): String =
        if (reason == SongFetch.CANT_REACH || reason.startsWith(SAVE_CATCH_ALL)) CUT_SHORT else reason

    /** The server hasn't yet answered on the network an attempt would go by. */
    private class NotAnswered : IOException()

    /** The clock a song's tries are paced by, and the wait between them: the real ones, or a
     *  test's stand-in (see [pacingForTests]). */
    internal interface Pacing {
        /** Now, in milliseconds (only differences count). */
        fun now(): Long

        /** Waits `millis`, or until `called` is let go (Media3 has called the download off):
         *  true if it was. */
        fun wait(millis: Long, called: java.util.concurrent.CountDownLatch): Boolean
    }

    private object RealPacing : Pacing {
        override fun now(): Long = System.nanoTime() / 1_000_000
        override fun wait(millis: Long, called: java.util.concurrent.CountDownLatch): Boolean =
            called.await(millis, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** A test's own clock for the pace of tries (set before anything is asked for). */
    @Volatile internal var pacingForTests: Pacing? = null
    private val pacing: Pacing get() = pacingForTests ?: RealPacing

    /** The tries at each song in this run of the app (PD-P2). */
    private val songTries = SongTries { pacing.now() }

    /** A failure that trying again won't help: passed to Media3 as final. */
    private class Final(cause: DownloadFailure) : RuntimeException(cause.reason, cause)

    /** Told when a download couldn't reach the server (see [SongDownloader]). */
    @Volatile var reachedFailed: () -> Unit = {}

    private fun openManager(reopened: kotlinx.coroutines.CompletableDeferred<Unit>? = null) {
        manager = DownloadManager(context, index, Factory()).apply {
            pauseDownloads()
            maxParallelDownloads = AT_ONCE
            minRetryCount = RETRIES
            // The engine's gate decides whether its network is usable, including servers
            // on home Wi-Fi that Android does not count as reaching the internet.
            requirements = Requirements(0)
            addListener(Listener(reopened))
        }
    }

    // Last in the class, and it must stay so: when the engine is made on the main thread this
    // runs at once, inside the constructor, and everything declared above must already have
    // its starting value. (Placed before the fields it uses, it found "not yet open" false,
    // and let Media3 start downloads before the folder had been swept.)
    init {
        onMain {
            if (closing) return@onMain
            openManager()
            follow()
        }
    }

    companion object {
        /** Songs fetched at a time. */
        const val AT_ONCE = 2

        /** Media3's own tries, after the first, at what is still passed to it to try again
         *  (a try whose Wi-Fi went: "Waiting for Wi-Fi."). A song that fails on the network is
         *  tried again by the downloader itself, paced ([PACE_MILLIS]), not by Media3. Media3
         *  counts afresh whenever more of it has arrived. */
        const val RETRIES = 5

        /** Room left on the phone after a batch of downloads, so they never fill it to the
         *  brim (Windows' `SPARE`). */
        const val SPARE = 500L * 1024 * 1024

        private const val TICK_MILLIS = 500L

        /** At most one change of what is drawn this often while songs keep arriving (see
         *  [shown]): four a second reads as steady counting, and a song's own progress moves
         *  only every [TICK_MILLIS] anyway, so nothing a person watches lags by more than a
         *  quarter of a second; twenty arrivals a second become four redraws. */
        const val SHOWN_EVERY_MILLIS = 250L

        /** The folder is added up at most this often (what it takes up is a number on a page). */
        private const val MEASURE_GAP_MILLIS = 2_000L

        /** A cover larger than this is not one. */
        private const val MOST_COVER_BYTES = 16L * 1024 * 1024

        /** How long Remove all waits for Media3 to let go of what it was fetching. */
        private const val LET_GO_MILLIS = 10_000L
        private const val LARGE_REMOVAL = 64
        private const val SELECTED_QUEUE_CHUNK = 32
        /** Under SQLite's limit on bound parameters on the oldest supported devices. */
        private const val INDEX_DELETE_CHUNK = 500

        /** How long a transfer whose network has gone waits to be stopped by Media3 (which
         *  [gate] is seeing to) before it gives the try up as failed. */
        private const val STOP_WAIT_MILLIS = 5_000L

        /** How long a cover waits for the server to answer on a network that has just come
         *  (then it is not kept this time, as with no network). */
        private const val ANSWER_WAIT_MILLIS = 60_000L

        /** While songs arrive, the folder is added up again every this many ticks. */
        private const val MEASURE_EVERY_TICKS = 10

        /** How many times a download that fails its checks is fetched, in all, before it is
         *  listed as failed. */
        const val VERIFY_TRIES = 3

        /** PD-P2: the wait before a song's next try after its 1st, 2nd, ... failure on the
         *  network in a row (the last, for every one after). The first try again goes at
         *  once, as the released app's did (Media3's own first retry), so a blip mends at once
         *  (`NeverWaitsTest` holds a cut-off download to resuming in the released app's time);
         *  then longer each time. At most five tries at one song in any minute; one a minute
         *  after the first few. */
        val PACE_MILLIS = longArrayOf(0L, 2_000L, 6_000L, 20_000L, 40_000L, 60_000L)

        /** PD-P2: a song that has failed this many times in a row **while the server
         *  answered** is listed as failed, with Retry (see [SongTries]). */
        const val ENOUGH_FAILURES = 6

        /** This many different songs given all their tries, one after another with none arriving
         *  between, and it is the server and not the songs: each other song is then asked for
         *  once, with no waiting, until one arrives or something is asked for afresh. Three,
         *  because [AT_ONCE] are fetched together: two may be broken songs side by side, and
         *  while a third is given its minute the other place brings any song that can come.
         *  (Three hundred songs, by sum: a server that refuses at once is done with in two or
         *  three minutes, where it took nearly three hours; one that hangs until the phone's
         *  own 30 s limit takes about 80 minutes, where it took ten hours. Never quicker than
         *  one try each: the songs behind a lost album may all be there.) */
        const val ENOUGH_SONGS = 3

        /** The words a song whose connection kept ending before it was whole is listed with
         *  (see [endedWords]): the fetch's own for an answer shorter than it said it was. */
        const val CUT_SHORT = "The download was cut short."

        /** How `SongFetch.failure` begins the words of a failure it has no words of its own
         *  for: "It couldn't be saved (ProtocolException)." */
        private const val SAVE_CATCH_ALL = "It couldn't be saved ("

        /** "340 MB", "12.4 GB" (Windows' `size_label`). */
        fun sizeLabel(bytes: Long): String {
            val megabytes = bytes / (1024.0 * 1024.0)
            return if (megabytes >= 1024.0) "%.1f GB".format(megabytes / 1024.0) else "%.0f MB".format(megabytes)
        }
    }
}

/**
 * The fetches under way into each downloads folder, across every engine there has been for
 * it in this run of the app: so that a new engine for a folder can wait for an old one's
 * fetches to finish unwinding before it touches the same files (see `Downloads`).
 */
internal object InFlight {
    private val counts = HashMap<String, Int>()
    private val quiet = HashMap<String, kotlinx.coroutines.CompletableDeferred<Unit>>()
    private val lock = Object()

    fun enter(dir: File) = synchronized(lock) {
        counts[dir.path] = (counts[dir.path] ?: 0) + 1
    }

    /** How many fetches are under way into `dir` now. */
    fun count(dir: File): Int = synchronized(lock) { counts[dir.path] ?: 0 }

    fun leave(dir: File) {
        val signal = synchronized(lock) {
            val left = (counts[dir.path] ?: 1) - 1
            if (left > 0) {
                counts[dir.path] = left
                null
            } else {
                counts.remove(dir.path)
                lock.notifyAll()
                quiet.remove(dir.path)
            }
        }
        signal?.complete(Unit)
    }

    suspend fun waitForNone(dir: File) {
        while (true) {
            val signal = synchronized(lock) {
                if ((counts[dir.path] ?: 0) == 0) return
                quiet.getOrPut(dir.path) { kotlinx.coroutines.CompletableDeferred() }
            }
            signal.await()
        }
    }

    /** Waits until nothing is being fetched into `dir`. Not for ever: a fetch that never
     *  lets go (it is interrupted, and should within moments) is not waited for past
     *  [MOST_MILLIS]. Returns whether the folder came free. */
    fun awaitNone(dir: File): Boolean = synchronized(lock) {
        val until = System.nanoTime() + MOST_MILLIS * 1_000_000
        while ((counts[dir.path] ?: 0) > 0) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) return@synchronized false
            lock.wait(left)
        }
        true
    }

    private const val MOST_MILLIS = 30_000L
}

/**
 * **The tries at each song that failed on the network, in this run of the app** (PD-P2). Kept
 * here, in memory, and nowhere else: a song whose task Media3 starts again (the downloads held
 * and let go, the network changed) is still paced and still counted; at the next start of
 * the app every song is tried afresh.
 *
 * - **Paced**: after each failure the next try waits [Downloads.PACE_MILLIS] (the first goes
 *   at once, then 2 s, longer each time, up to a minute), whatever the failure was (dropped,
 *   silent, an error answer).
 *   Before this, a song whose connection was dropped was asked for about 20 times a second,
 *   without end (PD-P1).
 * - **An end**: a song that has failed [Downloads.ENOUGH_FAILURES] times in a row **while the
 *   server answered** is done with ([failed] says so), and is listed as failed, with Retry.
 *   A failure while the server didn't answer counts for nothing towards that: the app waits
 *   for the server, as it always has. (Still paced.)
 * - **Bytes arriving** begin it all again: a try that brought more of the song than any before
 *   it was getting somewhere, as Media3's own count has it.
 * - **Song after song**: when [Downloads.ENOUGH_SONGS] different songs in a row have been given
 *   up on, the others are [hurried]: one try each, unless it brought more of the song.
 *   Always that one, however slow: the songs that failed may be the ones that are gone, an
 *   album say, and the rest there. (The next round asks in the same order, so songs passed
 *   over here would be passed over every time.) One song arriving, or
 *   anything asked for afresh (by hand, at a start, when the server is back), ends it.
 */
internal class SongTries(private val clock: () -> Long) {
    private class Run(var inARow: Int = 0, var all: Int = 0, var nextAt: Long = 0, var most: Long = 0)

    private val runs = HashMap<String, Run>()

    /** The songs given up on since one last arrived or something was asked for. */
    private val givenUp = HashSet<String>()

    /** The rest get one try each, with no waiting. */
    @get:Synchronized val hurried: Boolean get() = givenUp.size >= Downloads.ENOUGH_SONGS

    /** How long the song's next try is to wait from now (0: it may go now). */
    @Synchronized
    fun waitFor(id: String): Long = runs[id]?.let { maxOf(0L, it.nextAt - clock()) } ?: 0L

    /**
     * A try at `id` failed on the network. `answered`: the server answered when asked straight
     * after; `reached`: the most of the song that try had (bytes). Returns true if that is the
     * end of it: [Downloads.ENOUGH_FAILURES] in a row while the server answered. (Then the song
     * is forgotten here, as it is listed as failed, and Retry begins afresh.) Or the first
     * that brought no more of the song, when [hurried].
     */
    @Synchronized
    fun failed(id: String, answered: Boolean, reached: Long): Boolean {
        val run = runs.getOrPut(id) { Run() }
        val further = reached > run.most
        if (further) {
            run.most = reached
            run.inARow = 0
            run.all = 0
        }
        run.all++
        if (answered) run.inARow++
        if (run.inARow >= Downloads.ENOUGH_FAILURES || answered && hurried && !further) {
            gaveUp(id)
            return true
        }
        run.nextAt = clock() + Downloads.PACE_MILLIS[minOf(run.all, Downloads.PACE_MILLIS.size) - 1]
        return false
    }

    /** The song is listed as failed for the server's trouble, not the song's own. */
    @Synchronized
    fun gaveUp(id: String) {
        givenUp += id
        runs.remove(id)
    }

    /** The song came: the server can make songs. */
    @Synchronized
    fun came(id: String) {
        runs.remove(id)
        afresh()
    }

    /** Something was asked for: whatever the server could not do before, it is asked again. */
    @Synchronized
    fun afresh() {
        givenUp.clear()
    }

    /** The song was listed as failed, or is no longer asked for: nothing more to pace. */
    @Synchronized
    fun forget(id: String) {
        runs.remove(id)
    }

    /** How many tries in a row have failed while the server answered (for tests). */
    @Synchronized
    fun inARow(id: String): Int = runs[id]?.inARow ?: 0
}
