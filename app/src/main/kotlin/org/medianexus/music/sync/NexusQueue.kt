package org.medianexus.music.sync

import androidx.media3.common.Player
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core
import org.medianexus.music.net.PlayQueue
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.HostFence
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.PhoneLink.ContinueResult
import org.medianexus.music.nexus.SharingFetch
import org.medianexus.music.playback.Choices
import org.medianexus.music.playback.PlaybackPress
import org.medianexus.music.playback.QueueFiles
import org.medianexus.music.playback.QueueSaver
import org.medianexus.music.playback.SavedQueue
import org.medianexus.music.playback.SavedSharingClaim

/** Shares snapshots from the existing queue writer. The player only hands over its
 * press and small observations. The only entry point that installs an offer is pickup. */
internal class NexusQueue(
    private val record: NexusRecord,
    private val profile: SharingProfile,
    private val step: QueueStep,
    private val nexus: Nexus,
    private val scope: CoroutineScope,
    private val files: QueueFiles,
    private val saver: QueueSaver,
    private val songs: suspend (List<String>, Boolean) -> Map<String, Song>,
    private val playable: (Song) -> Boolean,
    private val sharingGeneration: () -> Long,
    private val enabled: () -> Boolean,
    private val mayPublish: () -> Boolean = { true },
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val elapsed: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    internal class Press(val action: PlaybackPress, val at: Long, val elapsed: Long, val seen: JsonPrimitive, val generation: Long)
    /** `fence`: one-host mode's writer fence as it stood at the choice ([HostFence]). */
    private class LocalChoice(val press: Press?, val fence: Long = HostFence.mark())
    private class LeavingAttempt(
        val choice: LocalChoice,
        val scope: AppScope,
        val generation: Long,
        val player: QueueHere?,
        val deadlineElapsed: Long,
        val wasPlaying: Boolean,
    )
    @Volatile private var localChoice = LocalChoice(null)
    private val read = Mutex()
    private val sending = Mutex()
    private val random = SecureRandom()
    private val pulse = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val offerLock = Any()
    private val continuing = java.util.concurrent.atomic.AtomicBoolean()
    private val offered = MutableStateFlow<Elsewhere?>(null)
    val elsewhere = offered.asStateFlow()
    private val pending = MutableStateFlow(false)
    val hasWaiting = pending.asStateFlow()
    private data class Offer(
        val scope: AppScope, val revision: JsonPrimitive, val queue: JsonObject,
        val slots: List<Song?>, val beforeChoice: LocalChoice, val device: JsonPrimitive?,
    )
    @Volatile private var offer: Offer? = null
    @Volatile private var readStarted: Long? = null
    private data class LosingSave(val scope: AppScope, val revision: ULong, val after: Long)
    private val losing = java.util.concurrent.atomic.AtomicReference<LosingSave?>()
    @Volatile private var dismissed = 0uL
    private data class Read(val scope: AppScope, val revision: JsonPrimitive, val began: Long)
    @Volatile private var seen: Read? = null
    @Volatile private var savedPress: Press? = null
    private var choice: ULong? = null
    @Volatile private var lastSend = Long.MIN_VALUE
    @Volatile private var movedAt: Long? = null
    @Volatile private var leaving = false
    @Volatile private var unacknowledgedClaim = false
    private val leaveLock = Any()
    @Volatile private var activeLeave: LeavingAttempt? = null
    private var leavingJob: Job? = null
    private var wake: Job? = null
    private val phone get() = profile.record

    init {
        scope.launch(Dispatchers.IO) {
            for (ignored in pulse) record.working { sending.withLock { save() } }
        }
    }

    /** At the press. Numeric scope and claim bytes are attached on the worker. */
    fun atPress(action: PlaybackPress, at: Long = now(), tick: Long = elapsed()): Press? {
        // Opening the saved profile can finish after Play. Only a cut-over worker can use the press.
        val start = action.kind == PlaybackPress.Kind.Start ||
            (action.kind as? PlaybackPress.Kind.Transport)?.command == Player.COMMAND_PLAY_PAUSE
        if (!action.origin.local || !(start && profile.opening || profile.cutOver) || !enabled()) return null
        val session = nexus.sharingSession.value?.scope
        val revision = seen?.takeIf { it.scope == session }?.revision ?: ZERO
        return Press(action, at, tick, revision, sharingGeneration())
    }

    fun claimed(choice: Press?, keepOffer: Boolean = false) {
        synchronized(offerLock) {
            localChoice = LocalChoice(choice)
            if (keepOffer && continuing.get()) offer = offer?.copy(beforeChoice = localChoice)
        }
        if (choice != null) {
            synchronized(leaveLock) {
                leaving = false
                activeLeave = null
                leavingJob = null
            }
            movedAt = null
        }
        changed()
    }

    fun changed() {
        pulse.trySend(Unit)
    }

    fun songMovedOn() {
        val choiceOfQueue = localChoice
        if (leaving || !mayPublish() || choiceOfQueue.press == null || !HostFence.allows(choiceOfQueue.fence)) return
        movedAt = elapsed()
        changed()
    }

    /** Suppresses ordinary settle timers and trailing pulses at leaving without asking for
     *  or waiting on a final save (used when swiping away a following/steering phone). */
    fun disarmLeaving() {
        synchronized(leaveLock) {
            leaving = true
            activeLeave = null
            leavingJob = null
            wake?.cancel()
            wake = null
        }
        movedAt = null
    }

    fun saveAtLeaving(wasPlaying: Boolean, deadlineMs: Long = 2_500L): Job? {
        synchronized(leaveLock) {
            if (leaving) return leavingJob
            leaving = true
            wake?.cancel()
            wake = null
            if (!profile.cutOver || !enabled() || !mayPublish()) {
                activeLeave = null
                leavingJob = null
                return null
            }
            val choiceOfQueue = localChoice
            if (!HostFence.allows(choiceOfQueue.fence)) {
                activeLeave = null
                leavingJob = null
                return null
            }
            val turn = nexus.sharingSession.value?.let { record.turn(it.scope) } ?: run {
                activeLeave = null
                leavingJob = null
                return null
            }
            if (nexus.sharingClockReport(turn.scope) == null) {
                activeLeave = null
                leavingJob = null
                return null
            }
            if (!isOwed(wasPlaying, choiceOfQueue.press)) {
                activeLeave = null
                leavingJob = null
                return null
            }
            val attempt = LeavingAttempt(
                choice = choiceOfQueue,
                scope = turn.scope,
                generation = sharingGeneration(),
                player = step.here,
                deadlineElapsed = elapsed() + deadlineMs,
                wasPlaying = wasPlaying,
            )
            activeLeave = attempt
            return scope.launch(Dispatchers.IO) {
                try {
                    record.working { sending.withLock { save(leavingAttempt = attempt) } }
                } finally {
                    synchronized(leaveLock) {
                        if (activeLeave === attempt) activeLeave = null
                    }
                }
            }.also { leavingJob = it }
        }
    }

    private fun stillValid(attempt: LeavingAttempt): Boolean =
        leaving &&
            activeLeave === attempt &&
            elapsed() < attempt.deadlineElapsed &&
            localChoice === attempt.choice &&
            sharingGeneration() == attempt.generation &&
            nexus.sharingSession.value?.scope == attempt.scope &&
            step.here === attempt.player &&
            mayPublish()

    private fun isOwed(wasPlaying: Boolean, latest: Press?): Boolean =
        if (latest != null) {
            wasPlaying || savedPress !== latest || lastSend == Long.MIN_VALUE || movedAt != null
        } else {
            unacknowledgedClaim
        }

    fun scopeChanged(session: AppScope?) {
        synchronized(offerLock) {
            if (seen?.scope != session) {
                seen = null
                dismissed = 0uL
            }
            if (!enabled() || offer?.scope != session) {
                clearOffer()
            }
        }
        synchronized(leaveLock) {
            leaving = false
            activeLeave = null
            leavingJob = null
        }
        movedAt = null
        unacknowledgedClaim = false
    }

    private fun clearOffer() {
        offer = null
        offered.value = null
    }

    private fun dismiss() {
        offer?.revision?.content?.toULongOrNull()?.let { dismissed = maxOf(dismissed, it) }
        clearOffer()
    }

    private fun dismissOvertakenOffer() = synchronized(offerLock) {
        if (!continuing.get() && offer?.let { it.beforeChoice !== localChoice } == true) dismiss()
    }

    private fun offerAllowed(scope: AppScope): Boolean =
        enabled() && nexus.appSession.value?.scope == scope &&
            nexus.sharingSession.value?.let { it.scope == scope && (!it.app.verified || it.capable) } == true

    fun continueHere(expected: Elsewhere) {
        if (offered.value !== expected || offer?.beforeChoice !== localChoice || !continuing.compareAndSet(false, true)) return
        val asked = Choices.take()
        val pickedAt = atPress(PlaybackPress.ContinueHere)
        scope.launch(Dispatchers.Default) {
            val held = synchronized(offerLock) {
                if (offered.value !== expected || !Choices.stands(asked)) return@launch
                offer?.takeIf { it.beforeChoice === localChoice && offerAllowed(it.scope) } ?: return@launch
            }
            val allowed = { offerAllowed(held.scope) && Choices.stands(asked) }
            fun finished() = synchronized(offerLock) {
                if (offer?.let { it.scope == held.scope && it.revision == held.revision } == true) dismiss()
            }
            when (nexus.continueFrom(held.device, allowed)) {
                ContinueResult.MOVED -> { finished(); return@launch }
                ContinueResult.PICKUP -> Unit
                ContinueResult.DECLINED, ContinueResult.CANCELLED -> return@launch
            }
            val pickedUp = record.working {
                if (!allowed()) return@working null
                val slots = held.slots.map { it?.takeIf(playable) }
                val picked = pickup(held.queue, slots) ?: return@working null
                val found = slots.filterNotNull().associateBy { it.id }
                val ids = ids(picked) ?: return@working null
                val songs = ids.map { found[it] ?: return@working null }
                val index = picked.int("index") ?: return@working null
                val position = ((picked.number("position")?.doubleOrNull ?: return@working null) * 1000).toLong()
                val context = picked.number("context")?.contentOrNull.orEmpty()
                val queued = picked.int("queued") ?: return@working null
                step.pickUpSharing(songs, index, position, context, queued, asked, allowed) { claimed(pickedAt) }
            }
            if (pickedUp == true) finished()
        }.invokeOnCompletion { continuing.set(false) }
    }

    suspend fun fetch(fetch: SharingFetch): JsonPrimitive? = record.working { readQueue(fetch.scope) }

    private suspend fun readQueue(scope: AppScope): JsonPrimitive? =
        read.withLock {
            val turn = record.turn(scope)?.takeIf { profile.cutOver } ?: return@withLock null
            val allowed = record.networkGuard(scope)
            val checked = seen
            val losingSave = losing.get()?.takeIf { it.scope == scope }
            if (losingSave != null && checked?.scope == scope && checked.began >= losingSave.after &&
                (checked.revision.content.toULongOrNull() ?: 0uL) >= losingSave.revision) {
                losing.compareAndSet(losingSave, null)
                return@withLock checked.revision
            }
            val began = elapsed()
            readStarted = began
            val result = try {
                record.request("queue_read", scope, allowed) { put("clock", nexus.sharingClockReport(scope) ?: JsonNull) }
            } finally {
                readStarted = null
            } ?: return@withLock null
            val answer = record.answer("queue_read", scope, result) ?: return@withLock null
            val revision = (answer["current"] as? JsonObject)?.number("revision") ?: return@withLock null
            val pendingRead = losing.get()?.takeIf { it.scope == scope }
            if (!allowed() || pendingRead != null && (revision.content.toULongOrNull() ?: 0uL) < pendingRead.revision) return@withLock null
            if (losingSave != null) losing.compareAndSet(losingSave, null)
            seen = Read(scope, revision, began)
            changed()
            val choiceThen = Choices.latest
            val choiceOfQueue = localChoice
            dismissOvertakenOffer()
            val here = step.observeSharing()
            val saved = saver.snapshot(files)
            val local = localWire(saved, here?.state)
            val looked = work("look") {
                put("scope", scope.wire)
                put("status", result.status)
                put("body", result.body)
                put("local", local ?: JsonNull)
                put("device", turn.owner.getValue("device"))
                put("stamp", saved?.stamp ?: 0)
                put("taken", saved?.taken?.let(::JsonPrimitive) ?: JsonNull)
                put("sounding", here?.state?.sounding == true)
                put("dismissed", dismissed.number())
                put("now", now())
                put("clock", nexus.sharingClockReport(scope) ?: JsonNull)
            } ?: return@withLock null
            val source = looked["offer"] as? JsonObject
            val device = source?.number("device")
            val offeredQueue = source?.get("queue") as? JsonObject
            val next = offeredQueue?.let { queue ->
                val ids = ids(queue) ?: return@let null
                val found = songs(ids.distinct(), true)
                val rows = ids.map { found[it]?.takeIf { song -> song.radioUrl.isEmpty() } }
                Offer(scope, revision, queue, rows, choiceOfQueue, device)
            }
            val preview = next?.let {
                val picked = pickup(it.queue, it.slots.map { song -> song?.takeIf(playable) })
                val id = picked?.let { view -> ids(view)?.getOrNull(view.int("index") ?: -1) }
                it.slots.firstOrNull { song -> song?.id == id }
            }
            synchronized(offerLock) {
                if (!allowed() || localChoice !== choiceOfQueue || !Choices.stands(choiceThen) ||
                    continuing.get() && offer != null) return@synchronized
                if (next == null || preview == null || (revision.content.toULongOrNull() ?: 0uL) <= dismissed) {
                    clearOffer()
                } else {
                    offer = next
                    // One-host mode: the quiet row names the device by its roster name (empty otherwise).
                    val by = org.medianexus.music.nexus.HostNames.of(
                        (scope.wire["generation"] as? JsonPrimitive)?.contentOrNull, device?.content?.toLongOrNull(),
                    ).orEmpty()
                    offered.value = Elsewhere(PlayQueue(current = preview.id, changed = revision.content, changedBy = by), preview.title, preview.artistLabel)
                }
            }
            revision
        }

    private suspend fun save(leavingAttempt: LeavingAttempt? = null) {
        val leavingSave = leavingAttempt != null
        if (leavingAttempt != null) {
            if (!stillValid(leavingAttempt)) return
        } else if (leaving) {
            return
        }
        dismissOvertakenOffer()
        if (!profile.cutOver || !enabled()) {
            pending.value = false
            unacknowledgedClaim = false
            return
        }
        val generation = leavingAttempt?.generation ?: sharingGeneration()
        val localAllowed = { profile.cutOver && enabled() && sharingGeneration() == generation }
        val owner = phone.keptOwner(localAllowed) ?: return
        val choiceOfQueue = leavingAttempt?.choice ?: localChoice
        val latest = choiceOfQueue.press
        val state = step.observeSharing()
        val saved = saver.snapshot(files)
        val session = nexus.sharingSession.value
        val turn = if (leavingAttempt != null) {
            session?.takeIf { it.scope == leavingAttempt.scope }?.let { record.turn(it.scope) }
        } else {
            session?.let { record.turn(it.scope) }
        }
        if (saved == null) {
            pending.value = false
            unacknowledgedClaim = false
            if (turn != null && latest == null) {
                phone.abandonQueueWrite(turn.owner, record.networkGuard(turn.scope))
                record.changed()
            }
            return
        }
        val claim = if (latest != null && savedPress !== latest) {
            if (leavingAttempt != null && !stillValid(leavingAttempt)) return
            if (latest.generation != generation || state == null || localChoice !== choiceOfQueue || !HostFence.allows(choiceOfQueue.fence)) return
            val pending = work("chose") { put("at", latest.at); put("revision", latest.seen) } ?: return
            val id = newId()
            val next = SavedSharingClaim(owner, id, pending, generation)
            if (!step.keepSharing(state.here, state.state.revision, next) {
                    HostFence.allows(choiceOfQueue.fence) && localAllowed() && localChoice === choiceOfQueue && (leavingAttempt == null || stillValid(leavingAttempt))
                }
            ) {
                if (!leavingSave && localChoice === choiceOfQueue && step.here === state.here) later(100)
                return
            }
            if (saver.snapshot(files)?.sharingClaim != next || localChoice !== choiceOfQueue) return
            savedPress = latest
            choice = id
            lastSend = Long.MIN_VALUE
            next
        } else if (saved.taken == null) saved.claimInGeneration(generation) else null

        if (turn == null) {
            val waiting = session?.owner == owner && claim != null && claim.owner == owner &&
                phone.acknowledgedQueueChoice(owner, localAllowed) != claim.choice.number() && localAllowed()
            pending.value = waiting
            unacknowledgedClaim = waiting
            return
        }
        pending.value = false
        val scope = turn.scope
        val allowed = record.networkGuard(scope)
        if (claim == null || claim.owner != turn.owner) {
            unacknowledgedClaim = false
            phone.abandonQueueWrite(turn.owner, allowed)
            record.changed()
            return
        }
        val thisRun = choice == claim.choice
        if (!thisRun) {
            if (phone.acknowledgedQueueChoice(turn.owner, allowed) == claim.choice.number()) {
                unacknowledgedClaim = false
                return
            }
            unacknowledgedClaim = true
        }
        val current = step.observeSharing()
        val sounding = !leavingSave && thisRun && current?.state?.sounding == true
        val moved = movedAt?.takeIf { thisRun }
        if (!thisRun) movedAt = null
        var refresh = 0L
        if (leavingAttempt != null) {
            if (!stillValid(leavingAttempt) || !isOwed(leavingAttempt.wasPlaying, latest)) return
        } else {
            val cadence = work("cadence") ?: return
            val time = elapsed()
            val settle = (cadence.int("settle_seconds") ?: return) * 1000L
            refresh = (cadence.int("sound_seconds") ?: return) * 1000L
            val wait = when {
                latest != null && time < latest.elapsed + settle -> latest.elapsed + settle - time
                lastSend == Long.MIN_VALUE -> 0
                moved != null && time < moved + settle -> moved + settle - time
                moved != null && sounding -> 0
                sounding && time < lastSend + refresh -> lastSend + refresh - time
                !sounding -> return
                else -> 0
            }
            if (wait > 0) {
                later(wait)
                return
            }
        }
        val clock = nexus.sharingClockReport(scope) ?: return
        val snapshot = saver.snapshot(files)?.takeIf { it.sharingClaim == claim } ?: return
        val local = localWire(snapshot, current?.state) ?: return
        // One-host mode: a save whose choice came before the word retired this phone's
        // activation, or while this phone is steering/following another host, is not sent.
        if (!HostFence.allows(choiceOfQueue.fence) || !mayPublish()) return
        if (leavingAttempt != null && !stillValid(leavingAttempt)) return
        val permit = {
            localAllowed() && allowed() && mayPublish() && localChoice === choiceOfQueue &&
                step.here === current?.here &&
                (current == null || current.here.sharingStill(current.state.revision, current.state.cursor)) &&
                HostFence.allows(choiceOfQueue.fence) &&
                (leavingAttempt == null || stillValid(leavingAttempt))
        }
        val capture = work("capture") {
            put("pending", claim.pending)
            put("this_run", thisRun)
            put("local", local)
            put("captured_at", now())
            put("sounding", sounding)
            put("place", if (sounding) nexus.sharingPlace(scope)?.let(::JsonPrimitive) ?: JsonNull else JsonNull)
        } ?: return
        val post = phone.reserveQueue(turn.owner, claim.choice.number(), capture, now(), clock, permit) ?: return
        val sent = elapsed()
        val finished = try {
            phone.settleQueueWrite(turn.owner, scope, { allowed() && localChoice === choiceOfQueue }) {
                record.checkedPost(scope, post, permit)
            }
        } finally {
            record.changed()
        } ?: return
        when (finished.number("after")?.contentOrNull) {
            "stored" -> {
                lastSend = sent
                if (movedAt == moved) movedAt = null
                unacknowledgedClaim = false
                if (!leavingSave) {
                    nexus.refreshSharing(scope)
                    if (sounding) later(refresh)
                }
            }
            "read_queue" -> {
                lastSend = sent
                if (movedAt == moved) movedAt = null
                unacknowledgedClaim = false
                val revision = finished.number("revision")?.content?.toULongOrNull() ?: return
                losing.set(LosingSave(scope, revision, minOf(sent, readStarted ?: sent)))
                if (!leavingSave) {
                    nexus.refreshSharing(scope)
                    if (sounding) later(refresh)
                }
            }
        }
    }

    private fun pickup(queue: JsonObject, slots: List<Song?>): JsonObject? = work("pickup") {
        put("queue", queue)
        put("songs", JsonArray(slots.map { it?.let(::songWire) ?: JsonNull }))
    }

    private fun later(wait: Long) {
        synchronized(leaveLock) {
            wake?.cancel()
            wake = if (leaving) null else scope.launch { delay(wait); changed() }
        }
    }

    private fun localWire(saved: SavedQueue?, current: SharingPlayerState?): JsonObject? {
        if (saved == null || !saved.valid) return null
        val cursor = current?.cursor?.takeIf { it in saved.order.indices } ?: saved.cursor
        val songs = saved.order.map { saved.songs[it] }
        return buildJsonObject {
            put("songs", JsonArray(songs.map(::songWire)))
            put("cursor", cursor)
            put("position", current?.position ?: saved.position)
            put("queued", songs.drop(cursor + 1).takeWhile { it.queued }.size)
            put("context", saved.context)
        }
    }

    private fun songWire(song: Song) = buildJsonObject {
        put("id", song.id)
        put("duration", song.duration.coerceAtLeast(0))
        put("radio", song.radioUrl.isNotEmpty())
    }

    private fun ids(queue: JsonObject): List<String>? = (queue["ids"] as? JsonArray)?.map { (it as JsonPrimitive).content }
    private fun JsonObject.number(key: String) = this[key] as? JsonPrimitive
    private fun JsonObject.int(key: String) = number(key)?.intOrNull
    private fun ULong.number(): JsonPrimitive = Nexus.number(toString())
    private fun newId(): ULong = random.nextLong().toULong().let { if (it == 0uL) 1uL else it }

    private fun work(kind: String, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject? =
        Core.nexusSharing(buildJsonObject {
            put("step", "saved_queue")
            put("work", buildJsonObject { put("kind", kind); fields() })
        }) as? JsonObject

    private companion object {
        val ZERO = JsonPrimitive(0)
    }
}
