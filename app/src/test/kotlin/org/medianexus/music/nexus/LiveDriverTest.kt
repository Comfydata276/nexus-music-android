package org.medianexus.music.nexus

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.medianexus.music.core.Core
import org.medianexus.music.store.SecretBox

class LiveDriverTest {
    private val backend = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val root = java.nio.file.Files.createTempDirectory("nexus-live-driver").toFile()
    private val uses = AtomicReference(LiveUse(foreground = true, playing = false, steering = true))
    private val wire = LinkedBlockingQueue<String>()
    private val socket = AtomicReference<WebSocket?>()
    private lateinit var driver: Nexus
    @Volatile private var refuseOpening = false
    @Volatile private var advertiseLinking = true
    @Volatile private var sendReady = true

    @Before
    fun start() {
        BackendStandIn.trust()
        backend.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    val hello = Core.nexusStandIn(buildJsonObject {
                        put("kind", "hello")
                        put("backend", BackendStandIn.BACKEND_ID)
                    })
                    val json = Json.parseToJsonElement(hello.bytes.decodeToString()).jsonObject
                    val capable = JsonObject(json + ("has" to buildJsonArray {
                        add(JsonPrimitive("accounts"))
                        if (advertiseLinking) add(JsonPrimitive("live"))
                    }))
                    MockResponse.Builder().code(hello.status).body(capable.toString()).build()
                }
                "/nexus/api/live" -> if (refuseOpening) {
                    wire.add("refused")
                    MockResponse.Builder().code(503).body("{}").build()
                } else MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        socket.set(webSocket)
                        wire.add("opened")
                        if (sendReady) webSocket.send(READY)
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        wire.add("closed")
                    }
                }).build()
                else -> backend.there(request)
            }
        }
        backend.start()
    }

    @After
    fun stop() {
        if (::driver.isInitialized) driver.stop()
        backend.stop()
        BackendStandIn.untrust()
        root.deleteRecursively()
    }

    @Test
    fun coreOpensOnlyWhileVisibleOrPlayingAndLinkIsOn() {
        begin(enabled = true)
        state("ready")
        assertEquals("opened", next())

        uses.set(LiveUse(foreground = false, playing = false, steering = true))
        driver.liveUseChanged()
        state("away")
        assertEquals("closed", next())

        uses.set(LiveUse(foreground = false, playing = true, steering = true))
        driver.liveUseChanged()
        state("ready")
        assertEquals("opened", next())

        uses.set(LiveUse(foreground = false, playing = true, steering = false))
        driver.liveUseChanged()
        state("disabled")
        assertEquals("closed", next())
        assertEquals(2, backend.asked.count { it == "GET /nexus/api/live" })
    }

    @Test
    fun anAuthenticatedEndBeforeReadyImmediatelySignsThisPhoneOut() = runBlocking {
        sendReady = false
        begin(enabled = true)
        assertEquals("opened", next())
        checkNotNull(socket.get()).send("""{"end":"session_ended"}""")
        val out = withTimeout(5_000) { driver.shown.first { it?.signIn?.state == "forced_out" } }
        assertEquals("sign_in", out?.screen)
        assertFalse(File(root, "signin").exists())
    }

    @Test
    fun aCapableServerDoesNotOpenWhenTheDevelopmentSwitchIsOff() {
        begin(enabled = false)
        assertNull(wire.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(0, backend.asked.count { it == "GET /nexus/api/live" })
    }

    @Test
    fun aVerifiedOldServerIsNeverProbedForLiveOrSharedRoutes() {
        advertiseLinking = false
        begin(enabled = true)
        assertFalse(driver.liveSupported.value)
        uses.set(LiveUse(foreground = false, playing = true, steering = true))
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull(wire.poll(300, TimeUnit.MILLISECONDS))
        val sharingPaths = setOf("/nexus/api/live", "/nexus/api/record-read", "/nexus/api/record-write",
            "/nexus/api/queue-read", "/nexus/api/queue-save", "/nexus/api/recent-starts")
        assertTrue(backend.asked.none { it.substringAfter(' ') in sharingPaths })
    }

    @Test
    fun replacingAnAvailableRouteAfterARefusalDoesNotRequestAnotherTicket() {
        refuseOpening = true
        uses.updateAndGet { it.copy(route = 1) }
        begin(enabled = true)
        assertEquals("refused", next())
        state("unavailable")

        uses.updateAndGet { it.copy(route = 2) }
        driver.liveRouteChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull(wire.poll(500, TimeUnit.MILLISECONDS))
        assertEquals(1, backend.asked.count { it == "GET /nexus/api/live" })
    }

    @Test
    fun linkOffSharesWhileVisibleOrPlayingAndForAnAcceptedWrite() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        val session = AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true)
        val now = 10_000L
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") },
            now = { now }, whenReadable = { it() }, event = { events.add(it) }, grant = { null },
        )
        fun configure(refresh: Boolean = false) = live.configure(session, null, sharing = true, refresh = refresh)
        fun eligibility() = events.removeFirst().getValue("configure").jsonObject.getValue("eligible_until_ms")
        try {
            uses.set(LiveUse(foreground = false, playing = false, steering = false))
            configure()
            assertEquals(JsonNull, eligibility())

            uses.updateAndGet { it.copy(playing = true) }
            configure()
            assertEquals("18446744073709551615", eligibility().toString())

            uses.updateAndGet { it.copy(foreground = true) }
            configure()
            assertEquals(setOf("refresh"), events.removeFirst().keys)
            configure()
            assertTrue(events.isEmpty())

            uses.updateAndGet { it.copy(foreground = false, playing = false, steering = true) }
            configure()
            assertEquals(JsonNull, eligibility())
            configure(refresh = true)
            val write = events.removeFirst().getValue("configure").jsonObject
            assertEquals(JsonPrimitive(now + 30_000), write["eligible_until_ms"])
            assertEquals(JsonPrimitive(false), write["steering"])
            configure()
            assertTrue(events.isEmpty())
        } finally {
            live.stop()
            worker.shutdownNow()
        }
    }

    @Test
    fun waitingEditsAreAdvertisedOncePerScopeAndClearedWhenDrained() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") },
            now = { 0 }, whenReadable = { it() }, event = { events.add(it) }, grant = { null },
        )
        val first = AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true)
        val next = AppSession(AppScope(buildJsonObject { put("generation", 2) }), false, true)
        fun waiting() = events.mapNotNull { it["sharing_waiting"]?.jsonObject }

        try {
            live.configure(first, null)
            assertTrue(waiting().isEmpty())
            live.configure(first, null, waiting = true)
            live.configure(first, null, waiting = true)
            live.configure(first, null)
            live.configure(next, null, waiting = true)
            assertEquals(
                listOf(first.scope.wire to true, first.scope.wire to false, next.scope.wire to true),
                waiting().map { it["scope"] to (it["waiting"] == JsonPrimitive(true)) },
            )
        } finally {
            live.stop()
            worker.shutdownNow()
        }
    }

    @Test
    fun oneReadWaitsForJournalAndAnExactCancellationMakesItStale() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val deferred = LinkedBlockingQueue<() -> Unit>()
        val delivered = LinkedBlockingQueue<JsonObject>()
        val origin = backend.address.toHttpUrl()
        val id = Json.parseToJsonElement("""{"account_generation":1,"line_generation":1}""").jsonObject
        val permit = buildJsonObject { put("line", id); put("serial", 1) }
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { OkHttpClient() }, now = { 0 },
            whenReadable = { deferred.add(it) }, event = { delivered.add(it) },
            grant = {
                Json.parseToJsonElement(
                    """{"upgrade":{"method":"GET","url":"wss://${origin.host}:${origin.port}/nexus/api/live","authorization":"Bearer ${"ab".repeat(32)}","headers":[["X-Nexus-Speaks","1,1"],["X-Nexus-Restore","0"]]}}""",
                ).jsonObject
            },
        )
        try {
            worker.submit {
                live.configure(AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true), origin)
                live.apply(live.receive(buildJsonObject {
                    put("effects", buildJsonArray {
                        add(buildJsonObject { put("open", buildJsonObject { put("permit", permit) }) })
                    })
                }))
            }.get(5, TimeUnit.SECONDS)
            assertEquals("opened", next())
            assertEquals(setOf("configure"), delivered.poll(5, TimeUnit.SECONDS)?.keys)
            val upgraded = deferred.poll(5, TimeUnit.SECONDS)!!
            assertNull(delivered.poll(100, TimeUnit.MILLISECONDS))
            worker.submit(upgraded).get(5, TimeUnit.SECONDS)
            assertEquals(setOf("upgraded"), delivered.poll(5, TimeUnit.SECONDS)?.keys)
            val ready = deferred.poll(5, TimeUnit.SECONDS)!!
            worker.submit {
                live.receive(buildJsonObject {
                    put("effects", buildJsonArray {
                        add(buildJsonObject { put("cancel", buildJsonObject { put("line", id) }) })
                    })
                })
                ready()
            }.get(5, TimeUnit.SECONDS)
            assertEquals("closed", next())
            assertNull(delivered.poll(100, TimeUnit.MILLISECONDS))
        } finally {
            worker.submit(live::stop).get(5, TimeUnit.SECONDS)
            worker.shutdownNow()
        }
    }

    @Test
    fun aDelayedOlderBlockCannotClearTheCurrentWake() {
        val worker = ScheduledThreadPoolExecutor(1)
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") }, now = { 0 },
            whenReadable = { it() }, event = {}, grant = { null },
        )
        try {
            worker.submit {
                live.configure(AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true), null)
                val clear = buildJsonObject { put("next_ms", JsonNull) }
                val deferred = live.receive(clear)
                val current = live.receive(buildJsonObject { put("next_ms", 60_000) })
                live.apply(current)
                val wake = worker.queue.single() as java.util.concurrent.Future<*>

                live.apply(deferred)
                assertFalse(wake.isCancelled)

                live.apply(live.receive(clear))
                assertTrue(wake.isCancelled)
            }.get(5, TimeUnit.SECONDS)
        } finally {
            worker.submit(live::stop).get(5, TimeUnit.SECONDS)
            worker.shutdownNow()
        }
    }

    private fun state(value: String) = runBlocking {
        withTimeout(8_000) { driver.liveStatus!!.first { it?.state == value } }
    }

    private fun next() = wire.poll(5, TimeUnit.SECONDS)

    private fun begin(enabled: Boolean) {
        val box = object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray) = sealed
        }
        val started = System.nanoTime()
        driver = Nexus(
            kept = NexusKept(File(root, "signin"), File(root, "device"), box),
            side = object : Nexus.Side {
                override fun handLogin(music: KeptMusic, account: KeptAccount?, generation: String) {}
                override fun notKept() = error("The fake sign-in could not be kept")
                override fun refused(count: String, generation: String) {}
                override fun musicForgotten(account: KeptAccount?, leaveOffline: Boolean) {}
                override fun inside(host: String): Boolean? = null
                override val permission: Boolean? = null
            },
            userAgent = "nexus-live-test",
            appVersion = "0.8.0",
            deviceName = "Test phone",
            offlineNow = { false },
            liveUse = if (enabled) uses::get else null,
            elapsed = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) },
        )
        driver.start()
        driver.press(buildJsonObject {
            put("sign_in", buildJsonObject {
                put("address", backend.address)
                put("email", "tester@example.org")
                put("password", "a made-up test password")
            })
        })
        runBlocking { withTimeout(8_000) { driver.appSession.first { it?.verified == true } } }
    }

    private companion object {
        const val READY = """{"ready":{"place":"01010101010101010101010101010101","places":[{"place":"01010101010101010101010101010101","device":1,"name":"Test phone","kind":"phone","speaks":[1,1]}],"revisions":{"record":0,"queue":0,"recent":0}}}"""
    }
}
