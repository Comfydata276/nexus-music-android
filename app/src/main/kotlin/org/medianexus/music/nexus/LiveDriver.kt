package org.medianexus.music.nexus

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.medianexus.music.core.Core
import org.medianexus.music.net.LocalNetwork

/** Read the same observations again at the write, even if their notification is still in flight. */
internal data class LiveUse(
    val foreground: Boolean,
    val playing: Boolean,
    val steering: Boolean,
    val route: Long? = null,
    val connected: Boolean = true,
    val localPermission: Boolean? = null,
    val oneHost: Boolean = false,
    /** Constant `false` until a later slice (B1r) supplies a follower hold. */
    val holding: Boolean = false,
) {
    /** May hold a line without a deadline: in front, playing, or holding. */
    val eligible get() = foreground || playing || holding

    fun recoverLink(liveSupported: Boolean): Boolean = !liveSupported && steering && eligible
}

/** The foreground-service term never opens a line and belongs to the pause that armed it. */
internal fun keepSteeredPause(
    peerPaused: Boolean,
    serviceForeground: Boolean,
    sameLine: Boolean,
    sameSession: Boolean,
    linked: Boolean,
    online: Boolean,
    inCall: Boolean,
): Boolean = peerPaused && serviceForeground && sameLine && sameSession && linked && online && !inCall

