package org.medianexus.music.nexus

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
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
) {
    val eligible get() = foreground || playing

    fun recoverLink(liveSupported: Boolean): Boolean = !liveSupported && steering && eligible
}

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
) {
    private val reader = executor("nexus-live-reader", 1)
    private val writer = executor("nexus-live-writer", 16)
    private data class Policy(val scope: AppScope, val steering: Boolean, val until: Long?, val sharing: Boolean)
    private var configured: Policy? = null
    private var sharingWaiting = false
    private var wasForeground = false
    private var origin: HttpUrl? = null
    private var timer: ScheduledFuture<*>? = null
    private var updateSequence = 0L
    private var timerSequence = 0L
    private var retiredThrough = 0uL
    @Volatile private var active: Attempt? = null
    @Volatile private var placed: Placed? = null
    private data class Placed(val attempt: Attempt, val place: String)

    internal fun sharingPlace(scope: AppScope): String? =
        placed?.takeIf { it.attempt.scope == scope && allowed(it.attempt) }?.place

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
        val policy = session?.let {
            // An accepted write can finish after the phone parks. Give its follow-up
            // reads time to finish without leaving the five-minute timer running.
            val until = when {
                current.eligible -> Long.MAX_VALUE
                sharing && refresh -> at + WRITE_REFRESH_MILLIS
                sharing && before?.scope == it.scope -> before.until?.takeIf { end -> end > at && end != Long.MAX_VALUE }
                else -> null
            }
            val steer = current.steering && (current.eligible || until == null)
            Policy(it.scope, steer, until, sharing)
        }
        if (before != policy) {
            if (before?.scope != policy?.scope) sharingWaiting = false
            configured = policy
            if (policy == null) {
                retire()
                return
            }
            event(lineEvent("configure") {
                put("scope", policy.scope.wire)
                put("steering", policy.steering)
                put("sharing", policy.sharing)
                put("eligible_until_ms", when (val until = policy.until) {
                    Long.MAX_VALUE -> Nexus.number("18446744073709551615")
                    null -> JsonNull
                    else -> JsonPrimitive(until)
                })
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

    /** An explicit opportunity from the person's permission grant. */
    fun permissionGranted() {
        val scope = configured?.scope ?: return
        event(lineEvent("reconnect") { put("scope", scope.wire) })
    }

    fun routeChanged() {
        val attempt = active ?: return
        if (attempt.route != use().route) attempt.line.cancel()
    }

    data class Update(val sequence: Long, val wire: JsonObject)

    /** Number a block when core returns it and cancel immediately, before any durable wait. */
    fun receive(line: JsonObject): Update {
        for (effect in effects(line)) {
            val id = effect.obj("cancel")?.obj("line") ?: continue
            id.text("line_generation")?.toULongOrNull()?.let { retiredThrough = maxOf(retiredThrough, it) }
            if (id == active?.id) retire()
        }
        return Update(++updateSequence, line)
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
        timer?.cancel(false)
        val deadline = (line["next_ms"] as? JsonPrimitive)?.longOrNull
        val scope = configured?.scope
        timer = if (deadline == null || scope == null) null else worker.schedule({
            event(lineEvent("tick") { put("scope", scope.wire) })
        }, (deadline - now()).coerceAtLeast(0), MILLISECONDS)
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
                LiveOpening(url, authorization, speaks.content, restore.content)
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
            writer.execute { attempt.line.send { checked(attempt, permit)?.text("text") } }
        } catch (_: RejectedExecutionException) {
            attempt.line.cancel()
        }
    }

    private fun allowed(attempt: Attempt): Boolean {
        val current = use()
        return active === attempt && online() && current.connected && current.eligible && current.steering &&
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
        val line = LiveLine(this, clock)
        @Volatile private var receiving: CompletableFuture<Boolean>? = null
        @Volatile private var readerRoom: CompletableFuture<Unit>? = null

        override fun opened() = read("upgraded")

        override fun opened(sample: SharingClock.Sample?) = read("upgraded", sample)

        override fun text(text: String) = read("text") { put("body", text) }

        override fun rejected(status: Int, body: String) = terminal("rejected") {
            put("status", status)
            put("body", body)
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
        attempt?.line?.cancel()
    }

    /** Called from the closer even if the worker is still finishing an ordinary account write. */
    fun cancelSocket() {
        active?.line?.cancel()
    }

    fun stop() {
        retire()
        timer?.cancel(false)
        status.value = null
        reader.shutdownNow()
        writer.shutdownNow()
    }

    private fun effects(line: JsonObject) = (line["effects"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private companion object {
        const val WRITE_REFRESH_MILLIS = 30_000L
        fun executor(name: String, slots: Int) = ThreadPoolExecutor(
            1, 1, 0L, SECONDS, ArrayBlockingQueue(slots), namedNexusThread(name),
        )
    }
}

private fun lineEvent(kind: String, fields: JsonObjectBuilder.() -> Unit): JsonObject =
    buildJsonObject { put(kind, buildJsonObject(fields)) }

private fun JsonObject.obj(key: String) = this[key] as? JsonObject
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
