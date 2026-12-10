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
import org.medianexus.music.net.LocalNetwork

/** Read the same observations again at the write, even if their notification is still in flight. */
internal data class LiveUse(
    val foreground: Boolean,
    val playing: Boolean,
    val steering: Boolean,
    val route: Long? = null,
    val connected: Boolean = true,
    val localPermission: Boolean? = null,
    /**
     * One-host mode (design D2 4.8): when the phone stopped being in front and meaning to play,
     * on the clock that counts through sleep; null while it is either. A paused phone not in
     * front may keep its line until [PAUSED_LINE_MILLIS] after this.
     */
    val quietSince: Long? = null,
    val oneHost: Boolean = false,
) {
    /** May hold a line without a deadline: in front, or the player means to play (as today). */
    val eligible get() = foreground || playing

    /** One-host mode: the one deadline for a paused phone not in front; null in steer mode or
     * while there is no deadline to keep. */
    val pausedDeadline: Long? get() = quietSince?.takeIf { oneHost && !eligible }?.plus(PAUSED_LINE_MILLIS)

    fun recoverLink(liveSupported: Boolean): Boolean = !liveSupported && steering && eligible

    companion object {
        /** The one deadline (design D2 4.8): how long a paused phone not in front keeps its line.
         * A guess at Android's freezer until it is measured on the owner's phone. */
        const val PAUSED_LINE_MILLIS = 30_000L
    }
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
    private val linkLog: LinkLog? = null,
) {
    private val wakeTimer = WakeTimer(worker, now, onFire = { late -> linkLog?.wake(late) }, heldBack = heldBack)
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
    private var stayAway = false
    /** One-host mode: the latest state the link has handed over, given to the line as it is. */
    private var hostReport: JsonObject = QUIET_REPORT
    @Volatile private var active: Attempt? = null
    @Volatile private var placed: Placed? = null
    private data class Placed(val attempt: Attempt, val place: String)
    @Volatile private var logOpenReason = LinkOpenReason.OTHER; private var logQuietDeadline: Long? = null; private var logQuietFired = false
    @Volatile private var logLeaving = LinkLeaving.NONE; @Volatile private var logLocalClose: LinkCloseWhy? = null
    @Volatile private var logLastRxAt = 0L; private var logLastStatus: String? = null

    internal fun sharingPlace(scope: AppScope): String? =
        placed?.takeIf { it.attempt.scope == scope && allowed(it.attempt) }?.place

    /**
     * Give an incoming command's answer time to write if applying it ends normal eligibility.
     * Offline, disabled linking, account or session loss, route or permission changes, socket
     * loss and expiry can still prevent delivery. The hold starts no Android service.
     */
    fun withSteeredReply(line: JsonObject, changed: () -> Unit, apply: () -> Int): Int {
        val attempt = active?.takeIf { !oneHost && it.id == line && allowed(it) } ?: return apply()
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
        } else {
            val attempt = active?.takeIf { it.id == line } ?: return false
            if (!allowed(attempt) || inCall() || !serviceForeground()) return false
            attempt.pausedByPeer.set(playback)
        }
        peerPauseChanged()
        linkLog?.eligibility(LinkEligSource.PEER_PAUSE, true)
        return true
    }

    fun canStartSteeredPause(line: JsonObject): Boolean {
        val attempt = active?.takeIf { it.id == line } ?: return false
        return if (oneHost) attempt.line.isOpen && canStartHostPause() else attempt.keepsSteeredPause(use())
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
        if (hostPause.compareAndSet(pause, null)) { peerPauseChanged(); linkLog?.eligibility(LinkEligSource.PEER_PAUSE, false) }
    }

    private fun endHostPause(pause: HostPause, serviceEnding: Boolean) {
        if (hostPause.get() !== pause) return
        pause.ending.set(true)
        val current = use()
        val at = now()
        // A quiet follower may still have time on its ordinary paused line. A destroyed
        // service, or one that has lost the foreground, leaves while it can still write.
        val ordinary = current.eligible || !serviceEnding && current.pausedDeadline?.let { it > at } == true
        if (!ordinary && sameSession(pause.scope) && active?.line?.isOpen == true && at >= leaveBy) {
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
        val pausedService = heldHost != null || heldSteering != null
        val policy = session?.let {
            // An accepted write can finish after the phone parks. Give its follow-up
            // reads time to finish without leaving the five-minute timer running.
            val paused = current.pausedDeadline?.takeIf { end -> end > at }
            noteQuiet(paused, current, pausedService, at)
            val answering = if (!oneHost && current.steering && online()) active?.answerUntil(at) else null
            if (current.eligible) {
                // Back in front, or playing, after closing the app: its leave is over too (the
                // line reopens rather than waiting out the leave's deadline; review LATER 2).
                if (oneHost && stayAway) leaveBy = 0
                stayAway = false
            }
            val until = when {
                // A leave-now (sign-out, the app closed) keeps its own deadline while it runs.
                oneHost && at < leaveBy -> { logOpenReason = LinkOpenReason.LEAVE_NOW; leaveBy }
                oneHost && stayAway -> null
                current.eligible || pausedService -> {
                    logOpenReason = if (current.foreground) LinkOpenReason.ACTIVITY else if (current.playing) LinkOpenReason.PLAY else LinkOpenReason.PEER_PAUSE
                    Long.MAX_VALUE
                }
                // One-host mode: the line, the check before each send and the leaving notice
                // all keep this one deadline (design D2 4.8).
                paused != null -> { logOpenReason = LinkOpenReason.QUIET_GRACE; paused }
                answering != null -> { logOpenReason = LinkOpenReason.REPLY_HOLD; answering }
                sharing && refresh -> { logOpenReason = LinkOpenReason.SHARING_REFRESH; at + WRITE_REFRESH_MILLIS }
                sharing && before?.scope == it.scope -> before.until?.takeIf { end ->
                    end > at && end != Long.MAX_VALUE && end != before.replyUntil
                }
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
                if (logQuietDeadline != null && !logQuietFired) linkLog?.quiet(LinkQuietEvent.CLEARED, LinkEligSource.ACCOUNT)
                logQuietDeadline = null; logQuietFired = false
                logLocalClose = LinkCloseWhy.SESSION_FENCE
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
        if (oneHost && closing) stayAway = true
        val policy = configured
        if (!oneHost || policy == null || active == null) {
            if (oneHost) hostPause.get()?.let(::clearHostPause)
            return then()
        }
        val at = now()
        // (Core offers "leaving" at the deadline less two seconds, and wakes only for an instant
        // still to come: just after now.)
        val until = at + LEAVE_BEFORE_MILLIS + LEAVE_CHECK_MILLIS
        leaveBy = until
        logLocalClose = LinkCloseWhy.LEAVE_NOW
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
        if (attempt.route != use().route) { logLocalClose = LinkCloseWhy.ROUTE; attempt.line.cancel() }
    }

    /** A block core returned, numbered, and the line time of the step that produced it (`at`:
     *  what its `next_ms` is judged against, P44). */
    data class Update(val sequence: Long, val wire: JsonObject, val at: Long)

    /** Number a block when core returns it and cancel immediately, before any durable wait. */
    fun receive(line: JsonObject, at: Long = now()): Update {
        for (effect in effects(line)) {
            val id = effect.obj("cancel")?.obj("line") ?: continue
            val gen = id.text("line_generation")?.toULongOrNull()?.also { retiredThrough = maxOf(retiredThrough, it) }
            val current = active
            if (current != null && id == current.id) { noteCoreCancel(current, gen?.toLong() ?: 0L, at); retire() }
        }
        return Update(++updateSequence, line, at)
    }

    private fun noteQuiet(paused: Long?, current: LiveUse, pausedService: Boolean, at: Long) {
        if (paused != null && logQuietDeadline != paused) { linkLog?.quiet(if (logQuietDeadline == null) LinkQuietEvent.ARMED else LinkQuietEvent.KEPT); logQuietDeadline = paused; logQuietFired = false }
        else if (paused == null && logQuietDeadline != null) {
            if (!logQuietFired) {
                if (current.pausedDeadline?.let { at >= it } == true && !current.eligible && !pausedService) linkLog?.quiet(LinkQuietEvent.FIRED, lateMs = (at - logQuietDeadline!!).coerceAtLeast(0L))
                else linkLog?.quiet(LinkQuietEvent.CLEARED, if (current.foreground) LinkEligSource.ACTIVITY else if (current.playing) LinkEligSource.PLAY_INTENT else if (pausedService) LinkEligSource.PEER_PAUSE else LinkEligSource.ACCOUNT)
            }
            logQuietDeadline = null; logQuietFired = false
        }
    }

    private fun noteCoreCancel(current: Attempt, gen: Long, at: Long) {
        if (current.loggedClose) return; current.loggedClose = true
        val quietFor = if (logLastRxAt > 0L) (at - logLastRxAt).coerceAtLeast(0L) else null
        val why = logLocalClose ?: when { logLeaving == LinkLeaving.WRITTEN && logQuietDeadline != null -> LinkCloseWhy.QUIET_EXPIRED; !online() -> LinkCloseWhy.OFFLINE; !use().connected -> LinkCloseWhy.NO_NETWORK; configured?.until == null -> LinkCloseWhy.INELIGIBLE; !current.line.isOpen -> LinkCloseWhy.OPEN_TIMEOUT; quietFor != null && quietFor >= 30_000L -> LinkCloseWhy.SILENCE; else -> LinkCloseWhy.CORE_CANCEL }
        if (why == LinkCloseWhy.QUIET_EXPIRED && logQuietDeadline != null && !logQuietFired) { linkLog?.quiet(LinkQuietEvent.FIRED, lateMs = (at - logQuietDeadline!!).coerceAtLeast(0L)); logQuietFired = true }
        linkLog?.lineClosed(gen, LinkCloseWho.CORE, why, logLeaving, quietFor.takeIf { why == LinkCloseWhy.SILENCE })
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
                    if (state == "reopening" && logLastStatus != state) {
                        val next = (line["next_ms"] as? JsonPrimitive)?.longOrNull
                        linkLog?.retryScheduled(active?.gen ?: 0L, ((next ?: update.at) - update.at).coerceAtLeast(0L))
                    }
                    logLastStatus = state
                }
                "fetch" -> fetch(body)
                "ready" -> {
                    val attempt = active?.takeIf { it.id == body.obj("line") } ?: continue
                    val place = body.obj("ready")?.text("place") ?: continue
                    placed = Placed(attempt, place)
                    logLastRxAt = now()
                    linkLog?.lineReady(attempt.gen)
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
        val gen = generation.toLong()
        linkLog?.lineAsked(gen)
        if (generation <= retiredThrough) { linkLog?.retryRefused(gen, LinkRefuseWhy.RETIRED); return }
        val scope = configured?.scope ?: run { linkLog?.retryRefused(gen, LinkRefuseWhy.NO_SESSION); return }
        val url = origin?.newBuilder()?.encodedPath("/nexus/api/live")?.build() ?: return
        retire()
        logLeaving = LinkLeaving.NONE; logLocalClose = null; logLastRxAt = 0L
        val current = use()
        val attempt = Attempt(id, scope, current.route, current.localPermission, gen)
        active = attempt
        // OkHttp bypasses its DNS hook for IP literals. Apply the same LOCAL decision
        // there before it can reach a socket, including when system routing would allow it.
        val localBlocked = current.localPermission == false &&
            LocalNetwork.judgeHost(url.host) == LocalNetwork.Nearness.LOCAL
        if (!allowed(attempt) || localBlocked) {
            attempt.loggedClose = true
            linkLog?.retryRefused(gen, if (localBlocked) LinkRefuseWhy.LOCAL_PERMISSION else if (!online()) LinkRefuseWhy.OFFLINE else if (!current.connected) LinkRefuseWhy.NO_NETWORK else if (stayAway) LinkRefuseWhy.STAY_AWAY else LinkRefuseWhy.INELIGIBLE)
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
        if (write.obj("report")?.get("leaving") == JsonPrimitive(true)) {
            logLeaving = when (sent) { LiveLine.Sent.WRITTEN -> LinkLeaving.WRITTEN; LiveLine.Sent.NOT_ATTEMPTED -> LinkLeaving.NOT_WRITTEN; LiveLine.Sent.FAILED -> LinkLeaving.FAILED }
        }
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

    private fun allowed(attempt: Attempt): Boolean {
        val current = use()
        // One-host mode: the check before each send keeps the line's own deadline (4.8).
        val held = if (oneHost) hostPause.get()?.scope?.sameSession(attempt.scope) == true
            else attempt.keepsSteeredPause(current)
        val eligible = current.eligible || held ||
            (!oneHost && attempt.answerUntil(now()) != null) ||
            oneHost && (current.pausedDeadline?.let { now() < it } == true || now() < leaveBy)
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

    private inner class Attempt(val id: JsonObject, val scope: AppScope, val route: Long?, val localPermission: Boolean?, val gen: Long) : LiveLine.Listener {
        val line = LiveLine(this, clock, wireForTests)
        val replies = CommandReplies()
        val pausedByPeer = AtomicReference<PausedPlayback?>(null)
        @Volatile var loggedClose = false

        fun holdsPauseInMemory(current: LiveUse = use()): Boolean {
            val probe = pausedByPeer.get() ?: return false
            return eligiblePause(current, serviceForeground = true, inCall = false) && pausedByPeer.get() === probe
        }

        fun clearPause(expected: PausedPlayback? = null): Boolean {
            if (expected == null) {
                if (pausedByPeer.getAndSet(null) == null) return false
            } else if (!pausedByPeer.compareAndSet(expected, null)) return false
            peerPauseChanged()
            linkLog?.eligibility(LinkEligSource.PEER_PAUSE, false)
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

        override fun opened() { logLastRxAt = now(); linkLog?.lineOpened(gen, logOpenReason); read("upgraded") }
        override fun opened(sample: SharingClock.Sample?, backend: String?) {
            logLastRxAt = now(); linkLog?.lineOpened(gen, logOpenReason)
            read("upgraded", sample) { backend?.let { put("backend", it) } }
        }
        override fun text(text: String) { logLastRxAt = now(); LinkTrace.stamp("line read ${text.length} ${text.take(48).replace('\n', ' ')}"); read("text") { put("body", text) } }
        override fun rejected(status: Int, body: String) = rejected(status, body, null)
        override fun rejected(status: Int, body: String, backend: String?) {
            loggedClose = true; linkLog?.retryRefused(gen, LinkRefuseWhy.HTTP_REFUSED, status)
            terminal("rejected") { put("status", status); put("body", body); backend?.let { put("backend", it) } }
        }
        override fun malformed() {
            if (!loggedClose) { loggedClose = true; linkLog?.lineClosed(gen, LinkCloseWho.TRANSPORT, LinkCloseWhy.PROTOCOL, logLeaving) }
            terminal("malformed")
        }
        override fun closed() = closed(LiveLine.CloseCause.LOCAL_CANCEL)
        override fun closed(cause: LiveLine.CloseCause) {
            if (!loggedClose) {
                loggedClose = true
                val (who, why) = when (cause) { LiveLine.CloseCause.PEER_CLOSE -> LinkCloseWho.TRANSPORT to LinkCloseWhy.PEER_CLOSE; LiveLine.CloseCause.IO_RESET -> LinkCloseWho.TRANSPORT to LinkCloseWhy.IO_RESET; LiveLine.CloseCause.LOCAL_CANCEL -> LinkCloseWho.PHONE to (logLocalClose ?: LinkCloseWhy.LOCAL_CANCEL) }
                linkLog?.lineClosed(gen, who, why, logLeaving)
            }
            terminal("closed")
        }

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
        const val WRITE_REFRESH_MILLIS = 30_000L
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
