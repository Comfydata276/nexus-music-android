package org.medianexus.music.downloads

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.medianexus.music.Reach
import org.medianexus.music.AccountGraph
import org.medianexus.music.AccountWiring
import org.medianexus.music.R
import org.medianexus.music.closeAndJoin
import org.medianexus.music.graph
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.net.Subsonic
import org.medianexus.music.store.CoverStore
import org.medianexus.music.store.Account
import org.medianexus.music.store.AccountDirs
import org.medianexus.music.store.Settings
import org.medianexus.music.playback.Choices
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.downloads.DownloadedListPage
import org.medianexus.music.ui.lists.SongListPage
import org.medianexus.music.ui.parts.HeroData
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.PageFeed
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

/**
 * The downloads on Media3's real download manager (its queue, its database, its tasks and
 * the way it stops them), with our own downloader, against a stand-in server. What is
 * waited for here is another thread's work (a download arriving): the test lets the main
 * thread run until it is so; the order of what happens is the test's to decide. A transfer
 * that must still be on its way when something else happens is held at a [Gate], never
 * slowed: a slowed one now and then finished first on a busy machine.
 */
@RunWith(RobolectricTestRunner::class)
class DownloadsTest {
    @get:Rule val composeAwake = ComposeAwake()
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    @get:Rule val folder = TemporaryFolder()
    private lateinit var server: MockWebServer
    private lateinit var context: Context
    private lateinit var database: StandaloneDatabaseProvider
    private lateinit var catalogue: Catalogue
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings = MutableStateFlow(Settings(downloadWifiOnly = false))
    private val reach = MutableStateFlow(Reach())
    private val asked: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())

    /** The size the server's library gives a song, where that is not its file's. */
    private val librarySize = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** By which network the server was asked whether it is there, each time (null: the
     *  phone's default route). */
    private val pings: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private val kept = mutableListOf<Pair<Boolean, Boolean>>()
    private var spare = 0L

    /** The songs the server has, by id. */
    private val files = HashMap<String, ByteArray>()

    /**
     * Where the server holds a song's transfer, its connection open: the next answer for the
     * song from its start sends `after` bytes and waits there until the test lets the rest
     * through (or the test ends: [stop] lets every gate through). Later answers for it are
     * not held. What is on its way stays on its way for as long as the test needs, however
     * slow or fast the machine is.
     */
    private class Gate(val after: Int) {
        private val there = java.util.concurrent.CountDownLatch(1)
        private val open = java.util.concurrent.CountDownLatch(1)

        /** Whether the transfer has been sent as far as the gate (see [reached]). */
        val isReached get() = there.count == 0L

        fun letThrough() = open.countDown()

        fun body(bytes: ByteArray) = object : mockwebserver3.MockResponseBody {
            override val contentLength: Long = bytes.size.toLong()

            override fun writeTo(sink: okio.BufferedSink) {
                sink.write(bytes, 0, after).flush()
                there.countDown()
                open.await(HELD_MINUTES, TimeUnit.MINUTES)
                sink.write(bytes, after, bytes.size - after).flush()
            }
        }
    }

    /** What the engine fetches with here unless a test brings its own: it never gives up on a
     *  quiet connection by itself. OkHttp's own limit is ten seconds without a byte, and a song
     *  held at a [Gate] is quiet for as long as the test needs: past ten seconds (the first page
     *  drawn, on a machine with much to do) the fetch ended, was carried on past the gate at
     *  once, and the song was done where a test had it "on its way". */
    private val patient = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()

    /** The gates not yet met, by song id, and every gate made. */
    private val ahead = java.util.concurrent.ConcurrentHashMap<String, Gate>()
    private val allGates: MutableList<Gate> = Collections.synchronizedList(mutableListOf())

    /** Holds the next transfer of song `id` from its start once `after` bytes have gone: part-way of
     *  [song]'s 200,000, or nothing is held back and the song can be done before a test looks (P99). */
    private fun gate(id: String, after: Int = 150_000) = Gate(after).also { ahead[id] = it; allGates += it }

    private fun openGates() = synchronized(allGates) { allGates.forEach { it.letThrough() } }

    /** Lets the main thread run until each of these transfers has got as far as its gate. */
    private fun reached(vararg gates: Gate) = until("held on its way") { gates.all { it.isReached } }

    /** A song whose transfer is held twice on its way: after `first` bytes, and again after
     *  `second`, each until the test lets it through. */
    private class TwoGates(val id: String, val first: Int, val second: Int) {
        val reachedFirst = java.util.concurrent.CountDownLatch(1)
        val openFirst = java.util.concurrent.CountDownLatch(1)
        val reachedSecond = java.util.concurrent.CountDownLatch(1)
        val openSecond = java.util.concurrent.CountDownLatch(1)
    }

    @Volatile private var twoGates: TwoGates? = null

    /** PD-P2: how the server answers a request for a song's bytes, if not as usual (null: as
     *  usual), given the song and the byte it is asked from. */
    @Volatile private var answerFor: ((String, Int) -> MockResponse?)? = null

    /** PD-P2: the server (or the way to it) answers no "are you there?". */
    @Volatile private var pingsUnanswered = false

    /** PD-P2: the stand-in clock a song's tries are paced by: a wait is never slept through,
     *  the clock is moved on by it. */
    private class StandInPacing : Downloads.Pacing {
        @Volatile var clock = 0L
        val waits: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        override fun now(): Long = clock
        @Synchronized override fun wait(millis: Long, called: CountDownLatch): Boolean {
            waits += millis
            clock += millis
            return called.count == 0L
        }

        /** Time that goes by while a request is out. */
        @Synchronized fun pass(millis: Long) { clock += millis }
    }

    private val paced = StandInPacing()

    /** PD-P2: each request for a song's bytes, and when by the stand-in clock. */
    private val streamed: MutableList<Pair<String, Long>> = Collections.synchronizedList(mutableListOf())
    @Volatile private var missing = setOf<String>()
    @Volatile private var heldCover: Gate? = null
    @Volatile private var heldPing: Gate? = null

    private val made = mutableListOf<Downloads>()

    @Before
    fun start() {
        context = RuntimeEnvironment.getApplication()
        connected()
        database = StandaloneDatabaseProvider(context)
        catalogue = Catalogue(folder.newFolder("downloads"), note = { notes += it to Thread.currentThread() })
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // "Are you there?", asked by whichever way the downloads will go out.
                if (request.url.encodedPath.endsWith("/ping") || request.url.encodedPath.endsWith("/ping.view")) {
                    pings += request.headers["X-Via"]
                    if (pingsUnanswered) return MockResponse.Builder().code(502).setHeader("Content-Type", "text/html").body("<html>502 Bad Gateway</html>").build()
                    val bytes = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.58.0"}}""".encodeToByteArray()
                    val answer = MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
                    return (heldPing?.let { answer.body(it.body(bytes)) } ?: answer.body(Buffer().write(bytes))).build()
                }
                asked += request
                val id = request.url.queryParameter("id").orEmpty()
                if (request.url.encodedPath.contains("getCoverArt") && id == "dc-album:1") {
                    val image = byteArrayOf(1, 2, 3)
                    val response = MockResponse.Builder().code(200).setHeader("Content-Type", "image/png")
                    val gate = heldCover
                    return (if (gate == null) response.body(Buffer().write(image)) else response.body(gate.body(image))).build()
                }
                // The library's own word on a song: as it was asked for, here.
                if (request.url.encodedPath.contains("getSong")) {
                    return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
                        .body(String(GatedServer.song(id, "flac", librarySize[id] ?: (files[id]?.size?.toLong() ?: 0), 10).body)).build()
                }
                val bytes = files[id]
                if (bytes == null || id in missing) return MockResponse.Builder().code(404).setHeader("Content-Type", "application/json").body("{}").build()
                val from = request.headers["Range"]?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                if (request.url.encodedPath.contains("stream")) streamed += id to paced.clock
                answerFor?.invoke(id, from)?.let { return it }
                val builder = MockResponse.Builder().setHeader("Content-Type", "audio/flac").setHeader("Accept-Ranges", "bytes").setHeader("Last-Modified", "Mon, 23 Nov 2026 07:57:08 GMT").setHeader("Date", GatedServer.now())
                val gate = if (from == 0) ahead.remove(id) else null
                if (gate != null) return builder.code(200).body(gate.body(bytes)).build()
                val hold = twoGates
                if (hold != null && hold.id == id && from == 0) {
                    return builder.code(200).body(object : mockwebserver3.MockResponseBody {
                        override val contentLength: Long = bytes.size.toLong()

                        override fun writeTo(sink: okio.BufferedSink) {
                            sink.write(bytes, 0, hold.first).flush()
                            hold.reachedFirst.countDown()
                            hold.openFirst.await(HELD_MINUTES, TimeUnit.MINUTES)
                            sink.write(bytes, hold.first, hold.second - hold.first).flush()
                            hold.reachedSecond.countDown()
                            hold.openSecond.await(HELD_MINUTES, TimeUnit.MINUTES)
                            sink.write(bytes, hold.second, bytes.size - hold.second).flush()
                        }
                    }).build()
                }
                return if (from > 0) {
                    builder.code(206).setHeader("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}").body(Buffer().write(bytes, from, bytes.size - from)).build()
                } else {
                    builder.body(Buffer().write(bytes)).build()
                }
            }
        }
        server.start()
    }

    /** The phone is on a network that Media3 counts as there (validated, on Wi-Fi). */
    private fun connected() {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        shadowOf(manager).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, caps)
    }

    @After
    fun stop() {
        openGates()
        twoGates?.let { it.openFirst.countDown(); it.openSecond.countDown() }
        CrashPoints.at = null
        made.forEach { it.release() }
        idle()
        scope.cancel()
        server.close()
        // Media3's database is closed by whoever opened it (P31).
        database.close()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Lets the main thread run until `ok`, as another thread's work finishes. */
    private fun until(what: String, ok: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(WAIT_MINUTES)
        while (true) {
            idle()
            if (ok()) return
            if (System.nanoTime() > deadline) fail("never: $what (${made.lastOrNull()?.state?.value})")
            Thread.yield()
        }
    }

    /** Where the catalogue is written and the start-up sweep runs: one thing at a time, at
     *  once unless a test holds it. */
    private val serial = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "disk").apply { isDaemon = true } }
    private val held = java.util.concurrent.LinkedBlockingQueue<Runnable>()
    @Volatile private var holding = false
    private val disk = object : kotlinx.coroutines.CoroutineDispatcher() {
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            if (holding) held += block else serial.execute(block)
        }
    }

    /** What the catalogue had to say, and on which thread it was doing what it said. */
    private val notes: MutableList<Pair<String, Thread>> = Collections.synchronizedList(mutableListOf())

    /** The phone's network as the downloads are told of it (a test changes it as Android
     *  would say it changed). */
    private var network: kotlinx.coroutines.flow.MutableStateFlow<org.medianexus.music.net.NetworkNow> = MutableStateFlow(org.medianexus.music.net.NetworkNow())

    /** The unmetered network the system has given, as a test says it comes and goes (null:
     *  the engine's own stand-in, the default route while it is unmetered). */
    private var routes: FakeRoutes? = null

    private class FakeRoutes : org.medianexus.music.net.UnmeteredRoutes {
        override val now = MutableStateFlow<org.medianexus.music.net.BoundRoute?>(null)
        val wanted = mutableListOf<Boolean>()
        override fun want(on: Boolean) {
            if (wanted.lastOrNull() != on) wanted += on
        }

        /** A network: every request made on it says so. */
        fun network(name: String) = org.medianexus.music.net.BoundRoute(
            name,
            OkHttpClient.Builder().addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("X-Via", name).build()) }.build(),
        )
    }

    /** By which network each request for a song came (null: the phone's default route). */
    private fun via(id: String): List<String?> = synchronized(asked) { asked.filter { it.url.queryParameter("id") == id }.map { it.headers["X-Via"] } }

    /** What the engines had to say for Diagnostics. */
    private val engineNotes: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** What says a file is the song (see above): a test may make it slow to answer. */
    private var check = AudioCheck { _, _, _ -> Inspected("flac", true, -1) }

    private fun downloads(
        pinned: File? = null,
        removeLyricsExcept: suspend (Set<String>) -> Boolean = { true },
        removeSelectedLyrics: (Set<String>) -> Boolean = { true },
        storageIo: CoroutineDispatcher = Dispatchers.IO,
        provider: DatabaseProvider = database,
        http: OkHttpClient = patient,
    ): Downloads {
        val api = Subsonic(server.url("/").toString(), "tester", "pass", OkHttpClient())
        val covers = CoverStore(folder.newFolder(), scope, Dispatchers.IO, fetch = { _, _ -> throw ApiError.Network("none") }, pinned = pinned)
        return Downloads(context, catalogue, api, http, provider, "acct", settings, reach, covers, { busy, wifi -> kept += busy to wifi }, scope, spare = { spare },
            // The songs here are not audio (what is and isn't a song is WholeDownloadTest's).
            check = check, disk = disk, network = network, note = { engineNotes += it }, unmeteredRoutes = routes,
            removeLyricsExcept = removeLyricsExcept, removeSelectedLyrics = removeSelectedLyrics, storageIo = storageIo)
            .also { made += it }
            .also { idle() }
    }

    private fun song(id: String, size: Int = 200_000): Song {
        files[id] = ByteArray(size) { (it * 7 + id.hashCode()).toByte() }
        return Song(id = id, title = id.uppercase(), album = "Album", albumId = "al-1", suffix = "flac", size = size.toLong(), duration = 10, track = id.last().digitToInt())
    }

    private fun <T> run(block: suspend () -> T): T {
        val result = scope.async { block() }
        until("an answer") { result.isCompleted }
        @Suppress("OPT_IN_USAGE")
        return result.getCompleted()
    }

    @Test
    fun theLastLiveStateIsShownAfterAQuietWindow() {
        val clock = shadowOf(Looper.getMainLooper())
        catalogue.keep(DownloadedList("playlist:p1", "C"))
        val engine = downloads()
        run { engine.download(emptyList()) }
        until("measured") { clock.idleFor(16, TimeUnit.MILLISECONDS); engine.state.value.occupied >= 0 }
        fun waitWindow() = clock.idleFor(Downloads.SHOWN_EVERY_MILLIS, TimeUnit.MILLISECONDS)
        fun change(name: String, urgent: Boolean = false) {
            catalogue.keep(DownloadedList("playlist:p1", name))
            if (urgent) engine.refresh()
            idle()
        }
        val mismatches = mutableListOf<String>()
        fun checkQuiet(step: String) {
            waitWindow()
            if (engine.state.value != engine.shown.value) {
                mismatches += "$step: live ${engine.state.value.collections}, shown ${engine.shown.value.collections}"
            }
        }

        // Start the counterexample exactly when the ordinary A was delivered. Startup and
        // the folder measurement can make their own publications before this point.
        change("A")
        until("ordinary A was shown") {
            clock.idleFor(1, TimeUnit.MILLISECONDS)
            engine.shown.value.collections.singleOrNull()?.name == "A"
        }
        change("B", urgent = true)
        assertEquals("B", engine.shown.value.collections.single().name)
        change("A")
        checkQuiet("ordinary A, urgent B, ordinary A")

        val random = kotlin.random.Random(42)
        repeat(150) { step ->
            when (random.nextInt(4)) {
                0 -> checkQuiet("seed 42, step $step")
                1 -> clock.idleFor(random.nextLong(1, 250), TimeUnit.MILLISECONDS)
                2 -> change(if (random.nextBoolean()) "A" else "B")
                3 -> change(if (random.nextBoolean()) "A" else "B", urgent = true)
            }
        }
        checkQuiet("final quiet window")
        assertTrue(mismatches.joinToString("\n"), mismatches.isEmpty())
    }

    @Test
    fun aQueuedPublicationCannotDriveTheKeeperAfterRelease() {
        val clock = shadowOf(Looper.getMainLooper())
        val engine = downloads()
        until("measured") { clock.idleFor(16, TimeUnit.MILLISECONDS); engine.state.value.occupied >= 0 }
        val random = kotlin.random.Random(4205)
        repeat(random.nextInt(5, 15)) { step ->
            catalogue.keep(DownloadedList("playlist:p1", "Name $step"))
            if (random.nextBoolean()) engine.refresh()
            clock.idleFor(random.nextLong(1, 250), TimeUnit.MILLISECONDS)
        }
        val live = engine.state.value
        catalogue.keep(DownloadedList("playlist:p1", "Queued on the main looper"))
        assertEquals("The main turn has yet to publish", live, engine.state.value)
        engine.release()
        val deliveries = kept.size
        val shown = engine.shown.value
        clock.idleFor(Downloads.SHOWN_EVERY_MILLIS * 2, TimeUnit.MILLISECONDS)
        assertEquals("Queued state reached the keeper after release", deliveries, kept.size)
        assertEquals(live, engine.state.value)
        assertEquals(shown, engine.shown.value)
        engine.refresh()
        assertEquals("Urgent state reached the keeper after release", deliveries, kept.size)
    }

    @Test
    fun offMainReleaseWaitsItsTurnWithAnInProgressPublication() {
        val engine = downloads()
        run { engine.download(emptyList()) }
        val name = "Closing during publication"
        val observer = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            engine.state.first { it.collections.any { list -> list.name == name } }
            Thread { engine.release() }.apply { start(); join() }
        }
        try {
            catalogue.keep(DownloadedList("playlist:p1", name))
            engine.refresh()
            assertTrue(observer.isCompleted)
            assertEquals(name, engine.shown.value.collections.single().name)
            val deliveries = kept.size
            idle()
            engine.refresh()
            assertEquals(deliveries, kept.size)
        } finally {
            observer.cancel()
        }
    }

    @Test
    fun aDeferredPermissionAnswerCannotStartDownloadsForAClosedAccount() {
        val account = pageAccount()
        val engine = account.downloads!!
        val song = song("s1")
        try {
            run { engine.download(emptyList()) }
            val publication = engine.state.value
            val keeperCalls = kept.size
            // Account replacement can originate off the main looper.
            Thread { account.close() }.apply { start(); join() }
            val result = run { runCatching { DownloadPages.songs(context, account, listOf(song)) } }
            idle()
            assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertTrue(catalogue.state.value.collections.isEmpty())
            assertFalse(song.id in catalogue.wantedBesides(null))
            assertEquals(publication, engine.state.value)
            assertEquals(keeperCalls, kept.size)
            assertTrue(via(song.id).isEmpty())
        } finally {
            run { account.closeAndJoin() }
        }
    }

    @Test
    fun cancelKeepsAListWhoseLastSongWasCommittedWhileMedia3StillShowsItPending() {
        val engine = downloads()
        val song = song("s1", 400_000)
        val songs = listOf(song)
        val list = list("playlist:p1", songs)
        val held = gate(song.id)
        run { engine.download(songs, list) }
        reached(held)
        // Hold Media3's transfer while committing the copy, to control the interval between
        // the catalogue's mark and Media3's completion callback.
        val saved = File(catalogue.dir, "s1.flac").apply { writeBytes(ByteArray(4)) }
        assertTrue(catalogue.add(Downloaded(song, saved.name, saved.length(), 1, "flac")))
        assertTrue(engine.state.value.active.any { it.song.id == song.id })

        assertEquals(Downloads.Toggled.NothingToCancel, run { engine.toggle(list, songs, Downloads.ListIntent.CANCEL) })
        assertEquals(Downloads.Toggled.NothingToCancel, run { engine.removeGroup(list.key, list.songs, cancelOnly = true) })
        val replies = mutableListOf<Boolean>()
        engine.cancel(list.songs) { replies += it }
        engine.cancelAll { replies += it }
        until("both cancels answered") { replies.size == 2 }
        assertEquals(listOf(true, true), replies)
        assertNotNull(catalogue.collection(list.key))
        assertTrue(saved.isFile)
    }

    @Test
    fun libraryPlaylistCancelResolvesTheWishOnDiskWhileASongIsBeingSaved() {
        reach.value = Reach(manual = true)
        val pending = song("s1")
        val group = list("playlist:p1", listOf(pending))
        val engine = downloads()
        run { engine.download(listOf(pending), group) }
        until("the playlist's song is queued") { pending.id in engine.pendingIds() }

        val unrelated = song("s2")
        val file = File(catalogue.dir, "s2.flac").apply { writeBytes(ByteArray(4)) }
        val entry = Downloaded(unrelated, file.name, file.length(), 1, "flac")
        val atAppend = CountDownLatch(1)
        val finishAppend = CountDownLatch(1)
        val write = FutureTask { catalogue.add(entry) }
        val writer = Thread(write, "unrelated catalogue append")
        val mainThread = Thread.currentThread()
        val diskThread = serial.submit<Thread> { Thread.currentThread() }.get(10, TimeUnit.SECONDS)
        CrashPoints.at = {
            if (it == "appended") {
                atAppend.countDown()
                check(finishAppend.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            writer.start()
            assertTrue(atAppend.await(10, TimeUnit.SECONDS))
            val watching = FutureTask {
                val threads = java.lang.management.ManagementFactory.getThreadMXBean()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                try {
                    var waiter: Thread? = null
                    while (waiter == null && System.nanoTime() < deadline) {
                        waiter = listOf(mainThread, diskThread).firstOrNull {
                            threads.getThreadInfo(it.id)?.lockOwnerId == writer.id
                        }
                        if (waiter == null) Thread.sleep(1)
                    }
                    waiter
                } finally {
                    finishAppend.countDown()
                }
            }
            Thread(watching, "observe Cancel waiting for the append").start()
            assertEquals(Downloads.Toggled.Cancelled, run {
                engine.toggle(group, listOf(pending), Downloads.ListIntent.CANCEL)
            })
            assertEquals("the catalogue lock was waited on by the UI", diskThread, watching.get(10, TimeUnit.SECONDS))
            assertTrue(write.get(10, TimeUnit.SECONDS))
            assertTrue(catalogue.has(unrelated.id))
            assertEquals(null, catalogue.collection(group.key))
        } finally {
            finishAppend.countDown()
            CrashPoints.at = null
        }
    }

    @Test
    fun aLastCommitCannotSlipBetweenGroupCancelAndWithdrawingTheWish() {
        checkCancelDecision { engine, list ->
            run { engine.removeGroup(list.key, list.songs, cancelOnly = true) }
        }
    }

    @Test
    fun aLastCommitCannotSlipBetweenSongCancelAndWithdrawingTheWish() {
        checkCancelDecision { engine, list ->
            var done = false
            engine.cancel(list.songs) { done = it }
            until("song Cancel answered") { done }
        }
    }

    @Test
    fun aLastCommitCannotSlipBetweenCancelAllAndWithdrawingTheWish() {
        checkCancelDecision { engine, _ ->
            var done = false
            engine.cancelAll { done = it }
            until("Cancel all answered") { done }
        }
    }

    private fun checkCancelDecision(cancel: (Downloads, DownloadedList) -> Unit) {
        val engine = downloads()
        val song = song("s1", 400_000)
        val list = list("playlist:p1", listOf(song))
        val transfer = gate(song.id)
        run { engine.download(listOf(song), list, own = true) }
        reached(transfer)

        val file = File(catalogue.dir, "s1.flac").apply { writeBytes(ByteArray(4)) }
        val entry = Downloaded(song, file.name, file.length(), 1, "flac")
        val monitor = checkNotNull(Catalogue::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(catalogue))
        val attempting = CountDownLatch(1)
        val commit = FutureTask {
            var hadWish = false
            attempting.countDown()
            val saved = catalogue.add(entry) {
                hadWish = catalogue.collection(list.key) != null
                false
            }
            saved to hadWish
        }
        var probed = false
        CrashPoints.at = { point ->
            if (point == "cancel-checked" && !probed) {
                probed = true
                Thread(commit).start()
                assertTrue(attempting.await(5, TimeUnit.SECONDS))
                // If Cancel has already dropped the catalogue lock, let the competing mark
                // reach disk before it can record the wish withdrawal.
                if (!Thread.holdsLock(monitor)) commit.get(5, TimeUnit.SECONDS)
            }
        }
        try {
            cancel(engine, list)
            assertTrue("reached the gap after checking whether the song was saved", probed)
            val (saved, hadWish) = commit.get(5, TimeUnit.SECONDS)
            assertTrue(saved)
            assertEquals("Cancel forgot the list after its last song was saved", hadWish, catalogue.collection(list.key) != null)
            assertTrue(file.isFile)
        } finally {
            CrashPoints.at = null
        }
    }

    @Test
    fun aCarThatReadAnIntermediateTitleGetsATrailingInvalidation() {
        val clock = shadowOf(Looper.getMainLooper())
        catalogue.keep(DownloadedList("playlist:p1", "C"))
        val engine = downloads()
        until("measured") { clock.idleFor(16, TimeUnit.MILLISECONDS); engine.state.value.occupied >= 0 }
        run { engine.download(emptyList()) } // Wait for startup before opening the test window.
        clock.idleFor(Downloads.SHOWN_EVERY_MILLIS, TimeUnit.MILLISECONDS)
        val original = DownloadedList("playlist:p1", "A")
        catalogue.keep(original)
        engine.refresh()
        assertEquals("A", engine.shown.value.collections.single().name)
        val revision = engine.browseChanges.value
        catalogue.keep(original.copy(name = "B"))
        idle()
        // This is the raw state read by PlaybackService's browse tree.
        assertEquals("B", engine.state.value.collections.single().name)
        catalogue.keep(original)
        idle()
        assertEquals("A", engine.state.value.collections.single().name)
        clock.idleFor(Downloads.SHOWN_EVERY_MILLIS, TimeUnit.MILLISECONDS)
        assertEquals(revision + 2, engine.browseChanges.value)

        // The mix watcher reads the catalogue directly. Even if both edits occur on
        // one main turn and the engine never publishes B, that read must be invalidated.
        catalogue.keep(original.copy(name = "B"))
        assertEquals("B", catalogue.collection(original.key)?.name)
        catalogue.keep(original)
        assertEquals(revision + 2, engine.browseChanges.value)
        clock.idleFor(Downloads.SHOWN_EVERY_MILLIS, TimeUnit.MILLISECONDS)
        assertEquals(revision + 4, engine.browseChanges.value)
    }

    @Test
    fun aListAlreadyQueuedElsewhereIsShownAsSoonAsItIsRecorded() {
        val gate = gate("s1")
        val track = song("s1", 400_000)
        val engine = downloads()
        run { engine.download(listOf(track), own = true) }
        reached(gate)
        engine.refresh()
        val record = DownloadedList("playlist:p1", "Mix", songs = listOf(track.id))
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(track), record) })
        assertEquals(record.key, engine.shown.value.collections.single().key)
        assertEquals(record.key, Catalogue(catalogue.dir).state.value.collections.single().key)
    }

    @Test
    fun theRemovalOfACompletedCopyIsShownBeforeAcknowledgingIt() {
        val engine = downloads()
        val track = song("s1")
        run { engine.download(listOf(track), own = true) }
        until("downloaded") { engine.state.value.stateOf(track.id) == SongState.Done && !engine.state.value.busy }
        engine.refresh()
        var acknowledged: Pair<Boolean, SongState>? = null
        engine.remove(listOf(track.id)) { done -> acknowledged = done to engine.shown.value.stateOf(track.id) }
        until("removal acknowledged") { acknowledged != null }
        assertEquals(true to SongState.None, acknowledged)
        assertFalse(catalogue.has(track.id))
    }

    @Test
    fun theBatchIsStillFinishingWhileTheLastFailureWaitsForDisk() {
        val gate = gate("s1")
        check = AudioCheck { _, _, _ -> Inspected(null, false, -1) }
        val engine = downloads()
        run { engine.download(listOf(song("s1", 400_000))) }
        reached(gate)
        until("busy") { engine.state.value.busy }
        holding = true
        try {
            gate.letThrough()
            until("idle, with the write queued") { !engine.state.value.busy && held.isNotEmpty() }
            assertTrue(engine.state.value.batchInProgress)
            assertEquals(0, engine.state.value.batchFailed)
        } finally {
            holding = false
            while (true) serial.execute(held.poll() ?: break)
        }
        until("the batch ended") { !engine.state.value.batchInProgress }
        assertEquals(1, engine.state.value.batchFailed)
        assertEquals("s1", engine.state.value.failed.single().song.id)
    }

    @Test
    fun aCoverPinnedAfterTheLastScanIsIncludedInTheFinalSize() {
        val clock = shadowOf(Looper.getMainLooper())
        val cover = Gate(1).also { heldCover = it; allGates += it }
        val engine = downloads(pinned = File(catalogue.dir, "covers"))
        val track = song("s1").copy(coverArt = "dc-album:1")
        run { engine.download(listOf(track), own = true) }
        reached(cover)
        until("idle after measuring the audio") {
            clock.idleFor(16, TimeUnit.MILLISECONDS)
            !engine.state.value.busy && engine.state.value.occupied == catalogue.dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        val before = engine.state.value.occupied
        cover.letThrough()
        until("the measured size includes the cover") {
            clock.idleFor(16, TimeUnit.MILLISECONDS)
            engine.state.value.occupied == before + 3
        }
    }

    private fun pageAccount(removeLyricsExcept: suspend (Set<String>) -> Boolean = { true }): AccountGraph {
        val api = Subsonic(server.url("/").toString(), "tester", "pass", OkHttpClient())
        val dirs = AccountDirs(folder.newFolder("page-data"), folder.newFolder("page-cache"))
        val account = Account(api.server, "tester", "page", dirs)
        return AccountGraph(account, api, wiring = AccountWiring(settings, reach, {}, downloads = {
            catalogue = it.catalogue
            downloads(removeLyricsExcept = removeLyricsExcept)
        }))
    }

    private fun ComponentActivity.showPage(account: AccountGraph, page: @Composable () -> Unit) {
        val ui = Ui(context.graph, Navigator.fresh()).also { it.account = account }
        setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui, content = page)
            }
        }
    }

    private fun actionIn(view: View, matches: (SemanticsNode) -> Boolean): (() -> Boolean)? {
        fun search(node: SemanticsNode): (() -> Boolean)? {
            if (matches(node)) node.config.getOrNull(SemanticsActions.OnClick)?.action?.let { return it }
            return node.children.firstNotNullOfOrNull(::search)
        }
        if (view is ViewRootForTest) return search(view.semanticsOwner.rootSemanticsNode)
        if (view is ViewGroup) return (0 until view.childCount).firstNotNullOfOrNull { actionIn(view.getChildAt(it), matches) }
        return null
    }

    @Test
    @org.robolectric.annotation.Config(application = org.medianexus.music.App::class, qualifiers = "w360dp-h680dp-mdpi")
    fun retryIsWithdrawnAndAnAlreadyDispatchedTapIsAnsweredWhileRemoving() {
        reach.value = Reach(manual = true)
        val cleaningLyrics = kotlinx.coroutines.CompletableDeferred<Unit>()
        val continueRemoval = kotlinx.coroutines.CompletableDeferred<Unit>()
        var armed = false
        val account = pageAccount {
            if (armed) {
                cleaningLyrics.complete(Unit)
                continueRemoval.await()
            }
            true
        }
        val engine = checkNotNull(account.downloads)
        val clock = shadowOf(Looper.getMainLooper())
        val toasts = mutableListOf<String>()
        val listening = scope.launch { context.graph.toasts.shown.collect { toasts += it } }
        try {
            run { engine.download(emptyList()) }
            val failed = song("s1")
            catalogue.failed(Failed(failed, "The server went away.", network = true))
            engine.refresh()
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val text = context.getString(R.string.retry_failed)
                fun retry() = actionIn(activity.window.decorView) {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { label -> label.text == text } == true
                }
                activity.showPage(account) { org.medianexus.music.ui.downloads.DownloadsContent(titled = true) }
                clock.idleFor(600, TimeUnit.MILLISECONDS)
                checkNotNull(retry()) { "The failure did not offer Retry" }

                armed = true
                val removal = scope.async { engine.removeAll() }
                until("the catalogue cleared before the lyrics step") {
                    cleaningLyrics.isCompleted && catalogue.state.value.failed.isEmpty()
                }
                assertTrue(engine.shown.value.removing)
                // A touch from the preceding frame can arrive before Compose has drawn
                // the new summary. Tap while its real semantics node is still attached.
                val precedingFrame = retry()
                precedingFrame?.invoke()
                clock.idleFor(75, TimeUnit.MILLISECONDS)
                val offeredDuringClear = retry()
                offeredDuringClear?.invoke()
                assertEquals("Retry was still offered for the cleared failure", null, offeredDuringClear)
                if (precedingFrame != null) {
                    assertTrue("the preceding frame's tap produced no words", context.getString(R.string.removing_downloads) in toasts)
                }
                assertTrue(engine.state.value.active.isEmpty())

                continueRemoval.complete(Unit)
                until("the removal finished") { removal.isCompleted }
            }
        } finally {
            continueRemoval.complete(Unit)
            listening.cancel()
            run { account.closeAndJoin() }
        }
    }

    @Test
    @org.robolectric.annotation.Config(application = org.medianexus.music.App::class, qualifiers = "w360dp-h680dp-mdpi")
    fun aCancelDrawnOnThePlaylistCannotRemoveTheCopyThatJustArrived() {
        val gate = gate("s1", after = 32_000)
        val other = gate("s2", after = 32_000)
        val track = song("s1")
        val record = DownloadedList("playlist:p1", "Mix", songs = listOf(track.id))
        val account = pageAccount()
        val engine = checkNotNull(account.downloads)
        val clock = shadowOf(Looper.getMainLooper())
        val toasts = mutableListOf<String>()
        val listening = scope.launch { context.graph.toasts.shown.collect { toasts += it } }
        try {
            run { account.pages.put(account.library.playlist("p1"), Playlist(id = "p1", name = "Mix", songs = listOf(track))) }
            run { engine.download(listOf(track), record) }
            run { engine.download(listOf(song("s2")), own = true) }
            reached(gate, other)
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val feed = PageFeed<Playlist>()
                activity.showPage(account) {
                    SongListPage(record.key, HeroData("Playlist", "Mix"), listOf(track), "Mix", feed, "Empty", downloadable = true)
                }
                clock.idleFor(600, TimeUnit.MILLISECONDS)
                val cancel = checkNotNull(actionIn(activity.window.decorView) {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(context.getString(R.string.cancel_downloading)) == true
                })
                // An ordinary publication opens a fresh display window. Time stays there
                // until the real Cancel callback has read the live engine.
                catalogue.keep(checkNotNull(catalogue.collection(record.key)).copy(name = "New mix"))
                idle()
                gate.letThrough()
                until("the first list finished while the other is still busy") {
                    val state = engine.state.value
                    state.stateOf(track.id) == SongState.Done && state.active.map { it.song.id } == listOf("s2")
                }
                assertTrue(engine.shown.value.active.any { it.song.id == track.id })
                cancel()
                until("the Cancel press has an answer") {
                    toasts.any { it == context.getString(R.string.removed_from_downloads) ||
                        it == context.getString(R.string.download_cancelled) || it == context.getString(R.string.nothing_left_to_cancel) }
                }
                assertTrue("the button labelled Cancel removed the finished playlist", catalogue.collection(record.key) != null)
                assertTrue("the button labelled Cancel removed the finished copy", catalogue.wholeFileOf(track.id) != null)
            }
        } finally {
            listening.cancel()
            run { account.closeAndJoin() }
        }
    }

    @Test
    @org.robolectric.annotation.Config(application = org.medianexus.music.App::class, qualifiers = "w360dp-h680dp-mdpi")
    fun aRemovedRowTappedOfflineDoesNotSendAPlayCommand() {
        reach.value = Reach(manual = true)
        context.graph.settings.update { it.copy(offline = true) }
        context.graph.watch.manual(true)
        val account = pageAccount()
        val engine = checkNotNull(account.downloads)
        val clock = shadowOf(Looper.getMainLooper())
        val track = song("s1")
        val record = DownloadedList("playlist:p1", "Mix", songs = listOf(track.id))
        try {
            until("measured") { clock.idleFor(16, TimeUnit.MILLISECONDS); engine.state.value.occupied >= 0 }
            File(catalogue.dir, "s1.flac").writeBytes(byteArrayOf(1, 2, 3, 4))
            catalogue.add(Downloaded(track, "s1.flac", 4, 1, "flac"))
            catalogue.keep(record)
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                activity.showPage(account) { DownloadedListPage(Route.Downloaded(record.key, record.name)) }
                clock.idleFor(600, TimeUnit.MILLISECONDS)
                val play = checkNotNull(actionIn(activity.window.decorView) {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == track.title } == true
                })
                catalogue.keep(record.copy(name = "New mix"))
                idle()
                // The removal's disk step has finished, and the frame on screen still offers
                // Play. The tap must check the account's live file before starting the player.
                catalogue.remove(listOf(track.id))
                until("the live state has lost the copy") { !engine.state.value.downloaded.containsKey(track.id) }
                assertEquals(SongState.Done, engine.shown.value.stateOf(track.id))
                val choice = Choices.latest
                play()
                assertEquals("the removed row sent a Play command", choice, Choices.latest)
            }
        } finally {
            run { account.closeAndJoin() }
        }
    }

    @Test
    fun aSongDownloadedBeforeItWasLikedTakesItsLikedDateWhenLikedSongsChanges() {
        // (P37 round 2.) Offline, Liked songs "newest first" goes by when each was liked, from
        // the downloads' own record of each song: one downloaded before it was liked (from an
        // album) kept a record with no such date, and sank to the bottom.
        reach.value = Reach(manual = true)
        val engine = downloads()
        val early = Song(id = "s1", title = "Early", albumId = "al-1", suffix = "flac")
        val late = Song(id = "s2", title = "Late", albumId = "al-1", suffix = "flac", starred = "2026-11-01T10:00:00Z")
        assertTrue(catalogue.add(Downloaded(early, "s1.flac", 4, 1, "flac")))
        assertTrue(catalogue.add(Downloaded(late, "s2.flac", 4, 1, "flac")))
        catalogue.keep(DownloadedList("liked", songs = listOf("s2")))
        // Liked songs as the server now has it: s1 liked since, on the 30th.
        val liked = listOf(early.copy(starred = "2026-11-30T09:00:00Z"), late)
        run { engine.follow(DownloadedList("liked"), liked) }
        assertEquals("2026-11-30T09:00:00Z", catalogue.entry("s1")?.song?.starred)
        assertEquals("only that field", "s1.flac", catalogue.entry("s1")?.file)
        assertEquals(listOf("s1", "s2"), catalogue.collection("liked")?.songs)
        // Another list's page changing touches no song's record.
        catalogue.keep(DownloadedList("playlist:p1", songs = listOf("s2")))
        run { engine.follow(DownloadedList("playlist:p1"), listOf(late.copy(starred = "2030-01-01T00:00:00Z"))) }
        assertEquals("2026-11-01T10:00:00Z", catalogue.entry("s2")?.song?.starred)
    }

    @Test
    fun anAlbumIsDownloadedWholeAndStaysDownloaded() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val songs = listOf(song("s1"), song("s2"), song("s3"))
        val list = DownloadedList("album:al-1", "Album", "Someone", songs = songs.map { it.id })
        val asked = run { engine.download(songs, list) }
        assertTrue(asked is Asked.Started && asked.count == 3)
        until("all three") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
        for (song in songs) assertArrayEquals(files[song.id], catalogue.fileOf(song.id)!!.readBytes())
        val state = engine.state.value
        assertFalse(state.busy)
        assertEquals(3, state.batchDone)
        assertEquals(listOf("album:al-1"), state.collections.map { it.key })
        // The keeper was told there was work, and then that there is none.
        assertTrue(kept.contains(true to false))
        assertEquals(false to false, kept.last())
        // Asked again: nothing new.
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(songs) })
    }

    @Test
    fun aDownloadMedia3StopsIsNeverTakenForFinished() {
        // Media3 takes a downloader that ends by being interrupted, without having been
        // stopped by Media3 itself, as having finished. Stopped part-way here (offline mode),
        // the song must still be on its way, not downloaded. (Held at a gate with half of it
        // sent, so it is.)
        val gate = gate("s1")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val one = song("s1", size = 400_000)
        run { engine.download(listOf(one)) }
        reached(gate)
        until("arriving") { engine.state.value.active.any { (it.state as? SongState.Fetching)?.fraction?.let { f -> f > 0.05f } == true } }
        reach.value = Reach(manual = true)
        until("held") { engine.state.value.held == Held.OFFLINE && engine.state.value.active.all { it.state == SongState.Waiting } }
        assertFalse(catalogue.has("s1"))
        assertEquals(Held.OFFLINE, engine.state.value.held)
        // On again: it carries on from where it stopped, by a range, and arrives whole.
        reach.value = Reach()
        until("arrived") { catalogue.has("s1") }
        assertTrue(asked.any { (it.headers["Range"] ?: "").startsWith("bytes=") && it.headers["Range"] != "bytes=0-" })
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
    }

    @Test
    fun theAppStoppedPartWayCarriesOnWhenItIsBack() {
        val gate = gate("s1")
        val first = downloads()
        until("ready") { first.state.value.settled }
        run { first.download(listOf(song("s1", size = 400_000), song("s2"))) }
        reached(gate)
        until("arriving") { first.state.value.active.any { it.state is SongState.Fetching } }
        // The app is stopped (its manager goes with it, part-way).
        first.release()
        made.remove(first)
        idle()
        assertFalse(catalogue.has("s1"))
        // Started again: what was waiting is read from Media3's list and carries on.
        val again = downloads()
        until("both") { catalogue.has("s1") && catalogue.has("s2") && !again.state.value.busy }
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
        assertFalse(again.state.value.busy)
    }

    @Test
    fun aFailureIsSaidInWordsAndRetriedOnRequest() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val gone = song("s1")
        missing = setOf("s1")
        run { engine.download(listOf(gone, song("s2"))) }
        until("settled") { engine.state.value.failed.isNotEmpty() && catalogue.has("s2") && !engine.state.value.busy }
        val failed = engine.state.value.failed.single()
        assertEquals("s1", failed.song.id)
        assertEquals("The server refused it (HTTP 404).", failed.reason)
        // Refused is final: asked once, not five times.
        assertEquals(1, asked.count { it.url.queryParameter("id") == "s1" })
        assertEquals(SongState.Failed("The server refused it (HTTP 404)."), engine.state.value.stateOf("s1"))
        // Kept through a restart of the app, with its reason.
        assertEquals("The server refused it (HTTP 404).", Catalogue(catalogue.dir).state.value.failed["s1"]?.reason)
        missing = emptySet()
        run { engine.retryFailed() }
        until("retried") { engine.state.value.downloaded.containsKey("s1") && !engine.state.value.busy }
        assertTrue(engine.state.value.failed.isEmpty())
    }

    @Test
    fun nothingIsStartedThatWontFit() {
        spare = Long.MAX_VALUE / 4
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val asked = run { engine.download(listOf(song("s1"))) }
        assertTrue(asked is Asked.NoRoom)
        assertEquals(200_000L, (asked as Asked.NoRoom).needed)
        idle()
        assertFalse(engine.state.value.busy)
        assertTrue(this.asked.isEmpty())
    }

    @Test
    fun cancelledAndRemovedSongsLeaveNothingBehind() {
        val gate = gate("s1")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1", size = 400_000))) }
        reached(gate)
        until("arriving") { engine.state.value.active.any { it.state is SongState.Fetching } }
        engine.cancel(listOf("s1"))
        until("gone") { !engine.state.value.busy }
        until("its part cleared") { catalogue.dir.listFiles()!!.none { it.name.endsWith(".part") } }
        assertFalse(catalogue.has("s1"))
        run { engine.download(listOf(song("s2"))) }
        until("s2") { catalogue.has("s2") }
        val file = catalogue.fileOf("s2")!!
        engine.remove(listOf("s2"))
        until("removed") { !catalogue.has("s2") }
        assertFalse(file.exists())
        assertFalse(Catalogue(catalogue.dir).has("s2"))
    }

    @Test
    fun theRecapHasThePersonsRemovalsOfWhatWasDownloadedOnly() {
        val engine = downloads()
        val recap = org.medianexus.music.nexus.RecordedActions()
        engine.recap = recap
        until("ready") { engine.state.value.settled }
        val first = listOf(song("s1"), song("s2"), song("s3"))
        run { engine.download(first, DownloadedList("playlist:p1", "Mix", songs = first.map { it.id })) }
        until("three") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
        // Downloading is no removal.
        assertEquals(emptyList<org.medianexus.music.nexus.RecapAction>(), recap.actions())
        // The person removes one downloaded song and one never downloaded: one removal.
        var told: Boolean? = null
        engine.remove(listOf("s1", "s9")) { told = it }
        until("removed") { told != null }
        assertEquals(listOf(org.medianexus.music.nexus.RecapAction.Download(false, "s1")), recap.actions())
        assertEquals("pressed when asked", 1, recap.presses.size)
        // And Remove all: what was downloaded then.
        recap.clear()
        assertTrue(run { engine.removeAll() })
        assertEquals(listOf("s2", "s3"), recap.actions().map { (it as org.medianexus.music.nexus.RecapAction.Download).songId }.sorted())
        assertTrue(recap.actions().all { it is org.medianexus.music.nexus.RecapAction.Download && !it.added })
    }

    @Test
    fun aDownloadedListFollowsItsPage() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val first = listOf(song("s1"), song("s2"))
        run { engine.download(first, DownloadedList("playlist:p1", "Mix", songs = first.map { it.id })) }
        until("two") { engine.state.value.downloaded.size == 2 && !engine.state.value.busy }
        // The playlist gained a song, and its order changed, on the server.
        val now = listOf(song("s3"), song("s2"), song("s1"))
        run { engine.follow(DownloadedList("playlist:p1", "Mix", songs = emptyList()), now) }
        until("three") { engine.state.value.downloaded.containsKey("s3") && !engine.state.value.busy }
        assertEquals(listOf("s3", "s2", "s1"), catalogue.collection("playlist:p1")!!.songs)
        assertEquals(listOf("s3", "s2", "s1"), DownloadedViews.playlist(engine.state.value, "playlist:p1")!!.songs.map { it.id })
        // One of its songs removed by hand: the list is no longer downloaded whole, so the
        // next look at it doesn't fetch the song straight back.
        engine.remove(listOf("s2"))
        until("forgotten, and removed") { catalogue.collection("playlist:p1") == null && !catalogue.has("s2") }
        run { engine.follow(DownloadedList("playlist:p1", "Mix"), now) }
        idle()
        assertFalse(engine.state.value.busy)
        assertFalse(catalogue.has("s2"))
        assertTrue(catalogue.has("s1") && catalogue.has("s3"))
    }

    @Test
    fun noWorkIsAcceptedUntilTheStartUpSweepIsOver() {
        // The sweep is held: it runs when the test says.
        holding = true
        // What an earlier run left: a file that is nobody's, and old.
        val stray = File(catalogue.dir, "stray.flac").also { it.writeBytes(ByteArray(9)); it.setLastModified(catalogue.opened - 60_000) }
        val engine = downloads()
        until("read") { engine.state.value.settled }
        val asking = scope.async { engine.download(listOf(song("s1"))) }
        // Media3's manager is up, and still nothing is taken on: the folder hasn't been swept.
        repeat(50) { idle() }
        assertFalse(asking.isCompleted)
        assertTrue(asked.isEmpty())
        assertTrue(stray.exists())
        // The sweep runs.
        holding = false
        while (true) serial.execute(held.poll() ?: break)
        until("asked") { asking.isCompleted }
        assertFalse(stray.exists())
        until("downloaded") { catalogue.has("s1") }
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
    }

    // ---- Lists that share songs (offline review 4) -----------------------------------------

    private fun list(key: String, songs: List<Song>) = DownloadedList(key, key, songs = songs.map { it.id })

    @Test
    fun removingOneOfTwoListsThatShareASongLeavesItForTheOther() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2, s3) = listOf(song("s1"), song("s2"), song("s3"))
        run { engine.toggle(list("playlist:p1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.DOWNLOAD) }
        run { engine.toggle(list("playlist:p2", listOf(s2, s3)), listOf(s2, s3), Downloads.ListIntent.DOWNLOAD) }
        until("all three") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
        // The first playlist's button again: it is removed.
        assertEquals(Downloads.Toggled.Removed, run { engine.toggle(list("playlist:p1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.REMOVE) })
        until("s1 gone") { !catalogue.has("s1") }
        repeat(20) { idle() }
        // The song the other playlist holds stays, and that playlist is still downloaded whole.
        assertTrue(catalogue.has("s2") && catalogue.has("s3"))
        assertTrue(catalogue.fileOf("s2")!!.isFile)
        assertEquals(listOf("playlist:p2"), engine.state.value.collections.map { it.key })
        assertEquals(listOf("s2", "s3"), DownloadedViews.playlist(engine.state.value, "playlist:p2")!!.songs.map { it.id })
        // And after the app is started again.
        assertEquals(setOf("s2", "s3"), Catalogue(catalogue.dir).state.value.ids)
        // A list that was never asked for itself, every song of which another download
        // holds: its button can remove nothing, and says so rather than "Removed".
        assertEquals(Downloads.Toggled.HeldElsewhere, run { engine.toggle(list("playlist:p3", listOf(s2)), listOf(s2), Downloads.ListIntent.REMOVE) })
        assertTrue(catalogue.has("s2"))
        assertEquals(listOf("playlist:p2"), engine.state.value.collections.map { it.key })
    }

    @Test
    fun cancellingAListLeavesWhatAnotherListIsWaitingFor() {
        // The two songs of the first playlist are held on their way (Media3 runs two at once:
        // the third waits its turn), so all of it is still on its way at the button.
        gate("s1")
        val held = gate("s2")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2, s3) = listOf(song("s1", size = 400_000), song("s2", size = 400_000), song("s3", size = 400_000))
        run { engine.toggle(list("playlist:p1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.DOWNLOAD) }
        run { engine.toggle(list("playlist:p2", listOf(s2, s3)), listOf(s2, s3), Downloads.ListIntent.DOWNLOAD) }
        // With all of it still on its way, the first playlist's button: it is cancelled.
        assertEquals(Downloads.Toggled.Cancelled, run { engine.toggle(list("playlist:p1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.CANCEL) })
        held.letThrough()
        until("the other list whole") { catalogue.has("s2") && catalogue.has("s3") && !engine.state.value.busy }
        assertFalse(catalogue.has("s1"))
        assertEquals(listOf("playlist:p2"), engine.state.value.collections.map { it.key })
        // What the other list wanted was not stopped and started again for it.
        assertEquals(1, asked.count { it.url.queryParameter("id") == "s2" })
    }

    @Test
    fun aSongDownloadedByItselfOutlivesAListItIsIn() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2) = listOf(song("s1"), song("s2"))
        run { engine.download(listOf(s1), own = true) }
        run { engine.toggle(list("album:al-1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.DOWNLOAD) }
        until("both") { engine.state.value.downloaded.size == 2 && !engine.state.value.busy }
        assertEquals(Downloads.Toggled.Removed, run { engine.toggle(list("album:al-1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.REMOVE) })
        assertFalse("the album's own song survived removal", catalogue.has("s2"))
        assertTrue("the separately wanted song did not survive album removal", catalogue.has("s1"))
        // The song can disappear from the catalogue before the wish has been installed on disk.
        val removal = kotlinx.coroutines.CompletableDeferred<Boolean>()
        engine.remove(listOf("s1")) { removal.complete(it) }
        until("individual removal was acknowledged after updating the wish") { removal.isCompleted }
        assertTrue("the individual removal did not succeed: $engineNotes", run { removal.await() })
        val reopened = Catalogue(catalogue.dir).state.value
        assertFalse("the individual song survived removal on disk", "s1" in reopened.ids)
        assertTrue("the individual wish survived removal on disk: ${reopened.singles}", reopened.singles.isEmpty())
        // With nothing left downloaded, what the downloads are said to take is what is
        // really left in their folder (their own small lists), not what was there before.
        val left = catalogue.dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        until("the post-removal storage survey reported $left bytes") { engine.state.value.occupied == left }
        assertTrue("$left bytes are left", left < 10_000)
    }

    @Test
    fun twoAlbumsAskedForTogetherCannotBothPassACheckThatOnlyOneFits() {
        // Nothing arrives meanwhile, and there is room for one of them: each needs 300 MB,
        // and all but 400 MB of what is free must be left spare. (Each is held on its way.)
        gate("a1", after = 64 * 1024)
        gate("b1", after = 64 * 1024)
        val each = 300L * 1024 * 1024
        spare = catalogue.dir.usableSpace - 400L * 1024 * 1024
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val one = listOf(song("a1").copy(size = each))
        val two = listOf(song("b1").copy(size = each))
        val first = scope.async { engine.toggle(list("album:a", one), one, Downloads.ListIntent.DOWNLOAD) }
        val second = scope.async { engine.toggle(list("album:b", two), two, Downloads.ListIntent.DOWNLOAD) }
        until("both answered") { first.isCompleted && second.isCompleted }
        @Suppress("OPT_IN_USAGE")
        val answers = listOf(first.getCompleted(), second.getCompleted()).map { (it as Downloads.Toggled.Asked).asked }
        assertEquals(1, answers.count { it is Asked.Started })
        // The other is told what is needed in all, with what is already on its way.
        assertEquals(2 * each, (answers.single { it is Asked.NoRoom } as Asked.NoRoom).needed)
        engine.cancelAll()
    }

    @Test
    fun askingAgainForWhatIsOnItsWayDoesNotStartItAgain() {
        val gate = gate("s1")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val one = song("s1", size = 400_000)
        // Asked for twice in the same breath (two taps; a page's list and its top-up), before
        // Media3 has so much as said the first is queued.
        val answers = run { listOf(engine.download(listOf(one)), engine.download(listOf(one))) }
        assertTrue(answers[0] is Asked.Started)
        assertEquals(Asked.AlreadyDownloaded, answers[1])
        reached(gate)
        until("arriving") { engine.state.value.active.any { it.state is SongState.Fetching } }
        // And again while it arrives.
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(one)) })
        gate.letThrough()
        until("arrived") { catalogue.has("s1") && !engine.state.value.busy }
        // It was fetched once, from its start: never stopped and begun again.
        assertEquals(listOf<String?>(null), asked.filter { it.url.queryParameter("id") == "s1" }.map { it.headers["Range"] })
    }

    @Test
    fun aFailureIsWrittenOffTheMainThreadAndAPhoneThatCantWriteCrashesNothing() {
        // The list of failures can't be written (the phone is full; here, something is in
        // its way).
        File(File(catalogue.dir, Catalogue.FAILED_FILE), "in-the-way").apply { parentFile.mkdirs(); writeText("x") }
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val gone = song("s1")
        missing = setOf("s1")
        run { engine.download(listOf(gone)) }
        // Said to the person all the same, from memory...
        until("failed") { engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        assertEquals("The server refused it (HTTP 404).", engine.state.value.failed.single().reason)
        // ...and the write that couldn't be made was tried somewhere other than the main thread.
        until("said") { notes.any { "failed.json couldn't be written" in it.first } }
        assertTrue(notes.filter { "couldn't be written" in it.first }.none { it.second === Looper.getMainLooper().thread })
    }

    // ---- When they may run (offline review 6) -----------------------------------------------

    @Test
    fun onAWifiWithNoInternetBeyondItDownloadsStillRun() {
        // A home Wi-Fi with a music server on it and nothing beyond: Android never marks it
        // as validated. It is unmetered, and it is a network; that is all that is asked of it.
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, caps)
        settings.value = Settings(downloadWifiOnly = true)
        // (As the app reads it from the system.)
        network = MutableStateFlow(org.medianexus.music.net.NetworkWatch(context).state.value)
        assertEquals(org.medianexus.music.net.NetworkNow(connected = true, unmetered = true), network.value)
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1"))) }
        until("downloaded") { catalogue.has("s1") }
    }

    @Test
    fun theSameNetworkTurningMeteredStopsWifiOnlyDownloadsAtOnce() {
        val gate = gate("s1")
        settings.value = Settings(downloadWifiOnly = true)
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1", size = 400_000))) }
        reached(gate)
        until("arriving") { engine.state.value.active.any { (it.state as? SongState.Fetching)?.fraction?.let { f -> f > 0.05f } == true } }
        // The network is the same one, and now counts as metered (a hotspot recognised as
        // one; the person marking it so).
        network.value = org.medianexus.music.net.NetworkNow(connected = true, unmetered = false)
        until("held for Wi-Fi") { engine.state.value.held == Held.WIFI && engine.state.value.active.all { it.state == SongState.Waiting } }
        assertFalse(catalogue.has("s1"))
        // No network at all, Wi-Fi only on: still waiting for Wi-Fi. Off: for any connection.
        network.value = org.medianexus.music.net.NetworkNow(connected = false, unmetered = false)
        until("still Wi-Fi") { engine.state.value.held == Held.WIFI }
        settings.value = Settings(downloadWifiOnly = false)
        until("any connection") { engine.state.value.held == Held.NETWORK }
        // Mobile data, and Wi-Fi only is off: it carries on, from where it stopped.
        network.value = org.medianexus.music.net.NetworkNow(connected = true, unmetered = false)
        until("arrived") { catalogue.has("s1") && !engine.state.value.busy }
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
    }

    @Test
    fun stoppedByAndroidTheTransfersStopUntilItCarriesThemOnAgain() {
        val gate = gate("s1")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1", size = 400_000))) }
        reached(gate)
        until("arriving") { engine.state.value.active.any { (it.state as? SongState.Fetching)?.fraction?.let { f -> f > 0.05f } == true } }
        // Android stops the job (its time is up; the network it was given went).
        engine.stoppedByAndroid(true)
        until("paused") { engine.state.value.held == Held.ANDROID && engine.state.value.active.all { it.state == SongState.Waiting } }
        // Nothing more arrives: the transfer itself has stopped, not only the watching of it.
        // Its fetch has ended with the server still holding the rest of the song.
        val part = File(catalogue.dir, SongFetch.partName("s1.flac"))
        until("its fetch has let go") { made.last().state.value.active.none { it.state is SongState.Fetching } && InFlight.count(catalogue.dir) == 0 && part.length() > 0 }
        val had = part.length()
        repeat(200) { idle() }
        assertEquals(had, part.length())
        assertFalse(catalogue.has("s1"))
        // The job runs again.
        engine.stoppedByAndroid(false)
        until("arrived") { catalogue.has("s1") && !engine.state.value.busy }
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
    }

    // ---- Smaller things (offline review 9) ----------------------------------------------------

    @Test
    fun aNewEngineWaitsForTheLastOnesFetchesToLetGoOfTheFolder() {
        // The first engine's fetch has everything and is checking it; it will be slow to
        // notice it has been stopped (as a thread in the middle of a write to disk is).
        val checking = java.util.concurrent.CountDownLatch(1)
        val letGo = java.util.concurrent.CountDownLatch(1)
        check = AudioCheck { _, _, _ ->
            checking.countDown()
            while (true) {
                try {
                    letGo.await()
                    break
                } catch (_: InterruptedException) {
                    // Not yet.
                }
            }
            Inspected("flac", true, -1)
        }
        val first = downloads()
        until("ready") { first.state.value.settled }
        run { first.download(listOf(song("s1"))) }
        assertTrue("the first engine's fetch never got as far as its check", checking.await(WAIT_MINUTES, TimeUnit.MINUTES))
        assertEquals(1, InFlight.count(catalogue.dir))
        // Signed out and straight back in to the same account: the old engine is released
        // (Media3 interrupts its tasks and doesn't wait for them), and a new one made on the
        // same folder and the same list of downloads.
        first.release()
        made.remove(first)
        idle()
        check = AudioCheck { _, _, _ -> Inspected("flac", true, -1) }
        val second = downloads()
        until("read") { second.state.value.settled }
        // It has the song to fetch, and doesn't begin: the old fetch still has the part file.
        repeat(200) { idle() }
        assertEquals("the new engine asked the server for it while the old fetch still had its files", 1, asked.count { it.url.queryParameter("id") == "s1" })
        assertTrue(
            "the new engine is fetching, with ${InFlight.count(catalogue.dir)} of the old one's fetches still in the folder (notes: $engineNotes)",
            second.state.value.active.none { it.state is SongState.Fetching },
        )
        // The old one lets go.
        letGo.countDown()
        until("downloaded by the new one") { catalogue.has("s1") && !second.state.value.busy }
        assertArrayEquals(files["s1"], catalogue.wholeFileOf("s1")!!.readBytes())
    }

    @Test
    fun theRoomDownloadsTakeCountsEverythingInTheirFolder() {
        val engine = downloads()
        run { engine.download(emptyList()) } // Wait for the startup sweep before laying out the test files.
        // What isn't a marked song and takes room all the same: a part of something on its
        // way, a cover kept with the downloads, something left lying.
        File(catalogue.dir, SongFetch.partName("zz.flac")).writeBytes(ByteArray(5_000))
        File(File(catalogue.dir, "covers").also { it.mkdirs() }, "al-1.640").writeBytes(ByteArray(7_000))
        File(catalogue.dir, "stray.bin").writeBytes(ByteArray(11_000))
        run { engine.download(listOf(song("s1"))) }
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        val all = catalogue.dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        until("measured") { engine.state.value.occupied == all }
        // More than the song alone: that is what the person is told.
        assertTrue(all >= 200_000L + 23_000L)
        assertEquals(all, engine.state.value.bytes)
        assertEquals(200_000L, engine.state.value.downloaded.values.sumOf { it.bytes })
    }

    @Test
    fun whatMedia3WritesToTheSystemLogOfAFailureHasNoCauseInIt() {
        // A release build: the failure's own words and no more.
        org.medianexus.music.quietMedia3(debug = false)
        try {
            val failure = RuntimeException("The server refused it (HTTP 404).", java.io.IOException("unexpected end of stream on http://music.example.org/rest/stream?u=ada&t=0123"))
            val logged = androidx.media3.common.util.Log.getThrowableString(failure)!!
            assertEquals("The server refused it (HTTP 404).", logged)
            assertFalse(logged.contains("music.example.org"))
        } finally {
            org.medianexus.music.quietMedia3(debug = true)
        }
        // And a failure of our own making never carries the exception it came from.
        assertEquals(null, DownloadFailure("Can't reach the server.", network = true).cause)
    }

    // ---- Groups on the Downloads page, and Cancel all (offline hardening 2, item 1) ---------

    @Test
    fun removingAnAlbumFromTheDownloadsPageLeavesWhatAPlaylistStillNeeds() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2, s3) = listOf(song("s1"), song("s2"), song("s3"))
        // A playlist downloaded whole holds two songs of an album; a third song of the album
        // was downloaded by itself. The Downloads page shows the album with all three.
        run { engine.toggle(list("playlist:p1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.DOWNLOAD) }
        run { engine.download(listOf(s3), own = true) }
        until("all three") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
        assertEquals(listOf("s1", "s2", "s3"), DownloadedViews.album(engine.state.value, "al-1")!!.songs.map { it.id })
        // The same membership and surviving wishes drive the words and the deletion.
        val remove = engine.groupRemovalImpact("album:al-1", listOf("s1", "s2", "s3"))
        assertEquals(DownloadImpact(songs = 1, bytes = catalogue.entry("s3")!!.bytes), remove)
        assertEquals(3, engine.state.value.downloaded.size)
        // The album's button on the Downloads page: Remove from downloads.
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup("album:al-1", listOf("s1", "s2", "s3")) })
        until("s3 gone") { !catalogue.has("s3") }
        repeat(20) { idle() }
        // What the playlist needs is still there, files and all, and the playlist is still
        // downloaded whole: nothing of it was forgotten.
        assertTrue(catalogue.has("s1") && catalogue.has("s2"))
        assertTrue(catalogue.fileOf("s1")!!.isFile && catalogue.fileOf("s2")!!.isFile)
        assertEquals(listOf("playlist:p1"), engine.state.value.collections.map { it.key })
        assertEquals(setOf("s1", "s2"), Catalogue(catalogue.dir).state.value.ids)
        assertEquals(listOf("playlist:p1"), Catalogue(catalogue.dir).state.value.collections.map { it.key })
        // Asked again, there is nothing of the album's own to remove, and it says so.
        assertEquals(Downloads.Toggled.HeldElsewhere, run { engine.removeGroup("album:al-1", listOf("s1", "s2")) })
        assertTrue(catalogue.has("s1") && catalogue.has("s2"))
    }

    @Test
    fun confirmingSelectionRemovesOnlyTheIdsNamedWhenItOpened() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1"), song("s2")), own = true) }
        until("both arrived") { engine.state.value.downloaded.size == 2 && !engine.state.value.busy }
        val selected = mutableSetOf("s1")
        val questions = org.medianexus.music.ui.shell.Confirmations()
        assertTrue(org.medianexus.music.ui.downloads.askSelectedDownloadRemoval(
            selected,
            { engine.selectionImpact(it, files = true) },
            { words, deed -> questions.ask(words, deed = deed) },
            { ids -> engine.remove(ids) },
        ))
        selected.clear()
        selected += "s2"
        assertTrue(catalogue.has("s1") && catalogue.has("s2"))
        questions.answer(checkNotNull(questions.pending), true)
        until("named copy gone") { !catalogue.has("s1") }
        assertTrue(catalogue.has("s2") && catalogue.fileOf("s2")!!.isFile)
    }

    @Test
    fun confirmingCancelAllStopsThePendingSongsNamedInTheQuestion() {
        val first = gate("s1")
        val second = gate("s2")
        val engine = downloads()
        run { engine.download(listOf(song("s1", 400_000))) }
        reached(first)
        val captured = engine.pendingIds()
        assertEquals(setOf("s1"), captured)
        assertEquals(1, engine.cancelAllImpact(captured).pending)
        run { engine.download(listOf(song("s2", 400_000))) }
        reached(second)

        var done: Boolean? = null
        engine.cancelAll(captured) { done = it }
        until("the confirmed cancel was recorded") { done != null }
        assertEquals(true, done)
        assertEquals(setOf("s2"), engine.pendingIds())
        assertGoneForGood(engine, listOf("s1"))
        assertTrue(catalogue.has("s2"))
    }

    @Test
    fun confirmingGroupRemovalLeavesASongAddedAfterTheQuestion() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1")), own = true) }
        until("first arrived") { engine.state.value.downloaded.size == 1 && !engine.state.value.busy }
        val captured = engine.membersOf("album:al-1", listOf("s1"))
        assertEquals(listOf("s1"), captured)
        run { engine.download(listOf(song("s2")), own = true) }
        until("second arrived") { engine.state.value.downloaded.size == 2 && !engine.state.value.busy }
        assertEquals(Downloads.Toggled.Removed, run {
            engine.removeGroup("album:al-1", captured, membersCaptured = true)
        })
        until("named copy gone") { !catalogue.has("s1") }
        assertTrue(catalogue.has("s2") && catalogue.fileOf("s2")!!.isFile)
    }

    // ---- A group action covers every member, and fails if it can't be recorded (offline hardening 3, item 4)

    /** Nothing of these songs is on the phone or on its way, and nothing arrives later. */
    private fun assertGoneForGood(engine: Downloads, ids: List<String>) {
        // Everything held on its way is let through: what had not really been stopped would
        // now arrive. And every fetch has ended, so nothing can arrive after the look.
        openGates()
        until("nothing on its way") { !engine.state.value.busy }
        until("every fetch has let go") { InFlight.count(catalogue.dir) == 0 }
        until("no parts left") { catalogue.dir.listFiles()!!.none { it.name.endsWith(".part") || it.name.endsWith(".part.meta") } }
        run { engine.download(emptyList()) }
        repeat(30) { idle() }
        for (id in ids) {
            assertFalse("$id is downloaded", catalogue.has(id))
            assertEquals(SongState.None, engine.state.value.stateOf(id))
            assertFalse("$id has a file", File(catalogue.dir, "$id.flac").exists())
        }
    }

    @Test
    fun removingAGroupFromTheDownloadsPageTakesEverySongOfItArrivedOrNot() {
        val gates = listOf(gate("s2"), gate("s3"))
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val songs = listOf(song("s1", size = 20_000), song("s2", size = 2_400_000), song("s3", size = 2_400_000), song("s4"))
        run { engine.toggle(list("album:al-1", songs), songs, Downloads.ListIntent.DOWNLOAD) }
        // One song of the album has arrived, and the others are on their way (two held at
        // their gates, the last waiting its turn).
        reached(*gates.toTypedArray())
        until("one arrived") { engine.state.value.downloaded.size == 1 && engine.state.value.active.size == 3 }
        // The Downloads page shows the album with what has arrived of it, and its button is
        // Remove: the page can only name the songs it shows.
        val shown = DownloadedViews.album(engine.state.value, "al-1")!!.songs.map { it.id }
        assertEquals(listOf("s1"), shown)
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup("album:al-1", shown) })
        // All of the album goes: what had arrived, and what was on its way. (Only the one
        // went, and the other three carried on arriving, for a list just forgotten.)
        assertGoneForGood(engine, songs.map { it.id })
        assertTrue(engine.state.value.collections.isEmpty())
        assertTrue(Catalogue(catalogue.dir).state.value.let { it.ids.isEmpty() && it.collections.isEmpty() })
    }

    @Test
    fun aGroupThatIsNoListIsRemovedWholeToo() {
        val gates = listOf(gate("s2"), gate("s3"))
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        // Songs of one album downloaded one at a time, and one of another album beside them.
        // The small ones first: the two big ones are held on their way, and Media3 runs two
        // at once. (A song in its last steps as the group is removed is the next test's.)
        val album = listOf(song("s1", size = 20_000), song("s2", size = 2_400_000), song("s3", size = 2_400_000))
        val other = song("s4", size = 20_000).copy(albumId = "al-2")
        run { engine.download(listOf(album[0], other) + album.drop(1), own = true) }
        until("the small ones arrived") { catalogue.has("s1") && catalogue.has("s4") }
        reached(*gates.toTypedArray())
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup("album:al-1", listOf("s1")) })
        assertGoneForGood(engine, album.map { it.id })
        // The other album's song is no part of it.
        assertTrue(catalogue.has("s4"))
        assertEquals(setOf("s4"), catalogue.state.value.singles)
    }

    @Test
    fun aSongInItsLastStepsAsItsGroupIsRemovedIsNotMarkedDownloadedAfterwards() {
        // A song's fetch has verified it, put its file at its name and synced the folder, and
        // has not yet marked it downloaded: it is held there. (That is what
        // aGroupThatIsNoListIsRemovedWholeToo met now and then on a busy machine, as "s3 has a
        // file": its last big song finishing as its album was removed.)
        val file = File(catalogue.dir, "s3.flac")
        val placed = java.util.concurrent.CountDownLatch(1)
        val onward = java.util.concurrent.CountDownLatch(1)
        CrashPoints.at = { point -> if (point == "placed" && file.exists() && placed.count > 0) { placed.countDown(); throughUninterrupted(onward) } }
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1")), own = true) }
        until("s1") { catalogue.has("s1") && !engine.state.value.busy }
        run { engine.download(listOf(song("s3")), own = true) }
        check(placed.await(WAIT_MINUTES, TimeUnit.MINUTES)) { "s3 never got to its last step" }
        // Its album is removed from the Downloads page, now.
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup("album:al-1", listOf("s1")) })
        // The removal has done all it does (nothing is on its way, the songs are unmarked),
        // and the song's file is at its name with nothing naming it.
        until("removed") { !catalogue.has("s1") && !engine.state.value.busy }
        check(file.exists() && !catalogue.has("s3"))
        // The fetch goes on. It must not mark the song: it was removed. (It did, and the song
        // was downloaded again, file and all, for nobody.)
        onward.countDown()
        assertGoneForGood(engine, listOf("s1", "s3"))
        assertTrue(Catalogue(catalogue.dir).state.value.ids.isEmpty())
    }

    /** Waits for `latch` as a step that can't be interrupted does (a sync to the disk): an
     *  interruption meanwhile is kept for what comes after. */
    private fun throughUninterrupted(latch: java.util.concurrent.CountDownLatch) {
        var interrupted = false
        while (true) {
            try {
                latch.await(HELD_MINUTES, TimeUnit.MINUTES)
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    @Test
    fun aCancelFromTheDownloadsPageStopsEverythingOnItsWayAndLeavesWhatHasArrived() {
        val gates = listOf(gate("s2"), gate("s3"))
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val songs = listOf(song("s1", size = 20_000), song("s2", size = 2_400_000), song("s3", size = 2_400_000))
        run { engine.toggle(list("album:al-1", songs), songs, Downloads.ListIntent.DOWNLOAD) }
        reached(*gates.toTypedArray())
        until("one arrived") { engine.state.value.downloaded.size == 1 && engine.state.value.active.size == 2 }
        val stop = engine.cancelAllImpact()
        assertEquals(DownloadImpact(pending = 2, collections = setOf("album:al-1")), stop)
        assertEquals(2, engine.state.value.active.size)
        // (What the page's button offers while a song it shows is itself on its way.)
        assertEquals(Downloads.Toggled.Cancelled, run { engine.removeGroup("album:al-1", listOf("s1"), cancelOnly = true) })
        assertGoneForGood(engine, listOf("s2", "s3"))
        assertTrue(catalogue.has("s1"))
        assertTrue(engine.state.value.collections.isEmpty())
    }

    @Test
    fun aListsOwnCancelStopsASongATopUpQueuedThatThePageHasNotCaughtUpWith() {
        gate("s2")
        gate("s3")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val page = listOf(song("s1", size = 20_000), song("s2", size = 2_400_000))
        run { engine.toggle(list("album:al-1", page), page, Downloads.ListIntent.DOWNLOAD) }
        until("one arrived") { catalogue.has("s1") && engine.state.value.active.size == 1 }
        // A top-up finds the album has gained a song, and queues it; the album's own page
        // still shows the two songs it had.
        val gained = song("s3", size = 2_400_000)
        run { engine.follow(list("album:al-1", page + gained), page + gained) }
        until("the gained song queued") { engine.state.value.active.any { it.song.id == "s3" } }
        // The page's button is Cancel (a song it shows is on its way). Pressed, it stops
        // every song of the list on its way, not only the ones the page names. (The gained
        // song used to go on downloading.)
        assertEquals(Downloads.Toggled.Cancelled, run { engine.toggle(list("album:al-1", page), page, Downloads.ListIntent.CANCEL) })
        assertGoneForGood(engine, listOf("s2", "s3"))
        assertTrue(catalogue.has("s1"))
        assertTrue(engine.state.value.collections.isEmpty())
    }

    @Test
    fun aCancelOrARemovalThePhoneWillNotRecordSaysSoAndChangesNothing() {
        gate("s2")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1", size = 20_000)), own = true) }
        until("arrived") { catalogue.has("s1") && !engine.state.value.busy }
        run { engine.download(listOf(song("s2", size = 2_400_000)), own = true) }
        until("on its way") { engine.state.value.active.any { it.song.id == "s2" } }
        val told = mutableListOf<Boolean>()
        catalogue.dir.setWritable(false)
        try {
            // A song's own Cancel, Cancel all, and a song's own Remove: none can be written
            // down, and each says so (each used to say it was done).
            engine.cancel(listOf("s2")) { told += it }
            engine.cancelAll { told += it }
            engine.remove(listOf("s1")) { told += it }
            until("answered") { told.size == 3 }
            assertEquals(listOf(false, false, false), told)
            assertTrue(engine.state.value.active.any { it.song.id == "s2" })
            assertTrue(catalogue.has("s1"))
        } finally {
            catalogue.dir.setWritable(true)
        }
        // Written down, they are done, and say so.
        engine.cancelAll { told += it }
        until("cancelled") { told.size == 4 }
        assertEquals(true, told.last())
        assertGoneForGood(engine, listOf("s2"))
    }

    @Test
    fun ifThePhoneWillNotRecordThatAListIsNoLongerWantedNothingIsRemovedAndItSaysSo() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2) = listOf(song("s1"), song("s2"))
        run { engine.toggle(list("album:al-1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.DOWNLOAD) }
        run { engine.download(listOf(song("s3").copy(albumId = "al-2")), own = true) }
        until("downloaded") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
        // The phone will take no new file in the downloads' folder (its storage is failing).
        catalogue.dir.setWritable(false)
        try {
            // The list's own button, the group's button on the Downloads page, a song's own
            // Remove, and a song downloaded by itself: none of them is done, and each says so
            // where there is someone to tell.
            assertEquals(Downloads.Toggled.Failed, run { engine.toggle(list("album:al-1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.REMOVE) })
            assertEquals(Downloads.Toggled.Failed, run { engine.removeGroup("album:al-1", listOf("s1", "s2")) })
            assertEquals(Downloads.Toggled.Failed, run { engine.removeGroup("album:al-2", listOf("s3")) })
            engine.remove(listOf("s1"))
            run { engine.download(emptyList()) }
            repeat(30) { idle() }
            // Everything is as it was: downloaded, its files there, the list still wanted
            // whole. And so it is for an app started again: nothing was reported removed that
            // would come back. (It was forgotten in memory and "Removed" was said; the list
            // was read back at the next start and fetched its songs again.)
            assertEquals(setOf("s1", "s2", "s3"), catalogue.state.value.ids)
            assertTrue(listOf("s1", "s2", "s3").all { catalogue.fileOf(it)!!.isFile })
            assertEquals(listOf("album:al-1"), engine.state.value.collections.map { it.key })
            val restarted = Catalogue(catalogue.dir)
            assertEquals(listOf("album:al-1"), restarted.state.value.collections.map { it.key })
            assertEquals(setOf("s3"), restarted.state.value.singles)
            assertTrue(notes.any { "nothing was removed" in it.first })
        } finally {
            catalogue.dir.setWritable(true)
        }
        // The phone takes writes again: removed, and still removed after a restart.
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup("album:al-1", listOf("s1", "s2")) })
        until("gone") { !catalogue.has("s1") && !catalogue.has("s2") }
        assertTrue(Catalogue(catalogue.dir).state.value.collections.isEmpty())
    }

    @Test
    fun removingAPlaylistFromTheDownloadsPageLeavesAnotherListWhole() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2, s3) = listOf(song("s1"), song("s2"), song("s3"))
        run { engine.toggle(list("playlist:p1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.DOWNLOAD) }
        run { engine.toggle(list("playlist:p2", listOf(s2, s3)), listOf(s2, s3), Downloads.ListIntent.DOWNLOAD) }
        until("all three") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup("playlist:p1", listOf("s1", "s2")) })
        until("s1 gone") { !catalogue.has("s1") }
        repeat(20) { idle() }
        assertTrue(catalogue.has("s2") && catalogue.has("s3"))
        assertEquals(listOf("playlist:p2"), engine.state.value.collections.map { it.key })
    }

    @Test
    fun anAlbumOfSongsDownloadedByThemselvesCanBeRemovedAsAGroup() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2) = listOf(song("s1"), song("s2"))
        run { engine.download(listOf(s1, s2), own = true) }
        until("both") { engine.state.value.downloaded.size == 2 && !engine.state.value.busy }
        // No list holds them: the group is the songs' own downloads, and removing it removes
        // them (it must not answer "something else has them" for ever).
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup("album:al-1", listOf("s1", "s2")) })
        until("gone") { engine.state.value.downloaded.isEmpty() }
        assertTrue(Catalogue(catalogue.dir).state.value.singles.isEmpty())
        // And so does the album's own button, on its page.
        run { engine.download(listOf(s1, s2), own = true) }
        until("both again") { engine.state.value.downloaded.size == 2 && !engine.state.value.busy }
        assertEquals(Downloads.Toggled.Removed, run { engine.toggle(list("album:al-1", listOf(s1, s2)), listOf(s1, s2), Downloads.ListIntent.REMOVE) })
        until("gone again") { engine.state.value.downloaded.isEmpty() }
    }

    @Test
    fun cancelAllIsNotUndoneByTheNextLookAtAList() {
        // The first two are held on their way; the third waits its turn.
        gate("s1")
        gate("s2")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val songs = listOf(song("s1", size = 400_000), song("s2", size = 400_000), song("s3", size = 400_000))
        run { engine.toggle(list("playlist:p1", songs), songs, Downloads.ListIntent.DOWNLOAD) }
        until("arriving") { engine.state.value.active.any { it.state is SongState.Fetching } }
        engine.cancelAll()
        until("stopped") { !engine.state.value.busy }
        // The playlist's page arrives from the server, and the server is found to be back:
        // both used to fetch every cancelled song again.
        run { engine.follow(list("playlist:p1", songs), songs) }
        run { engine.topUp { Downloads.ListUpdate(it, songs, System.nanoTime()) } }
        // (Something asked for afterwards has arrived: anything asked for before it would
        // have been asked of the server by now.)
        run { engine.download(listOf(song("s9"))) }
        until("the later one") { catalogue.has("s9") && !engine.state.value.busy }
        // No cancelled song was asked for a second time, and none arrived.
        for (song in songs) assertTrue(song.id, asked.count { it.url.queryParameter("id") == song.id } <= 1)
        assertEquals(setOf("s9"), catalogue.state.value.ids)
        // The wish to keep the list whole was withdrawn with the cancel, and stays withdrawn.
        assertTrue(engine.state.value.collections.isEmpty())
        assertTrue(Catalogue(catalogue.dir).state.value.collections.isEmpty())
    }

    @Test
    fun cancelAllLeavesWhatHadAlreadyArrived() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2) = listOf(song("s1"), song("s2", size = 400_000))
        run { engine.toggle(list("playlist:p1", listOf(s1)), listOf(s1), Downloads.ListIntent.DOWNLOAD) }
        until("s1") { catalogue.has("s1") && !engine.state.value.busy }
        gate("s2")
        run { engine.follow(list("playlist:p1", listOf(s1, s2)), listOf(s1, s2)) }
        until("arriving") { engine.state.value.active.any { it.state is SongState.Fetching } }
        engine.cancelAll()
        until("stopped") { !engine.state.value.busy }
        repeat(20) { idle() }
        // The song that had arrived is still a download; only the one on its way went.
        assertTrue(catalogue.has("s1") && catalogue.fileOf("s1")!!.isFile)
        assertFalse(catalogue.has("s2"))
    }

    @Test
    fun aListForgottenWhileItsPageWasBeingLookedAtFetchesNothing() {
        // The page of a list downloaded whole has arrived and is being looked at (the write
        // of its new order is held), and at that moment everything is cancelled. (Its song is
        // held on its way.)
        gate("s1")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val (s1, s2) = listOf(song("s1", size = 400_000), song("s2", size = 400_000))
        run { engine.toggle(list("playlist:p1", listOf(s1)), listOf(s1), Downloads.ListIntent.DOWNLOAD) }
        until("arriving") { engine.state.value.active.any { it.state is SongState.Fetching } }
        holding = true
        val following = scope.async { engine.follow(list("playlist:p1", listOf(s1, s2)), listOf(s1, s2)) }
        repeat(20) { idle() }
        engine.cancelAll()
        holding = false
        while (true) serial.execute(held.poll() ?: break)
        until("looked at") { following.isCompleted }
        // Something asked for afterwards has arrived: had the look at the page asked for the
        // list's songs, Media3 (which starts downloads in the order asked) would have asked
        // the server for them before it.
        run { engine.download(listOf(song("s9"))) }
        until("the later one") { catalogue.has("s9") && !engine.state.value.busy }
        assertFalse(catalogue.has("s2"))
        assertEquals(0, asked.count { it.url.queryParameter("id") == "s2" })
        assertEquals(null, catalogue.collection("playlist:p1"))
    }

    // ---- A repair with no room for it (offline hardening 2, item 3) -------------------------

    @Test
    fun aRepairThatCannotBeQueuedForWantOfRoomIsListedAsFailedNotDropped() {
        // Two downloads were marked whole; by the time the app is next started one file has
        // gone and the other is short.
        val first = downloads()
        until("ready") { first.state.value.settled }
        run { first.download(listOf(song("s1"), song("s2"))) }
        until("both") { first.state.value.downloaded.size == 2 && !first.state.value.busy }
        first.release()
        made.remove(first)
        idle()
        catalogue.fileOf("s1")!!.delete()
        catalogue.fileOf("s2")!!.let { it.writeBytes(it.readBytes().copyOf(1_000)) }
        // And the phone has no room to fetch them again.
        spare = Long.MAX_VALUE / 2
        catalogue = Catalogue(catalogue.dir)
        engineNotes.clear()
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        until("said") { engine.state.value.failed.size == 2 }
        // Neither is a download, neither is on its way, and both are shown as failed for
        // want of room: nothing says they are being fetched.
        assertTrue(engine.state.value.downloaded.isEmpty())
        assertFalse(engine.state.value.busy)
        assertEquals(setOf("Not enough room on the phone to download it again."), engine.state.value.failed.map { it.reason }.toSet())
        assertTrue("$engineNotes", engineNotes.any { "could not be queued: not enough room" in it })
        assertTrue("$engineNotes", engineNotes.none { it.endsWith("are fetched again") })
        // Room again, and Retry failed fetches them.
        spare = 0
        run { engine.retryFailed() }
        until("both again") { engine.state.value.downloaded.size == 2 && !engine.state.value.busy }
        assertTrue(engine.state.value.failed.isEmpty())
    }

    // ---- Wi-Fi only is a promise (offline hardening 2, item 5) -------------------------------

    private val mobileData = org.medianexus.music.net.NetworkNow(connected = true, unmetered = false)
    private val wifi = org.medianexus.music.net.NetworkNow(connected = true, unmetered = true)

    @Test
    fun startupPinsAnOldDownloadCoverOnWifiWithoutStartingTheKeeper() {
        settings.value = Settings(downloadWifiOnly = true)
        network.value = mobileData
        val available = FakeRoutes().also { routes = it }
        val track = song("s1").copy(coverArt = "dc-album:1")
        val audio = File(catalogue.dir, "s1.flac").apply { writeBytes(files.getValue(track.id)) }
        assertTrue(catalogue.add(Downloaded(track, audio.name, audio.length(), 1, "flac")))
        val pinned = File(catalogue.dir, "covers")
        val engine = downloads(pinned)
        val cover = File(pinned, "dc-album:1.640")
        until("the old cover asks for Wi-Fi") { engine.state.value.settled && available.wanted.lastOrNull() == true }
        assertFalse(cover.exists())
        assertTrue(via("dc-album:1").isEmpty())
        available.now.value = available.network("wifi")
        until("the old cover is pinned") { cover.isFile && available.wanted.lastOrNull() == false }
        assertEquals(listOf<String?>("wifi"), via("dc-album:1"))
        assertFalse(kept.any { it.first })
        assertTrue(engine.state.value.downloaded.containsKey(track.id))
    }

    @Test
    fun withWifiOnlyEveryTransferGoesByTheUnmeteredNetworkWhateverTheDefaultRouteIs() {
        settings.value = Settings(downloadWifiOnly = true)
        // Wi-Fi and mobile data are both up, and the phone's default route is mobile data.
        network.value = mobileData
        val both = FakeRoutes().also { routes = it }
        both.now.value = both.network("wifi")
        // The first two are held on their way while the default route flips.
        val gates = listOf(gate("s1"), gate("s2"))
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1", size = 400_000), song("s2", size = 400_000), song("s3"))) }
        reached(*gates.toTypedArray())
        until("arriving") { engine.state.value.active.any { it.state is SongState.Fetching } }
        // The default route flips between them as they arrive.
        repeat(6) {
            network.value = if (it % 2 == 0) wifi else mobileData
            repeat(5) { idle() }
        }
        gates.forEach { it.letThrough() }
        until("all three") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
        // Every request for every song went by the Wi-Fi, and none by the default route.
        for (id in listOf("s1", "s2", "s3")) assertTrue("$id came by ${via(id)}", via(id).isNotEmpty() && via(id).all { it == "wifi" })
        // The network was asked for while there was something to fetch, and let go after.
        assertEquals(listOf(true, false), both.wanted.filterIndexed { i, on -> i == 0 || both.wanted[i - 1] != on }.takeLast(2))
    }

    @Test
    fun withWifiOnlyAndNoUnmeteredNetworkNothingIsTransferredWhateverTheDefaultRouteLooksLike() {
        settings.value = Settings(downloadWifiOnly = true)
        // The default route is reported as unmetered (as in the moment a switch is under
        // way), and the system has no unmetered network to give.
        network.value = wifi
        routes = FakeRoutes()
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1"))) }
        until("held") { engine.state.value.held == Held.WIFI }
        repeat(50) { idle() }
        Thread.sleep(200)
        idle()
        assertTrue(asked.isEmpty())
        assertEquals(SongState.Waiting, engine.state.value.stateOf("s1"))
        // One arrives: the download goes by it.
        routes!!.now.value = routes!!.network("wifi")
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        assertEquals(listOf<String?>("wifi"), via("s1"))
    }

    @Test
    fun aTransferInFlightStopsWhenItsNetworkGoesOrTurnsMeteredAndCarriesOnByTheNext() {
        settings.value = Settings(downloadWifiOnly = true)
        network.value = mobileData
        val both = FakeRoutes().also { routes = it }
        both.now.value = both.network("wifi")
        val gate = gate("s1")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1", size = 2_400_000))) }
        val part = File(catalogue.dir, SongFetch.partName("s1.flac"))
        reached(gate)
        until("arriving") { part.length() > 100_000 }
        // The Wi-Fi goes (or the system says it has turned metered: the same word from it).
        // Mobile data is still there, and is the default route.
        both.now.value = null
        until("stopped") { engine.state.value.held == Held.WIFI && engine.state.value.active.none { it.state is SongState.Fetching } }
        until("its thread has let go") { InFlight.count(catalogue.dir) == 0 }
        val arrived = part.length()
        val requests = via("s1").size
        Thread.sleep(300)
        repeat(20) { idle() }
        // Nothing more arrives, by any route, and nothing has failed: it waits.
        assertEquals(arrived, part.length())
        assertEquals(requests, via("s1").size)
        assertTrue(engine.state.value.failed.isEmpty())
        assertTrue(arrived < 2_400_000)
        // Another unmetered network: carried on with, by that one alone.
        both.now.value = both.network("home")
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
        assertTrue("it came by ${via("s1")}", via("s1").take(requests).all { it == "wifi" } && via("s1").drop(requests).let { it.isNotEmpty() && it.all { v -> v == "home" } })
    }

    @Test
    fun wifiOnlySwitchedOnStopsATransferThatWasGoingByTheDefaultRoute() {
        // Wi-Fi only off, on mobile data: a download is under way by the default route.
        network.value = mobileData
        val both = FakeRoutes().also { routes = it }
        val gate = gate("s1")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1", size = 2_400_000))) }
        val part = File(catalogue.dir, SongFetch.partName("s1.flac"))
        reached(gate)
        until("arriving") { part.length() > 100_000 }
        assertEquals(listOf<String?>(null), via("s1"))
        // Wi-Fi only is switched on, and there is no Wi-Fi.
        settings.value = Settings(downloadWifiOnly = true)
        until("stopped") { engine.state.value.held == Held.WIFI && engine.state.value.active.none { it.state is SongState.Fetching } }
        until("its thread has let go") { InFlight.count(catalogue.dir) == 0 }
        val arrived = part.length()
        Thread.sleep(300)
        repeat(20) { idle() }
        assertEquals(arrived, part.length())
        // Wi-Fi comes: the rest arrives by it.
        both.now.value = both.network("wifi")
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        assertTrue("it came by ${via("s1")}", via("s1").drop(1).let { it.isNotEmpty() && it.all { v -> v == "wifi" } })
    }

    @Test
    fun anUnmeteredNetworkThatDoesNotReachTheServerIsAskedOnceInAWhileAndNoSongIsThrownAtIt() {
        settings.value = Settings(downloadWifiOnly = true)
        network.value = mobileData
        val both = FakeRoutes().also { routes = it }
        // A Wi-Fi that is up and on which the server can't be reached (a sign-in page, a
        // network the server isn't on). Mobile data would reach it; Wi-Fi only says not to.
        val reaches = java.util.concurrent.atomic.AtomicBoolean(false)
        val attempts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        both.now.value = org.medianexus.music.net.BoundRoute(
            "cafe",
            OkHttpClient.Builder().addInterceptor { chain ->
                attempts += chain.request().url.encodedPath.substringAfterLast('/')
                if (!reaches.get()) throw java.net.ConnectException("refused")
                chain.proceed(chain.request().newBuilder().header("X-Via", "cafe").build())
            }.build(),
        )
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download((1..8).map { song("s$it") }) }
        // The server is asked whether it is there, on that network, and doesn't answer.
        until("held for the server") { engine.state.value.held == Held.SERVER && engineNotes.any { "the server didn't answer on the unmetered network" in it } }
        // One question, and nothing else: no song was sent that way, nothing has failed,
        // and nothing at all went by the default route. (Every waiting song used to be
        // thrown at it, a minute apart, until all had failed.)
        until("all eight waiting") { engine.state.value.active.size == 8 }
        assertEquals(listOf("ping"), attempts.toList())
        assertTrue(engine.state.value.failed.isEmpty())
        assertTrue(engine.state.value.active.all { it.state == SongState.Waiting })
        assertTrue(asked.isEmpty() && pings.isEmpty())
        // Asked again after a pause, by the engine's own clock (the main looper's, which
        // only the test moves on): not before the pause is up, and still only the question.
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(org.medianexus.music.ServerWatch.AGAIN_MILLIS - 1_000, TimeUnit.MILLISECONDS)
        repeat(20) { idle() }
        assertEquals(listOf("ping"), attempts.toList())
        until("asked again") { clock.idleFor(1, TimeUnit.SECONDS); attempts.size >= 2 }
        until("and again") { clock.idleFor(1, TimeUnit.SECONDS); attempts.size >= 3 }
        assertTrue(attempts.all { it == "ping" })
        assertTrue(engine.state.value.failed.isEmpty())
        // The Wi-Fi now reaches the server (signed in to its page): the next question is
        // answered, and the songs go by it.
        reaches.set(true)
        until("all downloaded") { clock.idleFor(1, TimeUnit.SECONDS); engine.state.value.downloaded.size == 8 && !engine.state.value.busy }
        assertTrue(asked.all { it.headers["X-Via"] == "cafe" })
        assertEquals(listOf<String?>("cafe"), pings.toList())
    }

    @Test
    fun withWifiOnlyTheServerIsAskedOnTheUnmeteredNetworkNotThePhonesOwnRoute() {
        settings.value = Settings(downloadWifiOnly = true)
        // Wi-Fi and mobile data are both up, the phone's own route is mobile data, and by
        // that route the server can't be reached: the app as a whole is out of reach of it.
        network.value = mobileData
        reach.value = Reach(unreachable = true)
        val both = FakeRoutes().also { routes = it }
        both.now.value = both.network("wifi")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1"))) }
        // On the Wi-Fi it answers, and that is the network the download will use: it runs.
        // (It used to wait for the server to answer on a route it was never going to use.)
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        assertEquals(listOf<String?>("wifi"), via("s1"))
        assertEquals(listOf<String?>("wifi"), pings.toList())
    }

    @Test
    fun whatADownloadAsksOfTheLibraryGoesByItsOwnNetwork() {
        settings.value = Settings(downloadWifiOnly = true)
        network.value = mobileData
        val both = FakeRoutes().also { routes = it }
        both.now.value = both.network("wifi")
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        // The library's size for the song is not the file's: the server is asked for the
        // song again, once (it has no newer word here, and the download fails for that).
        val song = song("s1").copy(size = 123)
        librarySize["s1"] = 123
        run { engine.download(listOf(song)) }
        until("settled") { !engine.state.value.busy && engine.state.value.failed.isNotEmpty() }
        val again = synchronized(asked) { asked.filter { it.url.encodedPath.contains("getSong") } }
        assertTrue(again.isNotEmpty())
        assertTrue("it went by ${again.map { it.headers["X-Via"] }}", again.all { it.headers["X-Via"] == "wifi" })
    }

    @Test
    fun aDownloadIsStoppedCleanlyBeforeThePhoneIsFull() {
        // The first two (Media3 runs two at once) are held on their way; the third waits.
        val gates = listOf(gate("s1"), gate("s2", after = 64 * 1024))
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        run { engine.download(listOf(song("s1", size = 2_400_000), song("s2"), song("s3"))) }
        val part = File(catalogue.dir, SongFetch.partName("s1.flac"))
        reached(*gates.toTypedArray())
        until("arriving") { part.length() > 100_000 }
        // Something else fills the phone meanwhile: less than half the spare room is left.
        // And more arrives.
        spare = Long.MAX_VALUE / 2
        gates.forEach { it.letThrough() }
        until("all stopped") { engine.state.value.failed.size == 3 && !engine.state.value.busy }
        assertEquals(setOf("The phone is nearly out of space."), engine.state.value.failed.map { it.reason }.toSet())
        assertTrue(engine.state.value.downloaded.size <= 1)
        // What had arrived of it was given back.
        until("its part gone") { catalogue.dir.listFiles()!!.none { it.name.contains("s1") } }
        assertTrue("$engineNotes", engineNotes.any { "the phone is nearly out of space" in it })
        // Nothing was begun that there was no room for.
        assertEquals(0, via("s3").size)
        // Room again: Retry failed fetches them.
        spare = 0
        run { engine.retryFailed() }
        until("all three") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
    }

    @Test
    fun removeAllGivesBackEverythingTheDownloadsOccupy() {
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val songs = listOf(song("s1"), song("s2"))
        run { engine.toggle(list("playlist:p1", songs), songs, Downloads.ListIntent.DOWNLOAD) }
        run { engine.download(listOf(song("s3")), own = true) }
        until("three") { engine.state.value.downloaded.size == 3 && !engine.state.value.busy }
        // One more on its way, part-way; a cover kept with the downloads; a part some
        // earlier download left; something left lying; a failure on the list.
        val gate = gate("s4")
        run { engine.download(listOf(song("s4", size = 2_400_000))) }
        reached(gate)
        until("arriving") { File(catalogue.dir, SongFetch.partName("s4.flac")).length() > 100_000 }
        File(catalogue.dir, "covers").mkdirs()
        File(catalogue.dir, "covers/al-1.640").writeBytes(ByteArray(23_000))
        File(catalogue.dir, SongFetch.partName("old.flac")).writeBytes(ByteArray(50_000))
        File(catalogue.dir, SongFetch.metaName("old.flac")).writeText("{}")
        File(catalogue.dir, "stray.bin").writeBytes(ByteArray(9_000))
        catalogue.failed(Failed(song("s5"), "The server refused it (HTTP 404)."))
        assertTrue(run { engine.removeAll() })
        // Nothing is left but the downloads' own record, which says there are none.
        val left = catalogue.dir.walkTopDown().filter { it.isFile }.toList()
        assertTrue("left: ${left.map { it.name to it.length() }}", left.all { it.name == Catalogue.SONGS_FILE || it.name == Catalogue.LOG_FILE })
        assertTrue(left.sumOf { it.length() } < 100)
        until("measured") { engine.state.value.occupied in 0..99 }
        val state = engine.state.value
        assertTrue(state.downloaded.isEmpty() && state.collections.isEmpty() && state.failed.isEmpty() && !state.busy)
        // And after the app is started again: nothing comes back, nothing is fetched.
        val again = Catalogue(catalogue.dir)
        assertTrue(again.state.value.ids.isEmpty() && again.state.value.collections.isEmpty() && again.wanting.isEmpty())
    }

    private fun savedForRemoval(id: String, cover: String = ""): Song {
        val song = song(id, size = 4).copy(coverArt = cover)
        val file = File(catalogue.dir, "$id.flac").apply { writeBytes(ByteArray(4)) }
        catalogue.add(Downloaded(song, file.name, file.length(), 1, "flac"))
        return song
    }

    private fun indexed(song: Song, state: Int, stopReason: Int = Download.STOP_REASON_NONE): Download {
        val request = DownloadRequest.Builder(song.id, android.net.Uri.parse(server.url("/").toString()))
            .setData(kotlinx.serialization.json.Json.encodeToString(Ask.serializer(), Ask(song, 0, "flac")).toByteArray())
            .build()
        return Download(request, state, 1L, 1L, song.size, stopReason, Download.FAILURE_REASON_NONE)
    }

    @Test
    fun publishingOneCompletionDoesNotVisitTheOtherTenThousandQueueRows() {
        val index = DefaultDownloadIndex(database, "acct")
        repeat(10_000) {
            index.putDownload(indexed(Song(id = "waiting-$it"), Download.STATE_STOPPED, stopReason = 1))
        }
        val engine = downloads()
        run { engine.download(emptyList()) }
        val waiting = engine.state.value.active.map { it.song.id }
        assertEquals(10_000, waiting.size)
        val gate = gate("s1")
        run { engine.download(listOf(song("s1"))) }
        reached(gate)
        until("one song arriving") { engine.state.value.active.first().song.id == "s1" }
        var rows = 0
        engine.onPublicationRow = { rows++ }

        gate.letThrough()
        until("the finished song published and the queue updated") {
            val live = engine.state.value
            live.stateOf("s1") == SongState.Done && live.active.size == 10_000 && live.batchDone == 1
        }
        engine.onPublicationRow = null
        assertEquals(waiting, engine.state.value.active.map { it.song.id })
        println("P51 one-completion row inspections: $rows")
        assertTrue("a single completion inspected $rows rows", rows < 64)
    }

    @Test
    fun removingAQueueDoesNotPublishOneFullQueueSnapshotPerSong() {
        reach.value = Reach(manual = true)
        val count = 128
        val index = DefaultDownloadIndex(database, "acct")
        repeat(count) { index.putDownload(indexed(Song(id = "queued-$it"), Download.STATE_QUEUED)) }
        val engine = downloads()
        run { engine.download(emptyList()) }
        assertEquals(count, engine.state.value.active.size)
        val manager = Downloads::class.java.getDeclaredField("manager").apply { isAccessible = true }.get(engine) as DownloadManager
        var handedOut = 0L
        manager.addListener(object : DownloadManager.Listener {
            override fun onDownloadChanged(manager: DownloadManager, download: Download, finalException: Exception?) {
                handedOut += manager.currentDownloads.size
            }

            override fun onDownloadRemoved(manager: DownloadManager, download: Download) {
                handedOut += manager.currentDownloads.size
            }
        })
        assertTrue(run { engine.removeAll() })
        assertTrue("Media3 handed out $handedOut queue entries while removing $count songs", handedOut <= 4L * count)
        index.getDownloads().use { assertEquals(0, it.count) }
    }

    @Test
    fun removeAllReportsFailureBeforeClearingUnderAWriter() {
        val song = savedForRemoval("s1")
        val engine = downloads()
        run { engine.download(emptyList()) }
        // A worker unwinding in this folder need not be in the current manager's queue.
        InFlight.enter(catalogue.dir)
        try {
            val answer = scope.async { engine.removeAll() }
            until("Remove all answered with a writer still registered") {
                shadowOf(Looper.getMainLooper()).idleFor(125, TimeUnit.MILLISECONDS)
                answer.isCompleted
            }
            @Suppress("OPT_IN_USAGE")
            assertFalse(answer.getCompleted())
            assertTrue(catalogue.fileOf(song.id)?.isFile == true)
        } finally {
            InFlight.leave(catalogue.dir)
        }
        assertTrue(run { engine.removeAll() })
    }

    @Test
    fun retryAfterInterruptedRemovalClearsTheCatalogueFilesAndIndex() {
        val song = savedForRemoval("s1")
        val index = DefaultDownloadIndex(database, "acct")
        index.putDownload(indexed(song, Download.STATE_COMPLETED))
        val cover = File(catalogue.dir, "covers/al-1.640").apply { parentFile?.mkdirs(); writeBytes(ByteArray(4)) }
        val engine = downloads()
        run { engine.download(emptyList()) }
        val death = object : Error("Process stopped after writing the catalogue") {}
        CrashPoints.at = { if (it == "compact-emptied") throw death }
        try {
            assertTrue(runCatching { run { engine.removeAll() } }.exceptionOrNull() === death)
        } finally {
            CrashPoints.at = null
        }
        engine.release()
        idle()
        catalogue = Catalogue(catalogue.dir)
        val restarted = downloads()
        assertTrue(run { restarted.removeAll() })
        assertEquals(emptySet<String>(), catalogue.state.value.ids)
        assertFalse(cover.exists())
        index.getDownloads().use { assertEquals("a removed song is still in Media3 after the retry", 0, it.count) }
    }

    @Test
    fun aLaterDownloadKeepsItsExistingOfflineFileThroughRemoveAll() {
        reach.value = Reach(manual = true)
        val song = savedForRemoval("s1")
        val other = savedForRemoval("s2")
        val engine = downloads()
        run { engine.download(emptyList()) }
        InFlight.enter(catalogue.dir)
        val removing = scope.async { engine.removeAll() }
        val keeping = scope.async { engine.download(listOf(song), own = true) }
        try {
            until("a download asked for during removal was accepted") { keeping.isCompleted }
        } finally {
            InFlight.leave(catalogue.dir)
        }
        until("Remove all finished") { removing.isCompleted }
        @Suppress("OPT_IN_USAGE")
        assertEquals(Asked.AlreadyDownloaded, keeping.getCompleted())
        @Suppress("OPT_IN_USAGE")
        assertTrue(removing.getCompleted())
        assertTrue(catalogue.fileOf(song.id)?.isFile == true)
        assertTrue(song.id in Catalogue(catalogue.dir).state.value.singles)
        assertFalse(catalogue.has(other.id))
    }

    @Test
    fun aDeletionAfterRemoveAllKeepsOnlyTheRemainingSongInThePhoneAndCarProjection() {
        reach.value = Reach(manual = true)
        val a = savedForRemoval("s1")
        val b = savedForRemoval("s2")
        val c = savedForRemoval("s3")
        assertEquals(b.albumId, c.albumId)
        val kept = list("playlist:p1", listOf(b, c))
        val engine = downloads()
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(b, c), kept) })

        InFlight.enter(catalogue.dir)
        val clearing = scope.async { engine.removeAll() }
        try {
            until("Remove all is waiting for the writer") { engine.state.value.removing }
            assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(b, c), kept) })
        } finally {
            InFlight.leave(catalogue.dir)
        }
        assertTrue(run { clearing.await() })
        assertEquals(setOf(b.id, c.id), catalogue.state.value.ids)

        val removed = kotlinx.coroutines.CompletableDeferred<Boolean>()
        engine.remove(listOf(b.id)) { removed.complete(it) }
        assertTrue(run { removed.await() })
        until("the removal reached the display") { engine.shown.value.downloaded.keys == setOf(c.id) }

        val view = org.medianexus.music.ui.downloads.DownloadsView.of(engine.shown.value, "Liked songs")
        assertEquals(listOf(c.id), view.songs.map { it.id })
        assertEquals(1, view.albums.single().songs)
        assertEquals(listOf(c.id), DownloadedViews.songs(engine.shown.value).map { it.id })
        assertFalse(catalogue.has(a.id))
    }

    @Test
    fun removeAllCancelsACoverStillWaitingForTheWifiAnswer() {
        settings.value = Settings(downloadWifiOnly = true)
        network.value = mobileData
        reach.value = Reach(unreachable = true)
        val unanswered = gate("ping", after = 0).also { heldPing = it }
        val bound = FakeRoutes().also { routes = it }
        bound.now.value = bound.network("wifi")
        val engine = downloads(File(catalogue.dir, "covers"))
        val song = song("s1")
        val list = list("playlist:p1", listOf(song)).copy(coverArt = "cover-p1")
        run { engine.download(listOf(song), list) }
        reached(unanswered)
        until("the queue is held for the Wi-Fi answer") { engine.state.value.active.size == 1 }
        val removal = scope.async { engine.removeAll() }
        until("Remove all reported back with the network still unanswered") {
            shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
            removal.isCompleted
        }
        @Suppress("OPT_IN_USAGE")
        assertTrue("the unanswered cover kept Remove all from clearing", removal.getCompleted())
        assertFalse(engine.state.value.busy)
        assertEquals(emptyList<DownloadedList>(), catalogue.state.value.collections)
    }

    @Test
    fun playlistConfirmationCanReadWhileRemoveAllHasTheCatalogueLock() {
        val song = savedForRemoval("s1")
        val group = list("playlist:p1", listOf(song))
        catalogue.keep(group)
        val engine = downloads()
        run { engine.download(emptyList()) }
        val inClear = CountDownLatch(1)
        val leaveClear = CountDownLatch(1)
        CrashPoints.at = {
            if (it == "compact-emptied") {
                inClear.countDown()
                check(leaveClear.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            val removal = scope.async { engine.removeAll() }
            until("clear has the catalogue lock") { inClear.count == 0L }
            val confirm = FutureTask {
                engine.groupRemovalImpact(group.key, engine.membersOf(group.key, emptyList()))
            }
            Thread(confirm, "playlist-confirmation-read").apply { isDaemon = true }.start()
            try {
                confirm.get(1, TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                fail("opening the playlist confirmation waited behind disk I/O")
            } finally {
                leaveClear.countDown()
            }
            until("removal finished") { removal.isCompleted }
        } finally {
            leaveClear.countDown()
            CrashPoints.at = null
        }
    }

    @Test
    fun reconnectRetryWaitingForRemoveAllNeverRestartsTheRemovedFailure() {
        reach.value = Reach(manual = true)
        val song = song("s1")
        catalogue.failed(Failed(song, "Network went away.", network = true))
        val engine = downloads()
        run { engine.download(emptyList()) }
        val inClear = CountDownLatch(1)
        val leaveClear = CountDownLatch(1)
        CrashPoints.at = {
            if (it == "compact-emptied") {
                inClear.countDown()
                check(leaveClear.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            val removal = scope.async { engine.removeAll() }
            until("Remove all is between the index and catalogue publications") { inClear.count == 0L }
            assertTrue("the old failure is still published", song.id in catalogue.state.value.failed)
            val retry = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { engine.retryFailed(onlyNetwork = true) }
            leaveClear.countDown()
            until("removal and retry answered") { removal.isCompleted && retry.isCompleted }
            @Suppress("OPT_IN_USAGE")
            assertEquals("the retry captured a failure Remove all had cleared", null, retry.getCompleted())
            assertFalse(engine.state.value.busy)
        } finally {
            leaveClear.countDown()
            CrashPoints.at = null
        }
    }

    @Test
    fun restartSweepsUnlistedAudioEvenWhenTheClockWentBackAfterRemoveAll() {
        val song = savedForRemoval("s1")
        val audio = checkNotNull(catalogue.fileOf(song.id))
        // Simulate saving while the clock was ahead, then restarting at the current time.
        val future = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)
        assertTrue(audio.setLastModified(future))
        val index = DefaultDownloadIndex(database, "acct")
        index.putDownload(indexed(song, Download.STATE_COMPLETED))
        val engine = downloads()
        run { engine.download(emptyList()) }

        val death = object : Error("Process stopped before audio unlink") {}
        CrashPoints.at = { if (it == "compact-emptied") throw death }
        try {
            assertTrue(runCatching { run { engine.removeAll() } }.exceptionOrNull() === death)
        } finally {
            CrashPoints.at = null
        }
        engine.release()
        idle()
        assertTrue(audio.isFile)
        catalogue = Catalogue(catalogue.dir)
        assertTrue(audio.lastModified() > System.currentTimeMillis())
        val storage = StandardTestDispatcher()
        holding = true
        val restarted = try {
            val restarting = downloads(storageIo = storage)
            until("Media3 initialized with the startup sweep held") {
                restarting.state.value.settled && held.isNotEmpty()
            }
            assertTrue(audio.isFile)
            // A storage-change signal can arrive while Media3 is idle and the disk worker
            // has yet to sweep. The first survey must describe the recovered folder.
            restarting.offlineLyricsChanged()
            storage.scheduler.runCurrent()
            idle()
            assertEquals("storage was published before recovery", -1L, restarting.state.value.occupied)
            restarting
        } finally {
            holding = false
            while (true) serial.execute(held.poll() ?: break)
        }
        run { restarted.download(emptyList()) }
        assertTrue(catalogue.state.value.ids.isEmpty())
        assertFalse("startup left audio whose removal was already on disk", audio.exists())
        index.getDownloads().use { assertEquals(0, it.count) }
        until("startup measured storage") {
            storage.scheduler.runCurrent()
            restarted.state.value.occupied >= 0
        }
        assertEquals(catalogue.dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }, restarted.state.value.occupied)
        assertFalse("storage still offered to remove unlisted audio", restarted.state.value.hasRemovableFiles)
    }

    @Test
    fun restartSweepsAnUnreferencedPinnedCoverWithoutAnotherRemoveAll() {
        savedForRemoval("s1", cover = "orphan")
        val cover = File(catalogue.dir, "covers/orphan.640").apply { parentFile?.mkdirs(); writeBytes(ByteArray(4)) }
        val engine = downloads()
        run { engine.download(emptyList()) }
        val death = object : Error("Process stopped before unlink") {}
        CrashPoints.at = { if (it == "compact-emptied") throw death }
        try {
            assertTrue(runCatching { run { engine.removeAll() } }.exceptionOrNull() === death)
        } finally {
            CrashPoints.at = null
        }
        engine.release()
        idle()
        assertTrue("the cut came before the unlink", cover.exists())
        catalogue = Catalogue(catalogue.dir)
        val restarted = downloads()
        run { restarted.download(emptyList()) }
        assertEquals(emptySet<String>(), catalogue.state.value.ids)
        assertFalse("startup left an orphaned pinned cover", cover.exists())
        assertFalse(cover.parentFile!!.exists())
    }

    @Test
    fun aNewDownloadWaitsForTheRoomThatRemoveAllWillMake() {
        reach.value = Reach(manual = true)
        val pending = Song(id = "old", suffix = "flac", size = 96L * 1024 * 1024)
        DefaultDownloadIndex(database, "acct").putDownload(indexed(pending, Download.STATE_QUEUED))
        val engine = downloads()
        run { engine.download(emptyList()) }
        assertEquals(listOf("old"), engine.state.value.active.map { it.song.id })
        spare = catalogue.dir.usableSpace - 64L * 1024 * 1024
        InFlight.enter(catalogue.dir)
        val removal = scope.async { engine.removeAll() }
        try {
            until("Remove all is waiting for the writer") { engine.state.value.removing }
            val later = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                engine.download(listOf(song("s1")), own = true)
            }
            // Let the earlier ask take its capacity decision while the writer still holds
            // the removal. The fix instead waits for the removal to free the old queue.
            val finishedEarly = scope.async { kotlinx.coroutines.withTimeoutOrNull(500) { later.await() } }
            until("an answer or the test window ended") {
                shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.MILLISECONDS)
                finishedEarly.isCompleted
            }
            InFlight.leave(catalogue.dir)
            until("the removal and the new request both answered") { removal.isCompleted && later.isCompleted }
            @Suppress("OPT_IN_USAGE")
            assertEquals(Asked.Offline, later.getCompleted())
            until("only the later request is queued") { engine.state.value.active.map { it.song.id } == listOf("s1") }
        } finally {
            if (InFlight.count(catalogue.dir) > 0) InFlight.leave(catalogue.dir)
        }
    }

    @Test
    fun removingALargePlaylistDoesNotPauseAnUnrelatedDownload() {
        val ids = (1..100).map { "saved-$it" }
        for (id in ids) {
            val file = File(catalogue.dir, "$id.flac").apply { writeText("song") }
            catalogue.add(Downloaded(Song(id = id), file.name, file.length(), 1, "flac"))
        }
        val group = DownloadedList("playlist:p1", "Morning", songs = ids)
        catalogue.keep(group)
        val gate = gate("s1", after = 65_536)
        val engine = downloads()
        val other = song("s1", size = 2_400_000)
        run { engine.download(listOf(other), list("playlist:p2", listOf(other))) }
        reached(gate)
        until("unrelated song downloading") { engine.state.value.active.singleOrNull()?.state is SongState.Fetching }
        val manager = Downloads::class.java.getDeclaredField("manager").apply { isAccessible = true }.get(engine) as DownloadManager
        val pauses = mutableListOf<Boolean>()
        manager.addListener(object : DownloadManager.Listener {
            override fun onDownloadsPausedChanged(manager: DownloadManager, downloadsPaused: Boolean) {
                pauses += downloadsPaused
            }
        })

        val compacting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        CrashPoints.at = { point ->
            if (point == "compact-written") {
                compacting.countDown()
                check(finish.await(10, TimeUnit.SECONDS))
            }
        }
        val removal = scope.async { engine.removeGroup(group.key, group.songs) }
        try {
            until("the large removal reached disk") { compacting.count == 0L }
            val shown = engine.shown.value
            assertEquals(group.key, shown.removingGroup)
            assertFalse("selective removal must leave the Downloads page available", shown.removing)
            assertEquals("s1", shown.active.single().song.id)
        } finally {
            finish.countDown()
            CrashPoints.at = null
        }

        assertEquals(Downloads.Toggled.Removed, run { removal.await() })
        assertNull(engine.shown.value.removingGroup)
        assertTrue("removal paused the unrelated queue: $pauses", true !in pauses)
        assertEquals("s1", engine.state.value.active.single().song.id)
        assertFalse(catalogue.state.value.collections.any { it.key == group.key })
        gate.letThrough()
        until("the unrelated song finished on its original request") { catalogue.has(other.id) }
        assertEquals(1, via(other.id).size)
    }

    @Test
    fun aCutDuringSavedPlaylistRemovalLeavesEitherTheWholePlaylistOrTheExactSurvivors() {
        val points = listOf("compact-written", "playlist-removal-recorded", "compact-aside", "compact-placed",
            "compact-emptied", "playlist-catalogue-kept", "playlist-first-audio-removed", "playlist-index-removed",
            "playlist-files-removed", "playlist-wish-removed", "playlist-removal-finishing")
        for (point in points) {
            reach.value = Reach(manual = true)
            catalogue = Catalogue(folder.newFolder(), compactAfter = 7)
            val index = DefaultDownloadIndex(database, "acct")
            val selection = (100..165).map {
                savedForRemoval("selected-$it", if (it < 102) "shared-cover" else "selected-cover")
            }
            val other = savedForRemoval("unrelated-9", "other-cover")
            val shared = selection[0]
            val single = selection[1]
            val keep = setOf(other.id, shared.id, single.id)
            val all = selection + other
            val playlist = DownloadedList("playlist:selection", coverArt = "list-cover", songs = selection.map { it.id })
            val unrelated = DownloadedList("playlist:other", songs = listOf(other.id, shared.id))
            assertTrue(catalogue.keep(playlist))
            assertTrue(catalogue.keep(unrelated))
            assertTrue(catalogue.single(listOf(single.id)))
            val covers = File(catalogue.dir, "covers").apply { mkdirs() }
            for (cover in listOf("list-cover", "selected-cover", "shared-cover", "other-cover")) {
                File(covers, "$cover.640").writeText("cover")
            }
            val lyrics = folder.newFolder()
            for (song in all) {
                index.putDownload(indexed(song, Download.STATE_COMPLETED))
                File(lyrics, "${song.id}.json").writeText("null")
            }
            val removeLyrics: (Set<String>) -> Boolean = { ids -> ids.all { id ->
                val file = File(lyrics, "$id.json")
                file.delete() || !file.exists()
            } }
            val survivorFiles = keep.associateWith { checkNotNull(catalogue.fileOf(it)).readBytes().toList() }

            val engine = downloads(pinned = covers, removeSelectedLyrics = removeLyrics)
            run { engine.download(emptyList()) }
            val partial = File(catalogue.dir, SongFetch.partName("selected-102.flac")).apply { writeText("leftover") }
            val death = object : Error("Process stopped at $point") {}
            CrashPoints.at = { if (it == point) throw death }
            try {
                assertTrue("$point was reached", runCatching { run { engine.removeGroup(playlist.key, playlist.songs) } }.exceptionOrNull() === death)
            } finally {
                CrashPoints.at = null
            }

            engine.release()
            idle()
            catalogue = Catalogue(catalogue.dir)
            val restarted = downloads(pinned = covers, removeSelectedLyrics = removeLyrics)
            run { restarted.download(emptyList()) }
            if (point == "compact-written") {
                assertEquals("Before a removal is recorded, keep the playlist", playlist, catalogue.collection(playlist.key))
                assertEquals(all.mapTo(HashSet()) { it.id }, catalogue.state.value.ids)
                for (song in all) assertNotNull("$point lost the Media3 row for ${song.id}", index.getDownload(song.id))
                val browseRevision = catalogue.state.value.browseRevision
                assertEquals(Downloads.Toggled.Removed, run { restarted.removeGroup(playlist.key, playlist.songs) })
                assertEquals("the car is told once for this removal", browseRevision + 1, catalogue.state.value.browseRevision)
            }
            assertNull("$point left the playlist wish", catalogue.collection(playlist.key))
            assertEquals(unrelated, catalogue.collection(unrelated.key))
            assertEquals(setOf(single.id), catalogue.state.value.singles)
            assertEquals(keep, catalogue.state.value.ids)
            assertEquals(survivorFiles, keep.associateWith { checkNotNull(catalogue.fileOf(it)).readBytes().toList() })
            assertEquals(keep.size, catalogue.dir.listFiles().orEmpty().count { it.extension == "flac" })
            assertEquals(setOf("other-cover.640", "shared-cover.640"), covers.list().orEmpty().toSet())
            assertEquals(keep.map { "$it.json" }.toSet(), lyrics.list().orEmpty().toSet())
            assertFalse("the partial remained after $point", partial.exists())
            assertFalse("the record remained after $point", File(catalogue.dir, SavedPlaylistRemoval.NAME).exists())
            reach.value = Reach()
            run { restarted.follow(playlist, selection) }
            assertEquals(0, restarted.state.value.active.size)
            index.getDownloads().use { cursor ->
                val completed = buildSet { while (cursor.moveToNext()) add(cursor.download.request.id) }
                assertEquals("$point left the wrong Media3 rows", keep, completed)
            }
            restarted.release()
            idle()
        }
    }

    @Test
    fun startupDiscardsUnreadableOrForeignSavedPlaylistRemovalRecords() {
        reach.value = Reach(manual = true)
        val song = savedForRemoval("s1")
        val index = DefaultDownloadIndex(database, "acct")
        index.putDownload(indexed(song, Download.STATE_COMPLETED))
        val playlist = DownloadedList("playlist:morning", songs = listOf(song.id))
        assertTrue(catalogue.keep(playlist))
        val record = File(catalogue.dir, SavedPlaylistRemoval.NAME)
        repeat(2) { test ->
            if (test == 0) record.writeText("{")
            else SavedPlaylistRemoval("another-account", playlist.key, mapOf(song.id to "s1.flac"), emptySet()).record(catalogue.dir)
            val engine = downloads()
            run { engine.download(emptyList()) }
            assertFalse(record.exists())
            assertEquals(playlist, catalogue.collection(playlist.key))
            assertEquals(4L, checkNotNull(catalogue.wholeFileOf(song.id)).length())
            assertNotNull(index.getDownload(song.id))
            engine.release()
            idle()
        }
    }

    @Test
    fun aStartupRecoveryFailureAnswersRequestsAndLeavesRemoveAllAvailable() {
        reach.value = Reach()
        val pending = savedForRemoval("s1")
        val other = savedForRemoval("s2")
        val failure = song("s3")
        val playlist = DownloadedList("playlist:morning", songs = listOf(pending.id))
        assertTrue(catalogue.keep(playlist))
        catalogue.failed(Failed(failure, "Fixture failure"))
        val record = File(catalogue.dir, SavedPlaylistRemoval.NAME)
        SavedPlaylistRemoval("acct", playlist.key, mapOf(pending.id to "s1.flac"), emptySet()).record(catalogue.dir)
        val actualSync = org.medianexus.music.store.folderSync
        org.medianexus.music.store.folderSync = { if (it == catalogue.dir) false else actualSync(it) }
        val engine = try {
            val started = downloads()
            val download = runCatching { run { started.download(listOf(other), own = true) } }
            val retry = runCatching { run { started.retryFailed() } }
            val removeAll = runCatching { run { started.removeAll() } }
            assertEquals("Download must answer: ${download.exceptionOrNull()}", Asked.RemovalPending, download.getOrNull())
            assertEquals("Retry failed must answer: ${retry.exceptionOrNull()}", Asked.RemovalPending, retry.getOrNull())
            assertEquals(context.getString(org.medianexus.music.R.string.download_removal_pending), DownloadPages.said(context, Asked.RemovalPending))
            assertEquals("Remove all must answer even when disk writes fail", false, removeAll.getOrNull())
            until("the failed recovery did not stop storage measurement") { started.state.value.occupied >= 0 }
            val manager = Downloads::class.java.getDeclaredField("manager").apply { isAccessible = true }.get(started) as DownloadManager
            assertFalse("the engine did not leave Media3 paused after startup", manager.downloadsPaused)
            assertTrue(record.isFile)
            started
        } finally {
            org.medianexus.music.store.folderSync = actualSync
        }
        assertTrue(run { engine.removeAll() })
        assertFalse(record.exists())
        assertTrue(catalogue.state.value.songs.isEmpty())
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(emptyList()) })
    }

    @Test
    fun retryingAPlaylistRemovalDoesNotDeleteItsIndividuallyDownloadedSongs() {
        reach.value = Reach(manual = true)
        val selection = (100..164).map { savedForRemoval("selected-$it") }
        val single = selection.first()
        val playlist = DownloadedList("playlist:morning", songs = selection.map { it.id })
        val index = DefaultDownloadIndex(database, "acct")
        for (track in selection) index.putDownload(indexed(track, Download.STATE_COMPLETED))
        assertTrue(catalogue.keep(playlist))
        assertTrue(catalogue.single(listOf(single.id)))
        val audio = checkNotNull(catalogue.fileOf(single.id))
        var attempts = 0
        val engine = downloads(removeSelectedLyrics = { ++attempts > 1 })
        run { engine.download(emptyList()) }
        assertEquals(Downloads.Toggled.RemoveIncomplete, run { engine.removeGroup(playlist.key, playlist.songs, membersCaptured = true) })
        assertEquals(setOf(single.id), catalogue.state.value.ids)
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup(playlist.key, playlist.songs, membersCaptured = true) })
        assertNull(catalogue.collection(playlist.key))
        assertEquals(setOf(single.id), catalogue.state.value.ids)
        assertEquals(setOf(single.id), catalogue.state.value.singles)
        for (key in listOf(playlist.key, "liked")) {
            assertEquals(Downloads.Toggled.HeldElsewhere, run { engine.removeGroup(key, listOf(single.id), membersCaptured = true) })
        }
        assertEquals(4L, audio.length())
        assertNotNull(index.getDownload(single.id))
    }

    @Test
    fun removingDownloadsStillWorksAfterTheDatabaseWasDeleted() {
        reach.value = Reach(manual = true)
        for (mode in listOf("all", "small playlist", "large playlist")) {
            catalogue = Catalogue(folder.newFolder())
            val tracks = (100..if (mode == "large playlist") 163 else 101).map { savedForRemoval("gone-$it") }
            val playlist = DownloadedList("playlist:morning", songs = tracks.map { it.id })
            assertTrue(catalogue.keep(playlist))
            val index = DefaultDownloadIndex(database, "acct")
            for (track in tracks) index.putDownload(indexed(track, Download.STATE_COMPLETED))
            val engine = downloads()
            run { engine.download(emptyList()) }
            database.close()
            assertTrue("$mode deleted its live database", context.deleteDatabase(database.databaseName))
            if (mode == "all") assertTrue(run { engine.removeAll() })
            else assertEquals(mode, Downloads.Toggled.Removed, run { engine.removeGroup(playlist.key, playlist.songs) })
            assertTrue("$mode cleared the saved catalogue", catalogue.state.value.ids.isEmpty())
            assertFalse("$mode has audio left", catalogue.dir.listFiles().orEmpty().any { it.extension == "flac" })

            fun hasTable(): Boolean = database.readableDatabase.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE name = 'ExoPlayerDownloadsacct'", null,
            ).use { it.moveToFirst() }
            assertFalse("$mode unexpectedly recreated the table in the same engine", hasTable())
            val fresh = song("fresh-1")
            assertEquals(Asked.Offline, run { engine.download(listOf(fresh)) })
            assertTrue("$mode must recreate a usable index before accepting a new request", hasTable())
            val newIndex = DefaultDownloadIndex(database, "acct")
            until("$mode persisted the new queue row") { newIndex.getDownload(fresh.id) != null }
            engine.release()
            idle()

            val restarted = downloads()
            run { restarted.download(emptyList()) }
            assertEquals(listOf(fresh.id), restarted.state.value.active.map { it.song.id })
            assertTrue(run { restarted.removeAll() })
            restarted.release()
            idle()
        }
    }

    @Test
    fun recreatingTheMissingDownloadTablePreservesAnOlderWaitingRequest() {
        reach.value = Reach(manual = true)
        checkParkedQueueReopens(Held.OFFLINE)
    }

    @Test
    fun recreatingTheMissingDownloadTableDoesNotStartAQueueHeldForWifi() {
        settings.value = Settings(downloadWifiOnly = true)
        network.value = mobileData
        routes = FakeRoutes()
        checkParkedQueueReopens(Held.WIFI)
    }

    private fun checkParkedQueueReopens(heldFor: Held) {
        val index = DefaultDownloadIndex(database, "acct")
        val older = song("waiting-1")
        index.putDownload(indexed(older, Download.STATE_QUEUED))
        val checkingNewIndex = CountDownLatch(1)
        val release = CountDownLatch(1)
        val provider = object : DatabaseProvider by database {
            override fun getReadableDatabase(): SQLiteDatabase {
                if (Thread.currentThread().stackTrace.any {
                    it.className == Downloads::class.java.name && it.methodName == "indexIsReadable"
                }) {
                    checkingNewIndex.countDown()
                    throughUninterrupted(release)
                }
                return database.readableDatabase
            }
        }
        val engine = downloads(provider = provider)
        run { engine.download(emptyList()) }
        assertEquals(setOf(older.id), engine.state.value.active.map { it.song.id }.toSet())
        assertEquals(heldFor, engine.state.value.held)
        val manager = Downloads::class.java.getDeclaredField("manager").apply { isAccessible = true }
        val first = manager.get(engine) as DownloadManager

        // Leave Media3's version marker in place to reproduce a missing table with an
        // already initialized manager and a real request in memory.
        val db = database.writableDatabase
        db.execSQL("DROP TABLE ExoPlayerDownloadsacct")
        val request = scope.async { engine.download(listOf(older), own = true) }
        try {
            until("the reopened index is being verified before gate") { checkingNewIndex.count == 0L }
            val reopened = manager.get(engine) as DownloadManager
            assertTrue(reopened !== first)
            assertTrue("the replacement is paused before gate", reopened.downloadsPaused)
            assertTrue("the parked song made no connection before gate", via(older.id).isEmpty())
        } finally {
            release.countDown()
        }
        assertEquals(Asked.AlreadyDownloaded, run { request.await() })
        assertTrue("acceptance of a waiting song requires a recreated table", db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE name = 'ExoPlayerDownloadsacct'", null,
        ).use { it.moveToFirst() })
        val later = song("waiting-2")
        val expected = if (heldFor == Held.OFFLINE) Asked.Offline else Asked.Started(1, later)
        assertEquals(expected, run { engine.download(listOf(later), own = true) })
        assertEquals(heldFor, engine.state.value.held)
        assertTrue(via(older.id).isEmpty() && via(later.id).isEmpty())
        val restored = DefaultDownloadIndex(database, "acct")
        until("both waiting requests reached the new index") {
            restored.getDownload(older.id) != null && restored.getDownload(later.id) != null
        }
        engine.release()
        idle()
        val restarted = downloads()
        run { restarted.download(emptyList()) }
        assertEquals(setOf(older.id, later.id), restarted.state.value.active.map { it.song.id }.toSet())
        assertEquals(setOf(older.id, later.id), catalogue.state.value.singles)
    }

    @Test
    fun aMissingIndexCannotSilentlyAcceptASongWhileATransferStillOwnsTheManager() {
        val downloading = song("s1", size = 2_400_000)
        val gate = gate(downloading.id)
        val engine = downloads()
        run { engine.download(listOf(downloading), own = true) }
        reached(gate)
        try {
            database.writableDatabase.execSQL("DROP TABLE ExoPlayerDownloadsacct")
            val later = song("s2")
            val answer = run { engine.download(listOf(later), own = true) }
            assertEquals(Asked.QueueUnavailable, answer)
            assertTrue(DownloadPages.said(context, answer).contains("queue"))
            assertEquals(setOf(downloading.id), catalogue.state.value.singles)
            assertEquals(listOf(downloading.id), engine.state.value.active.map { it.song.id })
        } finally {
            gate.letThrough()
        }
    }

    @Test
    fun aFailedSmallUnmarkDoesNotCostTheNextPlaylistItsCopies() {
        reach.value = Reach(manual = true)
        val songs = (1..8).map { savedForRemoval("short-$it") }
        val overlap = songs.takeLast(3)
        val original = DownloadedList("playlist:old", songs = songs.map { it.id })
        val later = DownloadedList("playlist:new", songs = overlap.map { it.id })
        assertTrue(catalogue.keep(original))
        val index = DefaultDownloadIndex(database, "acct")
        songs.forEach { index.putDownload(indexed(it, Download.STATE_COMPLETED)) }
        val files = overlap.associate { it.id to checkNotNull(catalogue.fileOf(it.id)) }
        val oldBytes = files.mapValues { (_, file) -> file.readBytes().toList() }
        val engine = downloads()
        run { engine.download(emptyList()) }

        CrashPoints.at = { if (it == "append-half") throw java.io.IOException("Batched unmark refused") }
        try {
            assertEquals(Downloads.Toggled.RemoveIncomplete, run { engine.removeGroup(original.key, original.songs) })
        } finally {
            CrashPoints.at = null
        }
        assertEquals(original, catalogue.collection(original.key))
        assertFalse(File(catalogue.dir, SavedPlaylistRemoval.NAME).exists())
        assertTrue(files.values.all(File::isFile))

        // One already-saved member is named only in the list's wish.
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(overlap.dropLast(1), later) })
        for ((id, file) in files) {
            assertEquals(oldBytes[id], file.readBytes().toList())
            assertNotNull(catalogue.fileOf(id))
            assertEquals(Download.STATE_COMPLETED, index.getDownload(id)?.state)
            assertTrue(via(id).isEmpty())
        }
        assertTrue(engine.state.value.active.isEmpty())
    }

    @Test
    fun aTimedOutLargeRemovalKeepsTheNextAlbumsOverlappingCopies() {
        val songs = (100..163).map { savedForRemoval("old-$it") }
        val overlap = songs.take(3)
        val pending = song("last-9")
        val original = DownloadedList("liked", songs = songs.map { it.id } + pending.id)
        val later = DownloadedList("album:al-1", songs = overlap.map { it.id })
        val index = DefaultDownloadIndex(database, "acct")
        songs.forEach { index.putDownload(indexed(it, Download.STATE_COMPLETED)) }
        val files = overlap.associate { it.id to checkNotNull(catalogue.fileOf(it.id)) }
        val oldBytes = files.mapValues { (_, file) -> file.readBytes().toList() }
        val placed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = downloads()
        run { engine.download(emptyList()) }
        CrashPoints.at = { point ->
            if (point == "placed") {
                placed.countDown()
                throughUninterrupted(release)
            }
        }
        try {
            run { engine.download(listOf(pending), original) }
            until("the selected writer has placed its file") { placed.count == 0L }
            val removing = scope.async { engine.removeGroup(original.key, original.songs) }
            until("Media3 is retiring the selected writer") { pending.id !in engine.pendingIds() }
            shadowOf(Looper.getMainLooper()).idleFor(10_001, TimeUnit.MILLISECONDS)
            assertEquals(Downloads.Toggled.RemoveIncomplete, run { removing.await() })
            assertTrue(File(catalogue.dir, SavedPlaylistRemoval.NAME).isFile)
            assertEquals(original.songs, catalogue.collection(original.key)?.songs)
        } finally {
            CrashPoints.at = null
            release.countDown()
        }
        until("Media3 removed the released writer") { index.getDownload(pending.id) == null }

        assertEquals(Asked.AlreadyDownloaded, run { engine.download(overlap.dropLast(1), later) })
        assertNull(catalogue.collection(original.key))
        for ((id, file) in files) {
            assertEquals(oldBytes[id], file.readBytes().toList())
            assertNotNull(catalogue.fileOf(id))
            assertEquals(Download.STATE_COMPLETED, index.getDownload(id)?.state)
            assertTrue(via(id).isEmpty())
        }
        assertTrue(engine.state.value.active.isEmpty())
    }

    @Test
    fun aTimedOutLargeRemovalThenKeptRowResumesBelowOneMegabyteAndFinishesInCatalogue() {
        val songs = (1..64).map { song("row-${"%02d".format(it)}") }
        val first = songs[0]
        val second = songs[1]
        val kept = songs.last()
        val original = DownloadedList("playlist:big", songs = songs.map { it.id })
        val later = DownloadedList("album:kept", songs = listOf(kept.id))
        val index = DefaultDownloadIndex(database, "acct")
        val secondGate = gate(second.id, after = 1_000)
        val gate33 = gate(songs[32].id, after = 1_000)
        val gate34 = gate(songs[33].id, after = 1_000)
        val placed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cutAtBytes = 150_000
        val keptRequests = java.util.concurrent.atomic.AtomicInteger()
        val meta = File(catalogue.dir, SongFetch.metaName("${kept.id}.flac"))
        val metaExistsAtResume = java.util.concurrent.atomic.AtomicBoolean()
        val metaTextAtResume = java.util.concurrent.atomic.AtomicReference("")
        val engine = downloads()
        run { engine.download(emptyList()) }
        CrashPoints.at = { point ->
            if (point == "placed") {
                placed.countDown()
                throughUninterrupted(release)
            }
        }
        answerFor = { id, from ->
            if (id != kept.id) null else when (keptRequests.incrementAndGet()) {
                1 -> cutAt(kept.id, from, cutAtBytes)
                2 -> {
                    metaExistsAtResume.set(meta.isFile)
                    metaTextAtResume.set(if (meta.isFile) meta.readText() else "")
                    null
                }
                else -> null
            }
        }
        try {
            run { engine.download(songs, original) }
            until("first writer placed and all 64 rows live") { placed.count == 0L && engine.pendingIds().size == 64 }
            val removing = scope.async { engine.removeGroup(original.key, original.songs) }
            until("first batch retiring") { first.id !in engine.pendingIds() }
            shadowOf(Looper.getMainLooper()).idleFor(10_001, TimeUnit.MILLISECONDS)
            assertEquals(Downloads.Toggled.RemoveIncomplete, run { removing.await() })
            assertTrue(kept.id in engine.pendingIds())
            CrashPoints.at = null
            release.countDown()
            secondGate.letThrough()
            until("first batch retired") { index.getDownload(first.id) == null }

            assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(kept), later) })
            assertNull(catalogue.collection(original.key))
            until("kept song settled after resume") { !engine.state.value.busy && keptRequests.get() >= 2 }
        } finally {
            CrashPoints.at = null
            answerFor = null
            release.countDown()
            secondGate.letThrough()
            gate33.letThrough()
            gate34.letThrough()
        }

        val ranges = synchronized(asked) {
            asked.filter { it.url.queryParameter("id") == kept.id && it.url.encodedPath.contains("stream") }
                .map { it.headers["Range"] }
        }
        assertFalse(catalogue.has(first.id))
        assertTrue("resume record must exist after drop below 1 MiB", metaExistsAtResume.get())
        assertTrue("resume record must hold $cutAtBytes synced bytes: ${metaTextAtResume.get()}", "\"synced\":$cutAtBytes" in metaTextAtResume.get())
        assertEquals(listOf(null, "bytes=$cutAtBytes-"), ranges)
        assertTrue("retained song must finish in the catalogue", catalogue.has(kept.id))
        assertArrayEquals(files.getValue(kept.id), catalogue.fileOf(kept.id)!!.readBytes())
    }

    @Test
    fun aPlaylistWithAnUnplayableMemberCanBeRemoved() {
        val saved = savedForRemoval("song-1")
        val list = DownloadedList("playlist:two", songs = listOf(saved.id, "♪"))
        assertTrue(catalogue.keep(list))
        val engine = downloads()
        run { engine.download(emptyList()) }

        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup(list.key, list.songs) })
        assertNull(catalogue.collection(list.key))
        assertNull(catalogue.fileOf(saved.id))
    }

    @Test
    fun smallGroupRecoveryKeepsOtherDownloadsAtEveryCut() {
        reach.value = Reach(manual = true)
        val points = listOf("appended", "append-half", "playlist-catalogue-kept", "playlist-first-audio-removed",
            "playlist-index-removed", "playlist-removal-recorded", "playlist-wish-removed", "lyrics")
        for (point in points) {
            for ((key, registered) in listOf(
                "playlist:short" to true, "liked" to true, "album:al-1" to true, "album:al-1" to false,
            )) {
                catalogue = Catalogue(folder.newFolder())
                val selected = savedForRemoval("selected-1", "selected-cover")
                val retained = savedForRemoval("retained-2", "other-cover")
                val onlySingles = if (registered) emptySet() else setOf(selected.id)
                val group = DownloadedList(key, songs = listOf(selected.id, retained.id))
                val other = DownloadedList("playlist:other", songs = listOf(retained.id))
                assertTrue(catalogue.keep(other))
                if (registered) assertTrue(catalogue.keep(group))
                else assertTrue(catalogue.single(onlySingles.toList()))
                val dir = catalogue.dir
                val index = DefaultDownloadIndex(database, "acct")
                for (song in listOf(selected, retained)) index.putDownload(indexed(song, Download.STATE_COMPLETED))
                val retainedFile = checkNotNull(catalogue.fileOf(retained.id))
                retainedFile.writeBytes(byteArrayOf(1, 2, 3, 4))
                val lyric = folder.newFile().apply { writeText("cached lyrics") }
                val cut = object : Error("Killed at $point for $key ($registered)") {}
                val engine = downloads(removeSelectedLyrics = { ids ->
                    assertEquals(setOf(selected.id), ids)
                    assertFalse("audio must already have gone at the kill point", File(dir, "selected-1.flac").exists())
                    if (point == "lyrics") throw cut
                    lyric.delete() || !lyric.exists()
                })
                run { engine.download(emptyList()) }
                CrashPoints.at = { if (it == point) throw cut }
                try {
                    val killed = runCatching { run { engine.removeGroup(key, group.songs) } }
                    assertTrue("cut at $point for $key ($registered): $killed", killed.exceptionOrNull() === cut)
                } finally {
                    CrashPoints.at = null
                    engine.release()
                    idle()
                }
                catalogue = Catalogue(dir)
                val restarted = downloads(removeSelectedLyrics = { ids ->
                    assertEquals(setOf(selected.id), ids)
                    lyric.delete() || !lyric.exists()
                })
                run { restarted.download(emptyList()) }
                assertNull("the cut left $key desired", catalogue.collection(key))
                assertFalse("the cut left a single desired for $key", selected.id in catalogue.state.value.singles)
                assertEquals(other, catalogue.collection(other.key))
                assertArrayEquals(byteArrayOf(1, 2, 3, 4), retainedFile.readBytes())
                assertEquals(setOf(retained.id), catalogue.state.value.ids)
                assertNull(index.getDownload(selected.id))
                assertNotNull(index.getDownload(retained.id))
                assertFalse("the cut left offline lyrics for $key", lyric.exists())
                assertTrue(restarted.state.value.active.isEmpty())
                assertFalse(File(dir, SavedPlaylistRemoval.NAME).exists())
                assertTrue(via(selected.id).isEmpty())
                assertTrue(run { restarted.removeAll() })
                restarted.release()
                idle()
            }
        }
    }

    @Test
    fun startupAnswersWhileMedia3IsStillWithdrawingARecordedQueue() {
        reach.value = Reach(manual = true)
        val saved = (100..163).map { savedForRemoval("old-$it") }
        val pending = song("pending-1")
        val retained = savedForRemoval("retained-2")
        val group = list("playlist:removed", saved + pending + retained)
        val other = list("playlist:other", listOf(retained))
        assertTrue(catalogue.keep(group))
        assertTrue(catalogue.keep(other))
        val index = DefaultDownloadIndex(database, "acct")
        for (song in saved + retained) index.putDownload(indexed(song, Download.STATE_COMPLETED))
        index.putDownload(indexed(pending, Download.STATE_QUEUED))
        val dir = catalogue.dir
        val old = downloads()
        run { old.download(emptyList()) }
        val cut = object : Error("Process killed after recording a live removal") {}
        CrashPoints.at = { if (it == "playlist-removal-recorded") throw cut }
        try {
            assertTrue(runCatching { run { old.removeGroup(group.key, group.songs) } }.exceptionOrNull() === cut)
        } finally {
            CrashPoints.at = null
            old.release()
            idle()
        }

        catalogue = Catalogue(dir)
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val provider = object : DatabaseProvider by database {
            override fun getWritableDatabase(): SQLiteDatabase {
                if (Thread.currentThread().stackTrace.any {
                    it.className == DefaultDownloadIndex::class.java.name && it.methodName == "removeDownload"
                }) {
                    blocked.countDown()
                    throughUninterrupted(release)
                }
                return database.writableDatabase
            }
        }
        val start = System.nanoTime()
        val engine = downloads(provider = provider)
        try {
            until("Media3 reached the held withdrawal") { blocked.count == 0L }
            val ready = Downloads::class.java.getDeclaredField("ready").apply { isAccessible = true }
                .get(engine) as CompletableDeferred<*>
            assertTrue("startup must finish before Media3 answers", ready.isCompleted)
            val readyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            assertNull(catalogue.collection(group.key))
            assertEquals(setOf(retained.id), catalogue.state.value.ids)
            val atTap = System.nanoTime()
            val request = scope.async { engine.download(listOf(pending), own = true) }
            assertTrue("Download answers without waiting on Media3", request.isCompleted)
            assertEquals(Asked.RemovalPending, run { request.await() })
            val tapMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - atTap)
            assertEquals(Downloads.Toggled.RemovalPending, run { engine.toggle(group, listOf(pending), Downloads.ListIntent.CANCEL) })
            assertEquals(Downloads.Toggled.RemovalPending, run { engine.removeGroup(group.key, group.songs) })
            until("storage measured while the Media3 withdrawal is still held") { engine.state.value.occupied >= 0 }
            println("Recorded queue startup: ready observed in ${readyMs} ms, first tap answered in ${tapMs} ms")
        } finally {
            release.countDown()
        }
        until("the postponed withdrawal finished") { !File(dir, SavedPlaylistRemoval.NAME).exists() }
        assertNull(index.getDownload(pending.id))
        assertNotNull(index.getDownload(retained.id))
        assertEquals(4L, checkNotNull(catalogue.fileOf(retained.id)).length())
        assertTrue(via(pending.id).isEmpty())
    }

    @Test
    fun recoveryStopsOnlyTheRecordedPendingSongs() {
        reach.value = Reach(manual = true)
        for (point in listOf("playlist-removal-recorded", "playlist-index-removed",
            "playlist-files-removed", "playlist-wish-removed", "playlist-removal-finishing")) {
            catalogue = Catalogue(folder.newFolder())
            val removed = song("pending-1")
            val kept = song("pending-2")
            val index = DefaultDownloadIndex(database, "acct")
            for (song in listOf(removed, kept)) index.putDownload(indexed(song, Download.STATE_QUEUED))
            val target = DownloadedList("liked", songs = listOf(removed.id, kept.id))
            val other = DownloadedList("playlist:shared", songs = listOf(kept.id))
            assertTrue(catalogue.keep(target))
            assertTrue(catalogue.keep(other))
            val dir = catalogue.dir
            val engine = downloads()
            run { engine.download(emptyList()) }
            val parts = listOf(removed, kept).associateWith {
                File(dir, SongFetch.partName("${it.id}.flac")).apply { writeText(it.id) }
            }
            assertEquals(setOf(removed.id, kept.id), engine.state.value.active.map { it.song.id }.toSet())
            val death = object : Error("Killed at $point") {}
            CrashPoints.at = { if (it == point) throw death }
            try {
                assertTrue("$point was reached", runCatching { run { engine.removeGroup(target.key, target.songs) } }
                    .exceptionOrNull() === death)
            } finally {
                CrashPoints.at = null
                engine.release()
                idle()
            }
            catalogue = Catalogue(dir)
            val restarted = downloads()
            run { restarted.download(emptyList()) }
            until("$point finished the postponed withdrawal") { !File(dir, SavedPlaylistRemoval.NAME).exists() }
            assertNull("$point left the Liked wish", catalogue.collection(target.key))
            assertEquals(other, catalogue.collection(other.key))
            assertEquals(listOf(kept.id), restarted.state.value.active.map { it.song.id })
            assertNull(index.getDownload(removed.id))
            assertNotNull(index.getDownload(kept.id))
            assertFalse(parts.getValue(removed).exists())
            assertEquals(kept.id, parts.getValue(kept).readText())
            assertFalse(File(dir, SavedPlaylistRemoval.NAME).exists())
            assertTrue(run { restarted.removeAll() })
            restarted.release()
            idle()
        }
    }

    @Test
    fun aFullDiskDuringStartupRecoveryAllowsAnotherTry() {
        reach.value = Reach(manual = true)
        val pending = savedForRemoval("s1")
        val survivor = savedForRemoval("s2")
        catalogue.failed(Failed(song("s3"), "Fixture failure"))
        val playlist = DownloadedList("playlist:morning", songs = listOf(pending.id))
        assertTrue(catalogue.keep(playlist))
        val record = File(catalogue.dir, SavedPlaylistRemoval.NAME)
        SavedPlaylistRemoval("acct", playlist.key, mapOf(pending.id to "s1.flac"), emptySet()).record(catalogue.dir)
        CrashPoints.at = { if (it == "compact-written") throw java.io.IOException("No space left on device") }
        val engine = try {
            val started = downloads()
            assertEquals(Asked.RemovalPending, run { started.download(listOf(survivor)) })
            assertEquals(Asked.RemovalPending, run { started.retryFailed() })
            assertFalse(run { started.removeAll() })
            assertTrue(record.isFile)
            started
        } finally {
            CrashPoints.at = null
        }
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(survivor), own = true) })
        assertNull(catalogue.collection(playlist.key))
        assertFalse(record.exists())
        assertEquals(setOf(survivor.id), catalogue.state.value.ids)
    }

    @Test
    fun aFailedPlacementDoesNotReplayWhenAnOverlappingPlaylistIsDownloaded() {
        reach.value = Reach(manual = true)
        catalogue = Catalogue(catalogue.dir, compactAfter = 2)
        val tracks = (100..163).map { savedForRemoval("old-$it") }
        val shared = tracks.first()
        val original = DownloadedList("playlist:original", songs = tracks.map { it.id })
        val overlap = DownloadedList("playlist:overlap", songs = listOf(shared.id))
        assertTrue(catalogue.keep(original))
        val engine = downloads()
        run { engine.download(emptyList()) }
        assertTrue(File(catalogue.dir, Catalogue.SONGS_FILE).isFile)
        CrashPoints.at = { if (it == "compact-aside") throw java.io.IOException("The new snapshot could not be placed") }
        try {
            assertEquals(Downloads.Toggled.RemoveIncomplete, run { engine.removeGroup(original.key, original.songs) })
        } finally {
            CrashPoints.at = null
        }
        assertFalse(File(catalogue.dir, SavedPlaylistRemoval.NAME).exists())
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(shared), overlap) })
        assertEquals(original, catalogue.collection(original.key))
        assertEquals(tracks.size, Catalogue(catalogue.dir).state.value.ids.size)
        assertNotNull(catalogue.collection(overlap.key))
        assertEquals(4L, checkNotNull(catalogue.wholeFileOf(shared.id)).length())
        assertTrue(engine.state.value.active.isEmpty())
    }

    @Test
    fun recordReadErrorsAreRetriedAndRemoveAllCanClearThem() {
        reach.value = Reach(manual = true)
        val survivor = savedForRemoval("s1")
        val record = File(catalogue.dir, SavedPlaylistRemoval.NAME)
        assertTrue(record.mkdir())
        File(record, "keep").writeText("A directory cannot be read as a record")
        val engine = downloads()
        assertEquals(Asked.RemovalPending, run { engine.download(listOf(survivor)) })
        assertTrue(record.isDirectory)
        assertEquals(Asked.RemovalPending, run { engine.retryFailed() })
        assertTrue(run { engine.removeAll() })
        assertFalse(record.exists())
        assertTrue(catalogue.state.value.ids.isEmpty())
    }

    @Test
    fun aThrowingDatabaseProviderDuringStartupReplayLeavesTheRecordForAnotherTry() {
        reach.value = Reach(manual = true)
        val song = savedForRemoval("s1")
        val playlist = DownloadedList("playlist:morning", songs = listOf(song.id))
        assertTrue(catalogue.keep(playlist))
        val record = File(catalogue.dir, SavedPlaylistRemoval.NAME)
        SavedPlaylistRemoval("acct", playlist.key, mapOf(song.id to "s1.flac"), emptySet()).record(catalogue.dir)
        val fail = java.util.concurrent.atomic.AtomicBoolean()
        val provider = object : androidx.media3.database.DatabaseProvider {
            override fun getReadableDatabase(): android.database.sqlite.SQLiteDatabase {
                if (fail.get()) error("Fixture provider refused the read")
                return database.readableDatabase
            }
            override fun getWritableDatabase(): android.database.sqlite.SQLiteDatabase = database.writableDatabase
        }
        holding = true
        val engine = try {
            val opening = downloads(provider = provider)
            until("startup recovery waiting on the disk dispatcher") { held.isNotEmpty() }
            fail.set(true)
            opening
        } finally {
            holding = false
            while (true) serial.execute(held.poll() ?: break)
        }
        try {
            assertEquals(Asked.RemovalPending, run { engine.download(emptyList()) })
            assertTrue(record.isFile)
            until("storage enumeration survived the provider exception") { engine.state.value.occupied >= 0 }
        } finally {
            fail.set(false)
        }
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(emptyList()) })
        assertFalse(record.exists())
        assertTrue(catalogue.state.value.ids.isEmpty())
        assertNull(catalogue.collection(playlist.key))
    }

    @Test
    fun leftoverCoverDoesNotTurnACompletedRemovalIntoTryAgain() {
        reach.value = Reach(manual = true)
        val tracks = (100..163).map { savedForRemoval("with-cover-$it") }
        val playlist = DownloadedList("playlist:morning", coverArt = "old-cover", songs = tracks.map { it.id })
        assertTrue(catalogue.keep(playlist))
        val covers = File(catalogue.dir, "covers").apply { mkdirs() }
        val engine = downloads(pinned = covers)
        run { engine.download(emptyList()) }
        val refused = File(covers, "old-cover.640").apply { mkdirs() }
        File(refused, "held").writeText("This pin will not unlink as a file")
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup(playlist.key, playlist.songs) })
        assertNull(catalogue.collection(playlist.key))
        assertTrue(refused.exists())
        assertFalse(File(catalogue.dir, SavedPlaylistRemoval.NAME).exists())
        engine.release()
        idle()
        catalogue = Catalogue(catalogue.dir)
        val restarted = downloads(pinned = covers)
        run { restarted.download(emptyList()) }
        assertFalse(refused.exists())
    }

    @Test
    fun aPlaylistFollowReadBeforeRecoveryCannotQueueTheRemovedSongs() {
        val song = savedForRemoval("s1")
        val playlist = DownloadedList("playlist:morning", songs = listOf(song.id))
        assertTrue(catalogue.keep(playlist))
        val record = File(catalogue.dir, SavedPlaylistRemoval.NAME)
        SavedPlaylistRemoval("acct", playlist.key, mapOf(song.id to "s1.flac"), emptySet()).record(catalogue.dir)
        record.writeText(record.readText().removeSuffix("}") + ""","future":{"note":true}}""")
        holding = true
        val engine: Downloads
        val following: kotlinx.coroutines.Deferred<Unit>
        try {
            engine = downloads()
            until("the startup replay was waiting on disk") { held.isNotEmpty() }
            following = scope.async { engine.follow(playlist, listOf(song)) }
            until("follow saw the old wish and joined the disk queue") { held.size > 1 }
            assertEquals(playlist, catalogue.collection(playlist.key))
            assertTrue(record.isFile)
        } finally {
            holding = false
            while (true) serial.execute(held.poll() ?: break)
        }
        run { following.await() }
        assertNull(catalogue.collection(playlist.key))
        assertFalse(record.exists())
        assertTrue(engine.state.value.active.isEmpty())
        assertTrue(via(song.id).isEmpty())
    }

    @Test
    fun anUnwrittenPlaylistRemovalKeepsItsWishAndFiles() {
        val ids = (1..70).map { "kept-$it" }
        for (id in ids) {
            val file = File(catalogue.dir, "$id.flac").apply { writeText("song") }
            catalogue.add(Downloaded(Song(id = id), file.name, file.length(), 1, "flac"))
        }
        val group = DownloadedList("playlist:p1", "Morning", songs = ids)
        catalogue.keep(group)
        val engine = downloads()
        run { engine.download(emptyList()) }
        CrashPoints.at = { if (it == "compact-written") throw java.io.IOException("storage refused the snapshot") }
        try {
            assertEquals(Downloads.Toggled.RemoveIncomplete, run { engine.removeGroup(group.key, group.songs) })
        } finally {
            CrashPoints.at = null
        }
        assertEquals(group, Catalogue(catalogue.dir).collection(group.key))
        assertTrue(ids.all { catalogue.wholeFileOf(it) != null })
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup(group.key, group.songs) })
    }

    @Test
    fun removeAllDoesNotWaitForAnUninterruptibleCoverDnsLookup() {
        val song = savedForRemoval("s1")
        settings.value = Settings(downloadWifiOnly = true)
        network.value = mobileData
        val bound = FakeRoutes().also { routes = it }
        val inDns = CountDownLatch(1)
        val leaveDns = CountDownLatch(1)
        val requestFinished = CountDownLatch(1)
        val cover = java.util.concurrent.atomic.AtomicBoolean()
        val client = OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
            .dns { hostname ->
                if (cover.get()) {
                    inDns.countDown()
                    throughUninterrupted(leaveDns)
                }
                okhttp3.Dns.SYSTEM.lookup(hostname)
            }
            .addInterceptor { chain ->
                if (!chain.request().url.encodedPath.contains("getCoverArt")) chain.proceed(chain.request())
                else {
                    cover.set(true)
                    try {
                        chain.proceed(chain.request())
                    } finally {
                        requestFinished.countDown()
                    }
                }
            }.build()
        bound.now.value = org.medianexus.music.net.BoundRoute("wifi", client)
        val pins = File(catalogue.dir, "covers")
        val engine = downloads(pins)
        val list = list("playlist:p1", listOf(song)).copy(coverArt = "dc-album:1")
        try {
            run { engine.download(listOf(song), list) }
            until("the cover entered DNS") { inDns.count == 0L }
            val removal = scope.async { engine.removeAll() }
            // The Media3 idle callback comes from a real worker. Keep the writer deadline's
            // shadow clock still while waiting for it, and use until's wall-clock limit.
            until("Remove all answered while DNS was still blocked") { removal.isCompleted }
            @Suppress("OPT_IN_USAGE")
            val removed = removal.getCompleted()
            if (!removed) {
                val engineReason = synchronized(engineNotes) { engineNotes.toList() }
                val catalogueReason = synchronized(notes) { notes.map { it.first } }
                fail("Remove all returned false with cover DNS held. Engine: $engineReason. Catalogue: $catalogueReason")
            }
            assertTrue(catalogue.state.value.ids.isEmpty())
            assertEquals(1L, requestFinished.count)
            leaveDns.countDown()
            until("the retired request returned") { requestFinished.count == 0L }
            assertTrue("late DNS must not produce an offline cover", pins.listFiles().orEmpty().isEmpty())
        } finally {
            leaveDns.countDown()
        }
    }

    @Test
    fun aRefusedPlaylistWishLeavesItsQueuedSongRunning() {
        reach.value = Reach(manual = true)
        val s1 = savedForRemoval("s1")
        val s2 = song("s2")
        val group = list("playlist:p1", listOf(s1, s2))
        val engine = downloads()
        run { engine.download(listOf(s1, s2), group) }
        until("the playlist wish and queue are visible") { s2.id in engine.pendingIds() }
        val wishes = File(catalogue.dir, Catalogue.LISTS_FILE)
        assertTrue(wishes.delete() && wishes.mkdir())
        try {
            assertEquals(Downloads.Toggled.Failed, run { engine.removeGroup(group.key, group.songs, membersCaptured = true) })
            assertTrue("Remove changed the queue despite the failed wish write", s2.id in engine.pendingIds())
            assertTrue(catalogue.has(s1.id))
        } finally {
            wishes.delete()
        }
    }

    @Test
    fun aCarPageReadAfterRekeepingAPlaylistFollowsItAcrossRemoveAll() {
        reach.value = Reach(manual = true)
        val removed = savedForRemoval("s1")
        val retained = savedForRemoval("s2")
        val new = song("s3")
        val original = list("playlist:p1", listOf(removed, retained))
        val engine = downloads()
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(removed, retained), original) })

        InFlight.enter(catalogue.dir)
        val removal = scope.async { engine.removeAll() }
        val page = try {
            until("Remove all is waiting for the writer") { engine.state.value.removing }
            val rekept = original.copy(songs = listOf(retained.id))
            assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(retained), rekept) })
            reach.value = Reach()
            scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                engine.follow(rekept.copy(name = "Refreshed in the car"), listOf(retained, new))
            }
        } finally {
            InFlight.leave(catalogue.dir)
        }
        until("the removal and the fresh page both returned") { removal.isCompleted && page.isCompleted }
        val list = checkNotNull(catalogue.collection(original.key))
        assertEquals("Refreshed in the car", list.name)
        assertEquals(listOf(retained.id, new.id), list.songs)
        assertFalse(catalogue.has(removed.id))
        assertTrue(catalogue.has(retained.id))
        assertTrue("the fresh page's addition was not queued", new.id in engine.pendingIds() || catalogue.has(new.id))
    }

    @Test
    fun aPageWaitingAcrossRemoveAllDoesNotRestoreMembersToARekeptPlaylist() {
        reach.value = Reach(manual = true)
        val a = savedForRemoval("s1")
        val b = savedForRemoval("s2")
        val original = list("playlist:p1", listOf(a, b))
        val engine = downloads()
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(a, b), original) })
        val oldRead = System.nanoTime()
        InFlight.enter(catalogue.dir)
        val removing = scope.async { engine.removeAll() }
        val waiting = try {
            until("Remove all is waiting for the writer") { engine.state.value.removing }
            val stale = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { engine.follow(original, listOf(a, b)) }
            assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(b), original.copy(songs = listOf(b.id))) })
            stale
        } finally {
            InFlight.leave(catalogue.dir)
        }
        until("the removal and the old page both returned") { removing.isCompleted && waiting.isCompleted }
        // The old page may also have been in flight until after the wish was kept again.
        run { engine.follow(original, listOf(a, b), oldRead) }
        assertEquals(listOf(b.id), catalogue.collection(original.key)?.songs)
        assertFalse(catalogue.has(a.id))
        assertTrue(catalogue.has(b.id))
    }

    @Test
    fun aSupersededPageWaitingAcrossRemoveAllCannotRestoreARemovedSong() {
        reach.value = Reach(manual = true)
        val a = savedForRemoval("s1")
        val b = savedForRemoval("s2")
        val original = list("playlist:p1", listOf(a, b))
        val engine = downloads()
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(a, b), original) })

        val cache = org.medianexus.music.store.PageCache(
            folder.newFolder("playlist-pages"), scope, kotlinx.coroutines.Dispatchers.IO,
        )
        val spec = org.medianexus.music.store.PageSpec(original.key, org.medianexus.music.net.Playlist.serializer()) {
            org.medianexus.music.net.Playlist(id = "p1", name = "Car", songs = listOf(a, b))
        }
        InFlight.enter(catalogue.dir)
        val removal = scope.async { engine.removeAll() }
        val follow = try {
            until("Remove all is waiting for the writer") { engine.state.value.removing }
            val rekept = original.copy(songs = listOf(b.id))
            assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(b), rekept) })
            val page = run { cache.freshChange(spec) }
            reach.value = Reach()
            val stale = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                engine.follow(rekept.copy(name = page.value.name), page.value.songs, page.beganAtNanos) { cache.isCurrent(page) }
            }
            // The successful phone edit has already installed the replacement page when the
            // old collector is still inside follow, waiting for the writer and the clear.
            run { cache.put(spec, page.value.copy(name = "Edited", songs = listOf(b))) }
            stale
        } finally {
            InFlight.leave(catalogue.dir)
        }
        until("the removal and the waiting page returned") { removal.isCompleted && follow.isCompleted }
        assertFalse("the superseded page put the removed song back", a.id in engine.pendingIds() || catalogue.has(a.id))
        assertEquals(listOf(b.id), catalogue.collection(original.key)?.songs)
    }

    @Test
    fun manualRetryDuringRemoveAllKeepsTheFailureThePersonAskedFor() {
        reach.value = Reach(manual = true)
        val song = song("s1")
        catalogue.failed(Failed(song, "Network went away.", network = true))
        val engine = downloads()
        run { engine.download(emptyList()) }
        InFlight.enter(catalogue.dir)
        val removal = scope.async { engine.removeAll() }
        val retry = try {
            until("Remove all is waiting for the writer") { engine.state.value.removing }
            scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { engine.retryFailed() }
        } finally {
            InFlight.leave(catalogue.dir)
        }
        until("the removal and the manual retry answered") { removal.isCompleted && retry.isCompleted }
        @Suppress("OPT_IN_USAGE")
        assertEquals(Asked.Offline, retry.getCompleted())
        until("the manually retried song is queued") { engine.state.value.active.singleOrNull()?.song?.id == song.id }
    }

    @Test
    fun removingAnUnkeptAlbumWithdrawsIndividualWishesEvenForSharedSongs() {
        val x = savedForRemoval("s1")
        val y = savedForRemoval("s2")
        val engine = downloads()
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(x, y), own = true) })
        val other = list("playlist:p1", listOf(x))
        assertEquals(Asked.AlreadyDownloaded, run { engine.download(listOf(x), other) })
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup("album:al-1", listOf(x.id, y.id)) })
        assertTrue("the playlist still protects the shared song", catalogue.has(x.id))
        assertFalse("the album's own wish must be withdrawn", x.id in catalogue.state.value.singles)
        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup(other.key, other.songs) })
        assertFalse(catalogue.has(x.id))
    }

    @Test
    fun aSmallPlaylistRemovalSweepsTheTerminalFailedSongsParts() {
        val saved = savedForRemoval("s1")
        val failed = song("s2")
        catalogue.failed(Failed(failed, "The server refused it (HTTP 404).", network = false))
        val group = list("playlist:p1", listOf(saved, failed))
        catalogue.keep(group)
        val index = DefaultDownloadIndex(database, "acct")
        val request = indexed(failed, Download.STATE_QUEUED).request
        index.putDownload(Download(request, Download.STATE_FAILED, 1L, 1L, failed.size,
            Download.STOP_REASON_NONE, Download.FAILURE_REASON_UNKNOWN))
        val engine = downloads()
        run { engine.download(emptyList()) }
        val part = File(catalogue.dir, SongFetch.partName("s2.flac")).apply { writeText("partial") }
        val meta = File(catalogue.dir, SongFetch.metaName("s2.flac")).apply { writeText("{}") }

        assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup(group.key, group.songs, membersCaptured = true) })

        assertFalse("the terminal song's partial was left on disk", part.exists())
        assertFalse("the terminal song's resume record was left on disk", meta.exists())
        assertFalse(catalogue.has(saved.id))
        index.getDownloads().use { assertEquals(0, it.count) }
    }

    @Test
    fun aSmallPlaylistRemovalWhileARetryIsInFlightLeavesNothingBehindOnceMedia3Finishes() {
        val saved = savedForRemoval("s1")
        val failed = song("s2")
        catalogue.failed(Failed(failed, "Network went away.", network = true))
        val group = list("playlist:p1", listOf(saved, failed))
        catalogue.keep(group)
        val index = DefaultDownloadIndex(database, "acct")
        val request = indexed(failed, Download.STATE_QUEUED).request
        index.putDownload(Download(request, Download.STATE_FAILED, 1L, 1L, failed.size,
            Download.STOP_REASON_NONE, Download.FAILURE_REASON_UNKNOWN))

        // Hold the startup retry's response after 150 KB (under SYNC_EVERY), and hold its
        // cancellation IOException until after Catalogue.removeParts has swept the folder,
        // forcing SongFetch.mark() to recreate .part.meta after removeParts so only Media3's
        // RemoveTask can clear it.
        val transfer = gate(failed.id)
        val enteredBlockedRead = CountDownLatch(1)
        val sawCancelIo = CountDownLatch(1)
        val partsRemoved = CountDownLatch(1)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (chain.request().url.queryParameter("id") != failed.id) return@addInterceptor response
            val body = response.body
            val source = object : ForwardingSource(body.source()) {
                private var readSoFar = 0L

                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (readSoFar >= transfer.after) enteredBlockedRead.countDown()
                    return try {
                        super.read(sink, byteCount).also { if (it > 0) readSoFar += it }
                    } catch (e: IOException) {
                        sawCancelIo.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                        while (true) {
                            val remaining = deadline - System.nanoTime()
                            if (remaining <= 0) break
                            try {
                                partsRemoved.await(remaining, TimeUnit.NANOSECONDS)
                                break
                            } catch (_: InterruptedException) {
                                // Keep waiting until removeParts finishes.
                            }
                        }
                        throw e
                    }
                }
            }
            response.newBuilder().body(source.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
        }.build()

        val engine = downloads(http = http)
        val manager = Downloads::class.java.getDeclaredField("manager").apply { isAccessible = true }.get(engine) as DownloadManager
        var removedByMedia3 = false
        manager.addListener(object : DownloadManager.Listener {
            override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                if (download.request.id == failed.id) removedByMedia3 = true
            }
        })
        val part = File(catalogue.dir, SongFetch.partName("s2.flac"))
        val meta = File(catalogue.dir, SongFetch.metaName("s2.flac"))

        var partExistedAtSweep = true
        var metaExistedAtSweep = true
        var sawCancelBeforeRelease = false
        try {
            run { engine.download(emptyList()) }
            until("startup retry read the first chunk and blocked on the server") { enteredBlockedRead.count == 0L }
            assertTrue("expected partial on disk before removal", part.exists())
            assertTrue("expected resume record on disk before removal", meta.exists())

            CrashPoints.at = { point ->
                if (point == "playlist-files-removed") {
                    partExistedAtSweep = part.exists()
                    metaExistedAtSweep = meta.exists()
                    sawCancelBeforeRelease = sawCancelIo.await(5, TimeUnit.SECONDS)
                    partsRemoved.countDown()
                }
            }

            assertEquals(Downloads.Toggled.Removed, run { engine.removeGroup(group.key, group.songs, membersCaptured = true) })
            until("Media3 finished removing the retried song") { removedByMedia3 && manager.isIdle }
        } finally {
            CrashPoints.at = null
            partsRemoved.countDown()
            transfer.letThrough()
        }

        assertFalse("removeParts did not sweep the partial", partExistedAtSweep)
        assertFalse("removeParts did not sweep the resume record", metaExistedAtSweep)
        assertTrue("the retry's cancellation did not race after removeParts", sawCancelBeforeRelease)
        assertFalse("the retried song's partial was left on disk", part.exists())
        assertFalse("the retried song's resume record was left on disk", meta.exists())
        assertFalse(catalogue.has(saved.id))
        index.getDownloads().use { assertEquals(0, it.count) }
    }

    // ---- What the screens' grouping is made from (offline hardening 2, item 7) -----------------

    @Test
    fun aProgressTickHandsOnTheVeryListsOfWhatIsDownloaded() {
        // The second song's transfer is held at two gates, so that it is arriving, and then
        // further on, and not yet whole, whatever the machine's speed: a tick lands between.
        val hold = TwoGates("s2", first = 64 * 1024, second = 1_200_000).also { twoGates = it }
        val engine = downloads()
        until("ready") { engine.state.value.settled }
        val songs = listOf(song("s1"), song("s2", size = 2_400_000))
        run { engine.toggle(list("playlist:p1", songs), songs, Downloads.ListIntent.DOWNLOAD) }
        check(hold.reachedFirst.await(WAIT_MINUTES, TimeUnit.MINUTES)) { "the second song's transfer never began" }
        until("one downloaded, one arriving") { engine.state.value.downloaded.size == 1 && engine.state.value.active.any { it.state is SongState.Fetching } }
        val first = engine.state.value
        // As the song arrives the state is published again and again with how far it has got.
        hold.openFirst.countDown()
        check(hold.reachedSecond.await(WAIT_MINUTES, TimeUnit.MINUTES)) { "the second song's transfer stopped short" }
        engine.refresh()
        idle()
        until("further on") { engine.state.value !== first && engine.state.value.active != first.active }
        val later = engine.state.value
        // What is downloaded, and the lists, are the same objects: a page that makes its
        // grouping from them has nothing to make again.
        org.junit.Assert.assertSame(first.downloaded, later.downloaded)
        org.junit.Assert.assertSame(first.collections, later.collections)
        hold.openSecond.countDown()
        engine.cancelAll()
    }

    // ---- PD-P2: a song that keeps failing is tried at a pace, and has an end; the server
    // ---- out of reach ends nothing. (Waits are on the stand-in clock: none is slept through.)

    private fun pacedEngine(): Downloads = downloads().also { engine ->
        engine.pacingForTests = paced
        until("ready") { engine.state.value.settled }
    }

    /** Every "Why isn't it moving?" the engine has shown, as it changes. */
    private fun heldSeen(engine: Downloads): List<Held> {
        val seen = Collections.synchronizedList(mutableListOf<Held>())
        scope.launch { engine.state.collect { seen += it.held } }
        return seen
    }

    /** The connection dropped before anything of the answer is sent. */
    private fun droppedAtOnce(): MockResponse = MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()

    /** The server answers with an error page of its own. */
    private fun busy(): MockResponse = MockResponse.Builder().code(503).setHeader("Content-Type", "text/html").body("<html>busy</html>").build()

    /** The song's answer, from `from`, with its connection dropped once `at` bytes of the
     *  song are on their way (nothing more, if it is asked from there or beyond). */
    private fun cutAt(id: String, from: Int, at: Int): MockResponse {
        val bytes = files.getValue(id)
        val builder = MockResponse.Builder().setHeader("Content-Type", "audio/flac").setHeader("Accept-Ranges", "bytes")
            .setHeader("Last-Modified", "Mon, 23 Nov 2026 07:57:08 GMT").setHeader("Date", GatedServer.now())
        if (from > 0) builder.code(206).setHeader("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}") else builder.code(200)
        // What is sent is cut short of the length the answer states, and the connection is
        // shut once it has gone.
        return builder.body(Buffer().write(bytes, from, maxOf(0, at - from)))
            .setHeader("Content-Length", (bytes.size - from).toString())
            .onResponseEnd(mockwebserver3.SocketEffect.ShutdownConnection)
            .build()
    }

    /** When each request for `id`'s bytes came, by the stand-in clock. */
    private fun triesAt(id: String): List<Long> = synchronized(streamed) { streamed.filter { it.first == id }.map { it.second } }

    /** s1 answered by `answer` every time, s2 as usual: s1 is tried six times, paced, and
     *  listed as failed with Retry; s2 comes; nothing was held for the server. */
    private fun endsAfterSixPaced(requests: IntRange = 6..6, answer: (Int) -> MockResponse): Failed {
        val engine = pacedEngine()
        val held = heldSeen(engine)
        answerFor = { id, from -> if (id == "s1") answer(from) else null }
        run { engine.download(listOf(song("s1"), song("s2"))) }
        until("s1 listed as failed") { engine.state.value.failed.any { it.song.id == "s1" } && !engine.state.value.busy }
        assertTrue("the other song carries on", catalogue.has("s2"))
        // The pace table: six tries; the second at once, then waits of 2, 6, 20 and 40 s.
        assertTrue("${triesAt("s1").size} requests", triesAt("s1").size in requests)
        assertEquals(listOf(2_000L, 6_000L, 20_000L, 40_000L), paced.waits.toList())
        val at = triesAt("s1")
        // (Where OkHttp asks again by itself, a try can be two requests.)
        if (requests.first == requests.last) for (t in at) assertTrue("at most five tries in a minute: $at", at.count { it >= t && it < t + 60_000 } <= 5)
        // The server was asked after each failure, and answered each time.
        assertEquals(6, pings.size)
        // Never "Can't reach server": the server answered throughout.
        assertFalse("held for the server: $held", Held.SERVER in held)
        val failed = engine.state.value.failed.single()
        assertEquals("s1", failed.song.id)
        assertEquals(SongState.Failed(failed.reason), engine.state.value.stateOf("s1"))
        assertFalse("Can't reach the server.", failed.reason == SongFetch.CANT_REACH)
        assertTrue("a failure on the network, tried again when the server comes back and at the next start", catalogue.state.value.failed.getValue("s1").network)
        assertFalse(catalogue.has("s1"))
        assertTrue(engineNotes.any { "failed 6 times in a row while the server answered" in it })
        return failed
    }

    @Test
    fun aSongWhoseConnectionIsDroppedAtOnceIsPacedAndEndsAfterSixWhileTheServerAnswers() {
        // (OkHttp asks once more by itself when a connection is shut before any answer.)
        val failed = endsAfterSixPaced(6..12) { droppedAtOnce() }
        // In plain, true words, with no exception's name (OkHttp: "unexpected end of stream",
        // an IOException): on the row, and in the toast at the end of the batch.
        assertCutShortWords(failed)
    }

    /** PD-P2: the row and the toast of a song whose connection kept being dropped. */
    private fun assertCutShortWords(failed: Failed) {
        assertEquals("The download was cut short.", failed.reason)
        assertEquals(SongState.Failed("The download was cut short."), made.last().state.value.stateOf("s1"))
        assertEquals("“S1” couldn't be downloaded. The download was cut short.", DownloadPages.trouble(context, listOf(failed)))
    }

    @Test
    fun aSongWhoseConnectionIsDroppedPartWayIsPacedAndEndsAfterSixWhileTheServerAnswers() {
        val failed = endsAfterSixPaced { from -> cutAt("s1", from, 50_000) }
        // (OkHttp: a ProtocolException, "unexpected end of stream".)
        assertCutShortWords(failed)
        // What had arrived was carried on from, every time after the first.
        assertEquals(listOf<Int?>(null, 50_000, 50_000, 50_000, 50_000, 50_000), synchronized(asked) { asked.filter { it.url.encodedPath.contains("stream") && it.url.queryParameter("id") == "s1" }.map { it.headers["Range"]?.removePrefix("bytes=")?.substringBefore('-')?.toInt() } })
    }

    @Test
    fun aSongTheServerAnswersWithAnErrorIsPacedAndEndsAfterSix() {
        val failed = endsAfterSixPaced { busy() }
        assertEquals("The server couldn't send it (HTTP 503).", failed.reason)
    }

    @Test
    fun aSilentConnectionIsPacedAndEndsAfterSixWhileTheServerAnswers() {
        // The read limit is the app's own (30 s); a short one here, as the stand-in clock
        // can't shorten a socket's.
        val engine = downloads(http = OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build())
        engine.pacingForTests = paced
        until("ready") { engine.state.value.settled }
        answerFor = { id, _ -> if (id == "s1") MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.Stall).build() else null }
        run { engine.download(listOf(song("s1"))) }
        until("s1 listed as failed") { engine.state.value.failed.any { it.song.id == "s1" } && !engine.state.value.busy }
        assertEquals(6, triesAt("s1").size)
        assertEquals(listOf(2_000L, 6_000L, 20_000L, 40_000L), paced.waits.toList())
        assertEquals("The server took too long to answer.", engine.state.value.failed.single().reason)
    }

    @Test
    fun failuresWhileTheServerDoesNotAnswerNeverEndIt() {
        val engine = pacedEngine()
        // The server is down: its proxy answers everything with an error page.
        pingsUnanswered = true
        answerFor = { id, _ -> if (id == "s1") MockResponse.Builder().code(502).setHeader("Content-Type", "text/html").body("<html>502</html>").build() else null }
        run { engine.download(listOf(song("s1"))) }
        until("ten tries") { triesAt("s1").size >= 10 }
        // Not failed: it waits for the server, paced (never quicker than a minute apart, now).
        assertTrue(engine.state.value.failed.isEmpty())
        assertTrue(engine.state.value.busy)
        val waits = paced.waits.toList()
        assertEquals(listOf(2_000L, 6_000L, 20_000L, 40_000L, 60_000L, 60_000L, 60_000L, 60_000L), waits.take(9))
        // The server is back: the song comes by itself.
        pingsUnanswered = false
        answerFor = null
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
        assertTrue(engine.state.value.failed.isEmpty())
    }

    @Test
    fun anOutageInTheMiddleCountsForNothing() {
        val engine = pacedEngine()
        // Three failures while the server answers; then it is down for the 4th to the 11th
        // (any number of failures: none counts); then back, and still failing the song. The
        // server turns its pings off and on itself, at those requests, before each one's ping:
        // nothing here races the downloader.
        val n = java.util.concurrent.atomic.AtomicInteger()
        answerFor = { id, _ ->
            if (id != "s1") null else {
                when (n.incrementAndGet()) {
                    4 -> pingsUnanswered = true
                    12 -> pingsUnanswered = false
                }
                busy()
            }
        }
        run { engine.download(listOf(song("s1"))) }
        until("failed") { engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        // It ended after six in a row that the server answered (1-3 and 12-14), not before.
        assertEquals(14, triesAt("s1").size)
        assertEquals(14, pings.size)
    }

    @Test
    fun aBlipMendsOnTheFirstSpacedTry() {
        // (In the released app's time: NeverWaitsTest holds that, on the real clock.)
        val engine = pacedEngine()
        val once = java.util.concurrent.atomic.AtomicBoolean(true)
        answerFor = { id, from -> if (id == "s1" && once.getAndSet(false)) cutAt("s1", from, 50_000) else null }
        run { engine.download(listOf(song("s1"))) }
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        assertEquals(2, triesAt("s1").size)
        assertEquals("the next try goes at once", emptyList<Long>(), paced.waits.toList())
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
        assertTrue(engine.state.value.failed.isEmpty())
    }

    @Test
    fun retryAfterTheEndFetchesItAtOnce() {
        val engine = pacedEngine()
        answerFor = { id, _ -> if (id == "s1") busy() else null }
        run { engine.download(listOf(song("s1"))) }
        until("failed") { engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        val waited = paced.waits.size
        // The song is made good at the server, and Retry pressed: it comes, at once.
        answerFor = null
        run { engine.retryFailed() }
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        assertEquals(7, triesAt("s1").size)
        assertEquals("no wait before the retried try", waited, paced.waits.size)
        assertTrue(engine.state.value.failed.isEmpty())
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
    }

    @Test
    fun aSongThatEndedIsTriedAgainAtTheNextStart() {
        val first = pacedEngine()
        answerFor = { id, _ -> if (id == "s1") busy() else null }
        run { first.download(listOf(song("s1"))) }
        until("failed") { first.state.value.failed.isNotEmpty() && !first.state.value.busy }
        first.release()
        made.remove(first)
        idle()
        // The app starts again, the song now good at the server: it comes by itself.
        answerFor = null
        val again = pacedEngine()
        until("downloaded") { catalogue.has("s1") && !again.state.value.busy }
        assertTrue(again.state.value.failed.isEmpty())
        assertEquals(7, triesAt("s1").size)
    }

    @Test
    fun aSongThatFailsAgainAtTheNextStartIsNotToldAgain() {
        // Listed as failed on the network when the app last ran, and still broken at the server.
        val s1 = song("s1")
        catalogue.failed(Failed(s1, "The server couldn't send it (HTTP 503).", network = true))
        answerFor = { id, _ -> if (id == "s1") busy() else null }
        val engine = pacedEngine()
        // Tried again by itself at the start, six times, and listed as failed again, with its
        // words and Retry; nothing for the end-of-batch toast to say (none failed, none done).
        until("tried and failed again") { triesAt("s1").size == 6 && engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        assertEquals("The server couldn't send it (HTTP 503).", engine.state.value.failed.single().reason)
        assertEquals(0, engine.state.value.batchFailed)
        assertEquals(0, engine.state.value.batchDone)
        // Retry pressed, still broken: that is said, as any batch the person asked for is.
        run { engine.retryFailed() }
        until("failed again by hand") { triesAt("s1").size == 12 && engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        assertEquals(1, engine.state.value.batchFailed)
    }

    @Test
    fun aSongTheAppTriesAgainByItselfAndThatFailsAgainIsNotToldAgain() {
        // Asked for, failed six times while the server answered, and said (the person's batch).
        val engine = pacedEngine()
        answerFor = { id, _ -> if (id == "s1") busy() else null }
        run { engine.download(listOf(song("s1"))) }
        until("failed") { triesAt("s1").size == 6 && engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        assertEquals(1, engine.state.value.batchFailed)
        // Tried again by the app itself, as when the server comes back or the music sign-in is
        // renewed (at a cold start, either may come before the start-up's own retry), and still
        // broken: listed again with its words and Retry, and nothing new for the toast to say.
        run { engine.retryFailed(onlyNetwork = true) }
        until("failed again") { triesAt("s1").size == 12 && engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        assertEquals("The server couldn't send it (HTTP 503).", engine.state.value.failed.single().reason)
        assertEquals(0, engine.state.value.batchFailed)
        assertEquals(0, engine.state.value.batchDone)
    }

    @Test
    fun aSongThatFailsAgainQuietlyStillMovesDownloadingNOfM() {
        // Listed as failed when the app last ran, still broken, and tried again by the app as
        // it starts; meanwhile the person asks for two more, so the batch is of three.
        catalogue.failed(Failed(song("s1"), "The server couldn't send it (HTTP 503).", network = true))
        val asking = CountDownLatch(1)
        answerFor = { id, _ -> if (id == "s1") { asking.await(HELD_MINUTES, TimeUnit.MINUTES); busy() } else null }
        val engine = pacedEngine()
        until("tried again at the start") { triesAt("s1").isNotEmpty() }
        val last = gate("s3")
        run { engine.download(listOf(song("s2"), song("s3"))) }
        asking.countDown()
        reached(last)
        until("one came, one failed again") { catalogue.has("s2") && engine.state.value.failed.isNotEmpty() && engine.state.value.active.size == 1 }
        val state = engine.state.value
        assertEquals(3, state.batchTotal)
        // Two of the three are done with, and the third is arriving: "Downloading 3 of 3".
        assertEquals("Downloading N of M", 3, state.at)
        assertTrue("the bar: ${state.progress}", state.progress >= 2f / 3)
        // It is still not said again when the batch ends.
        assertEquals(0, state.batchFailed)
        last.letThrough()
        until("all done with") { !engine.state.value.busy && catalogue.has("s3") }
        assertEquals(2, engine.state.value.batchDone)
        assertEquals(0, engine.state.value.batchFailed)
        assertEquals(1f, engine.state.value.progress)
    }

    // ---- The server is there and cannot make the song now (its converter fails, its disk is
    // ---- full, its music folder is away). What a real Navidrome (0.64.2, 0.65.0) answers then:
    // ---- HTTP 200 with its own error, or a conversion cut short, which a proxy that asks it by
    // ---- HTTP/1.0 (Nginx Proxy Manager's own setting) passes on as an ordinary end.

    /** Navidrome's error in place of a song. Code 0 is trouble of the server's own; 70 is
     *  "there is no such song". */
    private fun navidromeSays(code: Int, message: String): MockResponse = MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").setHeader("Accept-Ranges", "none")
        .body("""{"subsonic-response":{"status":"failed","version":"1.16.1","type":"navidrome","serverVersion":"0.65.0 (b2debbb3)","openSubsonic":true,"error":{"code":$code,"message":"$message"}}}""").build()

    private fun conversionFailed() = navidromeSays(0, "Internal Server Error: sending transcoded file: copying data to cache: write /data/cache/transcoding/cd/6e/cd6e: no space left on device")

    /** A conversion as the server makes it, `bytes` of it: no length is said of one it is
     *  still making (`cached`: one it finished and kept, whose length it says). */
    private fun conversion(id: String, bytes: Int, cached: Boolean = false): MockResponse {
        val body = Buffer().write(files.getValue(id), 0, bytes)
        val answer = MockResponse.Builder().code(200).setHeader("Content-Type", "audio/mpeg")
        return if (cached) answer.setHeader("Accept-Ranges", "bytes").body(body).build() else answer.setHeader("Accept-Ranges", "none").chunkedBody(body, 8192).build()
    }

    /** Downloads are converted (128 kbps), and what arrives runs as long as there is of it: ten
     *  seconds for the whole 200,000 bytes. `cut`: it stops inside one of the MP3's frames, as a
     *  conversion that was broken off does (one that was finished ends with a whole frame). */
    private fun converting(cut: Boolean = false) {
        settings.value = settings.value.copy(downloadQuality = 128)
        check = AudioCheck { file, _, _ -> Inspected("mp3", true, file.length() * 50, partial = cut && file.length() < 200_000) }
    }

    @Test
    fun aConversionTheServerCannotMakeIsPacedAndEndsAfterSix() {
        converting()
        val failed = endsAfterSixPaced { conversionFailed() }
        assertEquals("The server didn't send the song.", failed.reason)
    }

    @Test
    fun aFileTheServerCannotReadIsPacedAndEndsAfterSix() {
        // Not a conversion: its music folder is away (a drive that dropped off).
        val failed = endsAfterSixPaced { navidromeSays(0, "Internal Server Error: open /music/one.flac: no such file or directory") }
        assertEquals("The server didn't send the song.", failed.reason)
    }

    @Test
    fun aConversionTheServerCanMakeAgainArrivesByItself() {
        converting()
        val engine = pacedEngine()
        val n = java.util.concurrent.atomic.AtomicInteger()
        answerFor = { id, _ -> if (id == "s1" && n.incrementAndGet() <= 3) conversionFailed() else null }
        run { engine.download(listOf(song("s1"))) }
        ended(engine)
        assertTrue("${engine.state.value.failed}", catalogue.has("s1"))
        assertEquals(4, triesAt("s1").size)
        assertEquals(listOf(2_000L, 6_000L), paced.waits.toList())
    }

    @Test
    fun aSongTheServerNoLongerHasIsFailedAtOnceAndNotTriedAgainByItself() {
        val engine = pacedEngine()
        answerFor = { id, _ -> if (id == "s1") navidromeSays(70, "data not found") else null }
        run { engine.download(listOf(song("s1"))) }
        until("failed") { engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        assertEquals(1, triesAt("s1").size)
        assertEquals("The server didn't send the song.", engine.state.value.failed.single().reason)
        assertFalse(catalogue.state.value.failed.getValue("s1").network)
    }

    /** Nothing under way, and how `s1` ended is on the page (it is written down first). */
    private fun ended(engine: Downloads) = until("s1 ended") { !engine.state.value.batchInProgress && (catalogue.has("s1") || engine.state.value.failed.isNotEmpty()) }

    @Test
    fun aConversionCutShortTheSameWayEachTimeIsNotKeptAsADownload() {
        // The server's disk is nearly full: every conversion stops at the same byte and its
        // answer comes to a clean end. Four of the song's ten seconds, never the song.
        converting(cut = true)
        val engine = pacedEngine()
        answerFor = { id, _ -> if (id == "s1") conversion("s1", 80_000) else null }
        run { engine.download(listOf(song("s1"))) }
        ended(engine)
        assertFalse("kept as a download: ${catalogue.entry("s1")}", catalogue.has("s1"))
        assertEquals("The download was cut short.", engine.state.value.failed.single().reason)
        assertEquals(Downloads.VERIFY_TRIES, triesAt("s1").size)
        assertTrue(catalogue.dir.listFiles()!!.none { it.name.startsWith("s1") })
        // Room made at the server: the app's own next try brings it, with nobody pressing Retry.
        answerFor = { _, _ -> null }
        run { engine.retryFailed(onlyNetwork = true) }
        until("came by itself") { catalogue.has("s1") && !engine.state.value.batchInProgress }
        assertEquals("", catalogue.entry("s1")!!.flaw)
        assertEquals(200_000L, catalogue.entry("s1")!!.bytes)
    }

    @Test
    fun aConversionCutShortDifferentlyEachTimeIsTriedAgainByTheApp() {
        // The converter dies somewhere else each time.
        converting(cut = true)
        val engine = pacedEngine()
        val n = java.util.concurrent.atomic.AtomicInteger()
        answerFor = { id, _ -> if (id == "s1" && n.incrementAndGet() <= Downloads.VERIFY_TRIES) conversion("s1", 100_000 - n.get() * 5_000) else null }
        run { engine.download(listOf(song("s1"))) }
        ended(engine)
        assertFalse(catalogue.has("s1"))
        assertEquals("The download was cut short.", engine.state.value.failed.single().reason)
        assertTrue("the app tries it again by itself", catalogue.state.value.failed.getValue("s1").network)
        run { engine.retryFailed(onlyNetwork = true) }
        until("came by itself") { catalogue.has("s1") && !engine.state.value.batchInProgress }
        assertEquals(200_000L, catalogue.entry("s1")!!.bytes)
    }

    @Test
    fun aConversionTheServerFinishedAndStillRunsShortIsKeptAsTheServersOwn() {
        // The song itself runs shorter than the library says: the server makes the whole
        // conversion, keeps it, and says its length the second time. That is all there is.
        converting()
        val engine = pacedEngine()
        val n = java.util.concurrent.atomic.AtomicInteger()
        answerFor = { id, _ -> if (id == "s1") conversion("s1", 80_000, cached = n.incrementAndGet() > 1) else null }
        run { engine.download(listOf(song("s1"))) }
        ended(engine)
        assertTrue("${engine.state.value.failed}", catalogue.has("s1"))
        assertEquals("The download was cut short.", catalogue.entry("s1")!!.flaw)
        assertEquals(2, triesAt("s1").size)
        assertEquals("no wait", emptyList<Long>(), paced.waits.toList())
    }

    @Test
    fun aSongTheLibraryTimesWronglyIsKeptThoughTheServerNeverSaysALength() {
        // The server keeps no conversions, so it makes the song afresh each time and never says
        // how long it is. The song is whole (it ends with a whole frame) and runs four seconds
        // where the library says ten: the same bytes twice are all there is.
        converting()
        val engine = pacedEngine()
        answerFor = { id, _ -> if (id == "s1") conversion("s1", 80_000) else null }
        run { engine.download(listOf(song("s1"))) }
        ended(engine)
        assertTrue("${engine.state.value.failed}", catalogue.has("s1"))
        assertEquals("The download was cut short.", catalogue.entry("s1")!!.flaw)
        assertEquals(2, triesAt("s1").size)
    }

    @Test
    fun whatIsWrittenDownOfASongThatFailedDoesNotSayTheServerWasOutOfReach() {
        val engine = pacedEngine()
        answerFor = { id, _ -> if (id == "s1") conversionFailed() else null }
        run { engine.download(listOf(song("s1"))) }
        ended(engine)
        until("said in Diagnostics") { engineNotes.any { "downloads: one failed (" in it } }
        assertTrue("$engineNotes", engineNotes.none { "out of reach" in it })
        assertTrue("$engineNotes", "downloads: one failed (the app tries it again by itself)" in engineNotes)
    }

    // ---- A long list, and a server that can make none of it.

    /** Waits (on the server's thread) until `count` songs are listed as failed; whether they are. */
    private fun giveUp(count: Int): Boolean {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (catalogue.state.value.failed.size < count && System.nanoTime() < end) Thread.sleep(5)
        return catalogue.state.value.failed.size >= count
    }

    private fun songs(range: IntRange) = range.map { song("s$it") }
    private fun List<Song>.tries() = map { triesAt(it.id).size }

    /** Three songs had `all` their tries; a fourth, fetched beside them, had some of them
     *  (whichever of the two fetches was slower); every other song was asked for once. */
    private fun threeWithAllTheirTriesAndTheRestOnce(list: List<Song>, all: Int) {
        val tries = list.tries()
        assertTrue("tries: $tries", tries.take(4).count { it == all } >= 3 && tries.take(4).all { it in 1..all })
        assertEquals("tries: $tries", List(list.size - 4) { 1 }, tries.drop(4))
    }

    @Test
    fun aLongListOnAServerThatCanMakeNoneOfItEndsSoonAndComesByItselfLater() {
        converting()
        val engine = pacedEngine()
        answerFor = { _, _ -> conversionFailed() }
        val list = songs(1..30)
        run { engine.download(list) }
        until("the list is done with") { !engine.state.value.batchInProgress && engine.state.value.failed.size == 30 }
        // Each of the others is asked for once: the server may be able to make some of them.
        threeWithAllTheirTriesAndTheRestOnce(list, all = 6)
        assertEquals(30, engine.state.value.batchFailed)
        assertTrue(engine.state.value.failed.all { it.reason == "The server didn't send the song." })
        assertTrue("the app tries them again by itself", catalogue.state.value.failed.values.all { it.network })
        answerFor = { _, _ -> null }
        run { engine.retryFailed(onlyNetwork = true) }
        until("came by themselves") { list.all { catalogue.has(it.id) } && !engine.state.value.batchInProgress }
    }

    @Test
    fun howeverSlowlyTheServerFailsEachOfTheRestIsAskedForOnce() {
        // The server takes the request and says nothing for a long time, song after song.
        converting()
        val engine = pacedEngine()
        answerFor = { _, _ -> paced.pass(30_000); busy() }
        val list = songs(1..30)
        run { engine.download(list) }
        until("the list is done with") { !engine.state.value.batchInProgress && engine.state.value.failed.size == 30 }
        threeWithAllTheirTriesAndTheRestOnce(list, all = 6)
        assertTrue("the app tries them again by itself", catalogue.state.value.failed.values.all { it.network })
        // Asked again (by the app at its next start, or by hand): it begins afresh.
        answerFor = { _, _ -> null }
        run { engine.retryFailed(onlyNetwork = true) }
        until("came by themselves") { list.all { catalogue.has(it.id) } && !engine.state.value.batchInProgress }
    }

    /** An album that is away at the head of a list, each try at it out for `slow` ms; every
     *  other song is there. They arrive in the same round, each asked for once. */
    private fun aLostAlbumAtTheHead(slow: Long) {
        converting()
        val engine = pacedEngine()
        val lost = songs(1..12)
        val there = songs(13..24)
        answerFor = { id, _ -> if (lost.any { it.id == id }) { paced.pass(slow); conversionFailed() } else null }
        run { engine.download(lost + there) }
        until("the list is done with") { !engine.state.value.batchInProgress && engine.state.value.failed.size + there.count { catalogue.has(it.id) } >= 24 }
        assertEquals("not on the phone", emptyList<String>(), there.map { it.id }.filterNot(catalogue::has))
        assertEquals("tries: ${there.tries()}", List(12) { 1 }, there.tries())
        assertEquals(12, engine.state.value.failed.size)
    }

    @Test
    fun aLostAlbumAtTheHeadOfAListDoesNotKeepTheRestFromArriving() = aLostAlbumAtTheHead(slow = 0)

    @Test
    fun aLostAlbumThatIsSlowToFailDoesNotKeepTheRestFromArrivingEither() = aLostAlbumAtTheHead(slow = 30_000)

    @Test
    fun brokenSongsAmongHealthyOnesEachGetAllTheirTries() {
        converting()
        val engine = pacedEngine()
        val broken = setOf("s1", "s4", "s7", "s10")
        answerFor = { id, _ -> if (id in broken) conversionFailed() else null }
        val list = songs(1..12)
        run { engine.download(list) }
        until("the list is done with") { !engine.state.value.batchInProgress && engine.state.value.failed.size == 4 }
        for (song in list) assertEquals(song.id, if (song.id in broken) 6 else 1, triesAt(song.id).size)
    }

    @Test
    fun aSongThatGotPartOfTheWayIsCarriedOnWithHoweverManyFailedBeforeIt() {
        // Three that cannot come, then one whose connection drops part-way, twice, further on
        // each time (a weak signal): it is on its way, and is neither given up on nor a reason
        // to leave the rest.
        val engine = pacedEngine()
        answerFor = { id, from -> when {
            id in setOf("s1", "s2", "s3") -> conversionFailed()
            // (Its first answer comes once the three have been given up on.)
            from < 600_000 && !giveUp(3) -> null
            from < 600_000 -> { paced.pass(30_000); cutAt(id, from, 600_000) }
            from < 1_200_000 -> { paced.pass(30_000); cutAt(id, from, 1_200_000) }
            else -> null
        } }
        val list = (1..6).map { song("s$it", 2_000_000) }
        run { engine.download(list) }
        until("the list is done with") { !engine.state.value.batchInProgress && engine.state.value.failed.size + engine.state.value.batchDone == 6 }
        assertEquals("${engine.state.value.failed}", listOf("s1", "s2", "s3"), engine.state.value.failed.map { it.song.id }.sorted())
        assertTrue(listOf("s4", "s5", "s6").all { catalogue.has(it) })
    }

    @Test
    fun conversionsBrokenOffOneAfterAnotherAreNotEachFetchedThreeTimes() {
        converting(cut = true)
        val engine = pacedEngine()
        answerFor = { id, _ -> conversion(id, 80_000) }
        val list = songs(1..12)
        run { engine.download(list) }
        until("the list is done with") { !engine.state.value.batchInProgress && engine.state.value.failed.size == 12 }
        threeWithAllTheirTriesAndTheRestOnce(list, all = 3)
        assertTrue(engine.state.value.failed.all { it.reason == "The download was cut short." })
        assertTrue(catalogue.state.value.failed.values.all { it.network })
    }

    @Test
    fun aFailedSongOfAListOpenedAgainIsTriedQuietlyAndASongItGainedIsSaid() {
        // An album downloaded whole, one of its songs broken at the server: it fails six times
        // while the server answers, and is said (the person's own batch).
        val engine = pacedEngine()
        answerFor = { id, _ -> if (id == "s2" || id == "s3") busy() else null }
        val page = listOf(song("s1"), song("s2"))
        run { engine.toggle(list("album:al-1", page), page, Downloads.ListIntent.DOWNLOAD) }
        until("one came, one failed") { catalogue.has("s1") && triesAt("s2").size == 6 && engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        assertEquals(1, engine.state.value.batchFailed)
        // Its page opened again, and found to have gained a song (broken too): the failed song
        // is tried again by itself (six paced tries) and fails again, listed with its words and
        // Retry and not said again; the gained song, new to the person, is said as before.
        val gained = page + song("s3")
        run { engine.follow(list("album:al-1", gained), gained) }
        until("both failed") { triesAt("s2").size == 12 && triesAt("s3").size == 6 && engine.state.value.failed.size == 2 && !engine.state.value.busy }
        assertEquals(setOf("The server couldn't send it (HTTP 503)."), engine.state.value.failed.map { it.reason }.toSet())
        assertEquals(1, engine.state.value.batchFailed)
        assertEquals(0, engine.state.value.batchDone)
    }

    /** The words of a page, as they are drawn now. */
    private fun laidOut(view: View) {
        if (view is ViewRootForTest) view.measureAndLayoutForTest()
        else if (view is ViewGroup) for (i in 0 until view.childCount) laidOut(view.getChildAt(i))
    }

    private fun wordsIn(view: View): List<String> {
        val words = mutableListOf<String>()
        fun read(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.mapTo(words) { it.text }
            node.children.forEach(::read)
        }
        fun look(at: View) {
            if (at is ViewRootForTest) read(at.semanticsOwner.unmergedRootSemanticsNode)
            else if (at is ViewGroup) for (i in 0 until at.childCount) look(at.getChildAt(i))
        }
        look(view)
        return words
    }

    /** A playlist of ten kept whole, s5 to s10 gone from the server and listed as failed, looked
     *  at again: the six are being tried by the app itself, their answers held until `answer`. */
    private fun lostAlbumLookedAtAgain(engine: Downloads, answer: CountDownLatch) {
        val lost = (5..10).map { "s$it" }.toSet()
        val ten = (1..10).map { song("s$it") }
        val kept = list("playlist:p1", ten)
        answerFor = { id, _ -> if (id in lost) navidromeSays(70, "data not found") else null }
        run { engine.toggle(kept, ten, Downloads.ListIntent.DOWNLOAD) }
        until("four came, six failed") { engine.state.value.failed.size == 6 && catalogue.has("s4") && !engine.state.value.batchInProgress }
        val before = lost.sumOf { triesAt(it).size }
        answerFor = { id, _ -> if (id in lost) { answer.await(HELD_MINUTES, TimeUnit.MINUTES); navidromeSays(70, "data not found") } else null }
        run { engine.follow(kept, ten) }
        until("asked for again") { lost.sumOf { triesAt(it).size } > before && engine.state.value.active.size == 6 }
    }

    private fun notificationTitle(engine: Downloads): String =
        DownloadKeeper.notification(context, engine.shown.value).extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString()

    @Test
    @org.robolectric.annotation.Config(application = org.medianexus.music.App::class, qualifiers = "w360dp-h680dp-mdpi")
    fun songsTheAppTriesAgainByItselfAreNotShownAsADownloadUntilThePersonAsksForOne() {
        val account = pageAccount()
        val engine = checkNotNull(account.downloads)
        val clock = shadowOf(Looper.getMainLooper())
        val answer = CountDownLatch(1)
        try {
            until("ready") { engine.state.value.settled }
            lostAlbumLookedAtAgain(engine, answer)
            Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                activity.showPage(account) { org.medianexus.music.ui.downloads.DownloadsContent(titled = true) }
                fun page(): List<String> {
                    clock.idleFor(600, TimeUnit.MILLISECONDS)
                    // (Robolectric lays nothing out again by itself: a list's new rows need asking.)
                    laidOut(activity.window.decorView)
                    return wordsIn(activity.window.decorView)
                }
                val downloading = context.getString(R.string.downloading_now)
                val counted = Regex("Downloading \\d+ of \\d+")

                // The page as it was before the look: what couldn't be downloaded, with Retry.
                var words = page()
                assertEquals("a count on the page: $words", null, words.firstOrNull(counted::matches))
                assertFalse("the page: $words", downloading in words)
                assertFalse("the page: $words", words.any { "on their way" in it || "on its way" in it })
                assertTrue("the page: $words", context.getString(R.string.couldnt_download_heading) in words)
                assertTrue("the page: $words", context.getString(R.string.retry_failed) in words)
                assertTrue("the page: $words", "S10" in words || "S5" in words)
                // The notification Android needs says so without a number.
                assertEquals(downloading, notificationTitle(engine))
                assertEquals(0, DownloadKeeper.notification(context, engine.shown.value).extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX))

                // One song asked for by the person meanwhile: counted as every batch is.
                val last = gate("s1x1")
                run { engine.download(listOf(song("s1x1"))) }
                words = page()
                assertTrue("the page: $words", "Downloading 1 of 7" in words)
                assertEquals("Downloading 1 of 7", notificationTitle(engine))
                answer.countDown()
                reached(last)
                until("the six failed again") { engine.state.value.failed.size == 6 && engine.state.value.active.size == 1 }
                assertTrue("the page: $words", page().contains("Downloading 7 of 7"))
                last.letThrough()
                until("all done with") { !engine.state.value.batchInProgress }
                // What is said at the end is of the person's song alone.
                assertEquals(1, engine.state.value.batchDone)
                assertEquals(0, engine.state.value.batchFailed)
            }
        } finally {
            answer.countDown()
            run { account.closeAndJoin() }
        }
    }

    @Test
    fun retryPressedWhileTheAppIsTryingASongAgainIsThePersonsOwnAsking() {
        val engine = pacedEngine()
        val answer = CountDownLatch(1)
        lostAlbumLookedAtAgain(engine, answer)
        val tries = triesAt("s5").size
        assertEquals(6, (run { engine.retryFailed() } as? Asked.Started)?.count)
        assertEquals("Downloading 1 of 6", notificationTitle(engine))
        answer.countDown()
        until("failed again") { !engine.state.value.batchInProgress && engine.state.value.failed.size == 6 }
        // Said, as whatever the person asks for is; and not asked for twice.
        assertEquals(6, engine.state.value.batchFailed)
        assertTrue("${triesAt("s5").size - tries} more", triesAt("s5").size - tries <= 1)
    }

    @Test
    fun aSongTriedAgainByTheAppThatComesOrIsCancelledLeavesTheFailedList() {
        val engine = pacedEngine()
        val answer = CountDownLatch(1)
        lostAlbumLookedAtAgain(engine, answer)
        run { engine.cancel(listOf("s10")) }
        until("cancelled") { engine.state.value.active.none { it.song.id == "s10" } }
        assertEquals((5..9).map { "s$it" }, engine.state.value.couldntBe.map { it.song.id }.sorted())
        // The server has them again.
        answerFor = null
        answer.countDown()
        until("each came, or failed once more") { !engine.state.value.batchInProgress }
        run { engine.retryFailed() }
        until("came") { !engine.state.value.batchInProgress && (5..9).all { catalogue.has("s$it") } }
        assertTrue("${engine.state.value.failed}", engine.state.value.failed.isEmpty())
        assertFalse(catalogue.has("s10"))
    }

    @Test
    fun aCutOffFileIsNeverListedAndIsCarriedOnFromOnceTheSongComes() {
        val engine = pacedEngine()
        answerFor = { id, from -> if (id == "s1") cutAt("s1", from, 50_000) else null }
        run { engine.download(listOf(song("s1"))) }
        until("a part on the disk") { triesAt("s1").size >= 2 }
        // Part-way, failing, and at its end: never listed, never offered to play.
        assertFalse(catalogue.has("s1"))
        assertFalse("s1" in engine.state.value.downloaded)
        until("failed") { engine.state.value.failed.isNotEmpty() && !engine.state.value.busy }
        assertFalse(catalogue.has("s1"))
        assertFalse("s1" in engine.state.value.downloaded)
        assertNull(catalogue.fileOf("s1"))
        val part = catalogue.dir.listFiles()!!.single { it.name.endsWith(".part") }
        assertEquals(50_000L, part.length())
        // Made good, and Retry: carried on from the part, and whole.
        answerFor = null
        run { engine.retryFailed() }
        until("downloaded") { catalogue.has("s1") && !engine.state.value.busy }
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
        assertEquals(50_000, synchronized(asked) { asked.last { it.url.encodedPath.contains("stream") && it.url.queryParameter("id") == "s1" } }.headers["Range"]?.removePrefix("bytes=")?.substringBefore('-')?.toInt())
    }

    // ---- a song listed as failed keeps what it has through a restart (PHONE-FIX2, E) ----

    /** A song listed as failed that waits for Retry, with the first 50,000 bytes of it in a part
     *  and [record] beside that, as an earlier run of the app left them. */
    private fun failedPartWay(id: String, record: String?): Song {
        val song = song(id)
        catalogue.failed(Failed(song, "The server refused it (HTTP 404).", network = false))
        partFile(id).writeBytes(files.getValue(id).copyOf(50_000))
        if (record != null) metaFile(id).writeText(record)
        return song
    }

    /** The app opened, and its sweep of the folder over (nothing is accepted before that). */
    private fun openedAndSwept(): Downloads = pacedEngine().also { engine -> run { engine.download(emptyList()) } }

    private fun partFile(id: String) = File(catalogue.dir, SongFetch.partName("$id.flac"))
    private fun metaFile(id: String) = File(catalogue.dir, SongFetch.metaName("$id.flac"))
    private fun recordOf(of: PartOf): String = kotlinx.serialization.json.Json.encodeToString(PartOf.serializer(), of)

    /** The record of a part that can be carried on from. */
    private val sound = PartOf(etag = "\"one\"", total = 200_000, synced = 50_000)

    /** Each request for `id`'s bytes: the byte it asks from, and the copy it asks for the rest of. */
    private fun requestsFor(id: String): List<Pair<Int, String?>> = synchronized(asked) {
        asked.filter { it.url.encodedPath.contains("stream") && it.url.queryParameter("id") == id }
            .map { (it.headers["Range"]?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0) to it.headers["If-Range"] }
    }

    /** The song as it is at the server now, whose tag is [tag]: whole, or the rest from `from`. */
    private fun tagged(id: String, from: Int, tag: String): MockResponse {
        val bytes = files.getValue(id)
        val builder = MockResponse.Builder().setHeader("Content-Type", "audio/flac").setHeader("Accept-Ranges", "bytes").setHeader("ETag", tag).setHeader("Date", GatedServer.now())
        if (from > 0) builder.code(206).setHeader("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}") else builder.code(200)
        return builder.body(Buffer().write(bytes, from, bytes.size - from)).build()
    }

    @Test
    fun aSongListedAsFailedIsCarriedOnFromItsPartAfterARestart() {
        val first = pacedEngine()
        answerFor = { id, from -> if (id == "s1") cutAt("s1", from, 50_000) else null }
        run { first.download(listOf(song("s1"))) }
        until("failed") { first.state.value.failed.isNotEmpty() && !first.state.value.batchInProgress }
        assertEquals(50_000L, partFile("s1").length())
        first.release()
        made.remove(first)
        idle()
        answerFor = null
        val before = requestsFor("s1").size
        val again = pacedEngine()
        until("came") { catalogue.has("s1") && !again.state.value.batchInProgress }
        assertEquals(listOf(50_000), requestsFor("s1").drop(before).map { it.first })
        assertArrayEquals(files["s1"], catalogue.fileOf("s1")!!.readBytes())
        assertTrue(again.state.value.failed.isEmpty())
        assertTrue("its part and record are gone", catalogue.dir.listFiles()!!.none { SongFetch.stemOfPart(it.name) == "s1" })
    }

    /** The song kept in part is another one at the server by the time the app is opened again:
     *  never joined, whichever way the server answers. */
    private fun changedMeanwhile(size: Int, answer: (Int) -> MockResponse) {
        failedPartWay("s1", recordOf(sound))
        val now = ByteArray(size) { (it * 11 + 3).toByte() }
        files["s1"] = now
        answerFor = { id, from -> if (id == "s1") answer(from) else null }
        val engine = openedAndSwept()
        run { engine.retryFailed() }
        until("came") { catalogue.has("s1") && !engine.state.value.busy }
        assertEquals("the rest was asked for, of that copy only", 50_000 to "\"one\"", requestsFor("s1").first())
        assertArrayEquals("the new song, whole", now, catalogue.fileOf("s1")!!.readBytes())
        assertEquals(size.toLong(), catalogue.entry("s1")!!.bytes)
        assertTrue(catalogue.dir.listFiles()!!.none { SongFetch.stemOfPart(it.name) == "s1" })
    }

    @Test
    fun aFailedSongReplacedWithOneOfAnotherTagIsFetchedWholeAfterARestart() = changedMeanwhile(200_000) { tagged("s1", 0, "\"two\"") }

    @Test
    fun aFailedSongReplacedWithOneOfAnotherLengthIsFetchedWholeAfterARestart() = changedMeanwhile(260_000) { tagged("s1", 0, "\"two\"") }

    @Test
    fun aServerThatSendsTheRestOfAnotherCopyIsNotBelievedAfterARestart() {
        // (Its condition ignored: the rest of the new copy is sent, under the new copy's tag.)
        changedMeanwhile(200_000) { from -> tagged("s1", from, "\"two\"") }
    }

    @Test
    fun aServerThatSendsTheRestOfALongerCopyIsNotBelievedAfterARestart() {
        // (And one that says the old tag of a file that has another length.)
        changedMeanwhile(260_000) { from -> tagged("s1", from, "\"one\"") }
    }

    @Test
    fun aPartWithoutARecordThatFitsItIsNotCarriedOnAfterARestart() {
        val records = listOf(
            null, // none beside it
            "{", // one that can't be read
            recordOf(sound.copy(etag = "")), // nothing the server can be asked about
            recordOf(sound.copy(etag = "", modified = "Mon, 23 Nov 2026 07:57:08 GMT", date = "Mon, 23 Nov 2026 07:57:09 GMT")), // a date too close to vouch
            recordOf(sound.copy(synced = 0)), // nothing of it known to be on the disk
            recordOf(sound.copy(total = 50_000)), // of a song no longer than the part
        )
        val songs = records.mapIndexed { n, record -> failedPartWay("s${n + 1}", record) }
        val engine = openedAndSwept()
        // (No use to its next try, so nothing to keep; the song is listed and tried as before.)
        for (song in songs) assertFalse("${song.id}: swept at the start", partFile(song.id).exists() || metaFile(song.id).exists())
        assertEquals(songs.map { it.id }.toSet(), engine.state.value.failed.map { it.song.id }.toSet())
        run { engine.retryFailed() }
        until("all came") { songs.all { catalogue.has(it.id) } && !engine.state.value.busy }
        for (song in songs) {
            assertEquals(song.id, listOf(0 to null), requestsFor(song.id))
            assertArrayEquals(song.id, files[song.id], catalogue.fileOf(song.id)!!.readBytes())
        }
    }

    @Test
    fun ofASongListedAsFailedOnlyWhatCanBeCarriedOnIsKeptAtTheStart() {
        failedPartWay("s1", recordOf(sound))
        // The same song asked for in MP3 quality, cut short: a conversion has no record.
        val converted = File(catalogue.dir, SongFetch.partName("s1.mp3")).apply { writeBytes(ByteArray(30_000)) }
        // One that is only ever a conversion, and a record whose part is gone.
        failedPartWay("s2", null)
        catalogue.failed(Failed(song("s3"), "The server refused it (HTTP 404).", network = false))
        metaFile("s3").writeText(recordOf(sound))
        openedAndSwept()
        assertTrue("kept, both of them", partFile("s1").length() == 50_000L && metaFile("s1").exists())
        for (file in listOf(converted, partFile("s2"), metaFile("s3"))) assertFalse(file.name, file.exists())
    }

    @Test
    fun removingASongListedAsFailedTakesItsPartAfterARestart() {
        failedPartWay("s1", recordOf(sound))
        failedPartWay("s2", recordOf(sound))
        val engine = openedAndSwept()
        assertTrue("kept at the start", partFile("s1").exists() && metaFile("s1").exists() && partFile("s2").exists())
        var done: Boolean? = null
        engine.remove(listOf("s1")) { done = it }
        until("removed") { done != null }
        assertEquals(true, done)
        assertFalse(partFile("s1").exists() || metaFile("s1").exists())
        assertEquals(listOf("s2"), engine.state.value.failed.map { it.song.id })
        assertTrue("the other one's stays", partFile("s2").exists() && metaFile("s2").exists())
        assertTrue(run { engine.removeAll() })
        assertFalse(partFile("s2").exists() || metaFile("s2").exists())
        assertTrue(engine.state.value.failed.isEmpty())
    }

    @Test
    fun onlyThePartOfASongListedAsFailedIsSparedAtTheStart() {
        failedPartWay("s1", recordOf(sound))
        // Nobody's: the part of a song neither asked for nor listed, and a whole file with no
        // mark, the listed song's too.
        partFile("s2").writeBytes(ByteArray(5_000))
        metaFile("s2").writeText(recordOf(sound))
        val whole = listOf("s1.flac", "s1.r.flac", "s2.flac").map { File(catalogue.dir, it).apply { writeBytes(ByteArray(9_000)) } }
        openedAndSwept()
        assertTrue("kept", partFile("s1").exists() && metaFile("s1").exists())
        assertFalse("swept", partFile("s2").exists() || metaFile("s2").exists())
        for (file in whole) assertFalse(file.name, file.exists())
    }

    @Test
    fun theKeptPartOfASongListedAsFailedCountsInTheRoomTaken() {
        failedPartWay("s1", recordOf(sound))
        val engine = openedAndSwept()
        run { engine.download(listOf(song("s2"))) }
        until("downloaded") { catalogue.has("s2") && !engine.state.value.busy }
        val all = catalogue.dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        until("measured") { engine.state.value.occupied == all }
        assertEquals("what the person is told", all, engine.state.value.bytes)
        assertTrue("$all", all >= 200_000L + 50_000L)
    }

    private companion object {
        /** How long another thread is given to do what a test waits for before it is taken
         *  never to happen: nothing here is ordered by time, so this only ends a test that
         *  has already failed. */
        const val WAIT_MINUTES = 2L

        /** How long the server holds an answer at a gate the test never opens (each test
         *  opens them all as it ends). */
        const val HELD_MINUTES = 10L
    }
}
