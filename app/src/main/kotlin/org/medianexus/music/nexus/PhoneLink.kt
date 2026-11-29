package org.medianexus.music.nexus

import android.os.SystemClock
import androidx.annotation.Keep
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreException
import org.medianexus.music.net.Song
import org.medianexus.music.playback.LinkSide

/** C12 stays on the account worker, C15 on this worker, and Media3 on its own looper.
 * The player looper does not call JNI, wait for a link turn, or perform a song lookup. */
internal class PhoneLink(
    private val scope: CoroutineScope,
    private val wanted: () -> Boolean,
    private val speak: (String) -> Unit,
    private val find: suspend (List<String>) -> Map<String, Song>,
) {
    internal data class Snapshot(val wire: JsonObject) {
        val rows get() = (wire["rows"] as? JsonArray).orEmpty()
        val remote get() = wire.obj("remote")
        val steering get() = wire.text("steering")
        val controlsRemote get() = wire["controls_remote"]?.jsonPrimitive?.booleanOrNull == true
        val route get() = wire.obj("routing")
    }

    private data class Door(
        val machine: Long,
        val send: (JsonObject) -> Unit,
        val close: () -> Unit,
    )

    private data class Turn(
        val event: JsonElement,
        val songs: Map<String, Song> = emptyMap(),
        val door: Door? = null,
        val lookupFinished: Boolean = false,
    )

    @Volatile private var player: LinkSide? = null
    @Volatile private var door: Door? = null
    @Volatile private var authority: Authority? = null
    private data class Authority(val line: JsonObject, val peers: List<JsonObject>)

    private val fence = AtomicLong()
    private val reduction = AtomicBoolean()
    private val wakeQueued = AtomicBoolean()
    private val mailbox = Channel<Turn>(64)
    private val random by lazy { SecureRandom() }
    private val shown = MutableStateFlow<Snapshot?>(null)
    val state = shown.asStateFlow()
    private var lastRevision: Long? = null
    private var lookup = false

    init {
        scope.launch {
            var timer: kotlinx.coroutines.Job? = null
            for (turn in mailbox) {
                if (turn.event == INGRESS) wakeQueued.set(false)
                if (turn.lookupFinished) lookup = false
                val current = door
                if (current == null || turn.door != null && turn.door !== current) continue
                timer?.cancel()
                val next = takeTurn(current, turn)
                if (next != null && wanted()) {
                    timer = launch {
                        delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                        mailbox.send(Turn(TICK, door = current))
                    }
                }
            }
        }
    }

    fun attach(side: LinkSide) {
        player = side
        wake()
    }

    fun detach(side: LinkSide) {
        if (player === side) {
            player = null
            detachLocal()
        }
    }

    fun open(machine: Long, send: (JsonObject) -> Unit, close: () -> Unit) {
        door = Door(machine, send, close)
        authority = null
        fence.incrementAndGet()
        wake()
    }

    fun shut() {
        door = null
        authority = null
        fence.incrementAndGet()
        shown.value = null
    }

    /** Called around a C12 reduction. It fences the final apply even if an account
     * replacement occurs before Kotlin has received the resulting Cancel. */
    fun reducing() { reduction.set(true) }
    fun reduced() { reduction.set(false) }

    fun ingress(out: JsonObject) {
        val line = out.obj("line")
        for (entry in (line?.get("effects") as? JsonArray).orEmpty()) {
            val effect = entry as? JsonObject ?: continue
            effect.obj("cancel")?.obj("line")?.let { closed ->
                if (authority?.line == closed) authority = null
                fence.incrementAndGet()
            }
            effect.obj("ready")?.let { body ->
                val current = body.obj("line") ?: return@let
                val ready = body.obj("ready") ?: return@let
                authority = Authority(current, (ready["places"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>())
                fence.incrementAndGet()
            }
            effect.obj("places")?.let { body ->
                val previous = authority ?: return@let
                if (previous.line == body.obj("line")) {
                    authority = previous.copy(peers = (body["places"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>())
                    fence.incrementAndGet()
                }
            }
        }
        if (out["link_ready"]?.jsonPrimitive?.booleanOrNull == true) wake()
    }

    fun wake() {
        if (door != null && wakeQueued.compareAndSet(false, true)) {
            if (mailbox.trySend(Turn(INGRESS)).isFailure) wakeQueued.set(false)
        }
    }

    private fun live(peer: JsonObject?): Boolean {
        val now = authority ?: return false
        return peer != null && peer.obj("line") == now.line && now.peers.any {
            it["place"] == peer["place"] && it["device"] == peer["device"]
        }
    }

    /** The rendered view can remain dimmed. App presses resume locally as soon as
     * C12 observes that the corresponding place has left. */
    fun remoteAction(event: JsonElement): Boolean {
        val captured = shown.value ?: return false
        val peer = captured.wire.obj("selected")
        if (!wanted() || !captured.controlsRemote || !live(peer)) return false
        post(event)
        return true
    }

    fun post(event: JsonElement) {
        val current = door ?: return
        if (mailbox.trySend(Turn(event, door = current)).isFailure) {
            scope.launch { mailbox.send(Turn(event, door = current)) }
        }
    }

    /** Called by already permitted local inputs. All subsequent controls see the
     * local player immediately, while the worker queues the same detach for C15. */
    fun detachLocal() {
        if (shown.value?.steering == null) return
        fence.incrementAndGet()
        shown.value = null
        post(JsonPrimitive("leave"))
    }

    private suspend fun takeTurn(door: Door, turn: Turn): Long? {
        val oldSide = player
        val oldFence = fence.get()
        val capture = withContext(Dispatchers.Main.immediate) { oldSide?.capture() }
        val snapshot = capture?.wire() ?: JsonObject(emptyMap())
        val port = PlayerPort(oldSide, oldFence, turn.songs, snapshot)
        val event = if (wanted()) turn.event else JsonPrimitive("leave")
        val revision = capture?.revision
        val input = buildJsonObject {
            put("machine", door.machine)
            put("now_ms", SystemClock.elapsedRealtime())
            put("event", event)
            put("player", snapshot)
            put("nonces", buildJsonArray { repeat(14) { add(JsonPrimitive(nonce())) } })
            put("choices", buildJsonArray {
                if (revision != null && lastRevision != null && lastRevision != revision) add(buildJsonObject {
                    put("who", "nobody")
                    put("what", "playing")
                })
            })
        }
        val out = try {
            Core.nexusLink(input, port)
        } catch (_: CoreException) {
            door.close()
            shown.value = null
            return null
        }
        lastRevision = port.appliedRevision ?: revision
        if (this.door !== door) return null
        if (out["ingress_fault"]?.jsonPrimitive?.booleanOrNull == true) door.close()
        if (fence.get() == oldFence && wanted()) shown.value = out.obj("snapshot")?.let(::Snapshot)
        for (value in (out["effects"] as? JsonArray).orEmpty()) {
            val effect = value as? JsonObject ?: continue
            effect.obj("send")?.let(door.send)
            effect.text("say")?.let(speak)
            effect.obj("work")?.let { work ->
                val command = work.obj("command") ?: return@let
                val args = command.obj("with")
                val ask = command.text("do")
                val ids = (args?.get(if (ask == "add") "ids" else "songs") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                finish(door, "finish_work", work, ids)
            }
            effect.obj("load_pull")?.let { work ->
                val ids = (work.obj("queue")?.get("songs") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                finish(door, "finish_pull", work, ids)
            }
            // Until the durable writer is attached, a move can never pause the giver.
            effect.obj("write_mark")?.text("handle")?.toLongOrNull()?.let { mark ->
                post(effect("mark_finished") { put("mark", mark); put("written", false) })
            }
            effect.text("pause_marked")?.toLongOrNull()?.let { mark ->
                post(effect("pause_marked") { put("mark", mark) })
            }
        }
        return out["next_ms"]?.jsonPrimitive?.longOrNull
    }

    private fun finish(door: Door, kind: String, work: JsonObject, ids: List<String>) {
        val handle = work.text("handle")?.toLongOrNull() ?: return
        if (ids.isEmpty() || lookup) {
            post(effect(kind) { put("work", handle); put("found", JsonArray(emptyList())) })
            return
        }
        lookup = true
        scope.launch {
            val songs = try {
                withContext(Dispatchers.IO) { find(ids.distinct()) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
            mailbox.send(Turn(effect(kind) {
                put("work", handle)
                put("found", buildJsonArray { songs.keys.forEach { add(JsonPrimitive(it)) } })
            }, songs, door, lookupFinished = true))
        }
    }

    private inner class PlayerPort(
        private val side: LinkSide?,
        private val expectedFence: Long,
        private val songs: Map<String, Song>,
        private val original: JsonObject,
    ) {
        var appliedRevision: Long? = null
            private set

        @Keep
        fun applyLinkCommand(input: ByteArray): ByteArray {
            val request = Json.decodeFromString(LinkSide.PlayerCommand.serializer(), input.decodeToString())
            val applied = runBlocking {
                withContext(Dispatchers.Main.immediate) {
                    if (side == null || side !== player || fence.get() != expectedFence || reduction.get() || !wanted()) {
                        return@withContext null
                    }
                    val result = side.apply(request, request.revision, songs)
                    if (result == LinkSide.REFUSED) null else result to side.capture()
                }
            }
            val updated = applied?.second
            appliedRevision = updated?.revision
            return buildJsonObject {
                put("changed", applied?.first ?: LinkSide.REFUSED)
                put("player", updated?.wire() ?: original)
            }.toString().encodeToByteArray()
        }
    }

    private fun nonce(): String = ByteArray(16).also(random::nextBytes).joinToString("") {
        val byte = it.toInt() and 255
        "${HEX[byte shr 4]}${HEX[byte and 15]}"
    }

    companion object {
        private const val HEX = "0123456789abcdef"
        private val INGRESS = JsonPrimitive("ingress")
        private val TICK = JsonPrimitive("tick")

        fun effect(name: String, fields: JsonObjectBuilder.() -> Unit): JsonObject =
            buildJsonObject { put(name, buildJsonObject(fields)) }
    }
}

private fun JsonObject.obj(key: String) = this[key] as? JsonObject
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
