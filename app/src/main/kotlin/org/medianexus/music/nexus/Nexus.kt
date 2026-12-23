package org.medianexus.music.nexus

import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.internal.concurrent.TaskRunner
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreException

/**
 * **The phone's side of the Nexus server, the backend of our own** (the Windows repository's
 * `docs/backend-design.md`): one device's dealings with it, which are **the shared core's
 * machine** (`nexus::client`). The phone drives it by its four calls in the order both apps make
 * them (5.5): **start** with what was kept, **happened** for whatever happens (a press, an
 * answer, a failure, the network, Offline, a tick, the music server refusing the login), **do**
 * each thing it gives back, and **stop**. Each thing to do is one of a closed few: **ask** the
 * backend this, **keep** or **forget** this where secrets are kept, **show** this, **hand** the
 * player this music login. Everything that decides is the machine's; the phone does the I/O.
 *
 * **Nothing that plays waits for it** (the design's section 6, R1): a cold start reads what sign-in
 * left on the phone and plays (`Session`) without it, the car is served, downloads run; this is
 * made after the app is already usable, by something off every one of those paths, and asks only
 * after that.
 *
 * - **Threads of its own, all of them:** the machine's ("nexus-worker": account reductions,
 *   writes of what is kept and effects), the requests' ("nexus-calls", which connect and grant
 *   at the first request write), and **its own OkHttp task runner** for its connection
 *   pool ("nexus-okhttp"), where the app's own client uses OkHttp's process-wide one. HTTP/1.1
 *   only. Shared with the rest of the app, and only these: the system's DNS and sockets, OkHttp's
 *   platform (TLS) and Okio's timeout watchdog.
 * - **HTTPS only, nothing followed, one request for each ask** (`nexusHttp`). The session goes to
 *   the backend alone (each ask is to the address the person typed, made by the machine); the
 *   music login goes to the player alone.
 * - **Nothing it does can take the app down:** every failure inside it is caught inside it.
 * - **Offline is honoured:** the machine is told, and asks nothing while it is on.
 */
