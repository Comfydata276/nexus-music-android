package org.medianexus.music.nexus

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ForwardingSink
import okio.Socket
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.medianexus.music.core.Core

/** S33 through the phone's JNI account, player, real report writer and a silent local judge. */
class OneHostRecoveryTest {
    private val backend = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val sockets = LinkedBlockingQueue<WebSocket>()
    private val reports = LinkedBlockingQueue<String>()

    @Before
    fun start() {
        BackendStandIn.trust()
        backend.answer = { request ->
            check(request.headers["X-Nexus-Host"] == "1")
            MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { sockets.add(webSocket) }
                override fun onMessage(webSocket: WebSocket, text: String) { reports.add(text) }
            }).build()
        }
        backend.start()
    }

    @After
    fun stop() {
        backend.stop()
        BackendStandIn.untrust()
    }

    @Test
    fun completedWritesWithoutJudgeCoverageGiveWayAtTheThirdRival() {
        Replay(writes = true).use { it.go() }
    }

    @Test
    fun writesBlockedUntilTheDriversDeadlineGiveWayAtTheThirdRival() {
        Replay(writes = false).use { it.go() }
    }

    private inner class Replay(private val writes: Boolean) : AutoCloseable {
        private val machine = Core.nexusMachine(link = true, oneHost = true)
        private val clock = AtomicLong()
        private val events = LinkedBlockingQueue<JsonObject>()
        private val grants = LinkedBlockingQueue<JsonObject>()
        private val wires = LinkedBlockingQueue<BlockedWire>()
        private val worker = Executors.newSingleThreadScheduledExecutor()
        private val port = PlayerPort()
        private val live = LiveDriver(
            worker, use = { LiveUse(foreground = true, playing = true, steering = false, oneHost = true) },
            online = { true }, http = { OkHttpClient() }, now = clock::get, whenReadable = { it() },
            event = { events.add(it) }, oneHost = true,
            grant = { permit ->
                val out = Core.nexusLinePermit(machine, permit, clock.get())
                out.obj("line_send")?.also { granted -> granted.obj("report")?.let { grants.add(it) } }
            },
            wireForTests = if (writes) null else { socket ->
                val held = BlockedWire()
                wires.add(held)
                held.wrap(socket)
            },
        )
        private lateinit var scope: AppScope

        fun go() {
            val saved = json("""{
                "nexus":"${backend.address}","backend_id":"${BackendStandIn.BACKEND_ID}",
                "account":7,"email":"wren@example.invalid","name":"Wren","device":3,
                "restore":1,"life":1,"change":1,"session":"${"cd".repeat(32)}",
                "sign_out":{"session":11,"secret":"${"08".repeat(32)}"}
            }""")
            val started = account(1, "start", buildJsonObject {
                put("app", json("""{"version":"0.9.2","kind":"phone","device_name":"Wren"}"""))
                put("kept", field("saved", saved)); put("given", GIVEN); put("at_ms", 1)
            })
            scope = AppScope(started.getValue("app_session").jsonObject.getValue("scope").jsonObject)
            worker.submit { live.configure(AppSession(scope, false, true), backend.address.toHttpUrl()) }
                .get(5, TimeUnit.SECONDS)
            val report = assertPlaying(2).getValue("effects").jsonArray
                .mapNotNull { it.jsonObject.obj("host_report") }.single()
            val act = report.getValue("act")
            val opened = line(2, host("configure", buildJsonObject {
                put("scope", scope.wire); put("sharing", false); put("eligible_until_ms", 120_000); put("report", report)
            }))
            var socket = open(1_000, opened)
            word(1_000, socket, rival = false)
            assertPlaying(1_000)
            var next = retire(6_000)
            repeat(3) { index ->
                val at = next.getValue("line").jsonObject.getValue("next_ms").jsonPrimitive.long
                socket = open(at, tick(at))
                val first = word(at, socket, rival = true)
                if (index == 2) {
                    val stopped = player(at)
                    assertFalse("the third rival must stop the phone", port.playing)
                    assertNotNull(port.fenced)
                    assertTrue(stopped.getValue("effects").jsonArray.any { it.jsonObject.obj("host_stopped") != null })
                    assertTrue("the repeated recovery exceeded 20 seconds", at - 1_000 <= 20_000)
                    println("S33 stop after ${at - 1_000} ms, completed writes=$writes")
                    return
                }

                assertPlaying(at)
                val grantAt = if (writes) at else at + 1_800
                val offer = if (writes) first else tick(grantAt)
                val waiting = if (writes) null else requireNotNull(wires.poll(5, TimeUnit.SECONDS))
                waiting?.arm?.set(true)
                apply(grantAt, offer, "send")
                val granted = requireNotNull(grants.poll(5, TimeUnit.SECONDS))
                val write = granted.getValue("write").jsonObject
                val permit = write.getValue("permit")
                val id = permit.jsonObject.getValue("line")
                val seq = write.getValue("seq")
                val by = write.getValue("write_by_ms").jsonPrimitive.long

                if (writes) {
                    assertEquals(granted.getValue("body").jsonPrimitive.content, reports.poll(3, TimeUnit.SECONDS))
                    val receipt = event { it.obj("host")?.obj("written") != null }
                    assertEquals(permit, receipt.getValue("host").jsonObject.getValue("written").jsonObject["permit"])
                    line(at + 1, receipt)
                } else {
                    assertTrue("the real report did not reach the blocked sink", waiting!!.entered.await(3, TimeUnit.SECONDS))
                }
                // The owed hold has elapsed, so a bounded claim now identifies a
                // completed write. No judge word has covered this report.
                tick(at + 2_100)
                val claim = account(at + 2_100, "line_latest_claim", buildJsonObject { put("line", id); put("act", act) })
                assertEquals(if (writes) seq else JsonNull, claim["seq"])

                val end = if (writes) at + 5_000 else by
                next = if (writes) retire(end) else {
                    val closed = event { it.obj("closed") != null }
                    assertEquals(id, closed.getValue("closed").jsonObject["line"])
                    assertNull(reports.poll())
                    line(end, closed)
                }
                assertPlaying(end)
            }
        }

        private fun open(at: Long, out: JsonObject): WebSocket {
            apply(at, out, "open")
            val socket = requireNotNull(sockets.poll(5, TimeUnit.SECONDS))
            line(at, event { it.obj("upgraded") != null })
            val ready = """{"ready":{"place":"${"01".repeat(16)}","places":[
                {"place":"${"01".repeat(16)}","device":3,"name":"Wren","kind":"phone","speaks":[1,1]},
                {"place":"${"02".repeat(16)}","device":4,"name":"Den","kind":"pc","speaks":[1,1]}
            ],"revisions":{"record":0,"queue":0,"recent":0}}}"""
            assertTrue(socket.send(ready))
            apply(at, line(at, event { it.obj("text") != null }), "ready")
            if (!writes && at == 1_000L) requireNotNull(wires.poll(5, TimeUnit.SECONDS))
            return socket
        }

        private fun word(at: Long, socket: WebSocket, rival: Boolean): JsonObject {
            val device = if (rival) 4 else null
            val act = if (rival) 1 else null
            assertTrue(socket.send("""{"host":{"n":1,"seen":0,"device":$device,"act":$act,"away":false,"car":false}}"""))
            return line(at, event { it.obj("text") != null })
        }

        private fun retire(at: Long): JsonObject = tick(at).also { apply(at, it, "cancel") }
        private fun tick(at: Long) = line(at, field("tick", field("scope", scope.wire)))
        private fun line(at: Long, event: JsonObject) = account(at, "line", buildJsonObject {
            put("event", event); put("at_ms", at); put("given", GIVEN)
        })

        private fun assertPlaying(at: Long) = player(at).also {
            assertTrue("the phone stopped before the third rival", port.playing)
        }

        private fun player(at: Long) = Core.nexusLink(buildJsonObject {
            put("machine", machine); put("now_ms", at); put("event", "ingress")
            put("player", port.state()); put("nonces", JsonArray(emptyList()))
        }, port).also {
            assertTrue((it["contract_broken"] as? JsonArray).orEmpty().isEmpty())
            assertEquals(JsonPrimitive(false), it["ingress_fault"])
        }

        private fun apply(at: Long, out: JsonObject, effect: String) {
            val block = out.getValue("line").jsonObject
            val effects = block.getValue("effects").jsonArray.filter { effect in it.jsonObject }
            assertTrue("no $effect effect at $at", effects.isNotEmpty())
            clock.set(at)
            worker.submit { live.apply(live.receive(field("effects", JsonArray(effects)), at)) }
                .get(5, TimeUnit.SECONDS)
        }

        private fun event(matches: (JsonObject) -> Boolean): JsonObject {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (true) {
                val next = checkNotNull(events.poll((until - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)) {
                    "the live driver did not produce the expected event"
                }
                if (matches(next)) return next
            }
        }

        private fun call(envelope: JsonObject) = Core.nexusCall(buildJsonObject {
            put("machine", machine); put("call", envelope)
        })

        private fun account(at: Long, kind: String, body: JsonObject): JsonObject {
            var out = call(field(kind, body))
            val effects = mutableListOf<JsonElement>()
            repeat(8) {
                assertFalse("the account turn rejected its input", "error" in out)
                effects += (out.obj("line")?.get("effects") as? JsonArray).orEmpty()
                val asks = (out["do"] as? JsonArray).orEmpty().mapNotNull { it.jsonObject.obj("ask") }
                if (asks.isEmpty()) {
                    if (effects.isEmpty()) return out
                    val line = JsonObject(out.obj("line").orEmpty() + ("effects" to JsonArray(effects)))
                    return JsonObject(out + ("line" to line))
                }
                for (ask in asks) {
                    val path = ask.getValue("url").jsonPrimitive.content.toHttpUrl().encodedPath
                    val route = when (path) {
                        "/nexus/api/hello" -> "hello"
                        "/nexus/api/devices" -> "devices"
                        "/nexus/api/music-login" -> "music_login"
                        else -> error("unexpected account request $path")
                    }
                    val id = ask.getValue("id")
                    assertEquals(JsonPrimitive(true), call(field("waits_for", buildJsonObject {
                        put("ask", id); put("at_ms", at)
                    }))["waits"])
                    val reply = Core.nexusStandIn(buildJsonObject {
                        put("kind", route); put("backend", BackendStandIn.BACKEND_ID)
                        put("device", 3)
                        if (route == "music_login") put("music", buildJsonObject {
                            put("address", backend.address); put("name", "wren")
                            put("salt", "08".repeat(32)); put("token", "08".repeat(16)); put("count", 1)
                        })
                    })
                    val answer = if (route == "hello") JsonObject(json(reply.bytes.decodeToString()) +
                        ("has" to JsonArray(listOf(JsonPrimitive("accounts"), JsonPrimitive("live"))))).toString()
                    else reply.bytes.decodeToString()
                    out = call(field("happened", buildJsonObject {
                        put("at_ms", at); put("given", GIVEN)
                        put("event", field("answered", buildJsonObject {
                            put("ask", id); put("status", reply.status); put("body", answer)
                            put("backend", BackendStandIn.BACKEND_ID)
                        }))
                    }))
                }
            }
            error("the account asks did not settle")
        }

        override fun close() {
            try {
                worker.submit(live::stop).get(5, TimeUnit.SECONDS)
            } finally {
                worker.shutdownNow()
                Core.nexusCall(buildJsonObject { put("machine", machine); put("close", true) })
            }
        }
    }

    internal class BlockedWire {
        val arm = java.util.concurrent.atomic.AtomicBoolean()
        val entered = CountDownLatch(1)
        private val cancelled = CountDownLatch(1)

        fun wrap(real: Socket): Socket = object : Socket by real {
            override val sink = object : ForwardingSink(real.sink) {
                override fun write(source: Buffer, byteCount: Long) {
                    if (!arm.compareAndSet(true, false)) {
                        super.write(source, byteCount)
                        return
                    }
                    entered.countDown()
                    check(cancelled.await(5, TimeUnit.SECONDS)) { "writer did not cancel its blocked socket" }
                    throw java.io.IOException("blocked write cancelled")
                }
            }

            override fun cancel() {
                try { real.cancel() } finally { cancelled.countDown() }
            }
        }
    }

    class PlayerPort {
        var playing = true
            private set
        var fenced: Long? = null
            private set
        fun fenceActivation(act: Long) { fenced = act }
        fun fenceLifted(act: Long) { if (fenced == act) fenced = null }
        fun otherHostNamed(@Suppress("UNUSED_PARAMETER") accountGeneration: Long) {}
        fun applyLinkCommand(input: ByteArray): ByteArray {
            val request = json(input.decodeToString())
            assertEquals(JsonPrimitive("moved"), request.getValue("command").jsonObject["do"])
            assertEquals(JsonPrimitive("nobody"), request["who"])
            assertNotNull("fence before player stop", fenced)
            playing = false
            return buildJsonObject { put("changed", 1); put("player", state()) }.toString().encodeToByteArray()
        }

        fun state() = buildJsonObject {
            put("queue_number", 9); put("playing", playing)
            if (playing) put("sounding_queue", 9)
            put("full", json("""{"now":{"id":"moon","title":"Moon road","duration":240}}"""))
        }
    }

    companion object {
        private val GIVEN = json("""{"now_ms":1800000000000,"local_offset_minutes":0}""")
        private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
        private fun field(name: String, value: JsonElement) = buildJsonObject { put(name, value) }
        private fun host(name: String, value: JsonElement) = field("host", field(name, value))
        private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    }
}
