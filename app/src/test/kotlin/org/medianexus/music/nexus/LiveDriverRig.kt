package org.medianexus.music.nexus

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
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

/** What [LiveDriverTest] and [LiveDriverSeriesTest] share: the backend's stand-in, the driver and
 *  their helpers. `warp` runs the driver's clock and its timers that many times faster than the
 *  wall's (PL1); 1 is real time. */
abstract class LiveDriverRig(internal val warp: Long) {
    internal val backend = BackendStandIn(BackendStandIn.Broken.ABSENT)
    internal val root = java.nio.file.Files.createTempDirectory("nexus-live-driver").toFile()
    internal val uses = AtomicReference(LiveUse(foreground = true, playing = false, steering = true))
    internal val wire = LinkedBlockingQueue<String>()
    internal val socket = AtomicReference<WebSocket?>()
    internal lateinit var driver: Nexus
    @Volatile internal var refuseOpening = false
    @Volatile internal var advertiseLinking = true
    @Volatile internal var sendReady = true
    @Volatile internal var sharingEnabled = false
    /** The upgrade is accepted, then closed before Ready. */
    @Volatile internal var dropBeforeReady = false
    /** The whole server out: every call answered 503, the hello too. */
    @Volatile internal var serverDown = false
    internal val failNextHello = java.util.concurrent.atomic.AtomicBoolean()
    internal val splitFailure = java.util.concurrent.atomic.AtomicInteger()
    internal val failedHellos = LinkedBlockingQueue<Long>()
    internal val failKeep = java.util.concurrent.atomic.AtomicBoolean()
    internal val keepFailed = CountDownLatch(1)
    internal val writtenToCore = LinkedBlockingQueue<JsonObject>()
    internal val receiptGate = AtomicReference<ReceiptGate?>()
    @Volatile internal var offlineMode = false
    internal val refusedAt = java.util.concurrent.CopyOnWriteArrayList<Long>()
    /** One-host stand-in: a first word after Ready, and a word that has seen each report. */
    @Volatile internal var judging = false
    @Volatile internal var manualWords = false
    internal val lineTexts = LinkedBlockingQueue<Pair<String, JsonObject>>()
    internal val frames = LinkedBlockingQueue<Pair<Int, JsonObject>>()
    internal val sockets = java.util.concurrent.atomic.AtomicInteger()
    internal val askChecks = java.util.concurrent.ConcurrentLinkedQueue<JsonObject>()
    internal val accountBoundaries = LinkedBlockingQueue<String>()
    internal val droppedAsks = LinkedBlockingQueue<JsonObject>()
    internal val answeredAsks = LinkedBlockingQueue<Pair<JsonPrimitive, Long>>()
    internal val heldHello = AtomicReference<HeldHello?>()
    internal val heldUpgrade = AtomicReference<HeldHello?>()
    internal val upgradedToCore = java.util.concurrent.atomic.AtomicInteger()
    internal val preparedPasswordWrite = AtomicReference<CountDownLatch?>()
    internal val continuePasswordWrite = CountDownLatch(1)
    internal val asleep = java.util.concurrent.atomic.AtomicLong()
    @Volatile internal var headerPark: HeaderPark? = null
    @Volatile internal var signOutWriteRelease: CountDownLatch? = null
    @Volatile internal var readyFrame = READY
    internal val started = System.nanoTime()
    /** The driver's clock (its `elapsed`), [warp] times the wall's. */
    internal fun elapsed() = TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - started) * warp)
    /** A wait of `millis` on the driver's clock. */
    internal fun pause(millis: Long) = Thread.sleep(millis / warp)
    /** `millis` on the driver's clock, as wall-clock milliseconds. */
    internal fun onTheWall(millis: Long) = millis / warp

    @Before
    fun start() {
        BackendStandIn.trust()
        backend.answer = { request ->
            val hello = request.url.encodedPath == "/nexus/api/hello"
            val split = hello && splitFailure.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0
            if (split) failedHellos.add(elapsed())
            if (serverDown || split || (hello && failNextHello.getAndSet(false))) {
                if (request.url.encodedPath == "/nexus/api/live") wire.add("refused")
                MockResponse.Builder().code(503).body("{}").build()
            } else when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    heldHello.getAndSet(null)?.let { hold ->
                        hold.authenticated = request.headers["Authorization"] != null
                        hold.entered.countDown()
                        check(hold.release.await(9, TimeUnit.SECONDS)) { "test did not release the hello" }
                    }
                    val hello = Core.nexusStandIn(buildJsonObject {
                        put("kind", "hello")
                        put("backend", BackendStandIn.BACKEND_ID)
                    })
                    val json = Json.parseToJsonElement(hello.bytes.decodeToString()).jsonObject
                    val capable = JsonObject(json + ("has" to buildJsonArray {
                        add(JsonPrimitive("accounts"))
                        if (advertiseLinking) add(JsonPrimitive("live"))
                        if (headerPark != null) add(JsonPrimitive("requests"))
                    }))
                    MockResponse.Builder().code(hello.status).body(capable.toString()).build()
                }
                "/nexus/api/live" -> {
                    heldUpgrade.getAndSet(null)?.let { hold ->
                        hold.entered.countDown()
                        check(hold.release.await(9, TimeUnit.SECONDS)) { "test did not release the upgrade" }
                    }
                    if (refuseOpening) {
                        refusedAt.add(elapsed())
                        wire.add("refused")
                        MockResponse.Builder().code(503).body("{}").build()
                    } else MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    val number = sockets.incrementAndGet()
                    var words = 0
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        // "Opened" lets the test change the script for the next connection.
                        val readyForThisSocket = sendReady
                        val dropThisSocket = dropBeforeReady
                        socket.set(webSocket)
                        wire.add("opened")
                        if (dropThisSocket) {
                            webSocket.close(1001, "going away")
                            return
                        }
                        if (readyForThisSocket) webSocket.send(readyFrame)
                        if (judging && request.headers["X-Nexus-Host"] == "1") webSocket.send(word(++words, 0))
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val frame = Json.parseToJsonElement(text).jsonObject
                        frames.add(number to frame)
                        val seq = frame["sound"]?.jsonObject?.get("seq")?.toString()?.toLong() ?: return
                        if (!manualWords) webSocket.send(word(++words, seq))
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        wire.add("closed")
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        wire.add("closed")
                    }
                }).build()
                }
                "/nexus/api/requests" -> backend.feature("requests_ready")
                else -> backend.there(request)
            }
        }
        backend.start()
    }

    @After
    fun stop() {
        headerPark?.let {
            it.release.countDown()
            Nexus.socketsForTests = null
        }
        if (::driver.isInitialized) driver.stop()
        backend.stop()
        BackendStandIn.untrust()
        root.deleteRecursively()
    }

    internal suspend fun signOutDuringFirstWrite(park: HeaderPark) {
        val releaseTell = CountDownLatch(1)
        signOutWriteRelease = releaseTell
        try {
            assertTrue("the first socket write did not park", park.entered.await(5, TimeUnit.SECONDS))
            driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
            withTimeout(4_500) { driver.appSession.first { it == null } }
            assertEquals("the old writer is still parked", 1L, park.release.count)
            assertTrue("sign-out left the retired call's socket open for ${park.path}", park.closed.await(3, TimeUnit.SECONDS))
            park.release.countDown()
            assertTrue("the parked write did not release", park.writeFinished.await(3, TimeUnit.SECONDS))
            assertTrue("the old POST reached the server", "POST ${park.path}" !in backend.asked)
            assertTrue("the separate sign-out tell is still held", "POST /nexus/api/signout" !in backend.asked)
        } finally {
            park.release.countDown()
            releaseTell.countDown()
        }
    }

    internal fun parkFirstPasswordWrite() = parkFirstWrite("/nexus/api/change-password")

    internal fun parkFirstWrite(path: String) = HeaderPark(path).also {
        headerPark = it
        Nexus.socketsForTests = it
    }

    internal fun pressPasswordChange() = driver.press(buildJsonObject {
        put("change_password", buildJsonObject {
            put("current", "a made-up test password")
            put("new", "Another made-up password")
            put("again", "Another made-up password")
        })
    })

    internal fun askDen(number: Int, payload: JsonObject): String {
        val nonce = number.toString(16).padStart(2, '0').repeat(16)
        assertTrue(checkNotNull(socket.get()).send(
            """{"peer":{"from":"$DEN_PLACE","device":2,"kind":"ask","nonce":"$nonce","number":$number,"payload":$payload}}""",
        ))
        return nonce
    }

    internal fun answerFor(nonce: String, withinMs: Long): JsonObject? {
        val limit = elapsed() + withinMs
        while (elapsed() < limit) {
            val frame = frames.poll((limit - elapsed()).coerceAtLeast(0), TimeUnit.MILLISECONDS)?.second ?: return null
            val peer = frame["peer"] as? JsonObject ?: continue
            if (peer["nonce"] == JsonPrimitive(nonce) && peer["kind"] == JsonPrimitive("answer")) {
                return peer["payload"]?.jsonObject
            }
        }
        return null
    }

    /** The normal live socket and native player turn use a small player in this fixture. */
    internal class NextPlayer {
        @Volatile var title = "North Arcade"
            private set
        val capture: JsonObject
            get() = buildJsonObject {
                put("playing", true)
                put("queue_number", 7)
                put("sounding_queue", 7)
                put("accepts_control", true)
                put("full", buildJsonObject {
                    put("now", buildJsonObject {
                        put("id", title.substringBefore(' ').lowercase())
                        put("title", title)
                        put("duration", 120)
                    })
                })
            }

        @Suppress("unused") // Native player port.
        fun readSteeredPlayer(): ByteArray = capture.toString().encodeToByteArray()

        @Suppress("unused") // Native player port.
        fun applyLinkCommand(input: ByteArray): ByteArray {
            val request = Json.parseToJsonElement(input.decodeToString()).jsonObject
            check(request["command"]?.jsonObject?.get("do") == JsonPrimitive("next"))
            title = "South Arcade"
            return buildJsonObject {
                put("changed", 1)
                put("player", capture)
            }.toString().encodeToByteArray()
        }
    }

    /** Park the actual first socket output after OkHttp has prepared the connected POST. */
    internal class HeaderPark(val path: String) : SocketFactory() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val writeFinished = CountDownLatch(1)
        private val armed = ThreadLocal<Boolean>()
        private val first = java.util.concurrent.atomic.AtomicBoolean(true)

        fun prepared(path: String) {
            if (path == this.path && first.compareAndSet(true, false)) armed.set(true)
        }

        override fun createSocket(): Socket = ParkedSocket()

        private inner class ParkedSocket : Socket() {
            @Volatile private var parked = false

            override fun close() {
                super.close()
                if (parked) closed.countDown()
            }

            override fun getOutputStream(): OutputStream = object : FilterOutputStream(super.getOutputStream()) {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    if (armed.get() != true) {
                        out.write(bytes, offset, length)
                        return
                    }
                    armed.remove()
                    parked = true
                    entered.countDown()
                    try {
                        check(release.await(9, TimeUnit.SECONDS)) { "test did not release the parked header write" }
                        out.write(bytes, offset, length)
                    } finally {
                        writeFinished.countDown()
                    }
                }
            }
        }

        override fun createSocket(host: String, port: Int): Socket = error("Only unconnected sockets are used")
        override fun createSocket(host: InetAddress, port: Int): Socket = error("Only unconnected sockets are used")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("Only unconnected sockets are used")
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("Only unconnected sockets are used")
    }

    internal class HeldHello {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var authenticated = false
    }

    // ---- P35: a line whose first attempt fails before any Ready ---------------------------------
    // Core `cef1e09` (test8's) reopens a lost line by itself only once it has been Ready (its
    // retry series starts there: `live_line.rs` `lost`); C27 (`f47c1f0`) cures that in core.
    // These pin the cure on the phone: each failed on `cef1e09` (1 Dec, P35 report).

    internal fun hellos() = backend.asked.count { it == "GET /nexus/api/hello" }

    internal fun rivalWordEndsPause(cancel: Boolean) = runTest {
        manualWords = true
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() }, clock = ::elapsed,
            dispatcher = StandardTestDispatcher(testScheduler), oneHost = true)
        uses.set(LiveUse(foreground = false, playing = true, steering = true, oneHost = true))
        begin(enabled = true, oneHost = true, link = link)
        assertEquals("opened", next())
        val original = awaitLineText(READY)
        testScheduler.runCurrent()

        driver.peerPaused(original, { true }, { false })
        uses.set(uses.get().copy(playing = false))
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertTrue("the paused service initially keeps the allowance", driver.peerPauseForUpdate())

        assertTrue(socket.get()!!.close(1001, "replacement"))
        assertEquals("closed", next())
        assertEquals(original, awaitLineText("closed"))
        assertEquals("opened", next())
        val replacement = awaitLineText(READY)
        assertTrue(original != replacement)
        testScheduler.runCurrent()
        assertTrue(driver.canStartHostPause())

        val rival = """{"host":{"n":1,"device":2,"act":88,"away":false,"car":false,"seen":0}}"""
        assertTrue(socket.get()!!.send(rival))
        assertEquals(replacement, awaitLineText(rival))
        if (cancel) {
            assertTrue(socket.get()!!.close(1001, "after the rival word"))
            assertEquals("closed", next())
            assertEquals(replacement, awaitLineText("closed"))
        } else {
            val nobody = word(2, 0)
            assertTrue(socket.get()!!.send(nobody))
            assertEquals(replacement, awaitLineText(nobody))
        }
        // Both frames reached the native inbox before the player's worker takes its turn.
        testScheduler.runCurrent()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertFalse("a valid word named another host", driver.peerPauseForUpdate())
    }

    internal fun awaitLineText(expected: String): JsonObject {
        val (body, line) = checkNotNull(lineTexts.poll(8, TimeUnit.SECONDS)) { "No line text reached the account worker" }
        assertEquals(expected, body)
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        return line
    }

    internal fun sawReceipt(permit: JsonObject): Boolean {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (true) {
            val event = writtenToCore.poll((limit - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                ?: return false
            if (event == permit) return true
        }
    }

    internal fun startReportPausedAfterWriting(): Pair<ReceiptGate, JsonObject> {
        val gate = ReceiptGate()
        judging = true
        uses.set(LiveUse(foreground = true, playing = true, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        // Wait for the ordinary quiet report's receipt so the held sink belongs to this act.
        checkNotNull(writtenToCore.poll(5, TimeUnit.SECONDS)) { "no quiet report receipt" }
        receiptGate.set(gate)
        driver.hostReport(report(77, sounding = true))
        assertEquals(77L, sound { it.long("act") == 77L }.second.long("act"))
        return gate to checkNotNull(gate.permits.poll(5, TimeUnit.SECONDS)) { "the write did not complete" }
    }

    internal fun report(act: Long, sounding: Boolean, leaving: Boolean = false) = buildJsonObject {
        put("act", act); put("sounding", sounding); put("holding", false); put("car", false)
        put("deliberate", false); put("leaving", leaving); put("started_at_ms", 1)
    }

    internal fun sound(match: (JsonObject) -> Boolean): Pair<Int, JsonObject> {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (System.nanoTime() < end) {
            val (line, frame) = frames.poll(200, TimeUnit.MILLISECONDS) ?: continue
            val sound = frame["sound"]?.jsonObject ?: continue
            if (match(sound)) return line to sound
        }
        error("No matching report reached the server")
    }

    internal fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()

    internal fun state(value: String) = runBlocking {
        withTimeout(8_000) { driver.liveStatus!!.first { it?.state == value } }
    }

    internal fun next() = wire.poll(EVENT_SECONDS, TimeUnit.SECONDS)

    internal fun begin(enabled: Boolean, oneHost: Boolean = false, watchResume: Boolean = false, link: PhoneLink? = null) {
        make(enabled, oneHost, watchResume, link)
        driver.press(buildJsonObject {
            put("sign_in", buildJsonObject {
                put("address", backend.address)
                put("email", "tester@example.org")
                put("password", "a made-up test password")
            })
        })
        runBlocking { withTimeout(8_000) { driver.appSession.first { it?.verified == true } } }
    }

    /** The app started again over the same saved sign-in (no sign-in pressed). */
    internal fun restart(enabled: Boolean = true) {
        driver.stop()
        make(enabled)
        runBlocking { withTimeout(8_000) { driver.appSession.first { it?.verified == true } } }
    }

    internal fun make(enabled: Boolean, oneHost: Boolean = false, watchResume: Boolean = false, link: PhoneLink? = null) {
        val box = object : SecretBox {
            override fun seal(plain: ByteArray): ByteArray {
                if (failKeep.get()) throw java.io.IOException("test keep failed")
                return plain
            }
            override fun open(sealed: ByteArray) = sealed
        }
        driver = Nexus(
            kept = NexusKept(File(root, "signin"), File(root, "device"), box),
            side = object : Nexus.Side {
                override fun handLogin(music: KeptMusic, account: KeptAccount?, generation: String) {}
                override fun notKept() {
                    if (!failKeep.get()) error("The fake sign-in could not be kept")
                    keepFailed.countDown()
                }
                override fun refused(count: String, generation: String) {}
                override fun musicForgotten(account: KeptAccount?, leaveOffline: Boolean) {}
                override fun inside(host: String): Boolean? = null
                override val permission: Boolean? = null
            },
            userAgent = "nexus-live-test",
            appVersion = "0.8.0",
            deviceName = "Test phone",
            offlineNow = { offlineMode },
            sharingUse = { sharingEnabled },
            liveUse = if (enabled) uses::get else null,
            elapsed = ::elapsed,
            phoneLink = link,
            oneHostLine = oneHost,
            beforeReportReceiptForTests = { event ->
                val permit = (event["host"] as? JsonObject)?.get("written")?.jsonObject?.get("permit")?.jsonObject
                if (permit != null) receiptGate.getAndSet(null)?.let { gate ->
                    gate.permits.add(permit)
                    check(gate.release.await(5, TimeUnit.SECONDS)) { "test did not release the completed receipt" }
                }
            },
            lineEventForTests = { event ->
                if ("upgraded" in event) upgradedToCore.incrementAndGet()
                (event["host"] as? JsonObject)?.get("written")?.jsonObject
                    ?.get("permit")?.jsonObject?.let(writtenToCore::add)
                if (manualWords) {
                    (event["text"] as? JsonObject)?.let { text ->
                        lineTexts.add((text.getValue("body") as JsonPrimitive).content to text.getValue("line").jsonObject)
                    }
                    (event["closed"] as? JsonObject)?.let { closed ->
                        lineTexts.add("closed" to closed.getValue("line").jsonObject)
                    }
                }
            },
            awake = if (watchResume) ({ elapsed() - asleep.get() }) else null,
            timersForTests = if (warp == 1L) null else { timer -> WarpedTimers(timer, warp) },
            afterHttpPreparedForTests = { path ->
                headerPark?.prepared(path)
                if (path == "/nexus/api/signout") signOutWriteRelease?.let { release ->
                    check(release.await(9, TimeUnit.SECONDS)) { "test did not release the sign-out tell" }
                }
                if (path == "/nexus/api/change-password") preparedPasswordWrite.getAndSet(null)?.let { parked ->
                    parked.countDown()
                    check(continuePasswordWrite.await(5, TimeUnit.SECONDS)) { "Test did not release the connected POST" }
                }
            },
            accountCallForTests = { call ->
                (call["waits_for"] as? JsonObject)?.let(askChecks::add)
                val event = (call["happened"] as? JsonObject)?.get("event") as? JsonObject
                if (event?.containsKey("transport_changed") == true) accountBoundaries.add("transport_changed")
                (event?.get("ask_cancelled") as? JsonObject)?.let(droppedAsks::add)
                (event?.get("answered") as? JsonObject)?.let { answer ->
                    val id = answer["ask"] as? JsonPrimitive
                    val status = answer.long("status")
                    if (id != null && status != null) answeredAsks.add(id to status)
                }
            },
        )
        driver.start()
    }

    internal class ReceiptGate {
        val permits = LinkedBlockingQueue<JsonObject>()
        val release = CountDownLatch(1)
    }

    internal companion object {
        /** The longest a wait for something that must come may last: a hang detector, not a
         *  measure. Five seconds ran out once with the machine loaded (P36). */
        const val EVENT_SECONDS = 30L

        fun word(n: Int, seen: Long) = """{"host":{"n":$n,"device":null,"act":null,"away":false,"car":false,"seen":$seen}}"""
        val DEN_PLACE = "02".repeat(16)
        const val READY = """{"ready":{"place":"01010101010101010101010101010101","places":[{"place":"01010101010101010101010101010101","device":1,"name":"Test phone","kind":"phone","speaks":[1,1]}],"revisions":{"record":0,"queue":0,"recent":0}}}"""
    }
}
