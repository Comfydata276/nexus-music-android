package org.medianexus.music

import android.content.Context
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.medianexus.music.net.Http
import org.medianexus.music.net.OfflineSwitch
import org.medianexus.music.playback.Callers
import org.medianexus.music.playback.DebugHosts
import org.medianexus.music.playback.KnownHosts
import org.medianexus.music.playback.PlayerConnection
import org.medianexus.music.playback.QueueSaver
import org.medianexus.music.store.KeystoreBox
import org.medianexus.music.store.SettingsStore
import org.medianexus.music.store.accountDirs

/**
 * The long-lived objects, built once when the process starts and handed to whatever needs
 * them. Screens and the playback service both take what they need from here; nothing here
 * belongs to a screen.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class Graph(
    context: Context,
    /** What seals what sign-in leaves on the phone: the Android Keystore, except in a test of
     *  a start from it (the test runner has no Keystore). */
    passwordBox: org.medianexus.music.store.SecretBox = KeystoreBox(),
) {
    private val app: Context = context.applicationContext

    /** The app's words, for what is said from outside a screen (a toast after a question). */
    val resources: android.content.res.Resources get() = app.resources

    /** Work that outlives any screen. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val http = Http.client(
        userAgent = "NexusMusic/${BuildConfig.VERSION_NAME} (Android)",
        // Android 17's local-network permission, judged at the address before any socket opens;
        // the music server's address found inside without it is told to the machine (6.4).
        dns = org.medianexus.music.net.LocalDns(held = { LocalAccess.grantedIn(app) }, blocked = { host -> musicBlocked(host) }),
    )

    /** The music server's name led only inside the house and the permission is not held: said
     *  to the machine for the login in use (`MusicLooked`), so its words and its question show. */
    private fun musicBlocked(host: String) {
        val now = session.state.value as? SessionState.SignedIn ?: return
        if (!host.equals(now.api.server.toHttpUrlOrNull()?.host, ignoreCase = true)) return
        val pass = now.api.login.pass
        nexus?.musicLooked(true, false, pass.handed.count, pass.generation)
    }

    /** What the last screen left for one made in its place while the app runs on. */
    val screenPutAway = org.medianexus.music.ui.shell.Navigator.PutAway()

    val notices = Notices()

    /** What the player has met, for Settings to show and share (see [Diagnostics]). */
    val diagnostics = Diagnostics(File(context.filesDir, "diagnostics.txt"), scope, Dispatchers.IO)
    private val folders = org.medianexus.music.nexus.Folders(File(context.filesDir, "accounts/carried.json"))

    internal val recording = org.medianexus.music.nexus.NexusRecording(context.noBackupFilesDir, recapEnabled = true)


    /** Who may connect to the player and read covers: this app, callers Android trusts with
     *  media, and the known hosts of media apps (Google's list; see `KnownHosts`). Made when
     *  first asked: the screens never need it. */
    val callers: Callers by lazy {
        val listed = context.resources.getXml(R.xml.allowed_media_browser_callers).use { KnownHosts.parse(it) }
        Callers(context, listed, DebugHosts::listed)
    }

    /** Read here, at start-up, because the first frame needs the theme. The file is small. */
    val settings: SettingsStore = SettingsStore.open(
        File(context.filesDir, "settings.json"), scope, Dispatchers.IO, folders::test1ClearedLegacySignIn,
    ).also { store ->
        // Enable linking at every live-app start, including over a saved false value.
        // The cutover still needs a verified capable server and its durable checkpoint.
        if (BuildConfig.NEXUS_LIVE) store.enableDeviceSharing()
    }

    /** The apps the person has been asked about, and has allowed, to control playback
     *  (see [org.medianexus.music.playback.ControlApps]). Made when first asked. */
    val controlApps: org.medianexus.music.playback.ControlApps by lazy {
        org.medianexus.music.playback.ControlApps(callers, settings, note = { text, now -> diagnostics.note(text, now) })
    }

    /** A tap, with the account it was made under; or a mark in the queue, for whoever
     *  waits until everything tapped before it has been carried out. */
    private class Tapped(val did: org.medianexus.music.sync.Chosen.Did?, val account: String, val reached: kotlinx.coroutines.CompletableDeferred<Unit>? = null)

    private val chosen = kotlinx.coroutines.channels.Channel<Tapped>(kotlinx.coroutines.channels.Channel.UNLIMITED)

    /**
     * The person changed one of the choices that are shared between devices (a pin, a
     * list's shuffle or sort, the theme), on a screen or with the player. It is made off the
     * main thread, in the order it was asked for, and **is on the disk before it shows as
     * made** (`sync/Chosen.kt`: if it is something shared, the shared core keeps it as the
     * change, for the account's other devices). If it couldn't be saved it isn't made, and
     * the person is told as for any setting that couldn't be saved.
     */
    fun choose(did: org.medianexus.music.sync.Chosen.Did) {
        // **Under the account signed in at this moment**: by the time its turn comes
        // another may have been taken on, and it is not that account's choice.
        chosen.trySend(Tapped(did, (session.state.value as? SessionState.SignedIn)?.account?.key.orEmpty()))
    }

    /** A browse choice returns its folder only after the order has had its turn on disk. */
    internal suspend fun chooseAndWait(did: org.medianexus.music.sync.Chosen.Did.Sort, owner: AccountGraph) {
        if (accounts.state.value !== owner) return
        val reached = kotlinx.coroutines.CompletableDeferred<Unit>()
        chosen.send(Tapped(did, owner.account.key, reached))
        reached.await()
    }

    /** Waits until everything tapped so far has been carried out (an account is not taken
     *  on with the one before's taps still on their way). */
    private suspend fun choicesSettled() {
        val reached = kotlinx.coroutines.CompletableDeferred<Unit>()
        chosen.trySend(Tapped(null, "", reached))
        reached.await()
    }

    /** The shared choices in the settings are made `account`'s (see sync/Belongs.kt): what
     *  was chosen under another account is put away with it first. False if that couldn't
     *  be done: then they are still the other account's, and this one is not signed in. */
    private val takeOn: suspend (String) -> Boolean = { account ->
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            choicesSettled()
            val before = settings.value
            val legacy = folders.legacyKey(before.server, before.username)
            org.medianexus.music.sync.Belongs.takeOn(
                settings, account, { key -> accountDirs(context.filesDir, context.cacheDir, key).data },
                legacyChoices = legacy?.let { it to File(context.filesDir, "accounts/.$it.in-step.json") },
            ) { diagnostics.note(it) }
        }
    }

    val offline = OfflineSwitch(settings.value.offline)

    /** What the Nexus server's part of the app keeps where secrets are kept (nexus/Kept.kt). */
    val nexusKept = org.medianexus.music.nexus.NexusKept(signInFile(context), File(context.noBackupFilesDir, "nexus-device.sealed"), passwordBox)

    val session: Session = Session(
        settings = settings,
        kept = nexusKept,
        folders = folders,
        http = http,
        offline = offline,
        dirsFor = { key -> accountDirs(context.filesDir, context.cacheDir, key) },
        notices = notices,
        scope = scope,
        io = Dispatchers.IO,
        takeOn = { key -> takeOn(key) },
        // 6.4, for the music server the backend hands over: judged as its own address, and told
        // to the shared core's machine.
        look = { address -> localForTests?.let { it.inside to it.permission } ?: localAccess.lookAt(address) },
        looked = { inside, permission, count, generation -> nexus?.musicLooked(inside, permission, count, generation) },
        mayBeWhy = { address -> localAccess.mayBeWhyStrictly(address) },
        // The shared core's rule for a refused music login (nexus::client): told the number.
        refusedLogin = { count, generation -> nexus?.musicRefused(count, generation) },
        carriesOver = { address, user, music -> music.carriesOver(address, user) },
    )

    /** The one writer of saved queues: it outlives the playback service and any account,
     *  so the last snapshot either hands it is still written. */
    val queueSaver = QueueSaver(scope, Dispatchers.IO)

    /** The phone's network, as Android reports it and as it changes (see [NetworkWatch]). */
    val network = org.medianexus.music.net.NetworkWatch(app, followDefaultRoute = true)

    /** What songs are streamed as: the one place the streaming limit is read (see
     *  [org.medianexus.music.playback.StreamQuality]). */
    val quality = org.medianexus.music.playback.StreamQuality(
        settings.state, network.state,
        unmeteredNow = network::unmeteredNow,
    )

    /** The unmetered network downloads are bound to while "Download on Wi-Fi only" is on
     *  (see [org.medianexus.music.net.UnmeteredNetwork]). */
    val unmetered = org.medianexus.music.net.UnmeteredNetwork(app, http) { diagnostics.note(it) }

    /** Media3's database: the kept songs' index and each account's list of downloads. */
    val database: androidx.media3.database.DatabaseProvider by lazy { databaseFor(app) }

    /**
     * Whether the server can be reached (see [ServerWatch]): noticed from every request the
     * account's client makes, asked again every 15 seconds while it can't be, and on its
     * return what was held back is sent and what was waiting carries on.
     */
    val watch: ServerWatch = ServerWatch(
        scope,
        ping = { accounts.state.value?.api?.ping(quiet = true) },
        // The first ask after start-up is given a few seconds, not the half minute a request
        // may take: on a link that swallows everything, the car must not wait that long to
        // be shown what is on the phone. (Its answer, if it comes later, is still heard.)
        firstGivesUpAfter = FIRST_ASK_MILLIS,
        cameOnline = { caughtUp(back = true) },
        // **A refusal by the music server never signs anyone out** (the backend design's 6.3):
        // the client set that login aside the moment it was refused and told the shared core's
        // rule, which renews it in the background. What is on the phone plays meanwhile.
        signInGone = {},
        caughtUp = { caughtUp(back = false) },
        // Not a server on the home network while the app isn't allowed to reach it: it can't
        // answer, so asking is for nothing. Allowed, asking resumes (see localAccess.allowed).
        mayAsk = { !localAccess.certain.value },
        wanted = ::wantsToKnow,
        setAside = { accounts.state.value?.api?.login?.isRefused == true },
    )

    internal val liveUseState = if (BuildConfig.NEXUS_LIVE) org.medianexus.music.nexus.LiveUseState() else null
    internal val liveForeground = liveUseState?.let { org.medianexus.music.nexus.LiveForeground(it) }

    /** Recording, the updater and one-host linking sample the same Android Auto observer. */
    internal val car = org.medianexus.music.playback.CarPresence(unread = { diagnostics.note("Android Auto: whether the phone is in the car could not be read, though it was before") })

    /** What happened between the phone and a car, kept across restarts for the Diagnostics
     *  export (P77; see [org.medianexus.music.playback.CarRecord]). */
    internal val carLog = org.medianexus.music.playback.CarLog(File(context.filesDir, "car-record.json"))
        .also { log -> org.medianexus.music.net.MusicCalls.onFirstProof = { log.proof(it) } }

    /** The signed-in account's refused moves, kept in its own folder (P43 item 3, C36). Written
     *  off the link's worker, in order. */
    internal val linkRefusals = org.medianexus.music.nexus.LinkRefusals(
        { key -> accountDirs(context.filesDir, context.cacheDir, key).data },
        write = java.util.concurrent.Executors.newSingleThreadExecutor { work -> Thread(work, "link-refusals").apply { isDaemon = true } }::execute,
        failed = { diagnostics.note(org.medianexus.music.nexus.LinkRefusals.WRITE_FAILED_NOTE) },
    )

    /** Where core's machine for a Jam this person joins is kept. **Only in a build that asks for it**
     *  (`-PnexusJamGuest=true`), until all of joining a Jam is accepted: without it there is no
     *  machine, no thread, no line, and nothing of a Jam to open or to see. */
    internal val jamDesk = if (!BuildConfig.NEXUS_JAM_GUEST) null else {
        val http = lazy { org.medianexus.music.nexus.jamHttp() }
        org.medianexus.music.jam.JamDesk(
            { what, heard -> org.medianexus.music.nexus.JamLine(http.value, what, heard) },
            pauseOwn = ::pauseForJam,
            changing = { org.medianexus.music.update.InstallGate.app.locked(it) },
        )
    }

    /** This phone's own player pauses as a Jam begins. The link is told first: a followed computer
     *  goes on by itself, and no press is for it. */
    internal fun pauseForJam(done: () -> Unit) {
        scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            phoneLink?.jamChanged()
            player.pauseOwn(done)
        }
    }
    internal val jams = jamDesk?.let { org.medianexus.music.jam.JamSide(it.link) } ?: org.medianexus.music.jam.JamSide()

    /** Text from another app that may have a Jam's link in it (core finds it): for the Join page. */
    internal fun jamOffered(text: String) {
        if (jamDesk != null) scope.launch { jams.offer(org.medianexus.music.core.Core.jamLink(text)) }
    }

    internal val phoneLink: org.medianexus.music.nexus.PhoneLink? = liveForeground?.let {
        org.medianexus.music.nexus.PhoneLink(
            scope,
            // One-host mode: the removed "Link my devices" preference is not consulted; wanted
            // whenever not Offline (design D2 5.6).
            wanted = { (BuildConfig.NEXUS_ONE_HOST || settings.value.linkMyDevices) && !settings.value.offline },
            oneHost = BuildConfig.NEXUS_ONE_HOST,
            speak = { words -> toasts.show(words) },
            find = { ids -> accounts.state.value?.linkedSongs(ids).orEmpty() },
            knowsPlaylist = { id -> accounts.state.value?.knowsPlaylist(id) == true },
            noteFallback = { diagnostics.note(LINK_FALLBACK_NOTE) },
            inJam = { jams.joined != null },
            noteContract = { clause -> diagnostics.note("Link: the app's report broke the port's contract ($clause)") },
            // (The account whose turn made it, by its folder: written there whoever is signed in.)
            refused = { line, person -> linkRefusals.record(line, person?.let(folders::of)) },
            heldBack = { diagnostics.note(org.medianexus.music.nexus.PhoneLink.HELD_NOTE) },
            heldTransportWords = { name ->
                when {
                    name == null -> context.getString(R.string.host_transport_changed)
                    name.isEmpty() -> context.getString(R.string.host_transport_reconnecting)
                    else -> context.getString(R.string.host_transport_reconnecting_to, name)
                }
            },
            car = { car.state.value.takeIf { BuildConfig.NEXUS_ONE_HOST } },
            speakTakeEnd = { words -> toasts.showTakeEnd(words) },
            playsHere = { toasts.playsHere() },
            onLikeHint = { ids, all -> accounts.state.value?.keepingUp?.likeHintReceived(ids, all) },
            onLikeLineLost = { accounts.state.value?.keepingUp?.likeLineLost() },
            onPlaylistHint = { ids, all -> accounts.state.value?.keepingUp?.playlistHintReceived(ids, all) },
        )
    }

    /** The visible activity can move the followed device by one hardware volume step. */
    internal var adjustFollowedVolume: ((direction: Int, repeat: Boolean) -> Boolean)? = null

    @Volatile private var playingWithoutLive = false

    /** The playback service's existing state write. Connection work observes it off the player. */
    var playing: Boolean
        get() = liveUseState?.current?.playing ?: playingWithoutLive
        set(value) {
            val observed = liveUseState
            if (observed == null) {
                playingWithoutLive = value
                recording.diagnostics.playing(value)
            } else {
                observed.setPlaying(value)
            }
        }

    /**
     * Whether anything wants to know, now, that the server is back: the app's screens in
     * front, something playing or meant to be, a car browsing the library, downloads waiting,
     * or changes held for the server. With none of those, an out-of-reach server is not asked after (see ServerWatch).
     */
    private fun wantsToKnow(): Boolean {
        if (org.medianexus.music.downloads.DownloadKeeper.visible || playing) return true
        // A car browsing the library, with the phone perhaps in a pocket (P73).
        if (browsing.now()) return true
        val account = accounts.state.value ?: return false
        return account.held.waiting.value > 0 || account.downloads?.state?.value?.busy == true
    }

    /** The library's browsers browsing now (a car's screen): see [wantsToKnow]. */
    internal val browsing = org.medianexus.music.playback.Browsing()

    /** Whether the app's screens are in front: the activity says, as it starts and stops.
     *  What only matters to someone looking (the look, every quarter of a minute, at what
     *  the person's other devices have changed) runs while this is true and not otherwise. */
    val front = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** Paused activities and a locked display cannot admit a Requests or stats read. */
    val resumed = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** Monotonic resume counter bumped strictly after any background hide finishes, so a visible
     *  stats page restores even when no recomposition ran between pause and resume (R-PS5F S1). */
    val resumeCount = kotlinx.coroutines.flow.MutableStateFlow(0L)

    internal fun interactive(): Boolean = app.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true

    internal val requestsRouter = org.medianexus.music.requests.RequestsRouter(resumed, ::interactive)

    internal val requestsUpgrade = org.medianexus.music.requests.RequestsUpgrade(
        context.filesDir, context.cacheDir, context.noBackupFilesDir,
    )

    /** What belongs to whoever is signed in: their library, covers, likes, downloads and
     *  queue. */
    val accounts = Accounts(session, scope) { signedIn ->
        // (The pins, each list's choices and the theme in the settings are this account's
        // by now: the session takes an account on before it says anyone is signed in, at a
        // typed sign-in and at a start from the saved password alike, and signs nobody in
        // if that can't be done. See [takeOn] and sync/Belongs.kt.)
        AccountGraph(
            signedIn.account, signedIn.api,
            wiring = AccountWiring(
                settings = settings.state,
                reach = watch.state,
                suspect = { watch.check() },
                downloads = { account -> downloadsFor(context.applicationContext, account) },
                note = { diagnostics.note(it) },
                network = network.state,
                inUse = { org.medianexus.music.downloads.DownloadKeeper.visible || playing },
                settingsStore = settings,
                front = front,
                requests = requestsRouter,
                quality = quality,
                cacheDatabase = database,
                recap = recording.actions(signedIn.account.nexusPerson),
                onLikeSettled = { id -> if (!settings.value.offline) phoneLink?.likeSettled(id) },
                onPlaylistSettled = { id -> if (!settings.value.offline) phoneLink?.playlistSettled(id) },
                playingPlaylist = { player.from.value.source.takeIf { it.startsWith("playlist:") } },
            ).also { wiring ->
                nexus?.let { driver ->
                    wiring.sharing = SharingWiring(
                        driver,
                        recording,
                        queueSaver,
                        current = { (session.state.value as? SessionState.SignedIn)?.api === signedIn.api },
                        mayPublish = {
                            phoneLink?.takeIf { (BuildConfig.NEXUS_ONE_HOST || settings.value.linkMyDevices) && !it.inCar }
                                ?.state?.value?.route?.steering != true
                        },
                    )
                }
            },
        )
    }

    /** The Nexus server's part of the app (`nexus/Nexus.kt`: the shared core's machine,
     *  driven): null until the app has started ([started]); made then, off the main thread,
     *  with everything of its own. Null too if it could not be made. */
    @Volatile var nexus: org.medianexus.music.nexus.Nexus? = null
        private set

    /**
     * The app has started (`App.onCreate`, once `App.graph` is assigned): **only now is the
     * Nexus server's part made and started**, off the main thread, after the app is already
     * usable (the backend design's 6.1). Nothing a cold start, the car or downloads go through
     * waits for it: the account was published from what sign-in left before it exists.
     */
    fun started() {
        if (!startedOnce.compareAndSet(false, true)) return
        // The updater: made, told how things stand, then it checks (off the main thread).
        if (BuildConfig.NEXUS_UPDATER) scope.launch {
            val made = try {
                org.medianexus.music.update.Updates.make(app, this@Graph, car)
            } catch (e: Exception) {
                diagnostics.note("Update: the updater couldn't be made (${e.javaClass.simpleName})")
                null
            } ?: return@launch
            updates = made
            org.medianexus.music.update.Updates.follow(this@Graph, made, car)
        }
        scope.launch(Dispatchers.IO) {
            try {
                makeNexus()
            } catch (e: Exception) {
                diagnostics.note("the Nexus server's part of the app couldn't be started: ${e.javaClass.simpleName}")
                // (Nobody is published without it: the car and downloads are not left waiting.)
                session.started()
            } catch (e: LinkageError) {
                diagnostics.note("the Nexus server's part of the app couldn't be started: ${e.javaClass.simpleName}")
                session.started()
            }
        }
    }

    private val startedOnce = java.util.concurrent.atomic.AtomicBoolean()

    private fun makeNexus() {
        val made = org.medianexus.music.nexus.Nexus(
            kept = nexusKept,
            side = object : org.medianexus.music.nexus.Nexus.Side {
                override fun handLogin(music: org.medianexus.music.nexus.KeptMusic, account: org.medianexus.music.nexus.KeptAccount?, generation: String) = session.handed(music, account, generation)
                override fun restored(music: org.medianexus.music.nexus.KeptMusic, account: org.medianexus.music.nexus.KeptAccount, generation: String) = session.restoredFrom(music, account, generation)
                override fun started() = session.started()
                override fun notKept() = session.notKept()
                override fun refused(count: String, generation: String) = session.refused(count, generation)
                override fun checkMusic(count: String, generation: String, done: (String) -> Unit) {
                    scope.launch(Dispatchers.IO) {
                        val account = accounts.state.value
                        var asked = true
                        val outcome = account?.api?.checkLogin(count, generation) { asked = false }
                        if (account != null && accounts.state.value === account) watch.musicChecked(ServerWatch.checked(outcome, asked))
                        done(outcome ?: "no_answer")
                    }
                }
                override fun signOutPressed() = this@Graph.signOutPressed()
                override fun musicForgotten(account: org.medianexus.music.nexus.KeptAccount?, leaveOffline: Boolean) {
                    session.forgotten(leaveOffline, account) { accounts.state.first { it == null } }
                }
                override fun passwordResult(words: String) = toasts.show(words)
                override fun noLogin() {
                    session.noLogin()
                }
                override fun inside(host: String): Boolean? = localForTests?.inside ?: localAccess.insideNow(host)
                override val permission: Boolean? get() = localForTests?.permission ?: localAccess.permissionNow
            },
            userAgent = "NexusMusic/${BuildConfig.VERSION_NAME} (Android)",
            appVersion = BuildConfig.VERSION_NAME.substringBefore('-'),
            deviceName = settings.value.deviceName.ifBlank { deviceName(app) },
            phoneLink = phoneLink,
            offlineNow = { settings.value.offline },
            recording = recording,
            sharingUse = { scope -> accounts.state.value?.sharingEnabled(scope) == true },
            sharingWaiting = { scope -> accounts.state.value?.sharingWaiting(scope) == true },
            sharingFetch = { fetch -> accounts.state.value?.fetchSharing(fetch) == true },
            // P80 N2 (C61 L2): a done delete's account's history goes: in hand if that account is
            // in hand (its folder carried over from before the backend or not), else from its own
            // folder on disk; never what is in hand for another account.
            clearRecentlyPlayed = { owner ->
                val person = owner.person
                val cleaned = when (val erased = person?.let { session.eraseHistoryOf(it).await() }) {
                    Session.HistoryErase.InHand -> accounts.state.value?.clearRecentlyPlayed(owner) ?: false
                    is Session.HistoryErase.Erased -> erased.ok
                    null -> true
                }
                // (Its own words, beside the delete's: the server's history went either way.)
                if (!cleaned) toasts.show(org.medianexus.music.nexus.StatsWords.PHONE_NOT_CLEARED, acrossAccounts = true)
            },
            // P80 closing round (C3): a delete's end is said to that person even if the account
            // changes (signed out) before it is painted.
            sayListening = { words -> toasts.show(words, acrossAccounts = true) },
            // Held-history results belong to the Nexus person who answered: shown even when the
            // music login is absent or still checking, survive the music login arriving for that
            // same person, and drop immediately on sign-out or person switch.
            sayHeld = { words, person -> toasts.showForPerson(words, person) },
            noteLocal = { line -> diagnostics.note(line) },
            peerPauseChanged = { updates?.peerPauseChanged() },
            awake = android.os.SystemClock::uptimeMillis,
            statsSignedIn = { signedIn ->
                scope.launch {
                    if (resumed.value && interactive()) nexus?.listening?.prefetch(signedIn)
                }
            },
            liveUse = liveUseState?.let { state ->
                {
                    val use = state.current
                    org.medianexus.music.nexus.LiveUse(
                        use.foreground, use.playing, BuildConfig.NEXUS_ONE_HOST || settings.value.linkMyDevices,
                        network.defaultRoute.value, network.state.value.connected, localAccess.permissionNow,
                        oneHost = BuildConfig.NEXUS_ONE_HOST, holding = use.holding,
                    )
                }
            },
        )
        nexus = made
        network.watchDefaultRoute(scope, made::liveRouteChanged)
        made.start()
        scope.launch {
            made.requestsScope.map { it?.person }.distinctUntilChanged().collect { toasts.accountChanged() }
        }
        // Whose Jam machine it is: another session's is another. Its name box begins with the
        // account's name.
        jamDesk?.let { desk ->
            scope.launch {
                made.appSession.map { it?.copy(checking = false) }.distinctUntilChanged()
                    .distinctUntilChanged { a, b -> if (a == null || b == null) a === b else a.scope.sameSession(b.scope) }
                    .collect { session -> desk.account(session?.name) }
            }
            // What it does about these is its own business: how long a place is kept with nobody
            // looking, and when a line is tried again.
            scope.launch { front.collect { desk.sight(it) } }
            scope.launch { network.state.map { it.connected }.distinctUntilChanged().collect { desk.network(it) } }
            scope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) { sounding.collect { desk.sounds(it) } }
        }
        if (liveUseState != null) {
            scope.launch {
                val link = if (BuildConfig.NEXUS_ONE_HOST) kotlinx.coroutines.flow.flowOf(true)
                    else settings.state.map { it.linkMyDevices }.distinctUntilChanged()
                combine(liveUseState.snapshots, link) { use, linked ->
                    use to linked
                }.distinctUntilChanged().collect {
                    made.liveUseChanged()
                }
            }
            scope.launch { accounts.state.collect { made.sharingWaitingChanged() } }
        }
        scope.launch {
            if (!requestsUpgrade.run()) diagnostics.note("Earlier Requests cleanup will be retried.")
        }
        scope.launch { requestsRouter.follow(made) }
        // The account whose verified session found Requests available is remembered, for its
        // entry on a later run while the server is still being checked; switched off, forgotten
        // (P43, C34 point 5). Keyed on the session without `checking` (P39, M3).
        scope.launch {
            combine(made.appSession.map { it?.copy(checking = false) }.distinctUntilChanged(), requestsRouter.access, accounts.state) { session, access, account ->
                val now = settings.state.value
                val next = org.medianexus.music.requests.RequestsKept.remembered(
                    session, account?.account?.nexusPerson, account?.account?.key, now.offline, access, now.requestsAccount)
                if (next != now.requestsAccount) settings.update { it.copy(requestsAccount = next) }
            }.collect {}
        }
        // The record of refused moves is the signed-in account's own, read from its folder; none
        // signed out (P43 item 3, C36 M1).
        scope.launch(Dispatchers.IO) { accounts.state.map { it?.account?.key }.distinctUntilChanged().collect(linkRefusals::account) }
        // P95: core's notice about the music sign-in, as a toast once for each set of words (C80).
        scope.launch {
            var told: String? = null
            kotlinx.coroutines.flow.combine(made.shown.map { it?.music to (it?.musicNeedsAttention == true) }, front, car.state.map { it.connected }) { (words, on), front, car -> Triple(on, words, front && !car) }
                .distinctUntilChanged().collect { (on, words, seen) ->
                    if (MusicNotice.due(on, words, seen, told)) toasts.show(words!!)
                    told = MusicNotice.told(on, words, seen, told)
                }
        }
        // Keep the process available while the Nexus sign-in completes.
        scope.launch {
            var held: org.medianexus.music.requests.SignInService.Hold? = null
            made.shown.map { it?.signIn?.state == "working" }.distinctUntilChanged().collect { working ->
                if (working && held == null) held = org.medianexus.music.requests.SignInService.hold(app)
                if (!working) {
                    held?.release?.invoke()
                    held = null
                }
            }
        }
    }

    /** P95: "Try again" while the music sign-in is refused: core's check now if its limit allows (C80); if not, said so. */
    fun checkMusicNow() {
        if (settings.value.offline) return toasts.show(app.getString(R.string.offline_mode_on))
        nexus?.checkMusicNow { sent -> if (!sent) toasts.show(app.getString(R.string.music_just_checked)) }
    }

    val toasts = Toasts(
        account = { (session.state.value as? SessionState.SignedIn)?.account?.key },
        person = ::currentNexusPerson,
        onNotice = { recording.diagnostics.note(org.medianexus.music.nexus.DiagnosticNote.APP_MESSAGE) },
    )

    /** H1: where the question about a held listening history stands on the screen, while the app's
     *  process lives. */
    internal val heldPlace = org.medianexus.music.ui.held.HeldPlace()
    /** RECAP-A1: the yearly recap notice's one opening by itself, per account and life, this run. */
    internal val recapOffer = org.medianexus.music.ui.settings.RecapOffer()

    /** What the server last said in refusing something asked from the car (see [Refusals]). */
    val refusals = Refusals()

    /** The sleep timer: the app's, not a screen's, so it carries on with the screens closed
     *  (see SleepTimer); the playback service pauses the music when it says. */
    val sleep = org.medianexus.music.playback.SleepTimer(scope)

    /** The player's part in Sign out: the music here stops the moment Sign out is tapped, and
     *  nothing starts again until the next account (brief P34, R4 and R5). Set by the player's
     *  service while it is running; called on any thread. */
    @Volatile var stopForSignOut: (() -> Unit)? = null

    /** When Sign out was tapped, and who was signed in then (review of P34, 7): read by the
     *  player's service whether or not it was running at the tap. */
    @Volatile private var signOutTapped: Pair<Long, SessionState>? = null
    @Volatile private var signOutNexus: Pair<Long, org.medianexus.music.nexus.AppScope>? = null

    private fun currentNexusPerson(): String? {
        val scope = nexus?.requestsScope?.value ?: return null
        val (at, who) = signOutNexus ?: return scope.person
        if (scope.sameSession(who) && android.os.SystemClock.elapsedRealtime() - at < SIGN_OUT_HOLDS_MS) return null
        return scope.person
    }

    /** Sign out was tapped and has not finished: nothing may start. It lifts when who is signed
     *  in changes, and in any case after [SIGN_OUT_HOLDS_MS], so a sign-out that never
     *  completes cannot leave Play refused for good. */
    /** Sign out was tapped (both modes): nothing of the account is sent from now, its music
     *  stops at once if the player is running, and nothing starts until it has gone. */
    fun signOutPressed() {
        // Signing out is a choice about where sound should be: nowhere (rule D).
        org.medianexus.music.playback.Choices.chooseWhere()
        val now = android.os.SystemClock.elapsedRealtime()
        signOutTapped = now to session.state.value
        signOutNexus = nexus?.requestsScope?.value?.let { now to it }
        session.fenceMusicForSignOut()
        stopForSignOut?.invoke()
        jamDesk?.signOut()
        toasts.accountChanged()
    }

    fun signingOut(): Boolean {
        val (at, who) = signOutTapped ?: return false
        return session.state.value === who && android.os.SystemClock.elapsedRealtime() - at < SIGN_OUT_HOLDS_MS
    }

    /** Whether a server on the home network can be reached (Android 17's permission). */
    val localAccess: LocalAccess = LocalAccess(context.applicationContext, session, settings, scope, network.state.map { it.vpn })

    private val reconnectCount = kotlinx.coroutines.flow.MutableStateFlow(0)

    /**
     * Goes up whenever whatever failed for want of a connection is worth trying again: the
     * server answers again after it couldn't be reached, the phone has a network again, or
     * it has just been allowed to reach the home network. Pages that failed load again, and
     * covers that failed are asked for again, without anyone doing anything.
     */
    val reconnects: kotlinx.coroutines.flow.StateFlow<Int> = reconnectCount

    private fun reached(ok: Boolean) {
        localAccess.reached(ok)
        watch.reached(ok)
    }

    /**
     * While the server couldn't be reached last time it was asked, asks it again (a ping).
     * The watch does so every 15 seconds by itself; this is the screens coming to the front.
     */
    fun checkIfDown() {
        watch.nudge()
        // (The Nexus server too: an unverified session asks at once, P35.)
        nexus?.cameToFront()
    }

    /**
     * The server answers again after being out of reach (`back`), or offline mode has been
     * switched off and the server found there (see [ServerWatch]): what was held back is
     * sent, and said once when it has been; downloads that failed for want of it are tried
     * again; downloaded playlists are topped up; pages and covers that failed ask again.
     */
    private fun caughtUp(back: Boolean) {
        reconnected()
        // As Windows says it, when it was out of reach; not after offline mode is switched off
        // by hand, which says nothing (the switch was in the person's own hand).
        val said = back && !settings.value.offline
        if (said) toasts.show(app.getString(R.string.back_online))
        val account = accounts.state.value ?: return
        account.scope.launch {
            account.flush()
            val sent = account.acceptedToSay()
            // Said once. (A toast takes the place of one still showing, so after "Back online"
            // it says both.)
            if (sent > 0) toasts.show(app.resources.getQuantityString(if (said) R.plurals.back_online_held_sent else R.plurals.held_sent, sent, sent))
            account.downloads?.let { downloads ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    downloads.retryFailed(onlyNetwork = true)
                    downloads.topUp { list -> freshList(account, list) }
                }
            }
        }
    }

    /**
     * The person turns Offline on or off. For the yearly recap the press is taken now, and the
     * switch recorded once the setting is on the disk (a setting read at start-up, or changed
     * by the app itself, is no person's switch and does not come this way).
     */
    fun switchOffline(on: Boolean) {
        if (settings.state.value.offline == on) return
        val press = offlineActions.press()
        settings.update { it.copy(offline = on) }
        if (press != null) scope.launch {
            if (settings.flush() && settings.state.value.offline == on) {
                offlineActions.record(press, listOf(org.medianexus.music.nexus.RecapAction.OfflineSwitched(on)))
            }
        }
    }

    /** The current account's actions, for a setting of the app's own (a test puts its own). */
    internal var offlineActions: org.medianexus.music.nexus.ActionRecorder = object : org.medianexus.music.nexus.ActionRecorder {
        override fun press() = recording.currentPress()
        override fun record(press: org.medianexus.music.nexus.ActionPress?, actions: List<org.medianexus.music.nexus.RecapAction>, claim: Boolean) =
            recording.record(press, actions, claim)
    }

    private fun downloadsFor(context: Context, account: AccountGraph) = org.medianexus.music.downloads.Downloads(
        context = context,
        catalogue = account.catalogue,
        api = account.api,
        http = http,
        database = database,
        accountKey = account.account.key,
        settings = settings.state,
        reach = watch.state,
        covers = account.covers,
        keeper = { busy, wifiOnly -> org.medianexus.music.downloads.DownloadKeeper.update(context, busy, wifiOnly) },
        scope = account.scope,
        spare = { org.medianexus.music.downloads.DebugSpare.spare(context) ?: org.medianexus.music.downloads.Downloads.SPARE },
        note = { diagnostics.note(it) },
        network = network.state,
        unmeteredRoutes = unmetered,
        removeLyricsExcept = account.lyrics::retainDownloaded,
        downloadedLyricsBytes = account.lyrics::downloadedBytes,
        removeSelectedLyrics = account.lyrics::removeDownloaded,
        refreshListAfter = account.pages::refreshAfter,
    ).also { downloads ->
        downloads.recap = account.recap
        downloads.reachedFailed = { watch.check() }
        account.lyrics.downloadedChanged = downloads::offlineLyricsChanged
    }

    /** A list downloaded whole, as the server has it now, with its songs. */
    private suspend fun freshList(
        account: AccountGraph,
        list: org.medianexus.music.downloads.DownloadedList,
    ): org.medianexus.music.downloads.Downloads.ListUpdate? {
        val library = account.library
        val page = when {
            list.key == "liked" -> account.pages.freshChange(library.liked())
            list.key.startsWith("album:") -> account.pages.freshChange(library.album(list.key.removePrefix("album:")))
            list.key.startsWith("playlist:") -> account.pages.freshChange(library.playlist(list.key.removePrefix("playlist:")))
            else -> return null
        }
        val (now, songs) = org.medianexus.music.downloads.DownloadedViews.listOf(list.key, page.value, list) ?: return null
        return org.medianexus.music.downloads.Downloads.ListUpdate(now, songs, page.beganAtNanos) { account.pages.isCurrent(page) }
    }

    private fun batchEnded(context: Context, state: org.medianexus.music.downloads.DownloadsState) {
        val (done, failed) = state.batchDone to state.batchFailed
        val said = when {
            failed == 0 && done == 1 -> context.getString(R.string.download_finished)
            failed == 0 && done > 1 -> context.resources.getQuantityString(R.plurals.songs_downloaded, done, done)
            done == 0 && failed > 0 -> org.medianexus.music.downloads.DownloadPages.trouble(context, state.failed)
            failed > 0 -> context.resources.getQuantityString(R.plurals.some_downloaded, done, done, failed)
            else -> null
        }
        said?.let(toasts::show)
    }

    private fun reconnected() {
        accounts.state.value?.covers?.retryFailed()
        org.medianexus.music.ui.parts.CoverRetry.now()
        reconnectCount.value++
    }

    /** The screens' one way to the player (the playback service's session). */
    val player: PlayerConnection = PlayerConnection(
        context.applicationContext, accounts, settings, scope,
        context.getString(R.string.live_stream), context.getString(R.string.lost_connection),
        quality = quality, screenWords = toasts::show,
    ).also { connection ->
        connection.phoneLink = phoneLink
        connection.jams = jams
        phoneLink?.startHere = { offer ->
            if (offer == null) connection.ownPlay() else scope.launch {
                // What was tapped, found as a follower's tapped song is found, then played here.
                val found = accounts.state.value?.linkedSongs(offer.songs).orEmpty()
                val songs = offer.songs.mapNotNull(found::get)
                val start = offer.songs.getOrNull(offer.index)?.let { id -> songs.indexOfFirst { it.id == id } } ?: 0
                if (songs.isEmpty()) connection.ownPlay()
                else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    connection.playHere(songs, start.coerceAtLeast(0), offer.context)
                }
            }
        }
    }

    init {
        scope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) { jams.inJam.collect { phoneLink?.jamChanged() } }
        // Offline mode is the person's own word, and leaves. Their server out of reach
        // (`reach.offline`) is not: the Jam may well be on somebody else's.
        scope.launch {
            settings.state.map { it.offline }.distinctUntilChanged()
                .collect { offline -> if (offline) jams.leave() }
        }
    }

    /** For the tests only: where an address leads and whether the local-network permission is
     *  held, as a test says (the build machine is not a phone on the owner's Wi-Fi). */
    class LocalForTests(val inside: Boolean, val permission: Boolean)

    /** Music is sounding here, or buffering to (the playback service says): the updater
     *  never installs then (update/Moment.kt). */
    val sounding = kotlinx.coroutines.flow.MutableStateFlow(false)

    /**
     * The app's own updater (update/Updater.kt): none in a build without it (-PnexusUpdater=
     * false, a Play Store copy), and none until the phone carries the core's rules for its
     * repository (update/Updates.kt). Made and started with the app, off the main thread, in
     * [started]: null until then.
     */
    @Volatile var updates: org.medianexus.music.update.Updater? = null
        private set

    companion object {
        /** The longest Sign out holds back a start if the account never goes (review of P34, 7). */
        const val SIGN_OUT_HOLDS_MS = 30_000L

        /** How long the server is given to answer the first time it is asked after start-up. */
        const val FIRST_ASK_MILLIS = 4_000L

        internal const val LINK_FALLBACK_NOTE = "Link my devices: local Play took over at the final playback check"

        @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
        private fun databaseFor(context: Context): androidx.media3.database.DatabaseProvider = androidx.media3.database.StandaloneDatabaseProvider(context)

        @Volatile internal var localForTests: LocalForTests? = null

        /** Where what sign-in left is kept, sealed. Out of backups: the key that opens it can't
         *  leave the phone anyway. */
        fun signInFile(context: Context): File = File(context.noBackupFilesDir, "nexus-signin.sealed")

        /** What this phone is called in the person's list of devices: its own name, as the
         *  person set it, or its model. */
        fun deviceName(context: Context): String =
            (try { android.provider.Settings.Global.getString(context.contentResolver, "device_name") } catch (_: RuntimeException) { null })
                ?.trim()?.takeIf { it.isNotEmpty() }?.take(64) ?: android.os.Build.MODEL.orEmpty().ifEmpty { "Android phone" }
    }

    init {
        quietMedia3(BuildConfig.DEBUG)
        carLog.processBegan(android.os.Process.getStartElapsedRealtime()) { org.medianexus.music.playback.endedForNotAnswering(context) }
        DebugHosts.load(context)
        car.listen(context)
        scope.launch { car.state.collect { if (it.changes > 0) carLog.car(it.connected) } }
        if (BuildConfig.NEXUS_ONE_HOST) scope.launch { car.state.collect { phoneLink?.carChanged() } }
        if (liveUseState != null) {
            scope.launch { liveUseState.snapshots.collect { recording.diagnostics.use(it.foreground, it.playing) } }
        } else {
            scope.launch { front.collect { recording.diagnostics.visible(it) } }
        }
        scope.launch { car.state.collect { recording.diagnostics.car(it.connected) } }
        liveForeground?.visible?.let { visible -> scope.launch { visible.collect { phoneLink?.frontChanged() } } }
        scope.launch {
            resumed.drop(1).distinctUntilChanged().collect { inFront ->
                // Hide immediately on background; on return, bump `resumeCount` strictly after
                // any preceding hide so a visible StatsPage restores even if Compose coalesced
                // `resumed` (true -> false -> true), while a covered StatsPage stays hidden.
                if (inFront) resumeCount.value += 1L else nexus?.listening?.appBackgrounded()
            }
        }
        // Calendar / zone / clock changes re-evaluate any visible stats period immediately.
        run {
            val calendarReceiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context, intent: android.content.Intent) {
                    nexus?.listening?.calendarChanged()
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_TIME_CHANGED)
                addAction(android.content.Intent.ACTION_TIMEZONE_CHANGED)
                addAction(android.content.Intent.ACTION_DATE_CHANGED)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(calendarReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(calendarReceiver, filter)
        }
        // P71: the screen lit or dark changes what paints the followed player: a turn at once.
        if (BuildConfig.NEXUS_ONE_HOST && phoneLink != null) {
            val screen = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context, intent: android.content.Intent) = phoneLink.frontChanged()
            }
            val lit = android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON).apply { addAction(android.content.Intent.ACTION_SCREEN_OFF) }
            // (Protected system broadcasts; on 12 and 12L, without the compat library's permission.)
            if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(screen, lit, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(screen, lit)
        }
        scope.launch {
            session.state.map { (it as? SessionState.SignedIn)?.account?.key }.distinctUntilChanged()
                .collect { toasts.accountChanged() }
        }
        scope.launch(Dispatchers.IO) {
            accounts.state.collect {
                recording.diagnostics.about(org.medianexus.music.nexus.PhoneDiagnostics(
                    androidMajor = android.os.Build.VERSION.RELEASE.substringBefore('.').toIntOrNull() ?: 0,
                    https = it?.account?.server?.startsWith("https://") == true,
                    localPermission = localAccess.permissionNow,
                    auto = org.medianexus.music.nexus.safe {
                        app.packageManager.getPackageInfo("com.google.android.projection.gearhead", 0)
                    } != null,
                ))
            }
        }
        // A debug build logs what each download did (by song id; never an address).
        if (BuildConfig.DEBUG) org.medianexus.music.downloads.CrashPoints.log = { android.util.Log.d("NexusDownloads", it) }
        // The shared core, loaded now, off the main thread, so that it is there by the time
        // anything asks (core/Core.kt). And the person's changes to what is shared, made in
        // turn (see [choose]).
        scope.launch(Dispatchers.IO) {
            // **What earlier versions kept and nothing reads now is removed when this one first
            // runs** (the backend design's section 11): the saved music-server password, and
            // the jam relay's key that went with it. Nothing falls back to either.
            // Their interrupted writes too (`.password.sealed.<run>-<n>.tmp`), unopened; a
            // deletion that fails is said, and tried again at the next start.
            if (!org.medianexus.music.store.sweepLegacySecrets(context.noBackupFilesDir)) diagnostics.note("an earlier version's saved password couldn't be removed yet: tried again at the next start")
            try {
                org.medianexus.music.core.Core.warm()
            } catch (e: org.medianexus.music.core.CoreException) {
                recording.diagnostics.note(org.medianexus.music.nexus.DiagnosticNote.LIBRARY_UNAVAILABLE)
                diagnostics.note("the shared library couldn't be loaded: ${e.message}")
            }
            for (tapped in chosen) {
                tapped.did?.let { did ->
                    val active = accounts.state.value ?: if (tapped.account.isNotEmpty()) accounts.restored() else null
                    val account = active?.takeIf { it.account.key == tapped.account }
                    if (account?.chooseShared(did) != true) settings.commit {
                        org.medianexus.music.sync.Chosen.made(it, did, tapped.account, System.currentTimeMillis() / 1000) { said -> diagnostics.note(said) }
                    }
                }
                tapped.reached?.complete(Unit)
            }
        }
        settings.damage?.let { notices.post(Notice.SettingsDamaged(it)) }
        // Said once when writing starts to fail, and taken back once a write succeeds.
        scope.launch {
            settings.saveFailed.collect { failed ->
                if (failed) notices.post(Notice.SettingsNotSaved) else notices.dismiss(Notice.SettingsNotSaved)
            }
        }
        // A like or unlike, a change to a playlist or a rating the server turned down has
        // already been put back; say so.
        scope.launch {
            accounts.state.collectLatest { account ->
                if (account == null) return@collectLatest
                kotlinx.coroutines.flow.merge(
                    account.likes.refused.map { context.getString(R.string.didnt_save, it.error.message.orEmpty()).trim() },
                    account.playlists.refused.map {
                        when {
                            it.outcome == org.medianexus.music.library.PlaylistRefused.Outcome.UNCONFIRMED -> context.getString(R.string.playlist_unconfirmed)
                            it.outcome == org.medianexus.music.library.PlaylistRefused.Outcome.UNSENT -> context.getString(R.string.playlist_unsent)
                            it.outcome == org.medianexus.music.library.PlaylistRefused.Outcome.CHANGED -> context.getString(R.string.playlist_changed_elsewhere)
                            it.outcome == org.medianexus.music.library.PlaylistRefused.Outcome.UNDO_CHANGED -> context.getString(R.string.playlist_undo_changed)
                            it.outcome == org.medianexus.music.library.PlaylistRefused.Outcome.GONE -> context.getString(R.string.playlist_gone)
                            it.outcome == org.medianexus.music.library.PlaylistRefused.Outcome.MISSING_SONGS -> context.getString(R.string.playlist_missing_songs)
                            else -> context.getString(R.string.didnt_save, it.error?.message.orEmpty()).trim()
                        }
                    },
                    account.ratings.refused.map { context.getString(R.string.couldnt_save_rating, it.error.message.orEmpty()).trim() },
                ).collect { toasts.show(it) }
            }
        }
        // Whether the server answers, from every request the account's client makes.
        scope.launch {
            var had = false
            accounts.state.collect { account ->
                // Signed out (not "not yet read", at start-up, when the job may be what
                // started the app): nothing of theirs is carried on, by job or service.
                if (account == null && had) org.medianexus.music.downloads.DownloadKeeper.letGo(app) {
                    accounts.state.value == null
                }
                had = account != null
                // What was found out about one account's server is not the next account's.
                watch.reset()
                // (What one account's server said is not the next account's to be shown.)
                refusals.clear()
                account?.api?.onReached = ::reached
                account?.api?.onUnsound = { watch.reached(false) }
                // Is its server there? With no network, no: from this instant. Otherwise it
                // is asked at once (see ServerWatch.begin).
                if (account != null) watch.begin(networkThere = network.state.value.connected)
                // When a batch of downloads ends, it is said, as Windows says it.
                account?.downloads?.let { downloads ->
                    account.scope.launch {
                        var busy = false
                        downloads.state.collect { state ->
                            if (state.removing) return@collect
                            if (busy && !state.batchInProgress && state.settled && state.batchTotal > 0) batchEnded(context, state)
                            busy = state.batchInProgress
                        }
                    }
                }
                // **The music login renewed after a refusal** (6.3): what waited for it is tried
                // once more under it: pages and covers that failed ask again, and downloads held
                // for it go on. (Playback's own entry: the service's era.)
                if (account != null) account.scope.launch {
                    account.api.login.renewals.drop(1).collect {
                        if (watch.renewed()) return@collect // ("Back online" held back for it: all of the below, and said.)
                        reconnected()
                        account.downloads?.let { downloads ->
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) { downloads.retryFailed(onlyNetwork = true) }
                        }
                    }
                }
                // Changes held from before that couldn't be read were set aside, not sent: said.
                if (account != null) account.scope.launch {
                    account.held.damaged.collect { if (it) toasts.show(context.getString(R.string.held_damaged)) }
                }
                // Downloaded lists topped up with what they gained while the app was away.
                if (account != null) account.scope.launch {
                    if (!watch.offline) account.downloads?.let { downloads ->
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) { downloads.topUp { list -> freshList(account, list) } }
                    }
                }
            }
        }
        // Allowed to reach the home network: what failed tries again.
        scope.launch {
            localAccess.allowed.collect {
                if (it > 0) {
                    reconnected()
                    watch.networkBack()
                    if (BuildConfig.NEXUS_LIVE) nexus?.livePermissionGranted()
                }
            }
        }
        // A network again (after none, or another one): the same.
        network.onBack = {
            reconnected()
            watch.networkBack()
            // (The Nexus server's machine asks what it owes: a renewal, a sign-out to tell.)
            nexus?.network(true)
        }
        // No network at all: the server is out of reach until it answers again.
        scope.launch {
            network.state.collect {
                if (!it.connected && accounts.state.value != null) watch.noNetwork()
                if (!it.connected) nexus?.network(false)
            }
        }
        // The switch in Settings and the one every request checks are the same.
        scope.launch {
            settings.state.map { it.offline }.distinctUntilChanged().collect {
                offline.on = it
                watch.manual(it)
                nexus?.offline(it)
                phoneLink?.wantedChanged()
            }
        }
    }
}

/**
 * What Media3 may write to the system log. It logs a failure with its stack trace and every
 * cause down the chain (a download's final failure, a load that failed), and an exception
 * from the network's own code can name the server it was talking to. A release build has it
 * log the failure's own message and no more; a debug build, everything, for whoever is at
 * the other end of adb.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun quietMedia3(debug: Boolean) {
    androidx.media3.common.util.Log.setLogStackTraces(debug)
}

/** The kind of network the phone is on now, in a word, for the diagnostics line about
 *  requests: Wi-Fi, mobile data, Ethernet, a VPN over one of them, or none. Nothing more. */
internal fun transportNow(context: android.content.Context): String = try {
    val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
    val caps = manager?.activeNetwork?.let { manager.getNetworkCapabilities(it) }
    if (caps == null) {
        "none"
    } else {
        val kind = when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "other"
        }
        if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) "VPN over $kind" else kind
    }
} catch (_: RuntimeException) {
    "unknown"
}
