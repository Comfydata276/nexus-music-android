package org.medianexus.music.nexus

import android.os.SystemClock
import androidx.annotation.Keep
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.medianexus.music.core.Core
import org.medianexus.music.net.Song
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.playback.LinkSide
import org.medianexus.music.playback.PlaybackPress
import org.medianexus.music.playback.Steered
import org.medianexus.music.playback.QueuePlace
import org.medianexus.music.ui.link.HostLink
import org.medianexus.music.ui.link.HostUi
import org.medianexus.music.ui.link.another

/** C12 stays on the account worker, C15 on this worker, and Media3 on its own looper.
 * The player looper does not wait for a link turn or perform a song lookup. Its final
 * peer check reads the account through a short JNI query that does not drive the account. */
internal class PhoneLink(
    private val scope: CoroutineScope,
    private val wanted: () -> Boolean,
    private val speak: (String) -> Unit,
    private val find: suspend (List<String>) -> Map<String, Song>,
    /** C48: whether this account has the playlist with this ID (its kept list of playlists). */
    private val knowsPlaylist: (String) -> Boolean = { false },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val nativeTurn: (JsonObject, Any) -> JsonObject = Core::nexusLink,
    private val noteFallback: () -> Unit = {},
    /** A clause of the port's contract the bridge found broken (release builds: counted in
     *  Diagnostics' local lines). */
    private val noteContract: (String) -> Unit = {},
    /** The app's one switch (design D2 5.6): one-host mode. Off is today's steering. */
    val oneHost: Boolean = false,
    /** One-host mode: the car as last seen (design D2 4.9); handed to core raw each turn. */
    private val car: () -> org.medianexus.music.playback.CarPresence.Seen? = { null },
    /** A move refused (core's one line of who decided and why, C36), with the Nexus person
     *  whose turn made it: for that account's own record of refusals (P43 item 3; its review, 1). */
    private val refused: (String, String?) -> Unit = { _, _ -> },
    /** The link clock's backstop held a wake back (P44): for Diagnostics' own log. */
    private val heldBack: () -> Unit = {},
    private val heldTransportWords: (String?) -> String = { name ->
        when {
            name == null -> "Playback devices changed. Try again."
            name.isEmpty() -> "Waiting for the device to reconnect. Try again shortly."
            else -> "Waiting to reconnect to $name. Try again shortly."
        }
    },
    /** P74 (F16 M6): a take's end, core's "nothing was moved" (`take_end`), shown as [speak]
     *  shows its words, and let go by [playsHere]. */
    private val speakTakeEnd: (String) -> Unit = speak,
    /** P74 (F16 M6): this phone now plays (its player started, or core said so): a take's end
     *  still shown or waiting is no longer true and goes. */
    private val playsHere: () -> Unit = {},
    /** One-host mode (P71): the app on screen, its screen lit, the playback service in
     *  Android's foreground; handed to the bridge each turn. */
    private val follow: () -> FollowFacts? = { null },
    /** One-host mode (P71 slice A): the follower card the bridge decided, each time it
     *  changes. Only noted; nothing is drawn from it yet. */
    private val cardDecided: (JsonObject) -> Unit = {},
    /** One-host mode (P71 M3): count of real CarPresence provider answers, fence, and sign-out tap check. */
    private val carAnswerReads: () -> Int = { 0 },
    private val followFence: org.medianexus.music.playback.FollowFence = org.medianexus.music.playback.FollowFence(),
    private val signingOut: () -> Boolean = { false },
    /** P84: peer like hint received over the live line, and line loss clearing owed hint marks. */
    private val onLikeHint: (ids: List<String>?, all: Boolean) -> Unit = { _, _ -> },
    private val onLikeLineLost: () -> Unit = {},
) : HostLink {
    internal data class Snapshot(val wire: JsonObject, val live: Boolean = true) {
        val rows get() = (wire["rows"] as? JsonArray).orEmpty()
        private val measuredVolume = wire.obj("steering_volume")
        val volumeSteps get() = live && wire["volume_steps"] == JsonPrimitive(true)
        val remote = wire.obj("remote")?.let(Steered::read)?.let {
            when {
                !live -> it.copy(stale = true, playing = false, playButtonShowsPause = false, volume = null)
                measuredVolume != null -> it.copy(volume = measuredVolume["level"]?.jsonPrimitive?.floatOrNull
                    ?.takeIf { measuredVolume["can_set"] == JsonPrimitive(true) })
                else -> it
            }
        }
        /** C48: the shown player's facts, as core gives them for the peer and the player version
         *  painted (`remote_facts`): its sound's words, the list it plays from, its song, its
         *  mute. Absent unless that player is steered or followed and reports them. */
        private val facts get() = wire.obj("remote_facts")?.takeIf { live }
        val remoteWords get() = facts?.text("words")?.takeIf(String::isNotEmpty)
        val remoteList get() = facts?.text("list")?.takeIf(String::isNotEmpty)
        val remoteSong get() = facts?.text("song")?.takeIf(String::isNotEmpty)
        val remotePlayWanted get() = facts?.get("play_wanted")?.jsonPrimitive?.booleanOrNull
        val remoteMuted get() = facts?.get("muted")?.jsonPrimitive?.booleanOrNull == true
        // A push names no song: with the song's ID among the facts, its cover is the song's.
        val previewSong = wire.obj("remote_preview")?.takeIf { live }?.let(Steered::songOf)?.let { song ->
            val id = remoteSong
            if (song.id.isEmpty() && id != null) song.copy(id = id, coverArt = id) else song
        }
        /** P79-2: the painted new song's ID as the bridge knows it (core saw that player play it at
         *  that version, or the up-next list names it alone): the song a like on it is for. Not
         *  [remoteSong], which may still be the song before. Null while it is not known. */
        val previewEntry get() = (wire.obj("remote_preview")?.takeIf { live }?.get("id") as? JsonPrimitive)?.content?.takeIf(String::isNotEmpty)
        /** Core's display of the shown player while its Full catches up (P64 read round,
         *  ruling 2): whether it is playing. The painted song is [previewSong]. */
        private val summaryPlaying get() = wire.obj("remote_summary")?.takeIf { live }?.get("playing")?.jsonPrimitive?.booleanOrNull
        /** The play button while [previewSong] is painted: what the player means to do, from its
         *  sound for that very version, else core's summary. */
        val previewPlaying get() = shownPlaying ?: remotePlayWanted ?: summaryPlaying ?: false
        /** The bridge's one decision about the painted entry (P64 second closing round, rule
         *  C): whether it plays, and whether a press made on that entry waits. A waiting press's
         *  projection counts only while its own entry is painted. The Devices row says the same,
         *  so every player reads these rather than deciding for itself. */
        private val shown get() = wire.obj("shown")?.takeIf { live }
        val shownPlaying get() = shown?.get("playing")?.jsonPrimitive?.booleanOrNull
        /** C50: core's "Waiting for the device…" for a press still owed its outcome (after 300 ms,
         *  never for volume); it is also what the sound words say then (`remoteWords`). */
        val shownWords get() = (shown?.get("words") as? JsonPrimitive)?.content.orEmpty()
        /** The handle of core's summary painted as [previewSong]: a press on that painting
         *  quotes it (rule A). */
        val summaryHandle: Long? get() = wire.obj("remote_summary")?.takeIf { live }?.get("handle")?.jsonPrimitive?.longOrNull
        val steering get() = wire.text("steering")
        val controlsRemote get() = live && wire["controls_remote"]?.jsonPrimitive?.booleanOrNull == true
        val route = LinkRouting.read(wire, live, remote?.handle)
        val away get() = wire.text("away").orEmpty()
        val steeringStatus get() = if (live) wire.text("steering_status").orEmpty() else away
        fun hasVolumeControl(): Boolean {
            if (!live) return false
            if (volumeSteps) return true
            if (measuredVolume != null) return measuredVolume["can_set"] == JsonPrimitive(true)
                && measuredVolume["level"]?.jsonPrimitive?.doubleOrNull != null
            val full = wire.obj("volume_reading")
            return if (full == null) remote?.volume != null else full["level"]?.jsonPrimitive?.doubleOrNull != null
        }

        fun volumeForStepDisplay(row: Long): Int? {
            if (!volumeSteps || selectedRow != row || !controlsRemote) return null
            val level = measuredVolume?.get("level")?.jsonPrimitive?.doubleOrNull
                ?: wire.obj("volume_reading")?.get("level")?.jsonPrimitive?.doubleOrNull
            return level?.let { (it * 100).roundToInt() }
        }

        val awaitingFull get() = previewSong != null || controlsRemote && remote == null
        val playHereWaiting get() = controlsRemote && wire["play_here_waiting"] == JsonPrimitive(true)
        val selected get() = wire.obj("selected")
        val selectedRow get() = wire.text("selected_row")?.toLongOrNull()
        /** One-host mode: core's `HostView` with each row's handle, and the activation now. */
        val host get() = wire.obj("host")?.takeIf { live }
    }

    private data class Door(
        val machine: Long,
        val send: (JsonObject) -> Unit,
        val fault: (JsonObject) -> Unit,
        /** One-host mode: the state owed to the line (core's `LineReport`). */
        val report: (JsonObject) -> Unit = {},
        val otherHost: (ULong) -> Unit = {},
        val socketLost: (JsonObject, Long) -> Unit = { _, _ -> },
    )

    private data class Turn(
        val event: JsonElement,
        val songs: Map<String, Song> = emptyMap(),
        val door: Door? = null,
        val lookupFinished: Boolean = false,
        val stamp: WrittenMark? = null,
        val takeover: LinkRouting.Decision? = null,
        val allowed: () -> Boolean = { true },
        val continuation: ContinuePress? = null,
        val volumeKey: String? = null,
        val appTransport: Boolean = false,
        val queueLookup: (() -> Unit)? = null,
        /** A press painted for a list that the player shown no longer plays from: what the
         *  page does instead (P57: a lapsed aim is never dropped). */
        val lapsed: (() -> Unit)? = null,
        /** C48: the list a peer's start named, found in this account's library by the lookup
         *  of that start's songs (`finish`); only then is it installed with the queue. */
        val list: String? = null,
        val takeHint: Moving? = null,
        /** After this turn the bridge drives the account of this person (a retirement's own
         *  turn: what it ends is still the retired account's). */
        val then: Owner? = null,
    ) {
        /** Its place in the mailbox, given as it goes in ([mail]): see [taken]. */
        var number = 0L
    }

    /** The Nexus person whose device the bridge drives; null signed out. */
    private class Owner(val person: String?)

    internal enum class ContinueResult { MOVED, PICKUP, DECLINED, CANCELLED }

    private class ContinuePress(val number: Long, val allowed: () -> Boolean) {
        val result = CompletableDeferred<ContinueResult>()
    }

    private val continueNumbers = AtomicLong()
    private val continuing = AtomicReference<ContinuePress?>()
    data class VolumeFeedback internal constructor(val machine: Long, val row: Long, val requestedLevel: Int?)

    private val volumeUpdates = Channel<VolumeFeedback>(Channel.CONFLATED)
    val volumeFeedback = volumeUpdates.receiveAsFlow()
    private enum class VolumeEnd { APPLIED, COALESCED, OBSOLETE, REPORTED, REFUSED, EXPIRED, UNKNOWN, UNKNOWN_REPORTED }

    private val pendingVolumeKeys = ConcurrentHashMap.newKeySet<String>()

    private class Mark(val plan: LinkSide.MarkPlan, val valid: AtomicBoolean) {
        var previous: QueuePlace? = null
    }

    private data class WrittenMark(val handle: Long, val mark: Mark, val previous: QueuePlace?)

    @Volatile private var player: LinkSide? = null
    @Volatile private var door: Door? = null
    @Volatile private var authority: Authority? = null
    private val retired = AtomicReference<JsonObject?>()
    private data class Authority(val line: JsonObject, val peers: List<JsonObject>)

    private val fence = AtomicLong()
    private val playerApply = Any()
    private var reduction: CompletableDeferred<Unit>? = null
    // Only the account worker enters or leaves a reduction. A nested line turn
    // is still part of the account turn publishing its fences.
    private var reducingDepth = 0
    private val wakeQueued = AtomicBoolean()
    private val room = Any()
    private var roomEpoch = 0L
    private var readerPaused = false
    private var readerWaiting: (() -> Unit)? = null
    // Socket ingress has its own bounded native inbox. This mailbox only posts
    // the one coalesced inbox wake and the app's own ordered intents.
    private val mailbox = Channel<Turn>(Channel.UNLIMITED)
    private val random by lazy { SecureRandom() }
    private val detaching = AtomicReference<Turn?>()
    private val shown = MutableStateFlow<Snapshot?>(null)

    /** The number of the last turn asked for, and of the last one taken (its snapshot shown, or
     *  dropped): P74 second closing round, a seek let go here is shown where it was let go until
     *  the turn that carries it has been taken. */
    val lastAsked: Long get() = synchronized(numbering) { lastNumber }
    private val numbering = Any()
    private var lastNumber = 0L
    private val takenTurn = MutableStateFlow(0L)
    val taken = takenTurn.asStateFlow()

    val state = shown.asStateFlow()
    private val fallbacks = MutableStateFlow(0L)
    val takeoverFallbacks = fallbacks.asStateFlow()
    private var lastChoice: LinkSide.ChoiceState? = null
    private var lastCard: JsonObject? = null
    private var lastNoted: List<String?>? = null
    private val cardState = MutableStateFlow<org.medianexus.music.playback.StampedCard?>(null)
    val card = cardState.asStateFlow()
    /** P71 (M4): refusal words from core while the follower card is held, tagged with the song before the turn. */
    @Volatile var cardRefusal: ((String, String?) -> Unit)? = null
    /** False after sign-out until the next account signs in (fix (e): no screen-edge turns signed out). */
    @Volatile private var signedIn = true

    val followPermitted: Boolean get() = signedIn && wanted() && !signingOut()

    init {
        followFence.onCut = { cardState.value = null }
    }

    /** Whether this phone is currently following another device or holding the follower card. */
    val followingOrHolding: Boolean
        get() = oneHost && followPermitted && (
            cardState.value?.card?.get("hold")?.jsonPrimitive?.booleanOrNull == true ||
                hostUi.value?.shown.let { it == HostUi.Shown.THERE || it == HostUi.Shown.HELD }
            )

    // One-host mode: what the screens read (P25's HostUi), filled from core's HostView.
    private val hostUi = MutableStateFlow<HostUi?>(null)
    override val host = hostUi.asStateFlow()
    /** "Play on this phone", past the link's routing: what was tapped (its song ids, the one
     * to start at, the list's name), or null for this phone's own player. */
    @Volatile var startHere: (OfferPlay?) -> Unit = {}
    data class OfferPlay(val songs: List<String>, val index: Int, val context: String)
    private data class Moving(val row: Long, val since: Long)
    private val moving = AtomicReference<Moving?>()
    private var lookup = false
    private val marks = mutableMapOf<Long, Mark>()

    /** The time the last turn handed the bridge, and the clock's backstop (P44). On the worker. */
    private var drivenAt = 0L
    private val backstop = WakeBackstop(heldBack)

    private val worker by lazy {
        scope.launch(dispatcher) {
            var timer: kotlinx.coroutines.Job? = null
            for (turn in mailbox) {
                if (turn.event == INGRESS) wakeQueued.set(false)
                if (turn.lookupFinished) lookup = false
                val current = door
                if (current == null || turn.door != null && turn.door !== current) {
                    turn.volumeKey?.let(::volumeTurnDiscarded)
                    turn.takeHint?.let(::clearTakeHint)
                    if (turn.appTransport) speak(heldTransportWords(null))
                    turn.then?.let { owner = it.person }
                    turn.continuation?.result?.complete(ContinueResult.CANCELLED)
                    turn.stamp?.let { stamp ->
                        stamp.mark.previous = stamp.previous
                        rollback(stamp.mark)
                    }
                    takenTurn.value = turn.number
                    continue
                }
                turn.stamp?.let { stamp ->
                    if (marks[stamp.handle] !== stamp.mark) {
                        stamp.mark.previous = stamp.previous
                        rollback(stamp.mark)
                    } else {
                        stamp.mark.previous = stamp.previous
                    }
                }
                timer?.cancel()
                if (turn.event == TICK && !showing() && !playerTurns()) {
                    takenTurn.value = turn.number
                    continue
                }
                val line = authority?.line
                val epoch = synchronized(room) { roomEpoch }
                val next = try {
                    takeTurn(current, turn)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    turn.volumeKey?.let { volumeEnded(it, VolumeEnd.UNKNOWN)?.let(speak) }
                    if (turn.appTransport) speak(heldTransportWords(null))
                    failed(current, line)
                    null
                } catch (_: LinkageError) {
                    turn.volumeKey?.let { volumeEnded(it, VolumeEnd.UNKNOWN)?.let(speak) }
                    if (turn.appTransport) speak(heldTransportWords(null))
                    failed(current, line)
                    null
                } finally {
                    takenTurn.value = turn.number
                    turn.takeHint?.let(::clearTakeHint)
                    drained(epoch)
                    // (The retired account's turn is over: the next one is the next account's.)
                    turn.then?.let { owner = it.person }
                }
                if (next != null && (showing() || playerTurns())) {
                    // (A wake the bridge leaves due at its own turn is driven once at once, then
                    // held back: never a spin on the bridge's lock. P44.)
                    val wait = backstop.wait(next, drivenAt, clock())
                    timer = launch {
                        delay(wait.coerceAtLeast(1))
                        mail(Turn(TICK, door = current))
                    }
                } else backstop.clear()
            }
        }
    }

    private fun enqueue(turn: Turn): Boolean {
        if (!mail(turn)) return false
        return worker.isActive
    }

    /** Into the mailbox, numbered in the order it goes in, so the turns are taken in their
     *  numbers' order and [taken] only rises. */
    private fun mail(turn: Turn): Boolean = synchronized(numbering) {
        turn.number = lastNumber + 1
        mailbox.trySend(turn).isSuccess.also { sent -> if (sent) lastNumber = turn.number }
    }

    private fun ready() = wanted() && authority != null

    /** One-host mode: the line was lost, not left (a server restart, a dropped socket). Core
     *  holds the last host for the server's ten seconds and then shows nobody, so its view and
     *  deadlines carry on until the next Ready (X6 fault 1: a tap while the line is away). */
    @Volatile private var lineAway = false
    private fun showing() = ready() || oneHost && lineAway && wanted()

    /** One-host mode: the bridge is handed the player on every turn, always: the line up, away
     *  or never there, in Offline, with the car, and after an account is retired, as Windows
     *  does. A start becomes core's activation when it happens, with its own press time, and
     *  core's latest report is sent after the next Ready (brief P34, R1). */
    private fun playerTurns() = ready() || oneHost && door != null
    /** The account was retired: the bridge ends its activation and forgets its presses, and
     *  the player here is stopped on that turn (brief P34, R4). */
    private val forgetHost = java.util.concurrent.atomic.AtomicBoolean(false)
    /** One-host mode: what happened here that no turn the bridge ran has been told yet (a turn
     *  that fails before the bridge runs keeps it; one that fails after does not). The link's
     *  worker only. */
    private val pendingEvents = mutableListOf<JsonObject>()

    fun attach(side: LinkSide) {
        synchronized(playerApply) { player = side }
        wake()
    }

    fun detach(side: LinkSide) {
        synchronized(playerApply) {
            if (player !== side) return
            player = null
        }
        // The service supplies the local player only. The account link still owns following.
        wake()
    }

    fun open(
        machine: Long, send: (JsonObject) -> Unit, fault: (JsonObject) -> Unit,
        report: (JsonObject) -> Unit = {}, otherHost: (ULong) -> Unit = {},
        socketLost: (JsonObject, Long) -> Unit = { _, _ -> },
    ) {
        synchronized(playerApply) {
            door = Door(machine, send, fault, report, otherHost, socketLost)
            detaching.set(null)
            authority = null
            lineAway = false
            fence.incrementAndGet()
        }
    }

    /** The account's scope changed. `sameAccount`: only its life moved (a history deletion,
     *  here or elsewhere): in one-host mode nothing is retired, its music plays on and its
     *  activation stands (review of P34, 5). With the switch off, as before. */
    fun retireAccount(sameAccount: Boolean = false, next: String? = owner) {
        if (oneHost && sameAccount) return
        val active = synchronized(playerApply) {
            val hadLine = authority != null || shown.value != null
            authority = null
            lineAway = false
            fence.incrementAndGet()
            hadLine
        }
        continuing.getAndSet(null)?.result?.complete(ContinueResult.CANCELLED)
        detaching.set(null)
        shown.value = null
        clearHost()
        if (next == null) signedIn = false
        followFence.cut()
        onLikeLineLost()
        HostNames.forget()
        if (oneHost) forgetHost.set(true)
        // One-host mode: the bridge is told on a turn of its own even with no line to leave;
        // with the switch off a turn is needed only to leave the line (P28 LATER 4).
        // The next account's from the turn after the retirement's own (P43 review, 1).
        val handed = door?.let {
            if (active) enqueue(Turn(LEAVE, door = it, then = Owner(next)))
            else if (oneHost) enqueue(Turn(INGRESS, door = it, then = Owner(next)))
            else false
        } == true
        if (!handed) owner = next
    }

    /** Whose device the bridge drives (the Nexus person; null signed out): a refusal its turn
     *  makes is that account's, whoever is signed in when it arrives (P43 review, 1). Set at a
     *  sign-in; a change of account goes through [retireAccount]. */
    @Volatile private var owner: String? = null
    @Volatile private var refusalScope: AppScope? = null

    fun accountIs(person: String?) {
        owner = person
        signedIn = person != null
    }

    fun shut() {
        continuing.getAndSet(null)?.result?.complete(ContinueResult.CANCELLED)
        synchronized(playerApply) {
            door = null
            authority = null
            lineAway = false
            fence.incrementAndGet()
        }
        pendingVolumeKeys.mapNotNull { volumeEnded(it, VolumeEnd.UNKNOWN) }.toSet().forEach(speak)
        refusalScope = null
        detaching.set(null)
        shown.value = null
        clearHost()
        followFence.cut()
        onLikeLineLost()
        HostNames.forget()
        settings.value = ""
        shownStatus = null
        drained()
    }

    /** A player apply already in progress finishes before a C12 reduction begins. A
     * callback queued during the reduction suspends until its result is published. */
    fun reducing() {
        synchronized(playerApply) {
            if (reducingDepth++ == 0) reduction = CompletableDeferred()
        }
    }

    fun reduced() {
        synchronized(playerApply) {
            if (--reducingDepth == 0) {
                val finished = reduction
                reduction = null
                finished?.complete(Unit)
            }
        }
    }

    internal fun playerCommandFence() = fence.get()

    internal suspend fun <T> carryOut(expectedFence: Long, sender: JsonObject? = null, apply: () -> T?): T? {
        while (true) {
            val pending = synchronized(playerApply) {
                // A steer command names its own sender. A roster update that keeps
                // that sender entitled is immaterial. Other work keeps its fence.
                if (sender == null && fence.get() != expectedFence) return null
                reduction ?: return if (sender == null || live(sender)) apply() else null
            }
            pending.await()
        }
    }

    /** A terminal socket callback can precede C12's turn while the journal is kept. */
    fun transportLost(line: JsonObject) {
        val at = if (oneHost) clock() else 0L
        synchronized(playerApply) {
            retired.set(line)
            if (authority?.line != line) return
            if (oneHost) door?.socketLost?.invoke(line, at)
            authority = null
            lineAway = oneHost
            fence.incrementAndGet()
        }
        fadeDepartedView()
        drained()
        if (oneHost) wakeIngress()
    }

    /** One socket frame can wait for the player worker. The account lane stays free. */
    fun whenReaderHasRoom(resume: () -> Unit) {
        val idle = synchronized(room) {
            if (!readerPaused) true else {
                readerWaiting = resume
                false
            }
        }
        if (idle) resume()
    }

    private fun drained(epoch: Long? = null) {
        val resume = synchronized(room) {
            if (epoch != null && epoch != roomEpoch) return
            readerPaused = false
            readerWaiting.also { readerWaiting = null }
        }
        resume?.invoke()
    }

    private fun failed(current: Door, line: JsonObject?) {
        android.util.Log.w("NexusLink", "The phone's link turn could not be completed.")
        if (current !== door || line == null || authority?.line != line) return
        transportLost(line)
        current.fault(line)
    }

    private fun fadeDepartedView() {
        val before = shown.value ?: return
        if (before.steering != null && before.live && !live(before.selected)) {
            shown.compareAndSet(before, before.copy(live = false))
        }
    }

    fun ingress(out: JsonObject) {
        // A complete account outcome can change the scope before Ready wakes
        // the link worker. Permit-only outcomes have no account session.
        if ("is_signing_in" in out) {
            refusalScope = out.obj("app_session")?.obj("scope")?.let(::AppScope)
        }
        var closedActiveLine = false
        val line = out.obj("line")
        synchronized(playerApply) {
            for (entry in (line?.get("effects") as? JsonArray).orEmpty()) {
                val effect = entry as? JsonObject ?: continue
                effect.obj("cancel")?.obj("line")?.let { closed ->
                    if (authority?.line == closed || authority == null && retired.get() == closed) {
                        if (authority?.line == closed) lineAway = oneHost
                        authority = null
                        closedActiveLine = true
                    }
                    fence.incrementAndGet()
                }
                effect.obj("ready")?.let { body ->
                    val current = body.obj("line") ?: return@let
                    if (!wanted() || retired.get() == current) return@let
                    val ready = body.obj("ready") ?: return@let
                    authority = Authority(current, (ready["places"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>())
                    lineAway = false
                    authority?.let { learnNames(it.line, it.peers) }
                    fence.incrementAndGet()
                }
                effect.obj("places")?.let { body ->
                    val previous = authority ?: return@let
                    if (previous.line == body.obj("line")) {
                        authority = previous.copy(peers = (body["places"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>())
                        authority?.let { learnNames(it.line, it.peers) }
                        fence.incrementAndGet()
                    }
                }
            }
        }
        fadeDepartedView()
        if (closedActiveLine) {
            drained()
            onLikeLineLost()
        }
        if (ready() && out["link_pause_reader"] == JsonPrimitive(true)) {
            synchronized(room) {
                roomEpoch++
                readerPaused = true
            }
        }
        if (out["link_ready"]?.jsonPrimitive?.booleanOrNull == true && (ready() || closedActiveLine)) {
            wakeIngress()
        }
    }

    fun wake() {
        if (playerTurns()) wakeIngress()
    }

    /** One-host mode: Settings' muted line, from core's view (linking off, a server that
     *  cannot judge), kept even while there is no line. */
    private val settings = kotlinx.coroutines.flow.MutableStateFlow("")
    override val settingsLine = settings.asStateFlow()

    @Volatile private var shownStatus: String? = null

    /** One-host mode: the line client's status as the driver shows it; core words Settings'
     *  line from it, so a change takes a turn at once, line or none. */
    fun lineStatus(state: String?) {
        if (!oneHost || shownStatus == state) return
        shownStatus = state
        wakeIngress()
    }

    /** One-host mode: Offline switched on or off. On, the phone is on its own at once: nothing
     *  shown as the host, every press here, the line left (X6 fault 3); off, the line's next
     *  Ready brings following back. */
    fun wantedChanged() {
        // Offline switched on (this phone's counterpart of "Link my devices" off) is a choice
        // about where sound should be: here only (rule D).
        if (!wanted()) {
            onLikeLineLost()
            org.medianexus.music.playback.Choices.chooseWhere()
        }
        if (!oneHost) {
            // Steer mode: Offline switched on while this phone steers another device lets go
            // of it at once, as Stop steering does (W28, P40 item 2). Read from the choice this
            // phone holds, not the line: Offline takes the line away first, and a let-go that
            // waited for the next press, or read the line, never happened.
            if (!wanted()) detachLocal()
            return
        }
        if (wanted()) return wake()
        followFence.cut()
        val current = door ?: return
        lineAway = false
        fence.incrementAndGet()
        shown.value = null
        clearHost()
        settings.value = ""
        enqueue(Turn(LEAVE, door = current))
    }

    /** One-host mode: the app came to the front or left it, which changes whether this phone
     *  may be started from elsewhere; the others are told at once (X6 fault 4). */
    fun frontChanged() {
        if (oneHost && signedIn && wanted()) wake()
    }

    /** One-host mode: the car connected or went; a turn hands it to core at once. */
    fun carChanged() {
        if (oneHost) wakeIngress()
    }

    /** One-host mode: the roster's device names, for the quiet row that names another device. */
    private fun learnNames(line: JsonObject, places: List<JsonObject>) {
        if (!oneHost) return
        val account = line.text("account_generation") ?: return
        for (place in places) {
            val device = place.text("device")?.toLongOrNull() ?: continue
            HostNames.heard(account, device, place.text("name").orEmpty())
        }
    }

    private fun wakeIngress() {
        if (door != null && wakeQueued.compareAndSet(false, true)) {
            if (!enqueue(Turn(INGRESS))) wakeQueued.set(false)
        }
    }

    private fun live(peer: JsonObject?): Boolean {
        val now = authority ?: return false
        return peer != null && retired.get() != now.line && peer.obj("line") == now.line && now.peers.any {
            it["place"] == peer["place"] && it["device"] == peer["device"]
        }
    }

    /** Only a press aimed at another device belongs to the link worker. */
    internal fun control(press: JsonElement, aim: PlayerAim, lapsed: (() -> Unit)? = null): Boolean =
        screenPress(aim, deferred = false, lapsed) { buildJsonObject { put("transport", press) } }

    internal fun queueSongs(songs: List<Song>, next: Boolean, aim: PlayerAim) {
        screenPress(aim, deferred = true) {
            effect("queue_songs") {
                put("songs", buildJsonArray {
                    songs.forEach { song -> add(JsonPrimitive(song.id.takeIf { song.radioUrl.isEmpty() }.orEmpty())) }
                })
                put("next", next)
            }
        }
    }

    internal fun checkQueueLookup(aim: PlayerAim, ready: () -> Unit) {
        val here = aim is PlayerAim.Here
        // Before a link exists or while explicitly offline there is no hold to ask about.
        if (here && (door == null || !wanted())) return ready()
        aimedTurn(queueLookup = ready) {
            effect("host_control") {
                (aim as? PlayerAim.Host)?.device?.let { put("device", it) }
                put("action", effect("check_queue") { put("here", here) })
            }
        }
    }

    private fun screenPress(aim: PlayerAim, deferred: Boolean, lapsed: (() -> Unit)? = null, action: () -> JsonObject): Boolean {
        if (aim is PlayerAim.Here) return false
        aimedTurn(deferred, lapsed = lapsed) {
            when (aim) {
                is PlayerAim.Host -> effect("host_control") {
                    aim.view?.let { put("view", it) }
                    aim.summary?.let { put("summary", it) }
                    aim.device?.let { put("device", it) }
                    aim.list?.let { put("list", it) }
                    put("action", action())
                }
                is PlayerAim.Steered -> effect("steer_control") {
                    aim.row?.let { put("row", it) }
                    aim.view?.let { put("view", it) }
                    aim.summary?.let { put("summary", it) }
                    aim.list?.let { put("list", it) }
                    put("action", action())
                }
                is PlayerAim.Here -> error("A local press cannot go to the link worker")
            }
        }
        return true
    }

    private fun aimedTurn(
        deferred: Boolean = false, queueLookup: (() -> Unit)? = null, takingHere: Boolean = false,
        lapsed: (() -> Unit)? = null, event: () -> JsonElement,
    ) {
        // Rule D: the press is a choice about where sound should be, and advances that one
        // order. Its page action, if it falls back later, acts only if nothing has advanced the
        // order since: no later press, device chosen, Stop steering, sign-out, song or list
        // started, pause or stop (see `Choices`). The press takes no place in the order of
        // music choices (a held or refused press must not overtake a lookup).
        val decision = org.medianexus.music.playback.Choices.chooseWhere()
        val lapsed = lapsed?.let { instead -> {
            if (org.medianexus.music.playback.Choices.whereStands(decision)) instead()
        } }
        val current = door?.takeIf { wanted() }
        if (current == null) {
            speak(heldTransportWords(null))
            return
        }
        val account = owner
        val session = refusalScope
        val allowed = { owner == account && wanted() &&
            (session == null || refusalScope?.sameSession(session) == true) }
        val submit = {
            val hint = if (takingHere) showMoving(HostUi.HERE) else null
            val turn = Turn(event(), door = current, allowed = allowed, appTransport = true,
                queueLookup = queueLookup, takeHint = hint, lapsed = lapsed)
            if (!enqueue(turn)) {
                hint?.let(::clearTakeHint)
                speak(heldTransportWords(null))
            }
        }
        if (deferred) scope.launch { submit() } else submit()
    }

    /** C48: the player the volume notice is for says its own mute is on (not merely zero). */
    fun displayedMuted(feedback: VolumeFeedback, captured: Snapshot?): Boolean =
        door?.machine == feedback.machine && captured != null && target(captured) == feedback.row &&
            captured.controlsRemote && captured.remoteMuted

    fun displayedVolume(feedback: VolumeFeedback, captured: Snapshot?): Int? {
        if (door?.machine != feedback.machine || target(captured) != feedback.row || captured == null) return null
        return if (captured.volumeSteps) captured.volumeForStepDisplay(feedback.row) else feedback.requestedLevel
    }

    fun hardwareVolume(row: Long, direction: Int, intervals: Int, repeat: Boolean): Boolean {
        val current = door ?: return false
        val key = nonce()
        val event = effect("hardware_volume") {
            put("row", row)
            put("direction", direction)
            put("intervals", intervals)
            put("repeat", repeat)
            put("key", key)
        }
        pendingVolumeKeys.add(key)
        LinkTrace.stamp("volume key $key pressed")
        if (!enqueue(Turn(event, door = current, volumeKey = key))) volumeTurnDiscarded(key)
        return true
    }

    private fun volumeTurnDiscarded(key: String) {
        volumeEnded(key, VolumeEnd.OBSOLETE)?.let(speak)
    }

    private fun volumeEnded(key: String, result: VolumeEnd): String? {
        if (!pendingVolumeKeys.remove(key)) return null
        LinkTrace.stamp("volume key $key ${result.name.lowercase()}")
        return when (result) {
            VolumeEnd.OBSOLETE, VolumeEnd.REFUSED -> "Couldn't change the other device's volume."
            VolumeEnd.UNKNOWN -> "Couldn't confirm the other device's volume."
            VolumeEnd.APPLIED, VolumeEnd.COALESCED, VolumeEnd.REPORTED, VolumeEnd.UNKNOWN_REPORTED -> null
            // The bridge reports expired keys together, once for the run.
            VolumeEnd.EXPIRED -> null
        }
    }

    fun queueViewChanged() {
        door?.let { enqueue(Turn(JsonPrimitive("queue_view_changed"), door = it)) }
    }

    /** One-host mode: the phone is in the car. It follows nobody from that moment, before core's
     *  next turn says so: every press and the volume act on its own player (design D2 4.9). */
    val inCar: Boolean get() = oneHost && car()?.connected == true

    fun startTarget(): Long? {
        if (inCar) return null
        val route = shown.value?.route ?: return null
        if (route.decide(LinkRouting.Origin.APP, LinkRouting.Input.START).action != LinkRouting.Action.REMOTE_START) return null
        // One-host mode: a start core sends to the host never falls through to this phone's
        // player; with the host's place gone it reaches core with no row, which says so.
        if (oneHost) return target() ?: NO_ROW
        return target() ?: run {
            // A stale app view carries on with this phone as soon as C12 loses the place.
            detachLocal()
            null
        }
    }

    fun target(captured: Snapshot? = shown.value): Long? {
        if (inCar || captured == null) return null
        if (!wanted() || !captured.controlsRemote || !live(captured.selected)) return null
        return captured.selectedRow
    }

    fun playHere(peer: JsonObject?) {
        aimedTurn { effect("play_here") { peer?.let { put("peer", it) } } }
    }

    /** One-host mode: the words for a press that did not get through were seen. */
    fun clearTrouble() {
        if (oneHost) post(JsonPrimitive("clear_trouble"))
    }

    override fun choose(row: Long, from: JsonPrimitive?) {
        if (!oneHost) return
        if (row == HostUi.HERE) {
            aimedTurn(takingHere = true) {
                effect("host_control") {
                    from?.let { put("device", it) }
                    put("action", "take_here")
                }
            }
            return
        }
        showMoving(row)
        post(effect("choose") { put("row", row) })
    }

    private fun showMoving(row: Long): Moving {
        val hint = Moving(row, clock())
        moving.set(hint)
        hostUi.update { it?.copy(moving = row) }
        return hint
    }

    private fun clearTakeHint(hint: Moving) {
        if (moving.compareAndSet(hint, null)) {
            hostUi.update { if (it?.moving == hint.row && moving.get() == null) it.copy(moving = null) else it }
        }
    }

    /** "Play on this phone": core takes the offer (a deliberate start here) and says what to
     * play, which the next turn hands to [startHere]. */
    override fun takeOffer(press: String) {
        if (oneHost) aimedTurn { effect("take_offer") { put("press", press) } }
    }


    private fun clearHost() {
        hostUi.value = null
        moving.set(null)
    }

    /** Core's HostView as the screens' HostUi. Nothing is decided here. */
    private fun publishHost(view: JsonObject, transportView: Long?) {
        val shownWire = view["shown"]
        val shownKind = when {
            shownWire is JsonPrimitive && shownWire.contentOrNull == "here" -> HostUi.Shown.HERE
            shownWire is JsonObject && "there" in shownWire -> HostUi.Shown.THERE
            shownWire is JsonObject && "held" in shownWire -> HostUi.Shown.HELD
            else -> HostUi.Shown.NOBODY
        }
        var coreMoving: Long? = null
        fun row(wire: JsonElement?): HostUi.Row? {
            val body = wire as? JsonObject ?: return null
            val key = body.text("handle")?.toLongOrNull() ?: return null
            if (body["moving"] == JsonPrimitive(true)) coreMoving = coreMoving ?: key
            return HostUi.Row(
                key, body.text("name").orEmpty(), phone = body.text("kind") == "phone",
                about = body.text("about").orEmpty(), tappable = body["tappable"] == JsonPrimitive(true),
                update = body.text("update").orEmpty(),
            )
        }
        val playingOn = row(view["playing_on"])
        val playOn = (view["play_on"] as? JsonArray).orEmpty().mapNotNull(::row)
        val notHere = (view["not_here"] as? JsonArray).orEmpty().mapNotNull(::row)
        val words = view.text("trouble").orEmpty()
        val press = view.text("trouble_press")
        // Core says which row the music is moving to (until it has moved, been refused, or
        // 30 s) and whether a take to this phone is under way; the tap's own moment shows
        // the spinner until core's view arrives.
        val pendingHint = moving.get()
        val going = pendingHint?.takeIf { it.row == HostUi.HERE || clock() - it.since < TAP_SHOWN_MS }
        if (going == null) moving.compareAndSet(pendingHint, null)
        val taking = (view["take_under_way"] == JsonPrimitive(true)).takeIf { it }?.let { HostUi.HERE }
        val before = hostUi.value
        hostUi.value = HostUi(
            shown = shownKind,
            hostName = view.text("host_name").orEmpty(),
            hostPhone = view.text("host_kind") == "phone",
            line = view.text("line").orEmpty(),
            sound = view.text("sound_words").orEmpty(),
            cue = view["cue"] == JsonPrimitive(true),
            dim = view["dim"] == JsonPrimitive(true),
            playingOn = playingOn,
            nothingPlaying = view.text("nothing_playing").orEmpty(),
            playsHere = view.text("plays_here").orEmpty(),
            thisPhone = HostUi.Row(
                HostUi.HERE, view.text("this_name").orEmpty(), phone = true,
                about = view.text("this_about").orEmpty(), tappable = view["may_take"] == JsonPrimitive(true),
            ),
            playOn = playOn,
            notHere = notHere,
            moving = coreMoving ?: taking ?: going?.row,
            trouble = words.takeIf { it.isNotEmpty() }?.let { HostUi.Trouble(it, view.text("offer").orEmpty(), press) },
            settings = view.text("settings").orEmpty(),
            transportDevice = (shownWire as? JsonObject)?.let { shown ->
                (shown.obj("there") ?: shown.obj("held"))?.get("device") as? JsonPrimitive
            },
            transportView = transportView,
            heldUntilMs = view.text("held_until_ms")?.toLongOrNull(),
        )
        // Debug builds say what the screens are given, for the walks (no names or songs).
        val after = hostUi.value
        if (org.medianexus.music.BuildConfig.DEBUG && after != null && (before?.shown != after.shown ||
                before.dim != after.dim || before.trouble?.words != after.trouble?.words || before.settings != after.settings)) {
            android.util.Log.d("NexusHost", "shown=${after.shown} dim=${after.dim} trouble=${after.trouble != null} " +
                "offer=${after.trouble?.offer?.isNotEmpty() == true} judging=${view.text("judging")} act=${view["act"]}")
        }
    }

    /** The saved queue's server device ID is the same ID carried in the live roster. */
    suspend fun continueFrom(device: JsonPrimitive, allowed: () -> Boolean): ContinueResult {
        if (!allowed()) return ContinueResult.CANCELLED
        val current = door
        if (current == null) {
            detachLocal()
            return ContinueResult.PICKUP
        }
        val press = ContinuePress(continueNumbers.incrementAndGet(), allowed)
        if (!continuing.compareAndSet(null, press)) return ContinueResult.CANCELLED
        try {
            val event = effect("continue_here") {
                put("press", press.number)
                put("device", device)
            }
            if (!enqueue(Turn(event, door = current, allowed = allowed, continuation = press))) {
                return ContinueResult.CANCELLED
            }
            val answer = withTimeoutOrNull(25_000) { press.result.await() }
            if (answer != null) return answer
            detachLocal()
            speak(CONTINUE_DECLINED)
            return ContinueResult.DECLINED
        } finally {
            continuing.compareAndSet(press, null)
            if (!press.result.isCompleted) {
                enqueue(Turn(effect("cancel_continue") { put("press", press.number) }, door = current))
            }
        }
    }

    fun post(event: JsonElement) {
        // A device chosen, or a device's row paused (Connect, either mode), is a choice about
        // where sound should be (rule D).
        if ((event as? JsonObject)?.let { "choose" in it || "pause_row" in it } == true) {
            org.medianexus.music.playback.Choices.chooseWhere()
        }
        val current = door ?: return
        if (ready() || event == LEAVE) enqueue(Turn(event, door = current))
    }

    /** P84: a song like or unlike made on this phone was confirmed by the music server. */
    fun likeSettled(id: String) {
        val current = door ?: return
        if (ready()) enqueue(Turn(effect("like_settled") { put("id", id) }, door = current))
    }

    /** Connect's "Stop steering": a choice about where sound should be (rule D), then the
     *  steered player let go as [detachLocal] does. */
    fun stopSteering() {
        org.medianexus.music.playback.Choices.chooseWhere()
        detachLocal()
    }

    /** Called by already permitted local inputs. All subsequent controls see the
     * local player immediately, while the worker queues the same detach for C15. */
    fun detachLocal() {
        if (shown.value?.steering != null) detachLocalOnPlayer()
    }

    /** Retire the selected target before local Play. C15 supplies words and the fallback count. */
    fun detachLocal(decision: LinkRouting.Decision): Boolean {
        if (decision.action != LinkRouting.Action.TAKE_OVER &&
            decision.action != LinkRouting.Action.TAKE_OVER_AND_COUNT_FALLBACK
        ) return false
        if (shown.value?.route?.steering != true) return false
        return detachLocalOnPlayer(decision)
    }

    private fun detachLocalOnPlayer(decision: LinkRouting.Decision? = null): Boolean {
        val current = door ?: return false
        val leave = Turn(LEAVE, door = current, takeover = decision)
        if (!detaching.compareAndSet(null, leave)) return false
        fence.incrementAndGet()
        shown.value = null
        enqueue(leave)
        return true
    }

    private suspend fun takeTurn(door: Door, turn: Turn): Long? {
        val forgetting = forgetHost.getAndSet(false)
        val oldSide = player
        val before = shown.value
        val oldFence = playerCommandFence()
        val taken = if (!oneHost) {
            oldSide?.takeIf { it === player && playerTurns() }?.let { side ->
                side.takeBroken()?.let { clause -> error("port contract broken: $clause") }
                side.latestSteered()
            }
        } else if (oldSide != null && playerTurns()) withContext(Dispatchers.Main.immediate) {
            oldSide.takeIf { it === player && playerTurns() }?.let { side ->
                // The retired account's music stops before the bridge looks (brief P34, R4), and
                // no start made under it is told.
                if (forgetting) side.stopHere()
                pendingEvents += side.takeEvents()
                // A report that broke the port's contract fails the turn, the clause named
                // (debug builds; see LinkSide.check).
                side.takeBroken()?.let { clause -> error("port contract broken: $clause") }
                side.capture()
            }
        } else null
        val sampledAt = if (oneHost) 0L else clock()
        // A queue captured for someone other than whoever is signed in now (a sign-out and a
        // sign-in while this turn waited) is not this account's to tell: the turn goes on
        // without it (P64 audit, MUST 4).
        val owned = taken?.let { forAccount(it, sampledAt) }
        val capture = taken?.takeIf { owned != null }
        val snapshot = owned ?: JsonObject(emptyMap())
        val port = PlayerPort(door, oldSide, oldFence, turn.songs, snapshot, capture, continuing.get(), turn.list)
        val markTurn = (turn.event as? JsonObject)?.containsKey("mark_finished") == true
        val event = turn.takeover?.let { decision ->
            effect("takeover") {
                put("routing", decision.token)
                put("stale", decision.stale)
                put("origin", decision.origin.ordinal)
                put("input", decision.input.ordinal)
            }
        } ?: when {
            // One-host mode: Offline leaves the line once (its own turn); the turns after it
            // still hand the bridge the player, and leave nothing (brief P34, R1).
            !wanted() && !markTurn -> if (oneHost && turn.event != LEAVE) INGRESS else LEAVE
            turn.allowed() -> turn.event
            else -> INGRESS
        }
        if (event != turn.event) turn.continuation?.result?.complete(
            if (turn.allowed()) ContinueResult.PICKUP else ContinueResult.CANCELLED,
        )
        if (event != turn.event) {
            turn.volumeKey?.let(::volumeTurnDiscarded)
        }
        val chooseTurn = (event as? JsonObject)?.containsKey("choose") == true ||
            (event as? JsonObject)?.obj("host_control")?.text("action") == "take_here"
        val choice = capture?.gate?.choice()
        val input = buildJsonObject {
            put("machine", door.machine)
            put("now_ms", clock().also { drivenAt = it })
            put("event", event)
            put("player", snapshot)
            if (oneHost) shownStatus?.let { put("line_status", it) }
            if (forgetting) put("forget_host", true)
            // One-host mode: what happened here since the last turn the bridge ran, in order
            // (P34 round 3: the bridge decides which press a start belongs to).
            // (Only with a player captured: a turn with none would take the events and lose the
            // start they make. Review of round 3, 6a.)
            if (oneHost && capture != null && pendingEvents.isNotEmpty()) put("events", JsonArray(pendingEvents.toList()))
            if (oneHost) car()?.let { seen ->
                put("car", buildJsonObject {
                    put("connected", seen.connected)
                    put("at_ms", seen.atMs)
                    put("changes", seen.changes)
                })
            }
            if (oneHost) follow()?.let { facts ->
                put("follow", buildJsonObject {
                    put("visible", facts.visible)
                    put("presenting", facts.presenting)
                    put("service_foreground", facts.serviceForeground)
                    put("card_failed", facts.cardFailed)
                })
            }
            put("nonces", buildJsonArray { repeat(14) { add(JsonPrimitive(nonce())) } })
            put("choices", buildJsonArray {
                // One-host mode: a press made before the first turn with a player (the line
                // away, or not up yet) is news too (X6 fault 1).
                val previous = lastChoice ?: choice?.takeIf { oneHost }?.copy(press = null)
                if (choice != null && previous != null && previous != choice) add(buildJsonObject {
                    val observed = choice.press?.takeIf { it != previous.press }
                    val press = observed?.value
                    put("who", if (press != null) "here" else "nobody")
                    put("what", "playing")
                    press?.let {
                        put("origin", it.origin.name.lowercase())
                        when (val kind = it.kind) {
                            PlaybackPress.Kind.Start -> put("press", "start")
                            PlaybackPress.Kind.Pickup -> put("press", "pickup")
                            is PlaybackPress.Kind.Transport -> put("transport", kind.command)
                            is PlaybackPress.Kind.QueueEdit -> put("queue_edit", kind.action)
                        }
                    }
                })
            })
        }
        if (oneHost && org.medianexus.music.BuildConfig.DEBUG) {
            // What the bridge is given each turn, for the walks (numbers only).
            android.util.Log.d("NexusHost", "turn playing=${snapshot["playing"]} sounding=${snapshot["sounding_queue"]} " +
                "queue=${snapshot["queue_number"]} choices=${input["choices"]} car=${input["car"]}")
        }
        val cardEpoch = if (oneHost) followFence.sample(inCar, carAnswerReads()) else 0L
        val beforeSong = before?.previewSong?.id?.ifEmpty { null } ?: before?.remote?.song?.id?.ifEmpty { null }
        val out = nativeTurn(input, port)
        val effects = (out["effects"] as? JsonArray).orEmpty()
        // Terminal results survive a discarded view or a fault on the same turn.
        val volumeWords = linkedSetOf<String>()
        for (value in effects) {
            val result = (value as? JsonObject)?.obj("volume_step_ended") ?: continue
            val key = result.text("key") ?: continue
            val name = result.text("result")
            val outcome = VolumeEnd.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: VolumeEnd.UNKNOWN
            volumeEnded(key, outcome)?.let(volumeWords::add)
        }
        // The bridge ran (no ingress fault): it has taken the events, whatever follows.
        val ran = out["ingress_fault"] != JsonPrimitive(true)
        if (!ran) turn.volumeKey?.let { volumeEnded(it, VolumeEnd.OBSOLETE)?.let(volumeWords::add) }
        if (effects.any { (it as? JsonObject)?.get("volume_keys_expired") != null }) {
            volumeWords.add("Some volume keys timed out before reaching the other device.")
        }
        volumeWords.forEach(speak)
        // (And on a retirement the bridge ran, with or without the player: what is kept is the
        // retired account's, and is never told under the next. Round 5, LATER 3a.)
        if (ran && (capture != null || forgetting)) pendingEvents.clear()
        // (A retirement the bridge did not take is told again on the next turn, the player
        // stopped again then: what was done in between is the retired account's too.)
        if (forgetting && !ran) forgetHost.set(true)
        // The bridge's own check of the port's contract: a debug build fails the turn on it, a
        // release build counts it in Diagnostics (the bridge took the safe reading).
        (out["contract_broken"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.forEach { clause ->
            android.util.Log.e("NexusHost", "port contract broken (bridge): $clause")
            if (org.medianexus.music.BuildConfig.DEBUG) error("port contract broken: $clause") else noteContract(clause)
        }
        check(!port.failed && ran)
        if (oneHost) (out.obj("snapshot")?.get("card") as? JsonObject).let { card ->
            val held = card?.get("hold")?.jsonPrimitive?.booleanOrNull == true
            val allowed = followFence.allowsHold(cardEpoch, inCar, followPermitted)
            cardState.value = if (card != null && (!held || allowed)) org.medianexus.music.playback.StampedCard(cardEpoch, card) else null
            if (card != lastCard) {
                lastCard = card
                if (card != null) {
                    if (org.medianexus.music.BuildConfig.DEBUG) android.util.Log.d("NexusHost", "card at=$drivenAt $card")
                    // Noted only when the hold, face, line or end changes, not on each screen edge.
                    val kinds = FollowFacts.kinds(card)
                    if (kinds != lastNoted) {
                        lastNoted = kinds
                        cardDecided(card)
                    }
                }
            }
        }
        // One-host mode: a turn without the player (the line away) has seen no choice; the last
        // one stands, so a press made meanwhile is told on the first turn with the player.
        lastChoice = port.appliedChoice ?: choice ?: lastChoice?.takeIf { oneHost }
        if (this.door !== door) {
            if (turn.appTransport) speak(heldTransportWords(null))
            return null
        }
        var said = false
        var started = false
        var offerStart: (() -> Unit)? = null
        var transportResult: JsonObject? = null
        for (value in effects) {
            val effect = value as? JsonObject ?: continue
            if (effect["takeover_fallback"] == JsonPrimitive(true)) {
                fallbacks.value++
                noteFallback()
            }
            // (The bridge's own: this phone's player started this turn.)
            if (effect["plays_here"] == JsonPrimitive(true) && "say" !in effect) started = true
            effect.obj("send")?.let(door.send)
            effect.obj("like_hint")?.let { hint ->
                val all = hint["all"] == JsonPrimitive(true)
                val ids = (hint["ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                onLikeHint(ids, all)
            }
            if (turn.appTransport && "app_transport" in effect) transportResult = effect
            effect.obj("host_report")?.let { report ->
                if (org.medianexus.music.BuildConfig.DEBUG) android.util.Log.d("NexusHost", "report $report")
                door.report(report)
            }
            effect.obj("offer_taken")?.let { taken ->
                val play = taken.obj("play")?.let { play ->
                    OfferPlay(
                        (play["songs"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                        play.text("index")?.toIntOrNull() ?: 0, play.text("context").orEmpty(),
                    )
                }
                // Started once this turn's routing (the presses here, for the offer) is shown.
                offerStart = { scope.launch(Dispatchers.Main) { startHere(play) } }
            }
            effect.obj("host_stopped")?.let { stopped ->
                if (org.medianexus.music.BuildConfig.DEBUG) android.util.Log.d("NexusHost", "stopped ${stopped["act"]}")
                // The audio has stopped and the writer is fenced: "handed on" is written to disk
                // only now, and the player never waits for it (the lead's ruling on retiring).
                val owner = stopped.text("owner") ?: return@let
                val side = oldSide ?: return@let
                scope.launch(Dispatchers.Main) { if (side === player) side.handedOn(owner) }
            }
            val scoped = effect.obj("scoped_refusal")
            val notice = scoped ?: effect
            val noticeOwner = if (scoped == null) owner else {
                val current = refusalScope ?: continue
                val generation = current.wire["generation"] ?: continue
                if (generation != scoped["generation"]) continue
                current.person ?: continue
            }
            notice.text("refusal")?.let { line -> refused(line, noticeOwner) }
            notice.text("say")?.let {
                if (notice["plays_here"] == JsonPrimitive(true)) playsHere()
                if (notice["take_end"] == JsonPrimitive(true)) speakTakeEnd(it) else speak(it)
                cardRefusal?.invoke(it, beforeSong)
                said = true
                // A later answer ends the immediate indication for the tapped row.
                val hint = moving.get()
                if (oneHost && hint != null && hint.row != HostUi.HERE && !chooseTurn) {
                    moving.compareAndSet(hint, null)
                }
            }
            effect.obj("continued")?.let { body ->
                val press = continuing.get()?.takeIf { it.number == body.text("press")?.toLongOrNull() } ?: return@let
                val result = when (body.text("result")) {
                    "moved" -> ContinueResult.MOVED
                    "pickup" -> ContinueResult.PICKUP
                    "cancelled" -> ContinueResult.CANCELLED
                    else -> ContinueResult.DECLINED
                }
                if (result == ContinueResult.DECLINED && !said && press.allowed()) speak(CONTINUE_DECLINED)
                press.result.complete(result)
            }
            effect.obj("work")?.let { work ->
                val command = work.obj("command") ?: return@let
                val args = command.obj("with")
                val ask = command.text("do")
                val ids = (args?.get(if (ask == "add") "ids" else "songs") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                val start = (args?.get("index") as? JsonPrimitive)?.intOrNull?.let(ids::getOrNull)
                // (The bridge names a list only for a start that installs a queue: `start_list`.)
                finish(door, "finish_work", work, ids, work.text("list"), start)
            }
            effect.obj("load_pull")?.let { work ->
                val ids = (work.obj("queue")?.get("songs") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                finish(door, "finish_pull", work, ids)
            }
            effect.obj("write_mark")?.let { body ->
                val handle = body.text("handle")?.toLongOrNull() ?: return@let
                val valid = AtomicBoolean(true)
                val tag = nonce()
                val sender = body.obj("reply_peer")
                fun markStillRelevant() = this@PhoneLink.door === door && wanted() &&
                    (if (sender == null) fence.get() == oldFence else live(sender))
                val plan = withContext(Dispatchers.Main.immediate) {
                    if (capture == null || oldSide !== player || !markStillRelevant()) null
                    else oldSide?.planMark(capture.revision, tag) { valid.get() && markStillRelevant() }
                }
                if (plan == null) {
                    markFinished(handle, false)
                } else {
                    marks[handle] = Mark(plan, valid)
                    post(effect("prepare_mark") {
                        put("mark", handle)
                        put("previous", plan.previous?.let(::JsonPrimitive) ?: JsonNull)
                    })
                }
            }
            effect.obj("install_mark")?.let { body ->
                val handle = body.text("handle")?.toLongOrNull() ?: return@let
                val owner = body.text("owner") ?: return@let
                val mark = marks[handle] ?: return@let
                scope.launch {
                    val previous = try {
                    mark.plan.writer.write(owner)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                    val kept = previous != null && try {
                        withContext(Dispatchers.Main.immediate) { mark.plan.wrote(owner) }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    mail(Turn(
                        effect("mark_finished") { put("mark", handle); put("written", kept) },
                        door = door, stamp = WrittenMark(handle, mark, previous),
                    ))
                }
            }
            effect.text("reject_mark")?.toLongOrNull()?.let { handle ->
                marks.remove(handle)?.let(::rollback)
                markFinished(handle, false)
            }
            effect.text("settled_mark")?.toLongOrNull()?.let { marks.remove(it) }
            effect.obj("undo_mark")?.text("handle")?.toLongOrNull()?.let { handle ->
                marks.remove(handle)?.let(::rollback)
            }
        }
        // After this turn's notices: a take's end said before the start goes with it.
        if (started) playsHere()
        val next = out.obj("snapshot")?.let { Snapshot(it) }
        if (turn === detaching.get() && next?.route?.steering != true) {
            detaching.compareAndSet(turn, null)
        }
        // A turn queued before the leave may have captured the new fence and
        // still hold the old native selection. The leave owns that interval.
        if (fence.get() == oldFence && wanted() && detaching.get() == null) {
            if (shown.compareAndSet(before, next) && next != null) {
                for (value in effects) {
                    val effect = value as? JsonObject ?: continue
                    val feedback = effect.obj("volume_feedback")
                    val row = (feedback?.text("row") ?: effect.text("volume_recovered"))?.toLongOrNull() ?: continue
                    if (target(next) != row) continue
                    val level = feedback?.get("level")?.jsonPrimitive?.doubleOrNull?.let { (it * 100).roundToInt() }
                    volumeUpdates.trySend(VolumeFeedback(door.machine, row, level))
                }
            }
        }
        // (Under the same check as the rest of the screen, and only with a current line: a turn
        // in flight across sign-out, or the leave it queues, does not bring the old account's
        // host view back.)
        if (oneHost && showing() && fence.get() == oldFence && wanted() && detaching.get() == null) {
            next?.host?.let {
                // The tap's indication lasts until core can show the outcome of this take.
                turn.takeHint?.let { hint -> moving.compareAndSet(hint, null) }
                publishHost(it, next.remote?.handle?.takeIf { next.previewSong == null })
            }
        }
        // Settings' line needs no line: with linking off at the server none ever opens.
        if (oneHost && fence.get() == oldFence) {
            if (!wanted()) settings.value = ""
            else out.obj("snapshot")?.let { settings.value = it.obj("host")?.text("settings").orEmpty() }
        }
        offerStart?.invoke()
        if (turn.appTransport) {
            when {
                event != turn.event || transportResult?.text("app_transport") == "changed" ->
                    heldTransportWords(null).let { speak(it); cardRefusal?.invoke(it, beforeSong) }
                transportResult?.text("app_transport") == "held" -> {
                    val name = transportResult?.text("host_name") ?: out.obj("snapshot")?.obj("host")?.text("host_name")
                    heldTransportWords(name.orEmpty()).let { speak(it); cardRefusal?.invoke(it, beforeSong) }
                }
                transportResult?.text("app_transport") == "queue_lookup" -> turn.queueLookup?.invoke()
                transportResult?.text("app_transport") == "list_lapsed" -> turn.lapsed?.let { instead ->
                    // Checked again where it runs: a sign-out, another session or a later press
                    // may have come between this turn and the hand-off to Main.
                    if (turn.allowed()) scope.launch(Dispatchers.Main) { if (turn.allowed()) instead() }
                }
            }
        }
        val linkWake = out["next_ms"]?.jsonPrimitive?.longOrNull
        val startDeadline = capture?.steer?.state?.deadline?.takeIf { it > sampledAt }
        return listOfNotNull(linkWake, startDeadline).minOrNull()
    }

    private fun markFinished(handle: Long, written: Boolean) {
        post(effect("mark_finished") { put("mark", handle); put("written", written) })
    }

    private fun rollback(mark: Mark) {
        mark.valid.set(false)
        val previous = mark.previous
        scope.launch {
            try {
                if (previous != null) mark.plan.writer.undo(previous)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                android.util.Log.w("NexusLink", "The phone could not undo its handoff mark.")
            } finally {
                withContext(Dispatchers.Main.immediate) { mark.plan.release() }
            }
        }
    }

    private fun finish(door: Door, kind: String, work: JsonObject, ids: List<String>, list: String? = null, start: String? = null) {
        val handle = work.text("handle")?.toLongOrNull() ?: return
        if (ids.isEmpty()) {
            post(effect(kind) { put("work", handle); put("found", JsonArray(emptyList())) })
            return
        }
        if (lookup) {
            post(effect("lookup_busy") { put("work", handle); put("pull", kind == "finish_pull") })
            return
        }
        lookup = true
        scope.launch {
            val songs = try {
                kotlinx.coroutines.withTimeoutOrNull(7_000) { withContext(Dispatchers.IO) { find(ids.distinct()) } }.orEmpty()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
            val known = list?.takeIf { key ->
                try {
                    LinkLists.known(key, start?.let(songs::get), knowsPlaylist)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            }
            mail(Turn(effect(kind) {
                put("work", handle)
                put("found", buildJsonArray { songs.keys.forEach { add(JsonPrimitive(it)) } })
            }, songs, door, lookupFinished = true, list = known))
        }
    }

    private inner class PlayerPort(
        private val source: Door,
        private val side: LinkSide?,
        private val expectedFence: Long,
        private val songs: Map<String, Song>,
        private val original: JsonObject,
        private var captured: LinkSide.Capture?,
        private val continuing: ContinuePress?,
        private val knownList: String? = null,
    ) {
        var appliedChoice: LinkSide.ChoiceState? = null
            private set
        var failed = false
            private set

        /** A steer-mode look takes the last callback's capture this late in the native turn,
         * including when several looks arrive together. It never posts to the player looper. */
        @Keep
        fun readSteeredPlayer(): ByteArray? {
            val latest = side?.takeIf { it === player && fence.get() == expectedFence && wanted() }?.latestSteered()
            return latest?.let { forAccount(it, clock()) }?.toString()?.encodeToByteArray()
        }

        /** One-host mode, on the link's turn and before the player is stopped: the writer's fence. */
        @Keep
        fun fenceActivation(act: Long) {
            HostFence.retire(act)
        }

        /** One-host mode: a stop that stopped being due without being carried out. */
        @Keep
        fun fenceLifted(act: Long) {
            HostFence.unretire(act)
        }

        /** A rival word was taken before any following word or player apply in this turn. */
        @Keep
        fun otherHostNamed(accountGeneration: Long) {
            if (source === door) source.otherHost(accountGeneration.toULong())
        }

        @Keep
        fun applyLinkCommand(input: ByteArray): ByteArray {
            return try {
                apply(input)
            } catch (fault: Exception) {
                failed = true
                throw fault
            } catch (fault: LinkageError) {
                failed = true
                throw fault
            }
        }

        private fun apply(input: ByteArray): ByteArray {
            val request = Json.decodeFromString(LinkSide.PlayerCommand.serializer(), input.decodeToString())
            val applied = runBlocking {
                withContext(Dispatchers.Main.immediate) {
                    val sender = request.replyPeer.takeUnless { oneHost }
                    carryOut(expectedFence, sender) {
                        if (side == null || side !== player || source !== door || !wanted()) return@carryOut null
                        if (request.continuing && continuing?.allowed?.invoke() != true) return@carryOut null
                        if (sender != null && !Core.nexusLinkPeerAllowed(source.machine, sender, clock())) return@carryOut null
                        // C48: the list goes in only as this turn's lookup found it.
                        val checked = request.copy(list = request.list?.takeIf { it == knownList })
                        val result = side.apply(checked, request.revision, songs, captured)
                        if (result == LinkSide.REFUSED) null else result to side.capture()
                    }
                }
            }
            val updated = applied?.second
            if (updated != null) captured = updated
            appliedChoice = updated?.gate?.choice()
            return buildJsonObject {
                put("changed", applied?.first ?: LinkSide.REFUSED)
                put("player", updated?.let { forAccount(it, if (oneHost) 0L else clock()) } ?: original)
            }.toString().encodeToByteArray()
        }
    }

    /**
     * P64 audit, MUST 4: the capture's wire for the signed-in account only, stamped with that
     * account's generation (the number its lines carry), so the bridge uses it only on that
     * account's line; null when the queue captured is another person's. Only an empty player
     * is nobody's: it is told as it is, stamped for the account signed in (a blank player for
     * its lines until its own queue is captured). A queue with nobody's name on it (an account
     * retired, its queue not yet cleared: ruling 4 of the round-2 witness) is null, never
     * given another account's number. Before the bridge has an account session (no line can
     * be that account's yet), an account's queue is told stamped with a generation no line
     * carries: the device's own rules read it, no line is told it.
     */
    private fun forAccount(capture: LinkSide.Capture, now: Long): JsonObject? {
        if (capture.person == null && capture.holds) return null
        val scope = refusalScope
        if (scope != null && capture.person != null && capture.person != scope.person) return null
        val wire = capture.wire(now)
        val generation = (scope?.wire?.get("generation") as? JsonPrimitive)?.longOrNull
            ?: if (scope == null && capture.person != null) NO_LINE_YET else return wire
        return JsonObject(wire + ("account" to JsonPrimitive(generation)))
    }

    private fun nonce(): String = ByteArray(16).also(random::nextBytes).joinToString("") {
        val byte = it.toInt() and 255
        "${HEX[byte shr 4]}${HEX[byte and 15]}"
    }

    internal fun anotherPlayerForScreen(): Boolean = !inCar && hostUi.value?.let { aim ->
        aim.another && (aim.heldUntilMs?.let { clock() < it } != false)
    } == true

    internal fun appTransportChanged() = speak(heldTransportWords(null))

    companion object {
        /** How long a tapped row shows it is moving before core's own view says. */
        private const val TAP_SHOWN_MS = 1_500L
        /** A row handle that is no row: a start for a host whose place has gone. */
        private const val NO_ROW = -2L
        /** The account stamp of a queue captured before the bridge has an account session. */
        private const val NO_LINE_YET = -1L
        private const val CONTINUE_DECLINED = "Couldn't move the music. Try again."
        private const val HEX = "0123456789abcdef"
        /** Diagnostics' own note when the link clock's backstop held a wake back (P44). */
        const val HELD_NOTE = "Link: a wake the bridge left due was held back 250 ms"
        private val INGRESS = JsonPrimitive("ingress")
        private val TICK = JsonPrimitive("tick")
        private val LEAVE = JsonPrimitive("leave")

        fun press(name: String, value: JsonElement): JsonObject =
            buildJsonObject { put(name, value) }

        fun effect(name: String, fields: JsonObjectBuilder.() -> Unit): JsonObject =
            buildJsonObject { put(name, buildJsonObject(fields)) }
    }
}

private fun JsonObject.obj(key: String) = this[key] as? JsonObject
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

/** One-host mode (P71): what the follower card's deciding needs from Android, each turn.
 *  `cardFailed`: Android refused the card's foreground since the last turn (slice B). */
internal data class FollowFacts(val visible: Boolean, val interactive: Boolean, val serviceForeground: Boolean,
    val cardFailed: Boolean = false) {
    /** Something paints the followed player: the app on screen, and its screen lit. */
    val presenting get() = visible && interactive

    companion object {
        /** Diagnostics' line for a decision: its kinds only (no device, song or account). */
        fun kinds(card: JsonObject): List<String?> = listOf("hold", "face", "line", "ended").map { card[it]?.jsonPrimitive?.contentOrNull }

        fun note(card: JsonObject): String {
            val line = card.text("line")
            val ended = card.text("ended")
            return "Follower card (decided, not shown): face ${card.text("face")}, " +
                (if (card["hold"]?.jsonPrimitive?.booleanOrNull == true) "held" else "not held") +
                (line?.let { ", line $it" } ?: "") +
                (if (card["ends_at_ms"]?.jsonPrimitive?.longOrNull != null) ", ends 2 minutes after the line went down" else "") +
                (ended?.let { ", ended: $it" } ?: "")
        }
    }
}
