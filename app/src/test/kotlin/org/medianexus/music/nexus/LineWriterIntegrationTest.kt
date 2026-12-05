package org.medianexus.music.nexus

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
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.medianexus.music.core.Core

/**
 * P64 read round: the phone's live writer end to end, as the app runs it. The account is core's
 * through the JNI, the line's grants are core's (`nexusLinePermit`), and the writer is the
 * production [LiveDriver] and [LiveLine] on a real WebSocket to a stand-in relay. Frames are
 * handed to the line as the bridge hands them (`Nexus.tellLine`: `{"peer": {line, frame,
 * until_ms}}`), an Ask with its request's deadline and a reply without one.
 *
 * 1. With the line's ordinary credit spent, a deferred command, a reply and the trailing Full
 *    are written one by one at core's pace, the reply first, each Ask with its deadline and the
 *    reply with none; no rolling second carries more than the line's ceiling.
 * 2. A reply waiting behind an Ask that is blocked in the socket gets no deadline of the Ask's:
 *    when the Ask's deadline retires the line, neither is written late.
 */
class LineWriterIntegrationTest {
    private val backend = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val sockets = LinkedBlockingQueue<WebSocket>()
    private val heard = LinkedBlockingQueue<Pair<Long, String>>()

    @Before
    fun start() {
        BackendStandIn.trust()
        backend.answer = {
            MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { sockets.add(webSocket) }
                override fun onMessage(webSocket: WebSocket, text: String) { heard.add(System.nanoTime() to text) }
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
    fun withTheCreditSpentADeferredCommandItsReplyAndTheTrailingFullGoAtCoresPace() {
        Rig(blocked = false).use { rig ->
            rig.ready(1_000)
            // Seven ordinary places in this second, all written at once.
            repeat(7) { n -> rig.hand(1_100, rig.reply(10 + n), until = null, expectSend = true) }
            repeat(7) { assertNotNull("ordinary write ${it + 1}", heard.poll(3, TimeUnit.SECONDS)) }
            // The credit is spent: a command, a reply and the trailing Full wait their turn.
            val command = rig.ask(30, """{"at":[1,12],"do":"pause","queue_number":42,"speaks":2,"t":"do"}""")
            val reply = rig.reply(31)
            val full = rig.ask(32, """{"t":"look","want":"full","speaks":1}""")
            val due = listOf(
                rig.hand(1_101, command, until = 1_101 + 12_000, expectSend = false),
                rig.hand(1_102, reply, until = null, expectSend = false),
                rig.hand(1_103, full, until = 1_103 + 12_000, expectSend = false),
            ).last()
            assertTrue("a paced write is due within the next second: $due", due != null && due in 2_000L..2_200L)
            assertNull("nothing written before its turn", heard.poll(300, TimeUnit.MILLISECONDS))
            // Core's pace: one write when each turn is due.
            var at = due!!
            val written = mutableListOf<String>()
            val times = mutableListOf<Long>()
            while (written.size < 3) {
                val out = rig.tick(at)
                rig.apply(at, out, "send")
                written += checkNotNull(heard.poll(3, TimeUnit.SECONDS)) { "the write due at $at" }.second
                times += at
                if (written.size == 3) break
                at = checkNotNull(out.getValue("line").jsonObject["next_ms"]?.jsonPrimitive?.longOrNull) { "the next turn: $out" }
                assertTrue("paced within the next second: next at $at", at <= 3_000)
            }
            assertEquals("one write each 143 ms", listOf(due, due + 143, due + 286), times)
            assertEquals("replies first, then the asks in ready order", listOf(reply, command, full), written)
            val grants = rig.grants.toList()
            val asks = grants.filter { it["text"]?.jsonPrimitive?.content in setOf(command, full) }
            assertEquals(2, asks.size)
            asks.forEach { assertNotNull("an Ask carries its write deadline: $it", it["write_by_ms"]) }
            val replies = grants.filter { it["text"]?.jsonPrimitive?.content == reply }
            assertNull("a reply has no deadline", replies.single()["write_by_ms"])
            assertNull(rig.closedEvent(200))
        }
    }

    @Test
    fun aReplyBehindAnAskBlockedInTheSocketIsNotWrittenLateWhenTheAsksDeadlineRetiresTheLine() {
        Rig(blocked = true).use { rig ->
            rig.ready(1_000)
            val wire = checkNotNull(rig.wires.poll(5, TimeUnit.SECONDS))
            wire.arm.set(true)
            val look = rig.ask(40, """{"t":"look","want":"full","speaks":1}""")
            rig.hand(1_100, look, until = 1_100 + 400, expectSend = true)
            assertTrue("the Ask reached the socket", wire.entered.await(3, TimeUnit.SECONDS))
            // A reply arrives for the line while the Ask is held in the socket.
            val reply = rig.reply(41)
            rig.hand(1_150, reply, until = null, expectSend = true)
            // The Ask's own deadline retires the line; the socket is let go afterwards.
            assertTrue("the deadline cancelled the socket", wire.cancelled.await(3, TimeUnit.SECONDS))
            wire.release.countDown()
            val closed = checkNotNull(rig.closedEvent(3_000)) { "the line was not retired" }
            rig.line(1_600, closed)
            assertNull("nothing written late on the retired line", heard.poll(500, TimeUnit.MILLISECONDS))
            assertNull("the reply was given the Ask's deadline", rig.grants.firstOrNull { it["text"]?.jsonPrimitive?.content == reply }?.get("write_by_ms"))
        }
    }

    private inner class Rig(private val blocked: Boolean) : AutoCloseable {
        private val machine = Core.nexusMachine(link = true, oneHost = false)
        private val clock = AtomicLong()
        private val events = LinkedBlockingQueue<JsonObject>()
        val grants = LinkedBlockingQueue<JsonObject>()
        val wires = LinkedBlockingQueue<LiveDriverTest.LateWire>()
        private val worker = Executors.newSingleThreadScheduledExecutor()
        private val live = LiveDriver(
            worker, use = { LiveUse(foreground = true, playing = true, steering = true) },
            online = { true }, http = { OkHttpClient() }, now = clock::get, whenReadable = { it() },
            event = { events.add(it) },
            grant = { permit ->
                Core.nexusLinePermit(machine, permit, clock.get()).obj("line_send")?.also(grants::add)
            },
            wireForTests = if (!blocked) null else { socket ->
                val held = LiveDriverTest.LateWire()
                wires.add(held)
                held.wrap(socket)
            },
        )
        private lateinit var scope: AppScope
        private lateinit var lineId: JsonObject
        private var nonce = 0

        fun ready(at: Long) {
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
            clock.set(2)
            worker.submit { live.configure(AppSession(scope, false, true), backend.address.toHttpUrl()) }.get(5, TimeUnit.SECONDS)
            val opened = line(2, event { it.obj("configure") != null })
            apply(at, opened, "open")
            val socket = requireNotNull(sockets.poll(5, TimeUnit.SECONDS))
            val upgraded = event { it.obj("upgraded") != null }
            lineId = upgraded.getValue("upgraded").jsonObject.getValue("line").jsonObject
            line(at, upgraded)
            assertTrue(socket.send("""{"ready":{"place":"${"01".repeat(16)}","places":[
                {"place":"${"01".repeat(16)}","device":3,"name":"Wren","kind":"phone","speaks":[1,1]},
                {"place":"${"02".repeat(16)}","device":4,"name":"Den","kind":"pc","speaks":[1,1]}
            ],"revisions":{"record":0,"queue":0,"recent":0}}}"""))
            apply(at, line(at, event { it.obj("text") != null }), "ready")
            heard.clear()
        }

        private fun nextNonce() = (++nonce).toString(16).padStart(2, '0').repeat(16)

        fun reply(number: Int) =
            """{"peer":{"to":"${"02".repeat(16)}","nonce":"${nextNonce()}","kind":"answer","number":$number,"payload":{"refused":"busy"}}}"""

        fun ask(number: Int, payload: String) =
            """{"peer":{"to":"${"02".repeat(16)}","nonce":"${nextNonce()}","kind":"ask","number":$number,"payload":$payload}}"""

        /** The bridge's send, told to the line; written at once when core grants it now. Returns
         *  when the line next wants a turn. */
        fun hand(at: Long, frame: String, until: Long?, expectSend: Boolean): Long? {
            val out = line(at, field("peer", buildJsonObject {
                put("line", lineId); put("frame", frame); until?.let { put("until_ms", it) }
            }))
            val sends = out.getValue("line").jsonObject.getValue("effects").jsonArray.count { "send" in it.jsonObject }
            assertEquals("a send on the same turn: $out", if (expectSend) 1 else 0, sends)
            if (expectSend) apply(at, out, "send")
            return out.getValue("line").jsonObject["next_ms"]?.jsonPrimitive?.longOrNull
        }

        fun tick(at: Long) = line(at, field("tick", field("scope", scope.wire)))

        fun closedEvent(millis: Long): JsonObject? {
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
            while (true) {
                val next = events.poll((until - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) ?: return null
                if (next.obj("closed") != null) return next
            }
        }

        fun line(at: Long, event: JsonObject) = account(at, "line", buildJsonObject {
            put("event", event); put("at_ms", at); put("given", GIVEN)
        })

        fun apply(at: Long, out: JsonObject, effect: String) {
            val effects = out.getValue("line").jsonObject.getValue("effects").jsonArray.filter { effect in it.jsonObject }
            assertTrue("no $effect effect at $at: $out", effects.isNotEmpty())
            clock.set(at)
            worker.submit { live.apply(live.receive(field("effects", JsonArray(effects)), at)) }.get(5, TimeUnit.SECONDS)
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

        private fun call(envelope: JsonObject) = Core.nexusCall(buildJsonObject { put("machine", machine); put("call", envelope) })

        private fun account(at: Long, kind: String, body: JsonObject): JsonObject {
            var out = call(field(kind, body))
            val effects = mutableListOf<JsonElement>()
            repeat(8) {
                assertFalse("the account turn rejected its input: $out", "error" in out)
                effects += (out.obj("line")?.get("effects") as? JsonArray).orEmpty()
                val asks = (out["do"] as? JsonArray).orEmpty().mapNotNull { it.jsonObject.obj("ask") }
                if (asks.isEmpty()) {
                    val line = JsonObject(out.obj("line").orEmpty() + ("effects" to JsonArray(effects)))
                    return JsonObject(out + ("line" to line))
                }
                for (ask in asks) {
                    val route = when (val path = ask.getValue("url").jsonPrimitive.content.toHttpUrl().encodedPath) {
                        "/nexus/api/hello" -> "hello"
                        "/nexus/api/devices" -> "devices"
                        "/nexus/api/music-login" -> "music_login"
                        else -> error("unexpected account request $path")
                    }
                    val id = ask.getValue("id")
                    call(field("waits_for", buildJsonObject { put("ask", id); put("at_ms", at) }))
                    val reply = Core.nexusStandIn(buildJsonObject {
                        put("kind", route); put("backend", BackendStandIn.BACKEND_ID); put("device", 3)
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

    private companion object {
        val GIVEN = json("""{"now_ms":1800000000000,"local_offset_minutes":0}""")
        fun json(text: String) = Json.parseToJsonElement(text).jsonObject
        fun field(name: String, value: JsonElement) = buildJsonObject { put(name, value) }
        fun JsonObject.obj(key: String) = this[key] as? JsonObject
    }
}