class Nexus internal constructor(
    private val kept: NexusKept,
    private val side: Side,
    private val userAgent: String,
    private val appVersion: String,
    private val deviceName: String,
    /** Whether offline mode is switched on by hand, now. */
    private val offlineNow: () -> Boolean,
    /** The listening journal and Diagnostics (`NexusRecording`): told who is signed in from what
     *  is kept, on this thread, and doing the machine's `Do::Journal`. None in a test of the
     *  sign-in alone (every read is then answered with nothing waiting). */
    private val recording: NexusRecording? = null,
    /** Null in ordinary builds. The app supplies its existing visibility and player state. */
    private val liveUse: (() -> LiveUse)? = null,
    private val elapsed: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val sharingUse: (AppScope) -> Boolean = { false },
    private val sharingWaiting: (AppScope) -> Boolean = { false },
    private val sharingFetch: (SharingFetch) -> Boolean = { false },
    private val phoneLink: PhoneLink? = null,
    /** P80 N2: a done delete's account's history goes (in hand, or from its folder on disk). */
    clearRecentlyPlayed: suspend (AppScope) -> Unit = {},
    /** Words of a delete's end with no sheet there to show them (a toast). */
    private val sayListening: (String) -> Unit = {},
    /** Words of a held-history question's end, scoped to the originating Nexus person. */
    private val sayHeld: (String, String?) -> Unit = { _, _ -> },
    private val statsSignedIn: (AppScope) -> Unit = {},
    /** One-host mode's line (design D2 5.6): the app's switch, as the link carries it. */
    private val oneHostLine: Boolean = phoneLink?.oneHost == true,
    /** A line for Diagnostics' own log, kept on this phone (P44: the backstop's count). */
    private val noteLocal: (String) -> Unit = {},
    peerPauseChanged: () -> Unit = {},
    beforeReportReceiptForTests: ((JsonObject) -> Unit)? = null,
    private val lineEventForTests: ((JsonObject) -> Unit)? = null,
    private val accountCallForTests: ((JsonObject) -> Unit)? = null,
    private val afterHttpPreparedForTests: ((String) -> Unit)? = null,
    private val awake: (() -> Long)? = null,
    /** Tests only (PL1): wraps each timer thread the machine keeps (its worker, the live line's
     *  deadlines), with [elapsed], so a test can run the clock faster. Null in the app: the
     *  timers are the plain executors, as ever. */
    private val timersForTests: ((ScheduledExecutorService) -> ScheduledExecutorService)? = null,
) {
    /** What the app does for the machine, beside the I/O. Called on the machine's thread. */
    interface Side {
        /** The player is to use this music login, in place of any other: a sign-in has completed,
         *  a start has read it, or it was renewed. `account` is who it is for, as kept;
         *  `generation` what a report about it carries back. */
        fun handLogin(music: KeptMusic, account: KeptAccount?, generation: String)

        /** **The machine's start** handed the player the login it keeps, for `account`: the
         *  account is published from it at once (nothing asked of anyone). */
        fun restored(music: KeptMusic, account: KeptAccount, generation: String) = handLogin(music, account, generation)

        /** The machine's start has been done (whatever it handed). */
        fun started() {}

        /** What the machine said to keep could not be written to the disk. */
        fun notKept()

        /** The login of this number, handed under this generation, is set aside: nothing more is
         *  sent with it. */
        fun refused(count: String, generation: String) = refused(count)

        fun refused(count: String) {}

        /** P89: probe the refused music login once and call `done` with "accepted", "refused" or "no_answer". */
        fun checkMusic(count: String, generation: String, done: (String) -> Unit) {}

        /** Another account was signed in with no music login: the one before is not the player's
         *  any more (`Hand::NoLogin`). */
        fun noLogin() = musicForgotten(null, leaveOffline = false)

        /** Stop admitting music requests for the outgoing account at the tap. */
        fun signOutPressed() {}

        /** The music login is forgotten (signed out, here or by the backend): the account goes,
         *  what is on the phone stays. */
        fun musicForgotten(account: KeptAccount?, leaveOffline: Boolean)

        fun passwordResult(words: String) {}

        /** Whether `host` leads inside the house on this network now (Android 17's local
         *  network), for an ask that never connected: null if it couldn't be judged. */
        fun inside(host: String): Boolean?

        /** Whether the local-network permission is held; null where the phone has none. */
        val permission: Boolean?
    }

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(namedNexusThread("nexus-worker"))
        .let { timersForTests?.invoke(it) ?: it }
    private val calls: ExecutorService = Executors.newFixedThreadPool(CALLS, namedNexusThread("nexus-calls"))

    /** The backend of OkHttp's scheduler for this alone: shut down with it. */
    @OptIn(okhttp3.internal.OkHttpInternalApi::class)
    private val backend = TaskRunner.RealBackend(namedNexusThread("nexus-okhttp"))

    /** OkHttp's scheduler for this alone (see the class). */
    @OptIn(okhttp3.internal.OkHttpInternalApi::class)
    internal val runner = TaskRunner(backend)

    @Volatile private var http: OkHttpClient? = null

    /** Its HTTP client, once made. (For the tests.) */
    internal val transport: OkHttpClient? get() = http

    /** The machine's number in the core; 0 until it is made. Set on [worker]. */
    @Volatile private var machine = 0L

    /** What is kept, as last put in place. Only touched on [worker]. */
    private var parts = NexusKept.Parts.NONE
    private var noticesSeen = JsonArray(emptyList())

    /** The old sign-in is still sealed on disk. Start signed out and allow a fresh sign-in. */
    private var savedCouldNotOpen = false

    private val stopped = AtomicBoolean()
    private val signInQueued = AtomicBoolean()
    private var signingIn = false
    private val inFlight = java.util.concurrent.ConcurrentHashMap<JsonPrimitive, Call>()
    private val random = SecureRandom()

    private val featureSession = MutableStateFlow<AppSession?>(null)
    internal val appSession: StateFlow<AppSession?> = featureSession
    private val featureOwner = MutableStateFlow<AppScope?>(null)
    internal val requestsScope: StateFlow<AppScope?> = featureOwner
    private var statsSignIn: AppScope? = null
    private val sharingState = MutableStateFlow<SharingSession?>(null)
    internal val sharingSession: StateFlow<SharingSession?> = sharingState
    internal val listening = AccountListening(this, clearRecentlyPlayed, sayListening)
    @Volatile private var liveApp: AppSession? = null
    private var failedLifeMove: AppScope? = null
    private val features = mutableMapOf<Long, FeatureFlight>()
    private val statsRequests = mutableMapOf<Pair<Long, Long>, Long>()
    private val featureResults = mutableMapOf<Long, JsonElement>()
    /** A call's own limit, and the longer wait for a deed written (tests shorten them). */
    internal var featureWithinMs = FEATURE_WITHIN_MS
    internal var writtenGraceMs = WRITTEN_GRACE_MS
    private val featureNumbers = java.util.concurrent.atomic.AtomicLong()
    internal val requestsDoor = RequestsDoor()
    private val clock = liveUse?.let { SharingClock(elapsed) }
    private val resumeClock = awake?.let { ResumeClock(elapsed, it) }
    private data class ScopedClock(val scope: AppScope, val sample: SharingClock.Sample)
    @Volatile private var sharingClock: ScopedClock? = null
    internal fun sharingPlace(scope: AppScope): String? = live?.sharingPlace(scope)
    private var clockNotBefore = 0L

    /** Recheck the session and the device clock wherever a queue turn uses the sample. */
    internal fun sharingClockReport(scope: AppScope): JsonObject? =
        sharingClock?.takeIf { it.scope == scope && featureOnline(scope) }
            ?.let { sample -> clock?.let { sample.sample.report(it.take()) } }

    private fun heardSharingClock(scope: AppScope, sample: SharingClock.Sample) {
        if (!featureOnline(scope) || sample.started.elapsed < clockNotBefore) return
        val before = sharingClock
        if (before == null || before.scope != scope || sample.finished.elapsed >= before.sample.finished.elapsed) {
            sharingClock = ScopedClock(scope, sample)
        }
    }

    private val live = liveUse?.let { use ->
        LiveDriver(
            worker, use, online = { !stopped.get() && !offlineNow() },
            http = ::backendHttp, now = elapsed, whenReadable = ::acceptLineInput,
            event = ::tellLine, grant = ::lineGrant, clock = clock, heardClock = ::heardSharingClock,
            transportLost = { phoneLink?.transportLost(it) },
            whenReaderHasRoom = { resume -> phoneLink?.whenReaderHasRoom(resume) ?: resume() },
            oneHost = oneHostLine,
            shown = { phoneLink?.lineStatus(it) },
            heldBack = { noteLocal(LINE_HELD_NOTE) },
            wakeAccount = ::wakeAccount,
            sameSession = { scope -> featureSession.value?.scope?.sameSession(scope) == true },
            pausedServiceExited = { configureLive() },
            peerPauseChanged = peerPauseChanged,
            reportReceipt = ::tellReportReceipt,
            beforeReportReceiptForTests = beforeReportReceiptForTests,
            timersForTests = timersForTests,
            fetch = { wire ->
                SharingFetch.read(wire)?.let { fetch ->
                    if (!sharingFetch(fetch)) sharingFetched(fetch, null)
                }
            },
        )
    }

    private val unlinkedWake = if (live == null) WakeTimer(worker, elapsed) { noteLocal(LINE_HELD_NOTE) } else null
    private val emptyLine = JsonObject(emptyMap())

    internal val liveStatus: StateFlow<LiveDriver.Status?>? get() = live?.status
    private val liveCapability = MutableStateFlow(false)
    internal val liveSupported: StateFlow<Boolean> = liveCapability

    private val connectShown = MutableStateFlow<ConnectShows?>(null)

    /** What Connect shows (core's `Client::connect_shows`, W28), from the latest answer: hidden
     *  (nobody signed in, or a different server answers), today's panel, or why it can't link
     *  just now, in core's words. Nothing of it is decided here (P40 item 2). */
    internal val connectShows: StateFlow<ConnectShows?> = connectShown

    private val showing = MutableStateFlow<NexusShown?>(null)

    /** What the machine shows now; null before it has started. */
    val shown: StateFlow<NexusShown?> = showing

    /** Its own threads, for a test to hold and to see end. */
    internal val workers: List<ExecutorService> get() = listOf(worker, calls)

    /** How many requests it has put on the wire. */
    internal val sent = AtomicInteger()

    /** How many requests of its are under way now. */
    internal val calling = AtomicInteger()

    /** How many of its answers' bodies are being read now (their heads have come). */
    internal val reading = AtomicInteger()

    /** Whether it has been started, and the machine has taken what was kept. */
    @Volatile var started = false
        private set

    val isStopped: Boolean get() = stopped.get()

    /** Whether the machine has been told Offline is on (only touched on [worker]). */
    private var toldOffline = false

    /** The machine advanced past a sign-in or device key we could not keep. Only sign-out
     *  is processed after that, until the next process starts from disk. */
    @Volatile private var criticalKeepFailed = false

    /** What the machine said after a change to the journal (taken, refused, life moved, send all
     *  again), in its order, waiting for the journal's writer to have made it: never waited for
     *  on this thread, but done when the writer says so ([resume]). Only touched on [worker]. */
    private var awaiting: Awaiting? = null
    /** At most one live reader can be waiting for the journal's turn. */
    private var pendingLineInput: (() -> Unit)? = null

    private data class Effects(
        val items: List<JsonObject>, val atStart: Boolean, val signOut: Boolean, val line: LiveDriver.Update?,
        val signInIsError: Boolean, val noticeAcknowledged: JsonObject?,
        /** The core turn these came from ([turns]); 0 for effects made here. */
        val turn: Long = 0L,
    )
    private class Awaiting(val rest: Effects, val change: JsonObject)
    private val ready = ArrayDeque<Effects>()

    /** Whether the last `Keep::DiagSchedule` was durably written (14.4): what a Diagnostics read
     *  is answered with only then. Only touched on [worker]. */
    private var scheduleKept = false

    /** The last `hello` answered here: its origin, its id, Diagnostics' default it says (absent
     *  is on), and whether it offers Jams. Used only for the backend signed in to. On [worker]. */
    private var heard: Heard? = null
    private data class Heard(val origin: String, val backend: String, val diagnostics: Boolean, val jams: Boolean)

    /**
     * **The one sink the journal and Diagnostics tell the machine through** (the same on every
     * publish): called on main, the journal's writer and reader and `nexus-diagnostics`, it only
     * puts the event on this machine's own thread, and never throws.
     */
    private val sink: RecordingEvent = { event ->
        try {
            happened(event)
        } catch (_: Throwable) {
        }
    }

    /** Starts it: on its own thread, after the app is usable. Returns at once. */
    fun start() = onWorker {
        gate?.invoke()
        try {
            begin()
        } finally {
            // (What the start handed is published by now; with nothing handed, or a start that
            // could not be made, nobody is.)
            started = true
            side.started()
        }
        worker.scheduleWithFixedDelay({ happened(buildJsonObject { put("tick", buildJsonObject {}) }) }, TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS)
    }

    private fun begin() {
        toldOffline = offlineNow()
        val loaded = kept.load()
        savedCouldNotOpen = loaded == null
        parts = loaded ?: NexusKept.Parts.NONE
        noticesSeen = kept.noticesSeen()
        // (Waits for the shared library's load if another thread has begun it: only this
        // thread waits.)
        Core.warm()
        resumeClock?.resumed()
        machineChoice = null
        machine = Core.nexusMachine(link = phoneLink != null, oneHost = phoneLink?.oneHost == true)
        phoneLink?.open(machine, send = { body ->
            onWorker { tellLine(buildJsonObject { put("peer", body) }) }
        }, report = ::hostReport, otherHost = { generation ->
            live?.hostNamedElsewhere(generation)
        }, socketLost = { line, at ->
            Core.nexusLinkSocketLost(machine, line, at)
        }, fault = { line ->
            onWorker {
                tellLine(buildJsonObject {
                    put("malformed", buildJsonObject { put("line", line) })
                })
            }
        })
        val keptJson = buildJsonObject {
            // The same Keystore may be busy. Leave the on-disk device key alone until
            // a fresh sign-in succeeds. The machine starts with a provisional key.
            put("device_secret", if (savedCouldNotOpen) JsonNull else kept.deviceSecret() ?: JsonNull)
            put("saved", parts.saved ?: JsonNull)
            // (Every slot as it was read, notes or not: the machine names one that does not read
            // by its place.)
            put("notes", JsonArray(parts.raw))
            put("notice_seen", noticesSeen)
            put("offline", toldOffline)
            // (The person's own Diagnostics choice, read here on this thread; none made: null.)
            put("diagnostics", recording?.let { safe { it.diagnostics.choice() } }?.let(::JsonPrimitive) ?: JsonNull)
            put("diag_schedule", kept.diagSchedule() ?: JsonNull)
        }
        parts = NexusKept.Parts(parts.saved, parts.raw)
        try {
            call(buildJsonObject {
                put("start", buildJsonObject {
                    put("app", buildJsonObject { put("version", appVersion); put("kind", "phone"); put("device_name", deviceName) })
                    put("kept", keptJson)
                    put("given", given())
                    put("at_ms", lineNow())
                })
            }, atStart = true)
        } finally {
            parts = parts.compact()
            // **Who is signed in, for the journal and Diagnostics, from what is kept, at every
            // start** (whatever started the process: the car, a media button, the app).
            publish()
        }
        if (recording?.recapEnabled == true) {
            tellAccount(recordingEvent("recap_enable", emptyLine))
            // H1: this app can put the question to the person. Core asks the server from here on.
            tellAccount(recordingEvent("held_enable", emptyLine))
        }
    }

    private val keptRecordingWords = MutableStateFlow<String?>(null)
    internal val recordingWords: StateFlow<String?> = keptRecordingWords
    private val keptRecapStatus = MutableStateFlow<RecapStatus?>(null)
    internal val recapStatus: StateFlow<RecapStatus?> = keptRecapStatus
    private val keptRecapChoice = MutableStateFlow<RecapChoiceView?>(null)
    /** A2: core's view of recap choices for the account signed in; null at a server without them
     *  (the phone shows what it showed before A2). */
    internal val recapChoice: StateFlow<RecapChoiceView?> = keptRecapChoice
    private val recapGate = RecapPressGate()
    /** A2: a write press of this phone's is out (see [RecapPressGate]). */
    internal val recapChoiceBusy: StateFlow<Boolean> = recapGate.busy
    /** Core turns whose effects were queued, counted (only touched on [worker]). */
    private var turns = 0L

    /** Worker only: whose recap choice the machine's latest answer holds (A2), whether or not
     *  that answer's effects are published yet. */
    private var machineChoice: JournalScope? = null
    private val keptRecording = MutableStateFlow(false)
    /** This device records for the account signed in (its consent is not NONE): Windows' `journal::recording()`. */
    internal val recordsNow: StateFlow<Boolean> = keptRecording

    internal fun refreshRecap(scope: JournalScope) = onWorker { recapPress(scope, "recap_refresh") }

    internal enum class RecapDemand { SETTINGS, STATS, DECEMBER }
    private val recapDemands = mutableSetOf<RecapDemand>()
    @Volatile internal var onRecapInputForTests: ((String) -> Unit)? = null

    /**
     * C54: the notice's state is wanted now: Settings' recap row came into view, or the app came to
     * the front with it showing (the row tells this from the lifecycle, never a recomposition).
     * Core paces the asks (at most one per 15 s, never beside one already out, none while signed
     * out, Offline or with nothing to ask); the app runs no timer or retry of its own.
     */
    internal fun recapWanted(source: RecapDemand = RecapDemand.SETTINGS) = onWorker {
        val wasEmpty = recapDemands.isEmpty()
        val added = recapDemands.add(source)
        if (machine != 0L && (wasEmpty || !added)) {
            onRecapInputForTests?.invoke("recap_wanted")
            tellAccount(recordingEvent("recap_wanted", emptyLine))
        }
    }
    /** C64: the recap row is out of view (core asks nothing more for it until it is in view). */
    internal fun recapUnwanted(source: RecapDemand = RecapDemand.SETTINGS) = onWorker {
        if (recapDemands.remove(source) && recapDemands.isEmpty() && machine != 0L) {
            onRecapInputForTests?.invoke("recap_unwanted")
            tellAccount(recordingEvent("recap_unwanted", emptyLine))
        }
    }

    /**
     * The notice's Accept (C53). Core holds it for exactly this sign-in, account and life, at most
     * 60 s and never while the dialog is off screen, and when it has not heard the server in this
     * epoch it says itself that the person is waiting for the server (C32). (Until P72 the phone
     * told that first, P69 ruling 4: core's own press now does it, so the phone no longer does.)
     */
    internal fun acceptRecap(scope: JournalScope) = onWorker { recapPress(scope, "recap_accept") }

    /**
     * The notice's dialog closed, by any way (Later, back, a tap outside, the account changed or
     * signed out, the screen gone): a held Accept is dropped and nothing that ends later shows a
     * line on it (C53). Not scoped: the dialog that closed may belong to an account no longer the
     * one signed in, and core's Later drops whatever is held.
     */
    internal fun recapLater() = onWorker { if (machine != 0L) tellAccount(recordingEvent("recap_later", emptyLine)) }

    /** The notice's dialog is not in front of the person (C53): core refuses an Accept and sends
     *  none held until [recapShown]. */
    internal fun recapHidden() = onWorker { if (machine != 0L) tellAccount(recordingEvent("recap_hidden", emptyLine)) }

    /** The notice's dialog is in front of the person again (C53): a press counts from here. */
    internal fun recapShown() = onWorker { if (machine != 0L) tellAccount(recordingEvent("recap_shown", emptyLine)) }

    /** A2: a press on the one-time notice or a recap switch, told to core for the account and life
     *  it was drawn for (one drawn for another is not told). Core decides whether anything is sent. */
    internal fun recapChoose(scope: JournalScope, press: RecapPress) {
        // (On the main thread: a second tap before the first is answered is not told at all.)
        if (!recapGate.take(press)) return
        if (stopped.get()) return run { if (press.writes) recapGate.dropped() }
        onWorker {
            val before = turns
            // (The machine's own latest choice too: its newest turn may not be published yet,
            // while an earlier turn's effects wait on the journal writer.)
            if (machine != 0L && machineChoice == scope && keptRecapChoice.value?.scope == scope &&
                parts.saved?.let(JournalScope::saved) == scope
            ) {
                if (press.writes) recapGate.told(before + 1)
                tellAccount(recordingEvent("recap_choose", buildJsonObject { put("press", press.wire) }))
                recapChoicesTold.incrementAndGet()
            }
            // (Not told, or the machine made no turn of it: nothing is out.)
            if (press.writes && turns == before) recapGate.dropped()
        }
    }

    private fun recapPress(scope: JournalScope, action: String) {
        if (machine != 0L && keptRecapStatus.value?.scope == scope && parts.saved?.let(JournalScope::saved) == scope) {
            tellAccount(recordingEvent(action, emptyLine))
        }
    }

    private val keptHeld = MutableStateFlow<HeldStatus?>(null)

    /** H1: the listening history the server holds until the person says what becomes of it, for
     *  the account signed in; null while there is none (or it is not known that there is). */
    internal val held: StateFlow<HeldStatus?> = keptHeld

    /** H1: "Keep it". */
    internal fun heldKeep() = heldPress("held_keep", emptyLine, needsServer = true)

    /** H1: "Delete it again", with the Nexus password. It goes to core and is kept nowhere. */
    internal fun heldDeleteAgain(password: String) =
        heldPress("held_delete_again", buildJsonObject { put("password", password) }, needsServer = true)

    /** H1: "Later": not asked again while the app runs, unless the person opens it. */
    internal fun heldLater() = heldPress("held_later", emptyLine)

    /** H1: the person went to the password or back from it: what was said of the try before goes. */
    internal fun heldTurned() = heldPress("held_turned", emptyLine)

    /** H1: the person opens the question themselves. */
    internal fun openHeld() = heldPress("held_open", emptyLine)

    private fun heldPress(press: String, body: JsonObject, needsServer: Boolean = false) = onWorker {
        if (machine == 0L) return@onWorker
        if (needsServer) {
            waitingTold.incrementAndGet()
            tell(WAITING_FOR_SERVER)
        }
        tellAccount(recordingEvent(press, body))
    }

    private fun showHeld(body: JsonObject?) {
        val next = body?.let(HeldStatus::read)?.takeIf { it.isOf(parts.saved?.let(JournalScope::saved)) }
        val changed = keptHeld.value != next
        keptHeld.value = next
        if (changed) listening.accessChanged()
    }

    private val jamsOffered = MutableStateFlow(false)

    /** Whether the server signed in to offers Jams, as its last `hello` says. The phone takes no
     *  part in them: only what deleting the listening history takes with it is said by this. */
    internal val offersJams: StateFlow<Boolean> = jamsOffered

    private fun showRecapStatus(body: JsonObject?) {
        // (The accepted text, read with Done, is core's, beside the status: `accepted_text`, P74 R14.)
        val shown = body?.let(RecapStatus::read)?.takeIf { parts.saved?.let(JournalScope::saved) == it.scope }
        if (keptRecapStatus.value == shown) return
        keptRecapStatus.value = shown
        recording?.recapStatus(shown, sink)
        listening.accessChanged()
    }


    private fun showRecapChoice(body: JsonObject?, turn: Long) {
        val shown = body?.let(RecapChoiceView::read)?.takeIf { parts.saved?.let(JournalScope::saved) == it.scope }
        val changed = keptRecapChoice.value != shown
        keptRecapChoice.value = shown
        recapGate.published(turn, shown)
        if (changed) listening.accessChanged()
    }

    /** Publish consent only after the account state is durable. */
    private fun publish() {
        val saved = parts.saved
        val notice = saved?.let { safe { Core.nexusRecordingNotice(it) } }
        if (keptRecapStatus.value?.scope != saved?.let(JournalScope::saved)) keptRecapStatus.value = null
        if (keptRecapChoice.value?.scope != saved?.let(JournalScope::saved)) keptRecapChoice.value = null
        keptRecordingWords.value = (notice?.get("words") as? JsonPrimitive)?.contentOrNull
        val scope = when ((notice?.get("scope") as? JsonPrimitive)?.contentOrNull) {
            "listening" -> RecordingConsent.LISTENING
            "listening_with_genres" -> RecordingConsent.LISTENING_WITH_GENRES
            else -> RecordingConsent.NONE
        }
        safe { recording?.publish(saved, scope, sink) }
        keptRecording.value = saved != null && scope != RecordingConsent.NONE
        tellDiagnostics(toldOffline)
    }

    /** Diagnostics' state, on every change of who is signed in, Offline, or the `hello` heard. */
    private fun tellDiagnostics(offline: Boolean) {
        val saved = parts.saved
        val signedIn = saved != null && saved["session"].let { it != null && it != JsonNull }
        val ours = heard?.takeIf {
            signedIn && (saved!!["nexus"] as? JsonPrimitive)?.contentOrNull?.trimEnd('/').equals(it.origin, ignoreCase = true) &&
                (saved["backend_id"] as? JsonPrimitive)?.contentOrNull.equals(it.backend, ignoreCase = true)
        }
        jamsOffered.value = ours?.jams == true
        val recording = recording ?: return
        safe { recording.diagnostics.state(signedIn, offline, ours?.diagnostics) }
    }

    /** The person pressed something: `press` as the machine reads it (`client::Press`, as
     *  `{"sign_out":{}}` and the rest). */
    fun press(press: JsonElement) {
        val form = press as? JsonObject
        val signIn = form?.containsKey("sign_in") == true || form?.containsKey("sign_in_with_code") == true
        if (signIn && !signInQueued.compareAndSet(false, true)) return
        val signOut = form?.containsKey("sign_out") == true
        if (signOut && !stopped.get()) side.signOutPressed()
        if (signOut && oneHostLine) {
            // One-host mode: the line says this phone is leaving, given up to two seconds to
            // write it, before the sign-out ends the session (review MUST 4).
            leaveNow { tell(buildJsonObject { put("pressed", press) }) }
            return
        }
        onWorker {
            try {
                if (machine == 0L || signIn && signingIn) return@onWorker
                tell(buildJsonObject { put("pressed", press) })
            } finally {
                if (signIn) signInQueued.set(false)
            }
        }
    }

    /** The phone's network went away or came back. */
    fun network(up: Boolean) = happened(networkEvent(up))

    private fun networkEvent(up: Boolean) = buildJsonObject {
        put("network", buildJsonObject { put("up", up) })
    }

    /** Offline mode was switched on or off. (Told once: the send of an ask may have told it
     *  first, see [prepareHttpWrite].) */
    fun offline(on: Boolean) = onWorker {
        if (machine == 0L || on == toldOffline) return@onWorker
        tellOffline(on)
    }

    /** The machine told of Offline; Diagnostics' state before it when switching off and after it
     *  when switching on (as Windows does), so nothing is shown as able to send while it is on. */
    private fun tellOffline(on: Boolean) {
        toldOffline = on
        if (!on) tellDiagnostics(false)
        tell(buildJsonObject { put("offline", on) })
        if (on) tellDiagnostics(true)
    }

    /** The music server refused the login of this number, handed under this generation
     *  (Subsonic's error 40). Both as the machine wrote them. */
    fun musicRefused(count: String, generation: String) = happened(buildJsonObject {
        put("music_refused", buildJsonObject { put("count", number(count)); put("generation", number(generation)) })
    })

    /** Reports the outcome of core's single-flight check of a refused music login (P89). */
    fun musicChecked(count: String, generation: String, outcome: String) = happened(buildJsonObject {
        put("music_checked", buildJsonObject { put("count", number(count)); put("generation", number(generation)); put("outcome", outcome) })
    })

    /** Where the music server's address handed over leads, and whether the permission is held
     *  (6.4), for the login of this number and generation. */
    fun musicLooked(inside: Boolean?, permission: Boolean?, count: String, generation: String) = happened(buildJsonObject {
        put("music_looked", buildJsonObject {
            put("look", look(inside, permission))
            put("count", number(count))
            put("generation", number(generation))
        })
    })

    private fun happened(event: JsonElement) = onWorker {
        if (machine != 0L) tell(event)
    }

    private fun tell(event: JsonElement) {
        checkResume()
        tellAccount(event)
    }

    private fun tellAccount(event: JsonElement) {
        call(buildJsonObject {
            put("happened", buildJsonObject {
                put("event", event)
                put("given", given())
                put("at_ms", lineNow())
            })
        })
    }

    private fun wakeAccount() {
        if (machine != 0L && !stopped.get()) tell(buildJsonObject { put("wake", emptyLine) })
    }

    internal fun liveUseChanged() = onWorker {
        configureLive()
        phoneLink?.wake()
    }

    internal fun withSteeredReply(line: JsonObject, apply: () -> Int): Int =
        live?.withSteeredReply(line, { onWorker { configureLive() } }, apply) ?: apply()

    internal fun peerPaused(line: JsonObject, serviceForeground: () -> Boolean, inCall: () -> Boolean) {
        if (live?.peerPaused(line, serviceForeground, inCall) == true && oneHostLine) {
            onWorker { configureLive() }
        }
    }

    internal fun canStartHostPause(): Boolean = live?.canStartHostPause() == true

    internal fun peerPauseForUpdate(): Boolean = live?.peerPauseForUpdate() == true

    internal fun canStartSteeredPause(line: JsonObject): Boolean = live?.canStartSteeredPause(line) == true

    internal fun forgetSteeredPause(serviceEnding: Boolean = false) {
        if (live?.forgetSteeredPause(serviceEnding) == true) onWorker { configureLive() }
    }

    internal fun livePermissionGranted() = onWorker { live?.permissionGranted() }

    /** One-host mode: leave now and then, on the machine's thread, `then` (at once without a
     * line): sign-out, and the app closed. */
    internal fun leaveNow(closing: Boolean = false, then: () -> Unit = {}) = onWorker {
        val line = live
        if (line == null || machine == 0L) then() else line.leaveNow(LEAVE_WITHIN_MS, closing) { if (machine != 0L) then() }
    }

    /** One-host mode: the link's state for the line, handed over on the line's thread. */
    internal fun hostReport(report: JsonObject) = onWorker { live?.report(report) }

    internal fun liveRouteChanged() = onWorker {
        if (machine == 0L) return@onWorker
        // A handoff can also be the first observation after suspend. One
        // transport boundary accounts for both on this turn.
        resumeClock?.resumed()
        transportChanged()
    }

    private fun checkResume() {
        if (machine != 0L && !stopped.get() && resumeClock?.resumed() == true) transportChanged()
    }

    private fun transportChanged() {
        clockNotBefore = elapsed()
        sharingClock = null
        live?.routeChanged()
        configureLive()
        tellAccount(buildJsonObject { put("transport_changed", emptyLine) })
    }

    private fun configureLive(refresh: Boolean = false) {
        val line = live ?: return
        val origin = (parts.saved?.get("nexus") as? JsonPrimitive)?.contentOrNull?.toHttpUrlOrNull()
        val app = featureSession.value
        val use = liveUse?.invoke()
        // The pinned core uses the same scoped hello clock for waiting sharing work and
        // for idle recovery. On a phone, only keep idle recovery armed while it is in use.
        val recoverLink = use?.recoverLink(liveCapability.value) == true
        line.configure(app, origin, sharing = app?.let { sharingUse(it.scope) } == true, refresh = refresh,
            waiting = recoverLink || app?.let { sharingWaiting(it.scope) } == true)
    }

    internal suspend fun continueFrom(device: JsonPrimitive?, allowed: () -> Boolean): PhoneLink.ContinueResult =
        if (device == null) PhoneLink.ContinueResult.PICKUP
        else phoneLink?.continueFrom(device, allowed) ?: PhoneLink.ContinueResult.PICKUP

    internal fun sharingWaitingChanged() = onWorker { configureLive() }

    internal fun refreshSharing(scope: AppScope) = onWorker {
        if (sharingUse(scope)) configureLive(refresh = true)
    }

    private fun sharingRouteMissing(scope: AppScope) {
        tellLine(buildJsonObject {
            put("check_hello", buildJsonObject { put("scope", scope.wire) })
        })
    }

    internal fun sharingFetched(fetch: SharingFetch, cursor: JsonPrimitive?) = onWorker {
        tellLine(buildJsonObject {
            put("fetched", buildJsonObject {
                put("scope", fetch.scope.wire)
                put("fetch", fetch.number)
                put("page", cursor?.let { buildJsonObject { put("cursor", it); put("more", false) } } ?: JsonNull)
            })
        })
    }

    /** The line time last handed to core (on the worker): a line block's `next_ms` is judged
     *  against the step that produced it (P44, the line clock's backstop). */
    private var lineAt = 0L

    private fun lineNow(): Long = elapsed().also { lineAt = it }

    private fun tellLine(event: JsonObject) = deliverLine(event, reportReceipt = false)

    /** The permit names the attempt that physically finished. Core can still
     * accept that receipt when new account input is fenced. */
    private fun tellReportReceipt(event: JsonObject) = deliverLine(event, reportReceipt = true)

    private fun deliverLine(event: JsonObject, reportReceipt: Boolean) {
        if (machine == 0L || !reportReceipt && (stopped.get() || criticalKeepFailed)) return
        checkResume()
        if (!reportReceipt && criticalKeepFailed) return
        linkReduction {
            val out = Core.nexusLineEvent(machine, event, lineNow(), given())
            lineEventForTests?.invoke(event)
            phoneLink?.ingress(out)
            if (!stopped.get() && !criticalKeepFailed) {
                applyOut(out, false, false)
            } else {
                // Receive any cancellations, without starting new work past the fence.
                (out["line"] as? JsonObject)?.let { live?.receive(it, lineAt) }
            }
        }
    }

    /** Called on the worker while the transport is waiting at its write. The returned grant
     * is consumed by that write alone. */
    private fun lineGrant(permit: JsonObject): JsonObject? {
        if (machine == 0L || stopped.get() || criticalKeepFailed || offlineNow()) return null
        checkResume()
        if (criticalKeepFailed) return null
        val app = liveApp?.takeIf { it.verified && !it.offline && it.scope.matchesKept(parts.saved) } ?: return null
        val line = permit["line"] as? JsonObject ?: return null
        if (line["account_generation"] != app.scope.wire["generation"]) return null
        return linkReduction {
            val out = Core.nexusLinePermit(machine, permit, lineNow())
            phoneLink?.ingress(out)
            (out["line"] as? JsonObject)?.let { line ->
                live?.let { it.apply(it.receive(line, lineAt)) }
            }
            out["line_send"] as? JsonObject
        }
    }

    /** How many times core has been told to look again at the app's coming to the front (for
     *  the tests). */
    internal val rechecksTold = java.util.concurrent.atomic.AtomicInteger()

    /**
     * The app has come to the front by the person's hand: the person is waiting for the server
     * (`Press::WaitingForServer`, core C32), so an unverified session is asked about at once,
     * or within 15 s of the last check, and the library's series is brought to its quick
     * spacing. The re-checks between are the library's own series (core C29, pinned since P39):
     * the app's own loop is gone, since each of its firings would restart the library's quick
     * phase (review of C29, its MUST). (A repeated "network up" no longer asks: C31.)
     */
    fun cameToFront() = onWorker {
        checkResume()
        val app = liveApp
        if (app == null || app.verified || app.offline || offlineNow() || stopped.get()) return@onWorker
        rechecksTold.incrementAndGet()
        waitingTold.incrementAndGet()
        tell(WAITING_FOR_SERVER)
    }

    /**
     * The person is waiting for the server (core C32): made at a PRESS that needs the server
     * while the session may be unverified, before the call the press makes. Core asks nothing
     * when the session is verified, signed out or Offline, and at most once in 15 s otherwise.
     * Never from a timer, a poll, a recomposition or a worker: every caller is a person's press
     * (P39, listed in its report).
     */
    /** P95: a check asked for by "Try again" is out, until it is answered. */
    val checkPressed = kotlinx.coroutines.flow.MutableStateFlow(false)
    private var pressChecked = false
    /** P95: "Try again" while refused: core's check now if its own limit allows (C80); [sent]: whether its answer held one. */
    fun checkMusicNow(sent: (Boolean) -> Unit) = onWorker { pressChecked = false; if (machine != 0L) tell(CHECK_MUSIC_NOW); sent(pressChecked) }

    fun waitingForServer() = onWorker {
        if (machine == 0L) return@onWorker
        waitingTold.incrementAndGet()
        tell(WAITING_FOR_SERVER)
    }

    /** How many times the person's waiting was told to core (for the tests). */
    internal val waitingTold = java.util.concurrent.atomic.AtomicInteger()
    /** Presses of the recap choice told to the machine (for the tests: its inputs). */
    internal val recapChoicesTold = java.util.concurrent.atomic.AtomicInteger()

    internal fun featureOnline(scope: AppScope): Boolean =
        !stopped.get() && !offlineNow() && appSession.value?.let { it.scope == scope && it.verified && !it.offline } == true

    /** A requests call, through [RequestsDoor]: two at once, a change ahead of waiting
     *  reads, so requests never crowd core's app calls (sharing keeps its own). */
    internal suspend fun postRequest(endpoint: FeatureEndpoint, body: String): FeatureResult =
        requestsDoor.through(body) {
            postFeature(endpoint.scope, FeaturePost("/nexus/api/requests", body), endpoint::active)
        }

    /**
     * One app call through core (P80 N1, C61 L1/L2). **Only core completes it**: the result is
     * core's `app_result`, delivered as decided (for the account it was decided for, whoever is
     * signed in by then), and core is told `app_taken` once it is. The phone decides nothing:
     * - Not handed to a machine (none, or the session not usable now): core never had it,
     *   stopped.
     * - At its own time limit the caller reads core: a deed written and not yet decided waits
     *   for core's own limits ([WRITTEN_GRACE_MS]); else core is told `app_cancelled` and its
     *   result is what the caller gets (a deed written: not known; else not reached or stopped).
     * - The caller cancelled (its screen gone): core is told `app_cancelled`; core still settles
     *   the call and its result is taken, for nobody.
     * Nothing here waits on a lock across a call into core, the UI or the network, and no wait
     * is unbounded: with the machine gone, stopped.
     */
    internal suspend fun postFeature(
        scope: AppScope,
        post: FeaturePost,
        allowed: () -> Boolean = { true },
        sharing: Boolean = false,
        stats: StatsAttempt? = null,
    ): FeatureResult {
        val request = featureNumbers.incrementAndGet()
        val done = CompletableDeferred<FeatureResult>()
        onWorker {
            if (machine == 0L || !canUseFeature(scope) || !allowed()) {
                done.complete(FeatureResult.Stopped)
                return@onWorker
            }
            if (stats != null) {
                statsRegister(machine, request, stats)
                statsRequests[stats.owner to stats.call] = request
            }
            features[request] = FeatureFlight(scope, post.deletesHistory, sharing, done, allowed, stats)
            tell(buildJsonObject {
                put("app_post", buildJsonObject {
                    put("request", request)
                    put("scope", scope.wire)
                    put("path", post.path)
                    put("body", post.body)
                })
            })
        }
        if (stopped.get()) done.complete(FeatureResult.Stopped)
        try {
            withTimeoutOrNull(featureWithinMs) { done.await() }?.let { return it }
            // The caller's own limit decides nothing: a deed written is core's to end.
            if (onWorkerAnswer { featureWaitsForCore(request) } == true) {
                withTimeoutOrNull(writtenGraceMs) { done.await() }?.let { return it }
            }
            onWorker { giveUp(request) }
            return withTimeoutOrNull(GIVEN_UP_MS) { done.await() } ?: FeatureResult.Stopped
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { onWorker { giveUp(request) } }
            throw cancelled
        }
    }

    private fun canUseFeature(scope: AppScope): Boolean =
        !stopped.get() && !criticalKeepFailed && !offlineNow() && liveApp?.scope == scope &&
            liveApp?.offline == false && featureSession.value?.scope == scope

    /** The session core has signed in now (its life may have moved before it is published),
     *  Offline or not. */
    internal fun coreSession(): AppScope? = liveApp?.scope

    internal fun statsMachine(): Long = machine
    internal fun statsOffline(): Boolean = stopped.get() || criticalKeepFailed || offlineNow()
    internal fun statsPublishedScope(): AppScope? = featureSession.value?.scope

    internal fun revokeStats(owner: Long, callId: Long) = onWorker {
        val request = statsRequests.remove(owner to callId) ?: return@onWorker
        val flight = features[request]
        if (flight != null) flight.localWithdraw = true
        if (machine != 0L) statsRetire(machine, request)
        giveUp(request)
    }

    private fun statsRegister(machineNumber: Long, request: Long, stats: StatsAttempt) {
        safe {
            Core.nexusCall(buildJsonObject {
                put("machine", machineNumber)
                put("stats_register", buildJsonObject {
                    put("request", request)
                    put("owner", stats.owner)
                    put("source", stats.source)
                    put("generation", stats.generation)
                    put("call", stats.call)
                    put("attempt", stats.attempt)
                })
            })
        }
    }

    private fun statsRetire(machineNumber: Long, request: Long) {
        safe {
            Core.nexusCall(buildJsonObject {
                put("machine", machineNumber)
                put("stats_retire", buildJsonObject { put("request", request) })
            })
        }
    }
    /** On [worker]: core holds this call's deed as written and has given no result yet. */
    private fun featureWaitsForCore(request: Long): Boolean {
        if (request !in features || request in featureResults || machine == 0L) return false
        val answer = safe { Core.nexusCall(buildJsonObject {
            put("machine", machine)
            put("call", buildJsonObject { put("app_call", buildJsonObject { put("request", request) }) })
        }) } ?: return false
        return (answer["written"] as? JsonPrimitive)?.booleanOrNull == true && answer["result"].let { it == null || it is JsonNull }
    }

    /** On [worker]: the caller stopped waiting. Core settles the call (`app_cancelled`) and its
     *  result comes as any other; nothing is completed here. */
    private fun giveUp(request: Long) {
        val flight = features[request] ?: return
        flight.stats?.let { stats ->
            if (statsRequests[stats.owner to stats.call] == request) statsRequests.remove(stats.owner to stats.call)
            if (machine != 0L) statsRetire(machine, request)
        }
        if (flight.givenUp) return
        flight.givenUp = true
        tell(buildJsonObject { put("app_cancelled", buildJsonObject { put("request", request) }) })
    }

    /** Runs [step] on [worker] and gives its answer; null if the worker cannot (stopped). */
    private suspend fun <T> onWorkerAnswer(step: () -> T): T? = withContext(Dispatchers.IO) {
        if (stopped.get()) return@withContext null
        try {
            worker.submit<T> { if (stopped.get()) null else step() }.get(STOP_SECONDS * 5, TimeUnit.SECONDS)
        } catch (_: Exception) {
            null
        }
    }

    /** Close retired calls before publishing app results or a new account. A call registered
     * after this snapshot checks its own registration before trying to connect. */
    private fun cancelRetiredAsks(calls: Map<JsonPrimitive, Call>) {
        if (calls.isEmpty()) return
        if (stopped.get()) {
            calls.values.forEach(Call::cancel)
            return
        }
        // Only a request made with a session's authority belongs to the retired account.
        // Core can stop waiting for an anonymous hello while its socket is still reading.
        val accountCalls = calls.filterValues { it.request().header("Authorization") != null }
        if (accountCalls.isEmpty()) return
        Core.nexusRetiredAsks(machine, accountCalls.keys).forEach { accountCalls[it]?.cancel() }
    }

    /** A feature scope is usable only once the kept session and the journal agree with core. */
    private fun publishFeatures() {
        val app = liveApp?.takeIf { !criticalKeepFailed && it.scope.matchesKept(parts.saved) && it.scope != failedLifeMove }
        featureSession.value = app
        val device = parts.saved?.get("device") as? JsonPrimitive
        // (Without `checking`: a flip of it alone redraws the screens that show it, and runs none
        // of the sharing and line work keyed on this session. Review of P39, M3.)
        sharingState.value = if (live == null || app == null || device == null) null else SharingSession(
            app.copy(checking = false), liveCapability.value, JsonObject(app.scope.wire.filterKeys { it in SHARING_OWNER_KEYS } + ("device" to device)),
        )
        if (app?.scope != sharingClock?.scope || app?.offline == true || app?.verified == false) sharingClock = null
        listening.sessionChanged(app)
        statsSignIn?.takeIf { it == app?.scope }?.let { scope ->
            statsSignIn = null
            if (app?.verified == true && !app.offline && app.statsOverview) statsSignedIn(scope)
        }
        // P80 N1 (C61 L1, L2): each result as core decided it, for the call's own account; its
        // caller checks what it needs of who is signed in now. Published here, after the
        // journal has made what this turn changed (a life moved is kept first).
        val results = featureResults.toMap()
        featureResults.clear()
        for ((request, result) in results) {
            val flight = features.remove(request) ?: continue
            flight.stats?.let { stats ->
                if (statsRequests[stats.owner to stats.call] == request) statsRequests.remove(stats.owner to stats.call)
                if (machine != 0L) statsRetire(machine, request)
            }
            deliver(request, flight, FeatureResult.fromCore(result, flight.answer), app)
        }
    }

    /** Hands core's result to the caller and tells core it was taken (after this turn). */
    private fun deliver(request: Long, flight: FeatureFlight, answer: FeatureResult, app: AppSession?) {
        if (answer is FeatureResult.Checked && answer.status == 200 && app?.scope == flight.scope && !app.offline) {
            answer.clock?.let { heardSharingClock(flight.scope, it) }
        }
        flight.done.complete(answer)
        onWorker { if (machine != 0L) tell(buildJsonObject { put("app_taken", buildJsonObject { put("request", request) }) }) }
    }

    /**
     * Stops admitting requests and closes the account and its live line. The machine processes
     * `{"stop":{}}` and releases its place in the library. Its outstanding requests are cancelled.
     */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        listening.shutdown()
        phoneLink?.shut()
        val closer = {
            live?.cancelSocket()
            if (oneHostLine) quiet { live?.finishReportWrites() }
            quiet {
                worker.submit {
                    live?.stop()
                    unlinkedWake?.replace(null, elapsed(), null)
                    pendingLineInput = null
                    liveCapability.value = false
                    featureSession.value = null
                    featureOwner.value = null
                    keptHeld.value = null
                    val number = machine
                    // P80 N1 (C61 L1): core gives every call still open its one result as it
                    // stops (written: not known; else stopped); those are delivered as decided.
                    // A call core never had (not yet handed over) is stopped.
                    val decided = if (number == 0L) null else safe {
                        Core.nexusCall(buildJsonObject { put("machine", number); put("call", buildJsonObject { put("stop", buildJsonObject {}) }) })
                    }
                    val given = (decided?.get("app_results") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                        .mapNotNull { row -> (row["request"] as? JsonPrimitive)?.longOrNull?.let { it to row["result"] } }.toMap()
                    for ((request, flight) in features) {
                        val result = given[request] ?: featureResults[request]
                        flight.done.complete(result?.let { FeatureResult.fromCore(it, flight.answer) } ?: FeatureResult.Stopped)
                    }
                    features.clear()
                    statsRequests.clear()
                    featureResults.clear()
                    if (number != 0L) {
                        quiet { Core.nexusCall(buildJsonObject { put("machine", number); put("close", true) }) }
                        machine = 0L
                        machineChoice = null
                    }
                }.get(STOP_SECONDS, TimeUnit.SECONDS)
            }
            quiet { cancelRetiredAsks(HashMap(inFlight)) }
            quiet { http?.connectionPool?.evictAll() }
            quiet { worker.shutdownNow() }
            quiet { calls.shutdownNow() }
            @OptIn(okhttp3.internal.OkHttpInternalApi::class)
            quiet { backend.shutdown() }
            @OptIn(okhttp3.internal.OkHttpInternalApi::class)
            quiet { backend.executor.shutdownNow() }
        }
        try {
            namedNexusThread("nexus-closer").newThread(closer).start()
        } catch (e: Exception) {
            closer()
        } catch (e: Error) {
            closer()
        }
    }

    /** Runs `step` on the machine's thread; whatever fails in it ends there. */
    private fun onWorker(step: () -> Unit) {
        if (stopped.get()) return
        try {
            worker.execute {
                try {
                    if (!stopped.get()) step()
                } catch (e: Exception) {
                    // (A refusal of the library's, an interrupt while it is let go of: nothing it
                    // was doing is the app's to fail over.)
                    lastFailure = e
                } catch (e: LinkageError) {
                    lastFailure = e
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
        }
    }

    /** One call to the machine, and everything it gives back done, in its order. On [worker].
     *  A sign-out can always go through, including after a failed keep. */
    private fun call(envelope: JsonObject, atStart: Boolean = false) {
        val happened = envelope["happened"] as? JsonObject
        val event = happened?.get("event") as? JsonObject
        val press = event?.get("pressed") as? JsonObject
        val signOut = press?.containsKey("sign_out") == true
        if (criticalKeepFailed && !signOut) return
        accountCallForTests?.invoke(envelope)
        linkReduction {
            val out = Core.nexusCall(buildJsonObject {
                put("machine", machine)
                put("call", envelope)
                put("offline_here", offlineNow())
            })
            phoneLink?.ingress(out)
            if (press?.containsKey("check_music_now") == true) pressChecked = (out["do"] as? JsonArray).orEmpty()
                .any { (it as? JsonObject)?.containsKey("check_music") == true }.also { if (it) checkPressed.value = true }
            applyOut(out, atStart, signOut)
        }
    }

    /** A queued player callback can resume after the roster and account fences are published. */
    private inline fun <T> linkReduction(reduce: () -> T): T {
        val link = phoneLink ?: return reduce()
        link.reducing()
        return try {
            reduce()
        } finally {
            link.reduced()
        }
    }

    private fun applyOut(out: JsonObject, atStart: Boolean, signOut: Boolean) {
        val does = (out["do"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: run {
            lastFailure = IllegalStateException("The shared machine refused an event.")
            return
        }
        if (inFlight.isNotEmpty()) cancelRetiredAsks(HashMap(inFlight))
        // The account output owns a full wake replacement. Omission means that the
        // preceding deadline is no longer due, including on a phone without a live driver.
        val lineWire = out["line"] as? JsonObject ?: emptyLine
        val line = live?.receive(lineWire, lineAt)
        unlinkedWake?.replace((lineWire["next_ms"] as? JsonPrimitive)?.longOrNull, lineAt, ::wakeAccount)
        if (live != null) {
            liveCapability.value = (out["live_supported"] as? JsonPrimitive)?.booleanOrNull == true
        }
        (out["connect_shows"] as? JsonObject)?.let { connectShown.value = ConnectShows.read(it) }
        val wasSigningIn = signingIn
        signingIn = (out["is_signing_in"] as? JsonPrimitive)?.booleanOrNull == true
        val nextApp = (out["app_session"] as? JsonObject)?.let(AppSession::read)?.copy(
            lyricsSearch = (out["lyrics_search_supported"] as? JsonPrimitive)?.booleanOrNull == true,
            statsOverview = (out["stats_overview_supported"] as? JsonPrimitive)?.booleanOrNull == true,
            statsLookback = (out["stats_lookback_supported"] as? JsonPrimitive)?.booleanOrNull == true,
            name = (out["account_name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
        if (liveApp != null && nextApp?.scope != liveApp?.scope) {
            val before = liveApp
            phoneLink?.retireAccount(sameAccount = nextApp != null && before != null && nextApp.scope.sameSession(before.scope),
                next = nextApp?.scope?.person)
        } else if (liveApp == null && nextApp != null) {
            // Signed in: the bridge drives this account's device (its refusals are its own).
            phoneLink?.accountIs(nextApp.scope.person)
        }
        if (wasSigningIn && !signingIn && nextApp?.scope != liveApp?.scope) statsSignIn = nextApp?.scope
        if (statsSignIn != nextApp?.scope) statsSignIn = null
        liveApp = nextApp
        // Requests can keep its navigation decision while the new life is being kept.
        // The transport still requires a fully published feature session.
        featureOwner.value = nextApp?.scope
        if (featureSession.value?.scope != liveApp?.scope) featureSession.value = null
        machineChoice = (out["recap_choice"] as? JsonObject)?.let(JournalScope::read)
        turns++
        // A2 (R-A2P round 2, item 1): core's Off holds at once, before this batch can wait behind
        // the journal writer: what is captured meanwhile does not go into the recap form.
        recording?.offSaid(recapOffsSaid(out), turns)
        ready.addLast(Effects(
            if (recording?.recapEnabled == true) withRecapEffects(does, out) + heldEffects(out) else does, atStart, signOut, line,
            (out["sign_in_is_error"] as? JsonPrimitive)?.booleanOrNull == true,
            out["recording_notice_acknowledged"] as? JsonObject,
            turn = turns,
        ))
        drain()
    }

    private fun drain() {
        while (awaiting == null && ready.isNotEmpty()) {
            val batch = ready.removeFirst()
            if (!criticalKeepFailed || batch.signOut) doAll(batch) else stageResults(batch.items)
        }
        if (awaiting == null) {
            publishFeatures()
            configureLive()
            if (awaiting == null) {
                val input = pendingLineInput
                pendingLineInput = null
                input?.invoke()
            }
        }
    }

    private fun acceptLineInput(step: () -> Unit) {
        if (awaiting == null) step() else pendingLineInput = step
    }

    /** The journal's writer has made a change, or could not: what waited behind it is done now,
     *  in its order, either way. (A change not made leaves events that may be read and sent
     *  again, which the backend takes once by their ids; holding the rest behind a journal that
     *  cannot write would hold the sign-in itself.) */
    private fun resume(waited: Awaiting, made: Boolean) {
        if (awaiting !== waited) return
        awaiting = null
        if (!made) lastFailure = IllegalStateException("the journal did not make ${waited.change.keys}")
        if ("life_moved" in waited.change) {
            failedLifeMove = if (made) null else liveApp?.scope?.takeIf { it.matchesKept(parts.saved) }
        }
        // (A life moved: the journal has the new one already, published at its Keep; told again,
        // which is nothing if it is the same.)
        publish()
        ready.addFirst(waited.rest)
        drain()
        if (live != null && made && "taken" in waited.change) {
            featureSession.value?.scope?.let(::refreshSharing)
        }
    }

    private data class PreparedHttpWrite(val machine: Long, val request: Long?, val feature: FeatureFlight?)

    /** Publish any offline or resume change before the transport reaches its header write. */
    private fun prepareHttpWrite(request: Long?): PreparedHttpWrite? = try {
        worker.submit<PreparedHttpWrite?> {
            if (machine == 0L || stopped.get() || criticalKeepFailed) return@submit null
            checkResume()
            if (criticalKeepFailed) return@submit null
            val offline = offlineNow()
            if (offline != toldOffline) tellOffline(offline)
            if (offline) return@submit null
            val feature = if (request == null) null else features[request] ?: return@submit null
            if (feature != null && (feature.givenUp || !feature.allowed() || !canUseFeature(feature.scope))) return@submit null
            val stats = feature?.stats
            if (stats != null && !stats.onAdmit(stats)) {
                feature.localWithdraw = true
                return@submit null
            }
            PreparedHttpWrite(machine, request, feature)
        }.get()
    } catch (_: Exception) {
        null
    }

    /** Sample the registered ask immediately before OkHttp starts writing its headers.
     *  For LBQ stats reads, replaces the separate `waits_for` path with the single combined
     *  native `stats_write` operation (lock order `machine -> registered feature/ask -> owner`). */
    private fun mayWriteHttp(
        prepared: PreparedHttpWrite,
        id: JsonPrimitive,
        onGrantedAsk: (Long) -> Unit = {},
    ): Boolean {
        if (machine != prepared.machine || stopped.get() || criticalKeepFailed || offlineNow()) return false
        val feature = prepared.feature
        if (feature != null && (feature.givenUp || !feature.allowed() ||
            featureSession.value?.scope != feature.scope)) return false
        val stats = feature?.stats
        val reqId = prepared.request
        if (stats != null && reqId != null) {
            val askId = id.longOrNull ?: return false
            val decision = try {
                stats.onWrite(prepared.machine, reqId, askId, elapsed(), offlineNow(), featureSession.value?.scope, stats)
            } catch (closed: CoreException) {
                if (!stopped.get()) throw closed
                return false
            }
            if (!decision.allowed) {
                if (decision.withdraw) feature.localWithdraw = true
                return false
            }
            // Native claim recorded `granted_ask = askId`: register cleanup unconditionally
            // so `transport_ended(askId)` always runs even if shutdown races this return.
            onGrantedAsk(askId)
            return !stopped.get() && !criticalKeepFailed
        }
        val check = buildJsonObject {
            put("waits_for", buildJsonObject { put("ask", id); put("at_ms", elapsed()) })
        }
        accountCallForTests?.invoke(check)
        return try {
            val answer = Core.nexusCall(buildJsonObject { put("machine", prepared.machine); put("call", check) })
            !stopped.get() && !criticalKeepFailed && (answer["waits"] as? JsonPrimitive)?.booleanOrNull == true
        } catch (closed: CoreException) {
            if (!stopped.get()) throw closed
            false
        }
    }

    private fun given(): JsonObject {
        val now = System.currentTimeMillis()
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        return buildJsonObject {
            put("now_ms", now)
            put("local_offset_minutes", TimeZone.getDefault().getOffset(now) / 60_000)
            put("random", bytes.joinToString("") { "%02x".format(it) })
        }.also { bytes.fill(0) }
    }

    private fun writeFailed(what: String) {
        lastFailure = IllegalStateException("could not write $what")
    }

    private fun keepFailed(what: String) {
        writeFailed(what)
        criticalKeepFailed = true
        keptHeld.value = null
        side.notKept()
        showKeepFailure(showing.value ?: NexusShown.of(JsonObject(emptyMap())))
    }

    private fun showKeepFailure(shown: NexusShown) {
        showing.value = shown.copy(
            screen = if (parts.session) "signed_in" else "sign_in",
            signIn = shown.signIn.copy(state = "not_kept", words = "", waitS = null, isError = true),
        )
    }

    /**
     * Do each effect in order. A failed sign-in or device key keep stops its batch.
     * A failed note must never prevent sign-out. Keep the notes with the sign-in in one
     * replacement when possible. If that write fails at sign-out, unlink the file so
     * the session cannot come back, and tell the backend from the note in memory.
     */
    private fun doAll(batch: Effects) {
        val does = batch.items
        fun rememberNotice() {
            batch.noticeAcknowledged?.let {
                noticesSeen = kept.rememberNotice(noticesSeen, it)
            }
        }
        if (batch.atStart) rememberNotice()
        var parts = this.parts
        var dirty = false
        var keepSaved = false
        var forgot = false
        fun flush(): Boolean {
            if (!dirty) return true
            if (!kept.save(parts)) {
                if (keepSaved) {
                    keepFailed("the sign-in")
                    return false
                }
                writeFailed("the sign-out records")
                if (forgot && !kept.forgetSignIn()) writeFailed("the removal of the sign-in")
            }
            val outgoing = this.parts.account
            this.parts = parts
            dirty = false
            if (keepSaved) {
                savedCouldNotOpen = false
                rememberNotice()
            }
            keepSaved = false
            publish()
            if (forgot) side.musicForgotten(outgoing, leaveOffline = batch.signOut)
            forgot = false
            return true
        }
        for ((index, thing) in does.withIndex()) {
            val (kind, value) = thing.entries.singleOrNull() ?: continue
            val inFile = when (kind) {
                "keep" -> (value as? JsonObject)?.keys?.singleOrNull().let { it == "saved" || it == "note" }
                "forget" -> (value is JsonPrimitive && value.contentOrNull == "saved") || (value is JsonObject && (value["note"] is JsonObject || value["unreadable_note"] is JsonObject))
                else -> false
            }
            if (inFile) dirty = true else if (!flush()) return stageResults(does.subList(index, does.size))
            when (kind) {
                "keep" -> {
                    val (part, kept) = (value as? JsonObject)?.entries?.singleOrNull() ?: continue
                    when (part) {
                        "device_secret" -> {
                            val provisional = batch.atStart && savedCouldNotOpen
                            if (!provisional && !this.kept.keepDeviceSecret(kept)) {
                                keepFailed("the device key")
                                return stageResults(does.subList(index + 1, does.size))
                            }
                        }
                        "saved" -> (kept as? JsonObject)?.let {
                            parts = parts.withSaved(it)
                            keepSaved = true
                        }
                        "note" -> (kept as? JsonObject)?.let { parts = parts.withNote(it) }
                        // A read after a failed keep is answered with no report.
                        "diag_schedule" -> {
                            scheduleKept = this.kept.keepDiagSchedule(kept)
                            if (!scheduleKept) writeFailed("the Diagnostics schedule")
                        }
                    }
                }
                "forget" -> when {
                    value is JsonPrimitive && value.contentOrNull == "saved" -> {
                        parts = parts.withSaved(null)
                        forgot = true
                    }
                    value is JsonPrimitive && value.contentOrNull == "device_secret" -> if (!this.kept.forgetDeviceSecret()) writeFailed("the removal of the device key")
                    value is JsonPrimitive && value.contentOrNull == "diag_schedule" -> {
                        scheduleKept = false
                        if (!this.kept.forgetDiagSchedule()) writeFailed("the removal of the Diagnostics schedule")
                    }
                    // (The person's choice did not read: none made, and the file goes.)
                    value is JsonPrimitive && value.contentOrNull == "diagnostics" -> recording?.let { safe { it.diagnostics.forgetChoice() } }
                    value is JsonObject && value["note"] is JsonObject -> (value["note"] as JsonObject).let { note ->
                        val backend = (note["backend_id"] as? JsonPrimitive)?.content
                        val session = (note["session"] as? JsonPrimitive)?.content
                        if (backend != null && session != null) parts = parts.withoutNote(backend, session)
                    }
                    // (By its place as handed to `start`: the slots are never shifted.)
                    value is JsonObject && value["unreadable_note"] is JsonObject ->
                        (((value["unreadable_note"] as JsonObject)["index"]) as? JsonPrimitive)?.content?.toIntOrNull()?.let { parts = parts.withoutNoteAt(it) }
                }
                "show" -> (value as? JsonObject)?.let {
                    var shown = NexusShown.of(it, batch.signInIsError)
                    val before = showing.value?.password
                    var password = shown.password
                    password.waitS?.let { seconds ->
                        val until = if (before != null && before.attempt == password.attempt && before.waitS == seconds) {
                            before.retryAt
                        } else elapsed() + seconds * 1_000
                        val waitWords = Core.nexusForm(buildJsonObject {
                            put("kind", "password_wait")
                            put("too_many_tries", password.state == "too_many_tries")
                        })["words"] as JsonPrimitive
                        password = password.copy(words = waitWords.content, retryAt = until)
                        shown = shown.copy(password = password)
                    }
                    if (password.attempt != 0uL && password.words.isNotEmpty() &&
                        (before?.attempt != password.attempt || before?.words.isNullOrEmpty())
                    ) side.passwordResult(password.words)
                    when {
                        criticalKeepFailed -> showKeepFailure(shown)
                        savedCouldNotOpen && shown.screen == "sign_in" && shown.signIn.state == "idle" ->
                            showing.value = shown.copy(signIn = shown.signIn.copy(state = "not_opened", isError = true))
                        else -> showing.value = shown
                    }
                }
                "hand" -> (value as? JsonObject)?.let { hand(it, batch.atStart) }
                "recap_status" -> showRecapStatus(value as? JsonObject)
                "recap_choice" -> showRecapChoice(value as? JsonObject, batch.turn)
                "held_status" -> showHeld(value as? JsonObject)
                // (How the question ended, core's words: said once, as a passing message for this person.)
                "held_said" -> (value as? JsonPrimitive)?.contentOrNull?.let { words ->
                    sayHeld(words, liveApp?.scope?.person ?: featureSession.value?.scope?.person)
                }
                "recap_journal" -> (value as? JsonObject)?.let { change ->
                    if ("taken" in change) listening.eventsSent()
                    val waited = Awaiting(batch.copy(items = does.subList(index + 1, does.size)), thing)
                    val recorder = recording
                    if (recorder != null) {
                        awaiting = waited
                        val done = safe {
                            recorder.recapEffect(change, sink, batch.turn) { made -> onWorker { resume(waited, made) } }
                        }
                        if (done == null) onWorker { resume(waited, false) }
                        return
                    }
                }
                "journal" -> (value as? JsonObject)?.let { change ->
                    if ("taken" in change) listening.eventsSent()
                    // A change to the journal: what follows waits for the writer to have made it.
                    if (journal(change, batch.copy(items = does.subList(index + 1, does.size)))) return
                }
                "ask" -> (value as? JsonObject)?.let(::send)
                "check_music" -> (value as? JsonObject)?.let(::checkMusic)
                "app_result" -> (value as? JsonObject)?.let(::stageResult)
            }
        }
        if (flush()) batch.line?.let { live?.apply(it) }
    }

    private fun stageResult(given: JsonObject) {
        val request = (given["request"] as? JsonPrimitive)?.longOrNull
        val result = given["result"]
        if (request != null && result != null && result !is JsonNull) {
            if (request in features) featureResults[request] = result
            // (A call this phone no longer holds: taken, so core can forget it.)
            else onWorker { if (machine != 0L) tell(buildJsonObject { put("app_taken", buildJsonObject { put("request", request) }) }) }
        }
    }

    /**
     * P80 closing round (C1): a batch cut short by a failed keep (storage full) still hands on
     * the results core decided in it: a delete done at the server is said done, and its history
     * cleaned, while the keep's failure is said on its own (`keepFailed`). Nothing else of the
     * batch is done.
     */
    private fun stageResults(items: List<JsonObject>) {
        for (thing in items) (thing["app_result"] as? JsonObject)?.let(::stageResult)
    }

    /** Hands the player what the machine said (`Do::Hand`), in its place among the rest. */
    private fun hand(hand: JsonObject, atStart: Boolean) {
        val (kind, value) = hand.entries.singleOrNull() ?: return
        val body = value as? JsonObject ?: return
        val generation = (body["generation"] as? JsonPrimitive)?.content ?: return
        when (kind) {
            "login" -> (body["login"] as? JsonObject)?.let(KeptMusic::of)?.let { music ->
                val account = parts.account
                if (atStart && account != null) side.restored(music, account, generation) else side.handLogin(music, account, generation)
            }
            "refused" -> (body["count"] as? JsonPrimitive)?.content?.let { side.refused(it, generation) }
            // Another account signed in with no music login: the old one is not the
            // player's any more (what is on the phone stays).
            "no_login" -> side.noLogin()
        }
    }

    private fun checkMusic(body: JsonObject) {
        val count = (body["count"] as? JsonPrimitive)?.content ?: return
        val generation = (body["generation"] as? JsonPrimitive)?.content ?: return
        side.checkMusic(count, generation) { outcome -> checkPressed.value = false; musicChecked(count, generation, outcome) }
    }

    /**
     * **The sending half's things to do** (`Do::Journal`), done by the journal and Diagnostics
     * (`NexusRecording`): a read goes to the journal's READER (or Diagnostics' own thread) and is
     * answered later through [sink]; a change goes to the journal's writer, and **what the machine
     * said after it waits until the writer has made it** (never waited for here). True when the
     * rest now waits. With no recording (a test of the sign-in alone), every read is answered with
     * nothing waiting.
     */
    private fun journal(thing: JsonObject, rest: Effects): Boolean {
        val (kind, value) = thing.entries.singleOrNull() ?: return false
        val body = value as? JsonObject ?: return false
        val recording = recording
        if (recording == null) {
            val read = body["read"] as? JsonPrimitive ?: return false
            when (kind) {
                "read_events" -> {
                    val account = body["account"] ?: return false
                    val life = body["life"] ?: return false
                    happened(buildJsonObject {
                        put("events_read", buildJsonObject { put("read", read); put("account", account); put("life", life); put("events", JsonArray(emptyList())) })
                    })
                }
                "read_diagnostics" -> happened(buildJsonObject {
                    put("diagnostics_read", buildJsonObject { put("read", read); put("text", JsonNull) })
                })
            }
            return false
        }
        if (kind == "read_events" || kind == "read_diagnostics") {
            safe { recording.journal(thing, scheduleKept, sink) { } }
            return false
        }
        val waited = Awaiting(rest, thing)
        awaiting = waited
        val done = safe {
            // (Called on the writer's thread, or at once: only puts the rest on this thread.)
            recording.journal(thing, scheduleKept, sink) { made -> onWorker { resume(waited, made) } }
        }
        if (done == null) onWorker { resume(waited, false) }
        return true
    }

    /** Sends one ask, once, on the requests' threads, and tells the machine what came of it.
     *  The machine grants the ask at the send itself, after connecting. Cancel a dropped
     *  ask in core so its registration and any waiting caller can be released. */
    private fun send(ask: JsonObject) {
        val id = ask["id"] as? JsonPrimitive ?: return
        val request = (ask["app_request"] as? JsonPrimitive)?.longOrNull
        val statsAttempt = if (request != null) {
            val flight = features[request] ?: run { happened(cancelledAsk(id)); return }
            flight.ask = id
            flight.stats
        } else null
        try {
            calls.execute {
                var sample: SharingClock.Sample? = null
                var localWithdraw = false
                val result = try {
                    beforeAsk?.invoke(this)
                    if (stopped.get()) cancelledAsk(id)
                    else outcome(id, ask, request, statsAttempt, { sample = it }) { localWithdraw = true }
                } catch (e: Exception) {
                    failed(id, "connect", null)
                } catch (e: LinkageError) {
                    failed(id, "connect", null)
                }
                if (request == null) {
                    happened(result)
                } else {
                    onWorker { featureAnswered(request, result, sample, localWithdraw) }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            happened(cancelledAsk(id))
        }
    }

    /** P80 N1 (C61 L1): whatever came of a call's ask goes to core, which alone decides the
     *  call's result (a dropped ask: core holds it again, or settles it). For a deliberate local
     *  stats withdrawal, sends `app_cancelled` BEFORE `ask_cancelled` so core does not count
     *  the local decision against Reach. */
    private fun featureAnswered(
        request: Long,
        event: JsonElement,
        sample: SharingClock.Sample?,
        localWithdraw: Boolean = false,
    ) {
        val flight = features[request]
        if (flight == null || event is JsonObject && "ask_cancelled" in event) {
            if (localWithdraw || flight?.localWithdraw == true) giveUp(request)
            tell(event)
            return
        }
        val answered = (event as? JsonObject)?.get("answered") as? JsonObject
        val stamp = answered?.get("backend")
        if (stamp != null && stamp != flight.scope.wire["backend"]) {
            tell(event)
            return
        }
        val status = (answered?.get("status") as? JsonPrimitive)?.intOrNull
        val body = (answered?.get("body") as? JsonPrimitive)?.contentOrNull
        if (status != null && body != null) flight.answer = FeatureResult.Checked(status, body, sample)
        tell(event)
        // A missing route can return a plain HTTP error instead of a Nexus reply.
        if (flight.sharing && (status == 404 || status == 405)) sharingRouteMissing(flight.scope)
    }

    private fun backendHttp(): OkHttpClient = http ?: synchronized(this) {
        http ?: nexusHttp(calls, runner, sent, socketsForTests, org.medianexus.music.net.LocalDns(held = { side.permission != false }))
            .also { http = it }
    }

    private fun outcome(
        id: JsonPrimitive,
        ask: JsonObject,
        request: Long?,
        statsAttempt: StatsAttempt?,
        observed: (SharingClock.Sample?) -> Unit,
        onLocalWithdraw: () -> Unit,
    ): JsonElement {
        val url = (ask["url"] as? JsonPrimitive)?.contentOrNull?.toHttpUrlOrNull()
        // (The machine only ever asks over HTTPS, at the address the person typed: anything else
        // is not sent.)
        if (url == null || !url.isHttps) return failed(id, "connect", null)
        val post = (ask["method"] as? JsonPrimitive)?.contentOrNull == "POST"
        val authorization = (ask["authorization"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val body = (ask["body"] as? JsonPrimitive)?.contentOrNull.orEmpty().toByteArray(Charsets.UTF_8)
        val within = withinForTests ?: (ask["within_ms"] as? JsonPrimitive)?.longOrNull ?: 15_000L
        val most = (ask["max_body"] as? JsonPrimitive)?.longOrNull ?: 4096L
        val client = backendHttp()
        calling.incrementAndGet()
        var prepared: PreparedHttpWrite? = null
        var grantedAsk: Long? = null
        val sent = try {
            exchange(
                client, url, post, authorization, body, userAgent, within, most, reading,
                stillWanted = {
                    prepared = prepareHttpWrite(request)
                    if (prepared != null) afterHttpPreparedForTests?.invoke(url.encodedPath)
                    prepared != null
                },
                mayWrite = { prepared?.let { mayWriteHttp(it, id) { askId -> grantedAsk = askId } } == true },
                diagnosticsOff = { recording?.diagnostics?.explicitlyOff == true },
                clock = clock.takeIf { request != null },
                heardBackend = { stamp ->
                    happened(buildJsonObject {
                        put("response_head", buildJsonObject { put("ask", id); put("backend", stamp) })
                    })
                },
            ) { call ->
                inFlight[id] = call
                cancelRetiredAsks(mapOf(id to call))
            }
        } finally {
            inFlight.remove(id)
            calling.decrementAndGet()
            body.fill(0)
            // Always signal transport_ended for the granted ask after actual I/O ends,
            // even if the feature table or session closed immediately after native claim.
            grantedAsk?.let { askId ->
                statsAttempt?.onTransportEnded?.invoke(askId, statsAttempt)
            }
        }
        if (sent is Sent.Dropped && prepared?.feature?.localWithdraw == true) {
            onLocalWithdraw()
        }
        if (sent is Sent.Answer) {
            observed(sent.clock)
            if (sent.status == 200 && url.encodedPath == HELLO_PATH) heardHello(url, sent.body, sent.backend)
        }
        return when (sent) {
            is Sent.Answer -> buildJsonObject {
                put("answered", buildJsonObject {
                    put("ask", id)
                    put("status", sent.status)
                    sent.backend?.let { put("backend", it) }
                    // As text when it is UTF-8, as the core reads it; otherwise its bytes.
                    val text = utf8(sent.body)
                    if (text != null) put("body", text) else put("body_bytes", buildJsonArray { sent.body.forEach { add(JsonPrimitive(it.toInt() and 0xFF)) } })
                })
            }
            // **Where no connection was ever opened, where the address leads and whether the
            // permission is held** (6.4): the machine then says whether to ask for it.
            is Sent.Failed -> failed(id, sent.how, if (sent.how == "name" || sent.how == "connect") url.host else null)
            Sent.Dropped -> cancelledAsk(id)
        }
    }

    /** A `hello` answered: Diagnostics' default it says (14.3), for Diagnostics' state, once it is
     *  the backend signed in to (its origin and its id). Only what Diagnostics shows; whether
     *  anything is sent is the machine's. */
    private fun heardHello(url: okhttp3.HttpUrl, body: ByteArray, stamp: String?) {
        val hello = safe { kotlinx.serialization.json.Json.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject } ?: return
        val id = (hello["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length == 32 } ?: return
        if (stamp != null && stamp != id) return
        if ((hello["nexus"] as? JsonPrimitive)?.isString != true) return
        val default = (hello["diagnostics"] as? JsonPrimitive)?.booleanOrNull ?: true
        val has = JsonArray((hello["has"] as? JsonArray).orEmpty().filter { (it as? JsonPrimitive)?.isString == true })
        val jams = safe { (Core.nexusForm(buildJsonObject { put("kind", "offers"); put("has", has) })["jams"] as? JsonPrimitive)?.booleanOrNull } == true
        val origin = "https://" + url.host + (if (url.port != 443) ":${url.port}" else "")
        onWorker {
            heard = Heard(origin, id, default, jams)
            tellDiagnostics(toldOffline)
        }
    }

    private fun cancelledAsk(id: JsonPrimitive): JsonObject = buildJsonObject {
        put("ask_cancelled", buildJsonObject { put("ask", id) })
    }

    private fun failed(id: JsonPrimitive, how: String, host: String?): JsonElement = buildJsonObject {
        put("failed", buildJsonObject {
            put("ask", id)
            put("failure", buildJsonObject {
                put("how", how)
                put("inside", host?.let { side.inside(it) }?.let(::JsonPrimitive) ?: JsonNull)
                put("permission", if (host != null) side.permission?.let(::JsonPrimitive) ?: JsonNull else JsonNull)
            })
        })
    }

    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    internal companion object {
        /** How long sign-out and closing wait for "leaving" to be written (review MUST 4). */
        const val LEAVE_WITHIN_MS = 2_000L
        /** Diagnostics' own note when the line clock's backstop held a wake back (P44). */
        const val LINE_HELD_NOTE = "Nexus line: a wake core left due was held back 250 ms"
        private val SHARING_OWNER_KEYS = setOf("backend", "account", "restore")
        /** A number the machine wrote, handed back to it as a number. */
        fun number(text: String): JsonPrimitive = JsonPrimitive(text.toBigDecimal())

        /** Where an address leads, and whether the local-network permission is held (`Look`). */
        fun look(inside: Boolean?, permission: Boolean?): JsonObject = buildJsonObject {
            put("inside", inside?.let(::JsonPrimitive) ?: JsonNull)
            put("permission", permission?.let(::JsonPrimitive) ?: JsonNull)
        }

        /** `Happened::Pressed(Press::WaitingForServer)` (core C32). */
        private val WAITING_FOR_SERVER = buildJsonObject { put("pressed", buildJsonObject { put("waiting_for_server", buildJsonObject {}) }) }
        private val CHECK_MUSIC_NOW = buildJsonObject { put("pressed", buildJsonObject { put("check_music_now", buildJsonObject {}) }) }

        /** How often the machine is told a minute has passed (`client::TICK_MS`). */
        const val TICK_MILLIS = 60_000L

        /** Where a backend answers `hello` (`proto::HELLO`). */
        const val HELLO_PATH = "/nexus/api/hello"

        /** The requests that may be under way at once: the machine never has two of a kind. */
        const val CALLS = 4

        /** Failures that got past every catch inside it (to its threads' own handler): for the
         *  tests, which hold it to none. */
        val escaped = AtomicInteger()

        /** The last failure its own thread caught (what, never its words): for the tests. */
        @Volatile var lastFailure: Throwable? = null

        /** For the tests only: run first on the machine's thread, before it starts. */
        @Volatile var gate: (() -> Unit)? = null

        /** For the tests only: run on a request's thread before each request. */
        @Volatile var beforeAsk: ((Nexus) -> Unit)? = null

        /** For the tests only: how long an ask may take, in place of the machine's limit (a
         *  request the stand-in holds is then held for the whole test). */
        @Volatile var withinForTests: Long? = null

        /** For the tests only: the sockets its requests are made with. */
        @Volatile var socketsForTests: javax.net.SocketFactory? = null

        /** How long a stop waits for the machine's own thread to let it go. */
        const val STOP_SECONDS = 2L

        private const val FEATURE_WITHIN_MS = 57_000L
        /** C61 (K2): how much longer a call whose deed was written is waited for, past the 57 s:
         *  core's own limits end it well inside this (a parked answer's check, 18 s; a
         *  reconciliation, 10 s from its first read, which may wait 17 s for a check). */
        private const val WRITTEN_GRACE_MS = 60_000L
        /** After telling core a caller gave up, its result comes in that same turn; this only
         *  bounds a worker that can no longer run (stopped). */
        private const val GIVEN_UP_MS = 10_000L

        const val CONNECT_SECONDS = 8L
        const val READ_SECONDS = 10L
    }
}

/** Everything the machine shows (`client::Shown`), as the screens read it. */
data class NexusShown(
    /** "sign_in" or "signed_in". */
    val screen: String,
    val signIn: SignInShown,
    /** The one row under Settings: "Nexus server: connected", and the rest. */
    val row: String,
    /** Who is signed in: "Ada (ada@example.org)". */
    val who: String?,
    /** A sentence about the music login, when there is something to say (6.3). */
    val music: String?,
    /** What this server records (13.6), to be shown until seen. */
    val notice: String?,
    val devices: DevicesShown,
    val password: Said,
    /** Whether a music login is held. */
    val plays: Boolean,
    /** The backend's address may be out of reach for want of the local-network permission
     *  (any ask that never connected, whatever asked): the app offers to ask. */
    val askPermission: Boolean = false,
    /** The same for the music server's address handed over. */
    val musicAskPermission: Boolean = false,
    /** The short line for the car about what is not on the phone, when there is one. */
    val car: String? = null,
    /** P95: core's notice about the music sign-in is on (C80): told once as a toast, in front. */
    val musicNeedsAttention: Boolean = false,
) {
    /** `waitS`: "come back in so many seconds", exactly: the form counts it down, its button
     *  disabled, and the person presses again. */
    data class SignInShown(val state: String, val words: String, val address: String, val email: String, val askPermission: Boolean, val waitS: Long? = null, val isError: Boolean = false)
    data class DevicesShown(val state: String, val rows: List<DeviceRow>, val words: String)

    /** `id` is the device's number as the machine wrote it, handed back as it is. */
    data class DeviceRow(val id: JsonPrimitive, val name: String, val kind: String, val thisOne: Boolean, val seen: String, val canForceOut: Boolean, val working: Boolean)
    data class Said(val state: String, val words: String, val attempt: ULong = 0uL, val waitS: Long? = null, val retryAt: Long = 0L)

    companion object {
        fun of(shown: JsonObject, signInIsError: Boolean = false): NexusShown {
            val signIn = shown["sign_in"] as? JsonObject ?: JsonObject(emptyMap())
            val devices = shown["devices"] as? JsonObject ?: JsonObject(emptyMap())
            val password = shown["password"] as? JsonObject ?: JsonObject(emptyMap())
            return NexusShown(
                screen = shown.text("screen").orEmpty(),
                signIn = SignInShown(signIn.text("state").orEmpty(), signIn.text("words").orEmpty(), signIn.text("address").orEmpty(), signIn.text("email").orEmpty(), signIn.flag("ask_permission"), (signIn["wait_s"] as? JsonPrimitive)?.longOrNull, signInIsError),
                row = shown.text("row").orEmpty(),
                who = shown.text("who"),
                music = shown.text("music"),
                notice = shown.text("notice"),
                devices = DevicesShown(
                    devices.text("state").orEmpty(),
                    (devices["rows"] as? JsonArray).orEmpty().mapNotNull { row ->
                        val one = row as? JsonObject ?: return@mapNotNull null
                        DeviceRow((one["id"] as? JsonPrimitive) ?: return@mapNotNull null, one.text("name").orEmpty(), one.text("kind").orEmpty(), one.flag("this_one"), one.text("seen").orEmpty(), one.flag("can_force_out"), one.flag("working"))
                    },
                    devices.text("words").orEmpty(),
                ),
                password = Said(
                    password.text("state").orEmpty(), password.text("words").orEmpty(),
                    (password["attempt"] as? JsonPrimitive)?.content?.toULongOrNull() ?: 0uL,
                    (password["wait_s"] as? JsonPrimitive)?.longOrNull,
                ),
                plays = shown.flag("plays"),
                askPermission = shown.flag("ask_permission"),
                musicAskPermission = shown.flag("music_ask_permission"),
                musicNeedsAttention = shown.flag("music_needs_attention"),
                car = shown.text("car"),
            )
        }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
    }
}

/** Runs `step`, and whatever it throws ends there. */
private inline fun quiet(step: () -> Unit) {
    try {
        step()
    } catch (e: Exception) {
    } catch (e: LinkageError) {
    }
}

/** Elapsed realtime counts suspend; uptime counts only time the device was awake. */
private class ResumeClock(private val elapsed: () -> Long, private val awake: () -> Long) {
    private var difference: Long? = null

    fun resumed(): Boolean {
        val before = awake()
        val elapsedNow = elapsed()
        val after = awake()
        // An ordinary process stall between the samples can shift the
        // difference by more than the resolution of the two clocks.
        if (after - before > 1) return false
        val now = elapsedNow - after
        val previous = difference
        difference = now
        return previous != null && now > previous + 2
    }
}

private val threadNumbers = AtomicInteger()

internal fun namedNexusThread(name: String) = java.util.concurrent.ThreadFactory { work ->
    Thread(work, "$name-${threadNumbers.incrementAndGet()}").apply {
        isDaemon = true
        // (Should anything slip past every catch on one of its threads, it ends that thread,
        // not the app.)
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ -> Nexus.escaped.incrementAndGet() }
    }
}

/** What Connect shows, as core said it (see [Nexus.connectShows]). */
internal data class ConnectShows(val shows: String, val reason: String?, val words: String?) {
    val hidden: Boolean get() = shows == "hidden"
    val linking: Boolean get() = shows == "linking"
    val offline: Boolean get() = reason == "offline"

    companion object {
        fun read(json: JsonObject): ConnectShows? {
            val shows = (json["shows"] as? JsonPrimitive)?.contentOrNull ?: return null
            return ConnectShows(shows, (json["reason"] as? JsonPrimitive)?.contentOrNull, (json["words"] as? JsonPrimitive)?.contentOrNull)
        }
    }
}