/** Translates the core's live effects into work on the private reader and writer. */
internal class LiveDriver(
    private val worker: ScheduledExecutorService,
    private val use: () -> LiveUse,
    private val online: () -> Boolean,
    private val http: () -> OkHttpClient,
    private val now: () -> Long,
    private val whenReadable: (() -> Unit) -> Unit,
    private val event: (JsonObject) -> Unit,
    private val grant: (JsonObject) -> JsonObject?,
    private val clock: SharingClock? = null,
    private val heardClock: (AppScope, SharingClock.Sample) -> Unit = { _, _ -> },
    private val fetch: (JsonObject) -> Unit = {},
    private val transportLost: (JsonObject) -> Unit = {},
    private val whenReaderHasRoom: (() -> Unit) -> Unit = { it() },
    /** The app's one switch (design D2 5.6): one-host mode's line, with the header and reports. */
    private val oneHost: Boolean = false,
    /** The line client's status as shown, each time it is shown (one-host Settings' line). */
    private val shown: (String) -> Unit = {},
    /** A wake left due was held back (P44): for Diagnostics' own log. */
    heldBack: () -> Unit = {},
    private val wakeAccount: (() -> Unit)? = null,
    private val sameSession: (AppScope) -> Boolean = { true },
    private val pausedServiceExited: () -> Unit = {},
    private val peerPauseChanged: () -> Unit = {},
    private val wireForTests: ((okio.Socket) -> okio.Socket)? = null,
    private val reportReceipt: (JsonObject) -> Unit = event,
    private val beforeReportReceiptForTests: ((JsonObject) -> Unit)? = null,
    /** Tests only (PL1): see [Nexus]'s `timersForTests`. Null in the app. */
    timersForTests: ((ScheduledExecutorService) -> ScheduledExecutorService)? = null,
) {
    private val wakeTimer = WakeTimer(worker, now, heldBack)
    private val reader = executor("nexus-live-reader", 1)
    private val writer = executor("nexus-live-writer", 16)
    /** A write's deadline is kept by its own timer, never by the account worker, whose
     *  durable saves must not postpone it (P64 read round, ruling 1). */
    private val deadlines: ScheduledExecutorService = ScheduledThreadPoolExecutor(1, namedNexusThread("nexus-live-deadline")).apply {
        removeOnCancelPolicy = true
    }.let { timersForTests?.invoke(it) ?: it }
    private data class Policy(
        val scope: AppScope, val steering: Boolean, val until: Long?, val sharing: Boolean, val replyUntil: Long?,
    )
    @Volatile private var configured: Policy? = null
    private var sharingWaiting = false
    private var wasForeground = false
    private var origin: HttpUrl? = null
    private var pausedServiceCheck: ScheduledFuture<*>? = null
    private var updateSequence = 0L
    private var timerSequence = 0L
    private var retiredThrough = 0uL
    /** One-host mode: a leave-now in progress lets the line write until then. */
    @Volatile private var leaveBy = 0L
    /** One-host mode: after leaving, wait until the app is in front or plays again. */
    @Volatile private var stayAway = false
    /** One-host mode: the latest state the link has handed over, given to the line as it is. */
    private var hostReport: JsonObject = QUIET_REPORT
    /** One-host mode: a peer command is mid-apply on the player thread (between `exo.pause()` and `peerPaused()`). */
    private val applyingPeer = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var active: Attempt? = null
    @Volatile private var placed: Placed? = null
    private data class Placed(val attempt: Attempt, val place: String)

    internal fun sharingPlace(scope: AppScope): String? =
        placed?.takeIf { it.attempt.scope == scope && allowed(it.attempt) }?.place

    /**
     * Give an incoming command's answer time to write if applying it ends normal eligibility.
     * Offline, disabled linking, account or session loss, route or permission changes, socket
     * loss and expiry can still prevent delivery. The hold starts no Android service.
     */
    fun withSteeredReply(line: JsonObject, changed: () -> Unit, apply: () -> Int): Int {
        if (oneHost) {
            if (active?.id != line) return apply()
            applyingPeer.incrementAndGet()
            return try {
                apply()
            } finally {
                applyingPeer.decrementAndGet()
                changed()
            }
        }
        val attempt = active?.takeIf { it.id == line && allowed(it) } ?: return apply()
        val wasEligible = attempt.replies.begin(now()) { use().eligible } ?: return apply()
        return try {
            apply()
        } finally {
            attempt.replies.finish(wasEligible, now()) { use().eligible }
            if (active === attempt) changed()
        }
    }

    private class PausedPlayback(val serviceForeground: () -> Boolean, val inCall: () -> Boolean)

    private class HostPause(val scope: AppScope, val playback: PausedPlayback) {
        val ending = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private val hostPause = AtomicReference<HostPause?>()

    /** An admitted peer Pause stopped the player. The host's record outlives its socket. */
    fun peerPaused(line: JsonObject, serviceForeground: () -> Boolean, inCall: () -> Boolean): Boolean {
        val playback = PausedPlayback(serviceForeground, inCall)
        if (oneHost) {
            val scope = configured?.scope?.takeIf { it.wire["generation"] == line["account_generation"] }
                ?: return false
            if (!sameSession(scope) || !serviceForeground() || inCall()) return false
            hostPause.set(HostPause(scope, playback))
            leaveBy = 0
            stayAway = false
        } else {
            val attempt = active?.takeIf { it.id == line } ?: return false
            if (!allowed(attempt) || inCall() || !serviceForeground()) return false
            attempt.pausedByPeer.set(playback)
        }
        peerPauseChanged()
        return true
    }

    /** SPIKE b2s: a queue taken paused is held as a peer's Pause is: this device is the paused
     *  host, for the account this line is set up for now (an adopt carries no reply line). */
    fun adoptedPaused(serviceForeground: () -> Boolean, inCall: () -> Boolean): Boolean {
        val generation = configured?.scope?.wire?.get("generation") ?: return false
        return oneHost && peerPaused(JsonObject(mapOf("account_generation" to generation)), serviceForeground, inCall)
    }

    fun canStartSteeredPause(line: JsonObject): Boolean {
        val attempt = active?.takeIf { it.id == line } ?: return false
        return if (oneHost) attempt.line.isOpen && canStartHostPause() else attempt.keepsSteeredPause(use())
    }

    /** Full current check for whether the peer-pause record may authorize opening a line. */
    private fun validHostPause(scope: AppScope, current: LiveUse): Boolean {
        val pause = hostPause.get() ?: return false
        return !pause.ending.get() && scope.sameSession(pause.scope) && sameSession(pause.scope) &&
            !current.playing && pause.playback.serviceForeground() && !pause.playback.inCall() &&
            hostPause.get() === pause
    }

    /** The host publishes whether its own paused player can start. */
    fun canStartHostPause(): Boolean {
        val pause = hostPause.get() ?: return false
        return !pause.ending.get() && sameSession(pause.scope) && !use().playing &&
            pause.playback.serviceForeground() && !pause.playback.inCall() && hostPause.get() === pause
    }

    /** The install gate uses the in-memory pause record. */
    fun peerPauseForUpdate(): Boolean = if (oneHost) {
        hostPause.get()?.let { !it.ending.get() && sameSession(it.scope) && !use().playing } == true
    } else active?.holdsPauseInMemory() == true

    /** Transport here ends the hold even if Media3 was already paused. */
    fun forgetSteeredPause(serviceEnding: Boolean = false): Boolean {
        if (!oneHost) return active?.clearPause() == true
        val pause = hostPause.get() ?: return false
        return forgetHostPause(pause, serviceEnding)
    }

    private fun forgetHostPause(pause: HostPause, serviceEnding: Boolean): Boolean {
        if (!pause.ending.compareAndSet(false, true)) return false
        try {
            worker.execute { endHostPause(pause, serviceEnding) }
        } catch (_: RejectedExecutionException) {
            clearHostPause(pause)
        }
        return true
    }

    /** The bridge accepted a rival word. End this record before the bridge takes another input. */
    fun hostNamedElsewhere(accountGeneration: ULong) {
        val pause = hostPause.get() ?: return
        val generation = (pause.scope.wire["generation"] as? JsonPrimitive)?.content?.toULongOrNull()
        if (generation == accountGeneration) forgetHostPause(pause, serviceEnding = false)
    }

    private fun clearHostPause(pause: HostPause) {
        if (hostPause.compareAndSet(pause, null)) peerPauseChanged()
    }

    private fun endHostPause(pause: HostPause, serviceEnding: Boolean) {
        if (hostPause.get() !== pause) return
        pause.ending.set(true)
        val current = use()
        val at = now()
        // A destroyed service, or one that has lost its hold while not eligible, leaves while it can still write.
        if (!current.eligible && sameSession(pause.scope) && active?.line?.isOpen == true && at >= leaveBy) {
            leaveNow(LEAVE_BEFORE_MILLIS + LEAVE_CHECK_MILLIS, closing = true) {}
        } else {
            clearHostPause(pause)
        }
        pausedServiceExited()
    }

    // Media3 leaves the foreground on its private timeout without a player callback.
    // This watcher follows the paused service across all of its line attempts.
    private fun watchHostPause(pause: HostPause?) {
        if (pause == null) {
            watchSteeredPause(null)
        } else if (pausedServiceCheck == null) {
            pausedServiceCheck = worker.schedule({
                pausedServiceCheck = null
                val current = hostPause.get()
                if (current === pause && !pause.ending.get() && !pause.playback.serviceForeground()) {
                    endHostPause(pause, serviceEnding = true)
                } else if (current?.ending?.get() != true) {
                    watchHostPause(current)
                }
            }, FOREGROUND_CHECK_MS, MILLISECONDS)
        }
    }

    private fun watchSteeredPause(attempt: Attempt?) {
        if (attempt == null) {
            pausedServiceCheck?.cancel(false)
            pausedServiceCheck = null
        } else if (pausedServiceCheck == null) {
            val paused = attempt.pausedByPeer.get() ?: return
            pausedServiceCheck = worker.schedule({
                pausedServiceCheck = null
                if (attempt.keepsSteeredPause(use())) {
                    watchSteeredPause(attempt)
                } else {
                    if (active === attempt && !paused.serviceForeground() && !allowed(attempt)) {
                        LinkTrace.stamp("closing the line at the end of the peer pause")
                        attempt.line.cancel()
                    }
                    pausedServiceExited()
                }
            }, FOREGROUND_CHECK_MS, MILLISECONDS)
        }
    }

    data class Status(val state: String, val words: String)
    val status = MutableStateFlow<Status?>(null)

    fun configure(
        session: AppSession?, address: HttpUrl?, sharing: Boolean = false, refresh: Boolean = false,
        waiting: Boolean = false,
    ) {
        origin = address
        val current = use()
        val applying = oneHost && applyingPeer.get() > 0
        val comingForward = current.foreground && !wasForeground
        wasForeground = current.foreground
        val before = configured
        val at = now()
        if (!oneHost && session != null && active?.scope?.sameSession(session.scope) == false) retire()
        val heldHost = hostPause.get()?.takeIf { pause ->
            if (session?.scope?.sameSession(pause.scope) == true) true
            else {
                clearHostPause(pause)
                false
            }
        }
        val heldSteering = if (!oneHost && session != null) active?.takeIf { it.keepsSteeredPause(current) } else null
        if (oneHost) watchHostPause(heldHost) else watchSteeredPause(heldSteering)
        val open = active?.isOpen == true
        val pausedService = if (oneHost) {
            session != null && if (open) heldHost != null else validHostPause(session.scope, current)
        } else heldSteering != null
        val policy = session?.let {
            val answering = if (!oneHost && current.steering && online()) active?.answerUntil(at) else null
            if (current.eligible) {
                // Back in front, or playing, after closing the app: its leave is over too (the
                // line reopens rather than waiting out the leave's deadline; review LATER 2).
                if (oneHost && stayAway) leaveBy = 0
                stayAway = false
            }
            val retained = if (sharing && before?.scope == it.scope) {
                before.until?.takeIf { end -> end > at && end != Long.MAX_VALUE && end != before.replyUntil }
            } else null
            val gate = decide(
                current, pausedService, hasOpenLine = open, at = at,
                replyUntil = answering, sharing = sharing, refresh = refresh, retainedUntil = retained,
                applying = applying,
            )
            // One-host mode has no quiet grace: when an open line loses eligibility, send "leaving" at once.
            val until = when {
                gate.unlimited -> Long.MAX_VALUE
                gate.keepUntilMs != null -> gate.keepUntilMs
                oneHost && open && !stayAway -> (at + LEAVE_BEFORE_MILLIS).also { leaveBy = it; stayAway = true }
                else -> null
            }
            val steer = oneHost || current.steering &&
                (current.eligible || pausedService || answering != null || until == null)
            Policy(it.scope, steer, until, sharing, answering)
        }
        if (before != policy) {
            if (before?.scope != policy?.scope) {
                sharingWaiting = false
                // Another account's line never carries this one's activation. Only its life
                // moving (a history deletion anywhere) is the same account: its report stands,
                // so nothing new is owed on its line (review of P34 round 2, MUST 2; as
                // Windows' `Driver::set_scope`).
                if (before == null || policy == null || !before.scope.sameSession(policy.scope)) hostReport = QUIET_REPORT
            }
            configured = policy
            if (policy == null) {
                retire()
                return
            }
            val eligibleUntil = when (val until = policy.until) {
                Long.MAX_VALUE -> Nexus.number("18446744073709551615")
                null -> JsonNull
                else -> JsonPrimitive(until)
            }
            event(if (oneHost) hostEvent("configure") {
                put("scope", policy.scope.wire)
                put("sharing", policy.sharing)
                put("eligible_until_ms", eligibleUntil)
                put("report", hostReport)
            } else lineEvent("configure") {
                put("scope", policy.scope.wire)
                put("steering", policy.steering)
                put("sharing", policy.sharing)
                put("eligible_until_ms", eligibleUntil)
            })
        }
        if (policy != null && configured?.scope == policy.scope && sharingWaiting != waiting) {
            sharingWaiting = waiting
            event(lineEvent("sharing_waiting") {
                put("scope", policy.scope.wire)
                put("waiting", waiting)
            })
        }
        // Eligibility starting already prompts a read in core. On foreground entry
        // during playback, the policy was already eligible and needs an explicit read.
        if ((refresh || comingForward) && policy?.sharing == true && policy.until != null &&
            (!oneHost || !stayAway) &&
            before?.scope == policy.scope && before.sharing && before.until?.let { it > at } == true
        ) {
            event(lineEvent("refresh") { put("scope", policy.scope.wire) })
        }
    }

    /** One-host mode: the link's state for the line (core's `LineReport`), handed over every
     * time it changes; the line client paces and numbers what it writes. */
    fun report(report: JsonObject) {
        if (!oneHost) return
        // "Leaving" is core's to write from the deadline; never one handed over while the phone
        // is in front or means to play (it would keep the line shut, review MUST 1).
        hostReport = if (report["leaving"] == JsonPrimitive(true) && use().eligible) {
            JsonObject(report + ("leaving" to JsonPrimitive(false)))
        } else report
        val scope = configured?.scope ?: return
        event(hostEvent("report") {
            put("scope", scope.wire)
            put("report", hostReport)
        })
    }

    /**
     * One-host mode, on the worker: leave now (sign-out, the app closed; review MUST 4). The
     * line's deadline is moved to now, so core writes "leaving" through its own path and then
     * closes the line; `then` runs once the line has closed, or after `within` milliseconds,
     * or at once when there is no line (and always in steer mode). Nothing waits on a thread
     * meanwhile. The next configuration gives the line its ordinary deadline back.
     */
    fun leaveNow(within: Long, closing: Boolean = false, then: () -> Unit) {
        val policy = configured
        if (!oneHost || policy == null || active == null) {
            if (oneHost && closing) stayAway = true
            if (oneHost) hostPause.get()?.let(::clearHostPause)
            return then()
        }
        val at = now()
        // (Core offers "leaving" at the deadline less two seconds, and wakes only for an instant
        // still to come: just after now.)
        val until = at + LEAVE_BEFORE_MILLIS + LEAVE_CHECK_MILLIS
        leaveBy = until
        if (closing) stayAway = true
        hostPause.get()?.let(::clearHostPause)
        configured = policy.copy(until = until)
        event(hostEvent("configure") {
            put("scope", policy.scope.wire)
            put("sharing", policy.sharing)
            put("eligible_until_ms", until)
            put("report", hostReport)
        })
        val give = at + within
        fun check() {
            if (active == null || now() >= give) then()
            else try {
                worker.schedule({ check() }, LEAVE_CHECK_MILLIS, MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                then()
            }
        }
        check()
    }

    /** An explicit opportunity from the person's permission grant. */
    fun permissionGranted() {
        val scope = configured?.scope ?: return
        event(lineEvent("reconnect") { put("scope", scope.wire) })
    }

    fun routeChanged() {
        val attempt = active ?: return
        val current = use()
        if (oneHost && !current.eligible && hostPause.get() == null) retire()
        else if (attempt.route != current.route) attempt.line.cancel()
    }

    /** A block core returned, numbered, and the line time of the step that produced it (`at`:
     *  what its `next_ms` is judged against, P44). */
    data class Update(val sequence: Long, val wire: JsonObject, val at: Long)

    /** Number a block when core returns it and cancel immediately, before any durable wait. */
    fun receive(line: JsonObject, at: Long = now()): Update {
        for (effect in effects(line)) {
            val id = effect.obj("cancel")?.obj("line") ?: continue
            id.text("line_generation")?.toULongOrNull()?.let { retiredThrough = maxOf(retiredThrough, it) }
            if (id == active?.id) retire()
        }
        return Update(++updateSequence, line, at)
    }

    fun apply(update: Update) {
        val line = update.wire
        for (effect in effects(line)) {
            val (kind, value) = effect.entries.singleOrNull() ?: continue
            val body = value as? JsonObject ?: continue
            when (kind) {
                "open" -> open(body)
                "send" -> send(body)
                "show" -> {
                    val state = body.text("status") ?: continue
                    val words = body.text("words") ?: continue
                    status.value = Status(state, words)
                    shown(state)
                }
                "fetch" -> fetch(body)
                "ready" -> {
                    val attempt = active?.takeIf { it.id == body.obj("line") } ?: continue
                    val place = body.obj("ready")?.text("place") ?: continue
                    placed = Placed(attempt, place)
                }
                // Places, Dispatch, Delivery and Cancel belong to P13's adapter.
            }
        }
        if (update.sequence <= timerSequence) return
        timerSequence = update.sequence
        val deadline = (line["next_ms"] as? JsonPrimitive)?.longOrNull
        val wake = wakeAccount ?: configured?.scope?.let { scope ->
            { event(lineEvent("tick") { put("scope", scope.wire) }) }
        }
        wakeTimer.replace(deadline, update.at, wake)
    }

    private fun open(effect: JsonObject) {
        val permit = effect.obj("permit") ?: return
        val id = permit.obj("line") ?: return
        val generation = id.text("line_generation")?.toULongOrNull() ?: return
        if (generation <= retiredThrough) return
        val scope = configured?.scope ?: return
        val url = origin?.newBuilder()?.encodedPath("/nexus/api/live")?.build() ?: return
        retire()
        val current = use()
        val attempt = Attempt(id, scope, current.route, current.localPermission)
        active = attempt
        // OkHttp bypasses its DNS hook for IP literals. Apply the same LOCAL decision
        // there before it can reach a socket, including when system routing would allow it.
        val localBlocked = current.localPermission == false &&
            LocalNetwork.judgeHost(url.host) == LocalNetwork.Nearness.LOCAL
        if (!allowed(attempt) || localBlocked) {
            attempt.line.cancel()
            return
        }
        try {
            attempt.line.open(http(), reader, url, stillWanted = { allowed(attempt) }) authorize@ {
                val upgrade = checked(attempt, permit)?.obj("upgrade") ?: return@authorize null
                val wss = upgrade.text("url")?.takeIf { it.startsWith("wss://") } ?: return@authorize null
                if (upgrade.text("method") != "GET" || ("https://" + wss.substring(6)).toHttpUrlOrNull() != url) {
                    return@authorize null
                }
                val authorization = upgrade.text("authorization") ?: return@authorize null
                val headers = (upgrade["headers"] as? JsonArray)?.filterIsInstance<JsonArray>() ?: return@authorize null
                val speaks = headers.singleOrNull { (it.getOrNull(0) as? JsonPrimitive)?.content == "X-Nexus-Speaks" }
                    ?.getOrNull(1) as? JsonPrimitive ?: return@authorize null
                val restore = headers.singleOrNull { (it.getOrNull(0) as? JsonPrimitive)?.content == "X-Nexus-Restore" }
                    ?.getOrNull(1) as? JsonPrimitive ?: return@authorize null
                // One-host mode asks for the judge's word with exactly one header; steer never does.
                val hostValue = if (oneHost) {
                    if (headers.size != 3) return@authorize null
                    (headers.singleOrNull { (it.getOrNull(0) as? JsonPrimitive)?.content == "X-Nexus-Host" }
                        ?.getOrNull(1) as? JsonPrimitive)?.content?.takeIf { it == "1" } ?: return@authorize null
                } else null
                LiveOpening(url, authorization, speaks.content, restore.content, hostValue)
            }
        } catch (_: Exception) {
            attempt.line.cancel()
        } catch (_: LinkageError) {
            attempt.line.cancel()
        }
    }

    private fun send(effect: JsonObject) {
        val permit = effect.obj("permit") ?: return
        val attempt = active?.takeIf { it.id == permit.obj("line") } ?: return
        try {
            writer.execute { write(attempt, permit) }
        } catch (_: RejectedExecutionException) {
            attempt.line.cancel()
        }
    }

    /** On the writer. A text frame as before; an Ask forwarded with its request's deadline
     * (C49: `write_by_ms` beside its text) is written by then or not at all, never late; in
     * one-host mode a report grant is written by its deadline or handed back unwritten. Every
     * successful report write returns that grant's permit. A write not finished by its
     * deadline closes the line, retiring the partly written frame with it: the writer's own
     * timer cancels the socket at the deadline, and a write that returns after it anyway is
     * the same cancelled attempt, never Written. */
    private fun write(attempt: Attempt, permit: JsonObject) {
        var report: JsonObject? = null
        var deadline: ScheduledFuture<*>? = null
        var writeBy: Long? = null
        fun writtenBy(by: Long): Boolean {
            val left = by - now()
            if (left <= 0) return false
            deadline = try {
                deadlines.schedule({ attempt.line.cancel() }, left, MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                return false
            }
            writeBy = by
            return true
        }
        val sent = attempt.line.send {
            val grant = checked(attempt, permit) ?: return@send null
            val granted = grant.obj("report")
            if (granted == null) {
                val text = grant.text("text") ?: return@send null
                if ("write_by_ms" !in grant) return@send text
                val by = grant.long("write_by_ms") ?: return@send null
                return@send text.takeIf { writtenBy(by) }
            }
            if (!oneHost) return@send null
            report = granted
            val write = granted.obj("write") ?: return@send null
            val by = write.long("write_by_ms") ?: return@send null
            if (!writtenBy(by)) return@send null
            granted.text("body")
        }.let { sent ->
            deadline?.cancel(false)
            val by = writeBy
            if (sent == LiveLine.Sent.WRITTEN && by != null && now() >= by) {
                attempt.line.cancel()
                LiveLine.Sent.FAILED
            } else sent
        }
        LinkTrace.stamp("line wrote $sent")
        val write = report?.obj("write") ?: return
        val reportPermit = write.obj("permit") ?: return
        when (sent) {
            LiveLine.Sent.NOT_ATTEMPTED -> handBack("not_written", reportPermit)
            LiveLine.Sent.WRITTEN -> handBack("written", reportPermit)
            LiveLine.Sent.FAILED -> Unit
        }
    }

    private fun handBack(kind: String, permit: JsonObject) {
        val receipt = hostEvent(kind) { put("permit", permit) }
        beforeReportReceiptForTests?.invoke(receipt)
        try {
            worker.execute { reportReceipt(receipt) }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun decide(
        current: LiveUse, pausedService: Boolean, hasOpenLine: Boolean, at: Long,
        replyUntil: Long? = null, sharing: Boolean = false, refresh: Boolean = false, retainedUntil: Long? = null,
        applying: Boolean = false,
    ): Core.LiveGateDecision = Core.nexusLiveGate(Core.LiveGateInput(
        foreground = current.foreground, playing = current.playing || applying, holding = current.holding,
        pausedService = pausedService, oneHost = oneHost, stayAway = stayAway, hasOpenLine = hasOpenLine,
        atMs = at, leaveByMs = leaveBy, replyUntilMs = replyUntil,
        sharing = sharing, refresh = refresh, retainedUntilMs = retainedUntil,
    ))

    private fun allowed(attempt: Attempt): Boolean {
        val current = use()
        val applying = oneHost && applyingPeer.get() > 0
        val at = now()
        val open = attempt.isOpen
        val held = if (oneHost) {
            if (open) hostPause.get()?.scope?.sameSession(attempt.scope) == true else validHostPause(attempt.scope, current)
        } else attempt.keepsSteeredPause(current)
        val gate = decide(current, held, open, at, replyUntil = if (!oneHost) attempt.answerUntil(at) else null, applying = applying)
        // An already-open one-host line whose leave has not started yet (`!stayAway`) is closed by
        // `configure()` writing "leaving", never cancelled silently by a reader/writer racing `liveUseChanged()`.
        val eligible = if (open) {
            gate.mayOpen || gate.unlimited || gate.keepUntilMs?.let { at < it } == true || (oneHost && !stayAway)
        } else gate.mayOpen
        return active === attempt && online() && current.connected && eligible && (oneHost || current.steering) &&
            current.route == attempt.route && current.localPermission == attempt.localPermission
    }

    private fun checked(attempt: Attempt, permit: JsonObject): JsonObject? {
        if (!allowed(attempt)) return null
        val result = turn { CheckedPermit(if (allowed(attempt)) grant(permit) else null) }
        if (result == null || (result.grant != null && !allowed(attempt))) {
            attempt.line.cancel()
            return null
        }
        return result.grant
    }

    private class CheckedPermit(val grant: JsonObject?)

    private inner class Attempt(val id: JsonObject, val scope: AppScope, val route: Long?, val localPermission: Boolean?) : LiveLine.Listener {
        val line = LiveLine(this, clock, wireForTests)
        @Volatile private var upgraded = false
        val isOpen: Boolean get() = upgraded && line.isOpen
        val replies = CommandReplies()
        val pausedByPeer = AtomicReference<PausedPlayback?>(null)

        fun holdsPauseInMemory(current: LiveUse = use()): Boolean {
            val probe = pausedByPeer.get() ?: return false
            return eligiblePause(current, serviceForeground = true, inCall = false) && pausedByPeer.get() === probe
        }

        fun clearPause(expected: PausedPlayback? = null): Boolean {
            if (expected == null) {
                if (pausedByPeer.getAndSet(null) == null) return false
            } else if (!pausedByPeer.compareAndSet(expected, null)) return false
            peerPauseChanged()
            return true
        }

        fun eligiblePause(current: LiveUse, serviceForeground: Boolean, inCall: Boolean): Boolean =
            keepSteeredPause(
                peerPaused = !current.playing,
                serviceForeground = serviceForeground,
                sameLine = active === this && line.isOpen && current.route == route &&
                    current.localPermission == localPermission,
                sameSession = sameSession(scope),
                linked = current.steering,
                online = online() && current.connected,
                inCall = inCall,
            )
        fun keepsSteeredPause(current: LiveUse): Boolean {
            val probe = pausedByPeer.get() ?: return false
            val serviceForeground = probe.serviceForeground()
            val inCall = probe.inCall()
            val keep = eligiblePause(current, serviceForeground, inCall)
            if (!keep && pausedByPeer.compareAndSet(probe, null)) {
                LinkTrace.stamp("peer pause hold ended; foreground service=$serviceForeground, call=$inCall")
                peerPauseChanged()
            }
            return keep && pausedByPeer.get() === probe
        }
        fun answerUntil(at: Long): Long? = replies.deadline(at) { use().eligible }
        @Volatile private var receiving: CompletableFuture<Boolean>? = null
        @Volatile private var readerRoom: CompletableFuture<Unit>? = null

        override fun opened() = read("upgraded")

        override fun opened(sample: SharingClock.Sample?, backend: String?) = read("upgraded", sample) {
            backend?.let { put("backend", it) }
        }

        override fun text(text: String) {
            LinkTrace.stamp("line read ${text.length} ${text.take(48).replace('\n', ' ')}")
            read("text") { put("body", text) }
        }

        override fun rejected(status: Int, body: String) = rejected(status, body, null)

        override fun rejected(status: Int, body: String, backend: String?) = terminal("rejected") {
            put("status", status)
            put("body", body)
            backend?.let { put("backend", it) }
        }

        override fun malformed() = terminal("malformed")

        override fun closed() = terminal("closed")

        /** Backpressure includes a temporarily parked journal turn. At most one received
         * message is waiting, and its wait ends on cancellation or the handoff deadline. */
        private fun read(kind: String, sample: SharingClock.Sample? = null, fields: (JsonObjectBuilder.() -> Unit)? = null) {
            val received = CompletableFuture<Boolean>()
            val room = CompletableFuture<Unit>()
            receiving = received
            readerRoom = room
            try {
                worker.execute {
                    whenReadable {
                        if (!received.isDone) {
                            val accepted = allowed(this)
                            if (accepted) {
                                if (kind == "upgraded") upgraded = true
                                if (kind == "text") LinkTrace.stamp("line to core")
                                event(scoped(kind, fields))
                                if (sample != null && active === this) heardClock(scope, sample)
                                whenReaderHasRoom { room.complete(Unit) }
                            }
                            received.complete(accepted)
                        }
                    }
                }
                if (received.untilDeadline() == true) {
                    // The existing core transport timer and cancellation still run.
                    // Only this socket reader waits for a drained player inbox.
                    room.get()
                } else line.cancel()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                line.cancel()
            } catch (_: RejectedExecutionException) {
                line.cancel()
            } finally {
                receiving = null
                readerRoom = null
            }
        }

        /** Cancellation can come from the worker itself. Its terminal callback must never wait. */
        private fun terminal(kind: String, fields: (JsonObjectBuilder.() -> Unit)? = null) {
            clearPause()
            receiving?.complete(false)
            readerRoom?.complete(Unit)
            if (active === this) transportLost(id)
            try {
                worker.execute {
                    if (active === this) {
                        active = null
                        placed = null
                        event(scoped(kind, fields))
                    }
                }
            } catch (_: RejectedExecutionException) {
            }
        }

        private fun scoped(kind: String, fields: (JsonObjectBuilder.() -> Unit)?) =
            lineEvent(kind) {
                put("line", id)
                fields?.invoke(this)
            }
    }

    private fun <T> turn(block: () -> T): T? {
        val task = try {
            worker.submit(Callable(block))
        } catch (_: RejectedExecutionException) {
            return null
        }
        return task.untilDeadline()
    }

    private fun <T> Future<T>.untilDeadline(): T? = try {
        get(5, SECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        cancel(false)
        null
    } catch (_: Exception) {
        cancel(false)
        null
    }

    private fun retire() {
        val attempt = active
        active = null
        placed = null
        writer.queue.clear()
        attempt?.clearPause()
        attempt?.line?.cancel()
    }

    /** Called from the closer even if the worker is still finishing an ordinary account write. */
    fun cancelSocket() {
        active?.line?.cancel()
    }

    /** Socket cancellation unblocks I/O. Keep the account executor available
     * until the writer has queued the outcome of every transport attempt. */
    fun finishReportWrites() {
        writer.shutdown()
        writer.awaitTermination(Long.MAX_VALUE, SECONDS)
    }

    fun stop() {
        retire()
        hostPause.get()?.let(::clearHostPause)
        watchSteeredPause(null)
        wakeTimer.replace(null, now(), null)
        status.value = null
        reader.shutdownNow()
        writer.shutdownNow()
        deadlines.shutdownNow()
    }

    private fun effects(line: JsonObject) = (line["effects"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private class CommandReplies {
        private data class Hold(val until: Long, val cap: Long)
        private var hold: Hold? = null
        private var applyingUntil: Long? = null

        @Synchronized
        fun begin(at: Long, eligible: () -> Boolean): Boolean? {
            val alreadyEligible = eligible()
            if (alreadyEligible) {
                hold = null
                // Cover synchronous player callbacks until the result of the command is known.
                applyingUntil = at + FIRST_REPLY_MS
            } else {
                val current = hold?.takeIf { at < it.until } ?: return null
                applyingUntil = minOf(current.cap, at + FOLLOWUP_REPLY_MS)
            }
            return alreadyEligible
        }

        @Synchronized
        fun finish(wasEligible: Boolean, at: Long, eligible: () -> Boolean) {
            hold = when {
                eligible() -> null
                wasEligible -> Hold(at + FIRST_REPLY_MS, at + MAX_REPLY_HOLD_MS)
                else -> hold?.let { it.copy(until = maxOf(it.until, minOf(it.cap, at + FOLLOWUP_REPLY_MS))) }
            }
            applyingUntil = null
        }

        @Synchronized
        fun deadline(at: Long, eligible: () -> Boolean): Long? {
            if (eligible()) {
                hold = null
                return null
            }
            return maxOf(hold?.until ?: Long.MIN_VALUE, applyingUntil ?: Long.MIN_VALUE).takeIf { at < it }
        }
    }

    private companion object {
        const val FOREGROUND_CHECK_MS = 1_000L
        const val FIRST_REPLY_MS = 10_000L
        const val FOLLOWUP_REPLY_MS = 2_000L
        const val MAX_REPLY_HOLD_MS = 30_000L
        /** Core's line offers "leaving" this long before the deadline (C21's `LEAVE_BEFORE_MS`). */
        const val LEAVE_BEFORE_MILLIS = 2_000L
        const val LEAVE_CHECK_MILLIS = 25L
        /** Core's `LineReport` for a device with nothing playing, until the link hands one over. */
        val QUIET_REPORT = buildJsonObject {
            put("act", JsonNull)
            put("sounding", false)
            put("holding", false)
            put("car", false)
            put("deliberate", false)
            put("leaving", false)
            put("started_at_ms", JsonNull)
        }
        fun executor(name: String, slots: Int) = ThreadPoolExecutor(
            1, 1, 0L, SECONDS, ArrayBlockingQueue(slots), namedNexusThread(name),
        )
    }
}

private fun lineEvent(kind: String, fields: JsonObjectBuilder.() -> Unit): JsonObject =
    buildJsonObject { put(kind, buildJsonObject(fields)) }

/** One-host mode's line events, nested under `host` (core's `client/json.rs`). */
private fun hostEvent(kind: String, fields: JsonObjectBuilder.() -> Unit): JsonObject =
    buildJsonObject { put("host", lineEvent(kind, fields)) }

private fun JsonObject.obj(key: String) = this[key] as? JsonObject
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
