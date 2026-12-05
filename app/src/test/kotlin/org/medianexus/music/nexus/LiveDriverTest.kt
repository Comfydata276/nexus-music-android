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
    /** The upgrade is accepted, then closed before Ready. */
    @Volatile private var dropBeforeReady = false
    /** The whole server out: every call answered 503, the hello too. */
    @Volatile private var serverDown = false
    private val failNextHello = java.util.concurrent.atomic.AtomicBoolean()
    private val splitFailure = java.util.concurrent.atomic.AtomicInteger()
    private val failedHellos = LinkedBlockingQueue<Long>()
    private val failKeep = java.util.concurrent.atomic.AtomicBoolean()
    private val keepFailed = CountDownLatch(1)
    private val writtenToCore = LinkedBlockingQueue<JsonObject>()
    private val receiptGate = AtomicReference<ReceiptGate?>()
    @Volatile private var offlineMode = false
    private val refusedAt = java.util.concurrent.CopyOnWriteArrayList<Long>()
    /** One-host stand-in: a first word after Ready, and a word that has seen each report. */
    @Volatile private var judging = false
    @Volatile private var manualWords = false
    private val lineTexts = LinkedBlockingQueue<Pair<String, JsonObject>>()
    private val frames = LinkedBlockingQueue<Pair<Int, JsonObject>>()
    private val sockets = java.util.concurrent.atomic.AtomicInteger()
    private val askChecks = java.util.concurrent.ConcurrentLinkedQueue<JsonObject>()
    private val accountBoundaries = LinkedBlockingQueue<String>()
    private val droppedAsks = LinkedBlockingQueue<JsonObject>()
    private val answeredAsks = LinkedBlockingQueue<Pair<JsonPrimitive, Long>>()
    private val heldHello = AtomicReference<HeldHello?>()
    private val preparedPasswordWrite = AtomicReference<CountDownLatch?>()
    private val continuePasswordWrite = CountDownLatch(1)
    private val asleep = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var headerPark: HeaderPark? = null
    @Volatile private var signOutWriteRelease: CountDownLatch? = null
    @Volatile private var readyFrame = READY
    private val started = System.nanoTime()
    private fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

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
                "/nexus/api/live" -> if (refuseOpening) {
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

    @Test
    fun theOnlyAskGrantUsesTheActualSendTime() {
        begin(enabled = false)
        val grants = askChecks.toList()
        assertTrue(grants.size >= 2)
        assertTrue(grants.all { it.long("at_ms")?.let { at -> at in 0..elapsed() } == true })
        assertEquals(grants.size, grants.map { it["ask"] }.distinct().size)
    }

    @Test
    fun aRouteChangeWhileLinkingIsOffStillReachesTheAccountAsATransportBoundary() {
        begin(enabled = false)
        driver.liveRouteChanged()
        assertEquals("transport_changed", accountBoundaries.poll(3, TimeUnit.SECONDS))
    }

    @Test
    fun aRealResumeIsATransportBoundaryWhileTheAccountRemainsOpen() {
        begin(enabled = false, watchResume = true)
        driver.cameToFront()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull(accountBoundaries.poll(100, TimeUnit.MILLISECONDS))
        asleep.addAndGet(5_000)
        driver.cameToFront()
        assertEquals("transport_changed", accountBoundaries.poll(3, TimeUnit.SECONDS))
        driver.cameToFront()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull(accountBoundaries.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anAskDeniedAtTheTransportGateIsCancelledInCore() {
        begin(enabled = false)
        val before = backend.asked.toList()
        Nexus.beforeAsk = { offlineMode = true }
        try {
            driver.press(buildJsonObject {
                put("change_password", buildJsonObject {
                    put("current", "a made-up test password")
                    put("new", "Another made-up password")
                    put("again", "Another made-up password")
                })
            })
            val cancelled = droppedAsks.poll(5, TimeUnit.SECONDS)
            assertTrue("no ask_cancelled reached core", cancelled?.long("ask") != null)
            assertEquals(before, backend.asked.toList())
        } finally {
            Nexus.beforeAsk = null
        }
    }

    @Test
    fun offlineReductionDropsAPasswordPostParkedBeforeItsFirstWrite() {
        begin(enabled = false)
        val parked = CountDownLatch(1)
        preparedPasswordWrite.set(parked)
        try {
            pressPasswordChange()
            assertTrue("POST never reached the connected transport", parked.await(5, TimeUnit.SECONDS))
            offlineMode = true
            driver.offline(true)
            driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        } finally {
            continuePasswordWrite.countDown()
        }
        val dropped = droppedAsks.poll(5, TimeUnit.SECONDS)
        assertTrue("no ask_cancelled reached core", dropped?.long("ask") != null)
        assertTrue(backend.asked.none { it == "POST /nexus/api/change-password" })
    }

    @Test
    fun aParkedHttpHeaderWriteDoesNotDelayTheLiveNext() {
        val park = parkFirstPasswordWrite()
        readyFrame = READY.replace("}],", """},{"place":"$DEN_PLACE","device":2,"name":"Den","kind":"pc","speaks":[1,1]}],""")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val player = NextPlayer()
        val link = PhoneLink(scope, { true }, {}, { emptyMap() }, clock = ::elapsed,
            nativeTurn = { input, _ -> Core.nexusLink(JsonObject(input + ("player" to player.capture)), player) })
        try {
            uses.set(uses.get().copy(playing = true))
            begin(enabled = true, link = link)
            state("ready")
            assertEquals("opened", next())
            val brief = askDen(1, Json.parseToJsonElement("""{"t":"look","want":"brief","speaks":2}""").jsonObject)
            val before = checkNotNull(answerFor(brief, 5_000)) { "Den could not see the playing phone" }
            assertEquals(JsonPrimitive("North Arcade"), before["title"])
            pressPasswordChange()
            assertTrue("the first socket write did not park", park.entered.await(5, TimeUnit.SECONDS))
            val at = elapsed()
            val press = askDen(2, buildJsonObject {
                put("t", "do")
                put("do", "next")
                put("speaks", before.getValue("speaks"))
                put("at", before.getValue("at"))
                put("queue_number", before.getValue("queue_number"))
            })
            val answer = answerFor(press, 4_500)
            assertEquals("Next must answer while the HTTP writer is still parked", JsonPrimitive(true), answer?.get("changed"))
            assertEquals("South Arcade", player.title)
            assertEquals(1L, park.release.count)
            println("Next answered in ${elapsed() - at} ms with the HTTP writer parked.")
        } finally {
            park.release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun aSecondConnectionCanWriteForTheSameAccountWhileTheFirstIsParked() = runBlocking {
        val park = parkFirstPasswordWrite()
        begin(enabled = false)
        val scope = checkNotNull(driver.appSession.value).scope
        pressPasswordChange()
        try {
            assertTrue("the first socket write did not park", park.entered.await(5, TimeUnit.SECONDS))
            val at = elapsed()
            val second = async(Dispatchers.Default) {
                Core.nexusRequestsStatus(FeatureEndpoint(driver, scope), previous = null)
            }
            val result = withTimeout(4_500) { second.await() }
            assertEquals("the second request must succeed while the first is parked", JsonPrimitive("server"), result["decision"])
            assertTrue("the second request reached the server", "POST /nexus/api/requests" in backend.asked)
            println("The independent request finished in ${elapsed() - at} ms with the first writer parked.")
            assertEquals(1L, park.release.count)
            assertEquals(scope, driver.appSession.value?.scope)
            assertTrue("the held request has not yet reached the server",
                backend.asked.none { it == "POST /nexus/api/change-password" })
        } finally {
            park.release.countDown()
        }
    }

    @Test
    fun signingOutClosesAPasswordPostAlreadyAtItsFirstSocketWrite() = runBlocking {
        val park = parkFirstPasswordWrite()
        begin(enabled = false)
        pressPasswordChange()
        signOutDuringFirstWrite(park)
    }

    @Test
    fun signingOutClosesAnAppFeatureAlreadyAtItsFirstSocketWrite() = runBlocking {
        val park = parkFirstWrite("/nexus/api/requests")
        begin(enabled = false)
        val scope = checkNotNull(driver.appSession.value).scope
        val feature = async(Dispatchers.Default) {
            Core.nexusRequestsStatus(FeatureEndpoint(driver, scope), previous = null)
        }
        signOutDuringFirstWrite(park)
        val result = withTimeout(4_500) { feature.await() }
        assertFalse("the retired feature cannot return a server result", result["decision"] == JsonPrimitive("server"))
    }

    @Test
    fun signingOutLeavesAnAnonymousHelloOnItsSocket() = runBlocking {
        begin(enabled = false)
        driver.stop()
        askChecks.clear()
        answeredAsks.clear()
        val park = parkFirstWrite("/nexus/api/hello")
        val hold = HeldHello()
        heldHello.set(hold)
        val before = hellos()
        try {
            make(enabled = false)
            assertTrue("the saved account did not send a hello", park.entered.await(5, TimeUnit.SECONDS))
            val verify = checkNotNull(askChecks.poll()?.get("ask") as? JsonPrimitive)
            park.release.countDown()
            assertTrue("the server did not receive the hello", hold.entered.await(5, TimeUnit.SECONDS))
            assertFalse(hold.authenticated)
            withTimeout(4_500) { driver.appSession.first { it != null } }
            driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
            withTimeout(4_500) { driver.appSession.first { it == null } }
            assertEquals("retirement cancelled the anonymous hello socket", 1L, park.closed.count)
            hold.release.countDown()
            withTimeout(5_000) {
                while (answeredAsks.poll() != (verify to 200L)) {
                    kotlinx.coroutines.delay(5)
                }
            }
            withTimeout(5_000) {
                while ("POST /nexus/api/signout" !in backend.asked) kotlinx.coroutines.delay(5)
            }
            assertEquals("sign-out required one fresh verification", before + 2, hellos())
        } finally {
            park.release.countDown()
            hold.release.countDown()
        }
    }

    private suspend fun signOutDuringFirstWrite(park: HeaderPark) {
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

    private fun parkFirstPasswordWrite() = parkFirstWrite("/nexus/api/change-password")

    private fun parkFirstWrite(path: String) = HeaderPark(path).also {
        headerPark = it
        Nexus.socketsForTests = it
    }

    private fun pressPasswordChange() = driver.press(buildJsonObject {
        put("change_password", buildJsonObject {
            put("current", "a made-up test password")
            put("new", "Another made-up password")
            put("again", "Another made-up password")
        })
    })

    private fun askDen(number: Int, payload: JsonObject): String {
        val nonce = number.toString(16).padStart(2, '0').repeat(16)
        assertTrue(checkNotNull(socket.get()).send(
            """{"peer":{"from":"$DEN_PLACE","device":2,"kind":"ask","nonce":"$nonce","number":$number,"payload":$payload}}""",
        ))
        return nonce
    }

    private fun answerFor(nonce: String, withinMs: Long): JsonObject? {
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
    private class NextPlayer {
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
    private class HeaderPark(val path: String) : SocketFactory() {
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

    private class HeldHello {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var authenticated = false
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

    // ---- P35: a line whose first attempt fails before any Ready ---------------------------------
    // Core `cef1e09` (test8's) reopens a lost line by itself only once it has been Ready (its
    // retry series starts there: `live_line.rs` `lost`); C27 (`f47c1f0`) cures that in core.
    // These pin the cure on the phone: each failed on `cef1e09` (1 Dec, P35 report).

    /** After a sign-in: the first attempt refused (503); the server healthy again. */
    @Test
    fun aFirstAttemptRefusedIsTriedAgainOnceTheServerIsBack() {
        refuseOpening = true
        begin(enabled = true)
        assertEquals("refused", next())
        refuseOpening = false
        assertEquals("the line was never tried again (asked ${backend.asked.count { it == "GET /nexus/api/live" }} times)", "opened", wire.poll(75, TimeUnit.SECONDS))
    }

    /** After a sign-in: accepted, then closed before Ready. */
    @Test
    fun aFirstAttemptDroppedBeforeReadyIsTriedAgain() {
        dropBeforeReady = true
        begin(enabled = true)
        assertEquals("opened", next())
        assertEquals("closed", next())
        dropBeforeReady = false
        assertEquals("opened", wire.poll(75, TimeUnit.SECONDS))
        state("ready")
    }

    /** After a sign-in: accepted, and no Ready (core gives up at its deadline). */
    @Test
    fun aFirstAttemptWithNoReadyIsTriedAgain() {
        sendReady = false
        begin(enabled = true)
        assertEquals("opened", next())
        sendReady = true
        assertEquals("closed", wire.poll(30, TimeUnit.SECONDS))
        assertEquals("opened", wire.poll(75, TimeUnit.SECONDS))
        state("ready")
    }

    /** The app started with a saved sign-in while the server refuses the line. */
    @Test
    fun anAppStartWithTheServerRefusingTriesAgainOnceItIsBack() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        refuseOpening = true
        restart()
        assertEquals("closed", wire.poll(10, TimeUnit.SECONDS))
        assertEquals("refused", wire.poll(10, TimeUnit.SECONDS))
        refuseOpening = false
        assertEquals("opened", wire.poll(75, TimeUnit.SECONDS))
    }

    /** Signed out and in again (the account had a line before) while the server refuses it. */
    @Test
    fun aSignInAgainWithTheServerRefusingTriesAgainOnceItIsBack() = runBlocking {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        withTimeout(8_000) { driver.appSession.first { it == null } }
        refuseOpening = true
        driver.press(buildJsonObject {
            put("sign_in", buildJsonObject {
                put("address", backend.address)
                put("email", "tester@example.org")
                put("password", "a made-up test password")
            })
        })
        withTimeout(8_000) { driver.appSession.first { it?.verified == true } }
        var seen = wire.poll(15, TimeUnit.SECONDS)
        while (seen == "closed") seen = wire.poll(15, TimeUnit.SECONDS)
        assertEquals("refused", seen)
        refuseOpening = false
        assertEquals("opened", wire.poll(75, TimeUnit.SECONDS))
    }

    /** The app started with a saved sign-in while the whole server is out (its hello too); the
     *  server back. */
    @Test
    fun anAppStartWithTheWholeServerOutOpensOnceItIsBack() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        make(enabled = true)
        Thread.sleep(5_000)
        val triedWhileOut = wire.count { it == "refused" }
        wire.clear()
        serverDown = false
        val opened = wire.poll(75, TimeUnit.SECONDS)
        assertEquals("the line opened once the server was back (tried while out: $triedWhileOut; session ${driver.appSession.value}; " +
            "line ${driver.liveStatus?.value}; asked since: ${backend.asked.takeLast(6)})", "opened", opened)
        // Verified: the library's series stops (no hello asked again by it).
        val hellos = hellos()
        Thread.sleep(20_000)
        assertEquals("no re-check once verified", hellos, hellos())
    }

    private fun hellos() = backend.asked.count { it == "GET /nexus/api/hello" }

    @Test
    fun aHealthyLiveRouteWaitsForHelloAndRecoversByItself() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        val from = backend.asked.size
        val closedAt = elapsed()
        splitFailure.set(2)
        assertTrue(socket.get()!!.close(1001, "fixture lost the socket"))
        val first = failedHellos.poll(8, TimeUnit.SECONDS) ?: error("loss did not ask hello")
        val second = failedHellos.poll(8, TimeUnit.SECONDS) ?: error("first failed hello did not back off and retry")
        assertTrue(second - first >= 1_000)
        val waiting = backend.asked.drop(from)
        assertEquals(listOf("GET /nexus/api/hello", "GET /nexus/api/hello"), waiting)
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (wire.poll((limit - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) != "opened") {
            assertTrue("the healthy live route did not reopen", System.nanoTime() < limit)
        }
        state("ready")
        val asked = backend.asked.drop(from)
        assertEquals(listOf("GET /nexus/api/hello", "GET /nexus/api/hello", "GET /nexus/api/hello", "GET /nexus/api/live"), asked.take(4))
        println("Split failure: first hello after ${first - closedAt} ms, retry after ${second - first} ms, Ready after ${elapsed() - closedAt} ms")
    }

    @Test
    fun withoutALiveDriverTheAccountStillWakesToVerifyItsSavedSignIn() = runBlocking {
        begin(enabled = false)
        driver.stop()
        failNextHello.set(true)
        val before = hellos()
        make(enabled = false)
        withTimeout(20_000) { driver.appSession.first { it?.verified == true } }
        assertTrue("the account retried its hello", hellos() >= before + 2)
        assertEquals(0, backend.asked.count { it == "GET /nexus/api/live" })
    }

    /** P39 (core C29/C32 pinned): signed in, unverified, linking on, and no connection at all
     *  (none is ever opened while unverified). The library's own series asks the hello again
     *  at its due times: the driver wakes the line at core's `next_ms` though there is no
     *  socket (C34's "what the phone must show"). With the app's own loop gone, nothing else
     *  asks. */
    @Test
    fun withNoConnectionTheLibrarysSeriesStillAsksTheServer() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        val livesBefore = backend.asked.count { it == "GET /nexus/api/live" }
        make(enabled = true)
        // The start's own hello, then the series' quick phase (each within 15 s of the last).
        val first = run { Thread.sleep(3_000); hellos() }
        // (Core C34: "checking" while the series' check is out or within 15 s, so through
        // the quick phase.)
        val checking = (1..6).map { Thread.sleep(5_000); driver.appSession.value?.checking }
        assertTrue("checking through the quick phase: $checking", checking.all { it == true })
        Thread.sleep(3_000)
        val again = hellos() - first
        assertTrue("the series asked again with no connection: $again in 33 s (session ${driver.appSession.value}; asked ${backend.asked.takeLast(6)})", again >= 2)
        assertEquals("no connection was ever opened while unverified", livesBefore, backend.asked.count { it == "GET /nexus/api/live" })
        assertEquals("the app told core nothing of its own", 0, driver.rechecksTold.get())
    }

    /** Started with the server out and Offline on: nothing is asked of the server, however
     *  long; the session waits. */
    @Test
    fun anUnverifiedStartInOfflineAsksNothing() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        offlineMode = true
        driver.stop()
        make(enabled = true)
        val asked = backend.asked.size
        Thread.sleep(12_000)
        assertEquals("nothing asked in Offline: ${backend.asked.drop(asked)}", asked, backend.asked.size)
        assertEquals("core never told to look again in Offline", 0, driver.rechecksTold.get())
    }

    /** Unverified (started with the server out): a sign-out stops the re-checks. */
    @Test
    fun aSignOutStopsTheRechecks() = runBlocking {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        make(enabled = true)
        // (The library's series asks again within 15 s of its start's hello.)
        val start = hellos()
        withTimeout(20_000) { while (hellos() <= start) kotlinx.coroutines.delay(50) }
        driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        withTimeout(10_000) { driver.appSession.first { it == null } }
        // (A hello already on its way when the session ended is counted on arrival.)
        kotlinx.coroutines.delay(1_000)
        val asked = hellos()
        kotlinx.coroutines.delay(20_000)
        assertEquals("no re-check after the sign-out", asked, hellos())
    }

    /** Unverified: coming to the front asks at once (core's fresh series), between the
     *  library's own re-checks. */
    @Test
    fun comingToTheFrontAsksAtOnce() = runBlocking {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        make(enabled = true)
        // Coming to the front is the person waiting (core C32): told to core as that press. (That
        // it asks at once, where the series alone could not, is shown in the long phase:
        // `inTheLongPhaseCheckingFollowsTheSeriesAndThePersonsPressAsksAtOnce`.)
        val start = hellos()
        withTimeout(20_000) { while (hellos() <= start) kotlinx.coroutines.delay(20) }
        val before = hellos()
        driver.cameToFront()
        withTimeout(2_000) { while (driver.waitingTold.get() < 1) kotlinx.coroutines.delay(20) }
        withTimeout(16_000) { while (hellos() <= before) kotlinx.coroutines.delay(20) }
        assertEquals(1, driver.rechecksTold.get())
        // Verified, signed out or Offline: coming to the front says nothing.
    }

    /**
     * Review of P39, LATER 2 and 3, and M3, in the series' long phase (after its first two
     * minutes): after a failed check `checking` turns false, and true again 15 s before the next
     * check, at a wake the driver made (no hello between); each flip alone is published as a
     * session; 16 s after a failure (past the press's 15 s limit) with `checking` still false, no
     * check is due within 15 s, so a hello within 3 s of the app coming to the front is the
     * person's press, not the series (a bound the series alone cannot meet); and a flip of
     * `checking` alone
     * does not change the sharing session (nothing keyed on it runs again).
     */
    @Test
    fun inTheLongPhaseCheckingFollowsTheSeriesAndThePersonsPressAsksAtOnce() = runBlocking {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        make(enabled = true)
        val sessions = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, AppSession?>>()
        val sharing = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, Any?>>()
        val watching = listOf(
            launch(Dispatchers.Default) { driver.appSession.collect { sessions += elapsed() to it } },
            launch(Dispatchers.Default) { driver.sharingSession.collect { sharing += elapsed() to it } },
        )
        try {
            // The quick phase ends after two minutes: then a failure leaves `checking` false.
            withTimeout(200_000) { driver.appSession.first { it != null && !it.verified && !it.checking && elapsed() > 100_000 } }
            val falseAt = elapsed()
            val hellosThen = hellos()
            // True again before the next check, with no hello between: the driver's wake.
            withTimeout(330_000) { driver.appSession.first { it?.checking == true } }
            val trueAt = elapsed()
            assertEquals("no hello between the flips (the flip to true came at a wake, not an answer)", hellosThen, hellos())
            withTimeout(20_000) { while (hellos() <= hellosThen) kotlinx.coroutines.delay(20) }
            val checkedAt = elapsed()
            assertTrue("true ${checkedAt - trueAt} ms before the check (C34: 15 s)", checkedAt - trueAt in 12_000..17_000)
            assertTrue("false for ${trueAt - falseAt} ms first", trueAt - falseAt > 5_000)
            // That check fails: false again, and no check due within 15 s.
            // The press asks only if nothing was asked in the last 15 s (C32), so it is made 16 s
            // after a failure, while `checking` is still false: by C34 no check is then due
            // within 15 s, so a hello within 3 s is the press's. (After a 30 s gap's failure
            // `checking` is true again at 15 s: that one is passed over for the next.)
            var before: Int
            do {
                withTimeout(250_000) { driver.appSession.first { it != null && !it.checking } }
                before = hellos()
                kotlinx.coroutines.delay(16_000)
            } while (driver.appSession.value?.checking != false || hellos() != before)
            val pressedAt = elapsed()
            driver.cameToFront()
            withTimeout(3_000) { while (hellos() <= before) kotlinx.coroutines.delay(20) }
            assertTrue("the person's press asked within 3 s (${elapsed() - pressedAt} ms)", elapsed() - pressedAt < 3_000)
            // Each flip was published alone: two sessions in a row that differ only in `checking`.
            val seen = sessions.map { it.second }.filterNotNull()
            assertTrue("a flip of checking alone is published: $seen", seen.zipWithNext().any { (a, b) -> a.checking != b.checking && a.copy(checking = b.checking) == b })
            // The sharing session did not change across the flips.
            val sharingSinceFalse = sharing.filter { it.first >= falseAt }.map { it.second }.distinct()
            assertTrue("the sharing session changed with checking: $sharingSinceFalse", sharingSinceFalse.size <= 1)
        } finally {
            watching.forEach { it.cancel() }
        }
    }

    /** The control: a line that was Ready and drops (the server restarting) is tried again by
     *  core's own back-off today (C25), within a few seconds. */
    @Test
    fun aLineThatWasReadyAndDropsIsTriedAgainWithinSeconds() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        Thread.sleep(6_000)
        checkNotNull(socket.get()).close(1012, "restarting")
        assertEquals("closed", next())
        assertEquals("opened", wire.poll(15, TimeUnit.SECONDS))
    }

    @Test
    fun replacingAnAvailableRouteAfterARefusalDoesNotRequestAnotherTicket() {
        refuseOpening = true
        uses.updateAndGet { it.copy(route = 1) }
        begin(enabled = true)
        assertEquals("refused", next())
        // (C27: a refused first attempt is asked for again on the back-off: "reopening".)
        state("reopening")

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
            assertEquals(setOf("configure"), delivered.poll(EVENT_SECONDS, TimeUnit.SECONDS)?.keys)
            val upgraded = deferred.poll(EVENT_SECONDS, TimeUnit.SECONDS)!!
            assertNull(delivered.poll(100, TimeUnit.MILLISECONDS))
            worker.submit(upgraded).get(5, TimeUnit.SECONDS)
            assertEquals(setOf("upgraded"), delivered.poll(EVENT_SECONDS, TimeUnit.SECONDS)?.keys)
            val ready = deferred.poll(EVENT_SECONDS, TimeUnit.SECONDS)!!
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

    /** P44 (C37's review: the driver's own backstop). A wake core leaves due at the very step
     *  that produced it is driven once at once; left due again, it is held back 250 ms each
     *  time and counted, never a spin on core's lock. Before, each was driven again at once. */
    @Test
    fun aWakeCoreLeavesDueAtItsOwnStepIsDrivenOnceAtOnceThenHeldBack() {
        val worker = ScheduledThreadPoolExecutor(1)
        val ticks = java.util.concurrent.atomic.AtomicInteger()
        val held = java.util.concurrent.atomic.AtomicInteger()
        val clock = { System.nanoTime() / 1_000_000 }
        lateinit var live: LiveDriver
        live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") }, now = clock,
            whenReadable = { it() }, grant = { null }, heldBack = { held.incrementAndGet() },
            event = { event ->
                // Core, each step, leaves its wake due at that very step.
                if ("tick" in event) {
                    ticks.incrementAndGet()
                    val at = clock()
                    live.apply(live.receive(buildJsonObject { put("next_ms", at) }, at))
                }
            },
        )
        try {
            worker.submit {
                live.configure(AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true), null)
                val at = clock()
                live.apply(live.receive(buildJsonObject { put("next_ms", at - 1_000) }, at))
            }.get(5, TimeUnit.SECONDS)
            Thread.sleep(1_100)
            val driven = ticks.get()
            assertTrue("driven at once, then about every 250 ms: $driven in 1.1 s, not a spin", driven in 3..7)
            assertTrue("each held back is counted (${held.get()})", held.get() in driven - 2..driven)
            // Ahead of its step again: when due, and the backstop lets go.
            worker.submit {
                val at = clock()
                live.apply(live.receive(buildJsonObject { put("next_ms", at + 60_000) }, at))
            }.get(5, TimeUnit.SECONDS)
            val before = ticks.get()
            Thread.sleep(400)
            assertEquals(before, ticks.get())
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

    @Test
    fun oneHostConfiguresWithItsReportAndThePausedPhonesOneDeadline() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        val session = AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true)
        var now = 100_000L
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") },
            now = { now }, whenReadable = { it() }, event = { events.add(it) }, grant = { null }, oneHost = true,
        )
        fun configured() = events.removeFirst().getValue("host").jsonObject.getValue("configure").jsonObject
        try {
            // The removed preference is not consulted: a phone whose saved default is false still links.
            uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
            live.configure(session, null)
            val first = configured()
            assertEquals("18446744073709551615", first.getValue("eligible_until_ms").toString())
            assertFalse("steering" in first)
            assertEquals(JsonNull, first.getValue("report").jsonObject.getValue("act"))

            // Paused and not in front: the one deadline, thirty seconds after it went quiet.
            uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = now - 1_000, oneHost = true))
            live.configure(session, null)
            assertEquals(JsonPrimitive(now - 1_000 + LiveUse.PAUSED_LINE_MILLIS), configured().getValue("eligible_until_ms"))

            // Every state the link hands over goes to the line as it is.
            val report = buildJsonObject {
                put("act", 77); put("sounding", true); put("holding", false); put("car", false)
                put("deliberate", false); put("leaving", false); put("started_at_ms", 90_000)
            }
            live.report(report)
            val sent = events.removeFirst().getValue("host").jsonObject.getValue("report").jsonObject
            assertEquals(session.scope.wire, sent.getValue("scope"))
            assertEquals(report, sent.getValue("report"))

            // Past the deadline the line is not wanted, and a new configuration carries the latest report.
            now += LiveUse.PAUSED_LINE_MILLIS
            uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
            live.configure(session, null)
            assertEquals(report, configured().getValue("report"))
            uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = now - LiveUse.PAUSED_LINE_MILLIS, oneHost = true))
            live.configure(session, null)
            assertEquals(JsonNull, configured().getValue("eligible_until_ms"))
        } finally {
            live.stop()
            worker.shutdownNow()
        }
    }

    @Test
    fun nineSecondRepeatsOnlyBuyTimeForTheirOwnReply() {
        ReplyWire(backend).use { rig ->
            rig.open()
            rig.pause()
            val pausedAt = rig.now
            rig.now = pausedAt + 9_000
            rig.noOp()
            assertEquals(JsonPrimitive(pausedAt + 11_000), rig.deadline())
            for (seconds in listOf(18L, 27L, 36L)) {
                rig.now = pausedAt + seconds * 1_000
                rig.noOp()
                rig.configure()
                assertEquals(JsonNull, rig.deadline())
            }
        }
    }

    /** C49, the deadline hand-off: an Ask granted with `write_by_ms` before that deadline is
     *  written as granted, and the line stays. */
    @Test
    fun anAskGrantedBeforeItsDeadlineIsWrittenUnchanged() {
        ReplyWire(backend).use { rig ->
            rig.open()
            rig.writeByMs = rig.now + 1_000
            rig.sendReply()
            assertEquals(rig.answer, rig.heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))
            assertNull(rig.closed.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** An Ask whose deadline passes between its grant and the write (the writer stalled) is
     *  dropped, never written late; nothing of it reached the socket, so the line stays and the
     *  next frame is written alone. */
    @Test
    fun anAskWhoseDeadlinePassesBeforeTheWriteStartsIsDroppedNotSentLate() {
        ReplyWire(backend).use { rig ->
            rig.open()
            rig.writeByMs = rig.now + 50
            rig.granted = { rig.now += 100 }
            rig.sendReply()
            assertNull("an expired Ask was written", rig.heard.poll(1, TimeUnit.SECONDS))
            assertNull(rig.closed.poll(100, TimeUnit.MILLISECONDS))
            rig.writeByMs = null
            rig.granted = {}
            rig.sendReply()
            assertEquals(rig.answer, rig.heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))
            assertNull("the dropped Ask came later", rig.heard.poll(500, TimeUnit.MILLISECONDS))
        }
    }

    /** An Ask whose write has started but is not finished by its deadline retires the partly
     *  written frame with the line. */
    @Test
    fun anAskStillBeingWrittenAtItsDeadlineRetiresTheLine() {
        val blocked = OneHostRecoveryTest.BlockedWire()
        ReplyWire(backend, wire = blocked::wrap).use { rig ->
            rig.open()
            blocked.arm.set(true)
            rig.writeByMs = rig.now + 300
            rig.sendReply()
            assertTrue("the Ask did not reach the socket", blocked.entered.await(5, TimeUnit.SECONDS))
            assertEquals(rig.line, rig.closed.poll(5, TimeUnit.SECONDS))
            assertNull(rig.heard.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** P64 read round, ruling 1: the account worker parked on a durable save cannot postpone
     *  an Ask's deadline. The socket is held past the deadline while the worker stays parked;
     *  the writer's own timer cancels the socket at the deadline, so when the socket is let go
     *  nothing of the late Ask reaches the relay, and the line is retired. */
    @Test
    fun anAccountWorkerParkedOnASaveCannotPostponeAnAsksDeadline() {
        val late = LateWire()
        ReplyWire(backend, wire = late::wrap).use { rig ->
            rig.open()
            late.arm.set(true)
            rig.writeByMs = rig.now + 1_500
            rig.sendReply()
            // The worker is parked only once the Ask is in the socket: its grant is checked on
            // the worker first, so parking sooner could hold the Ask back before any write
            // (a race the gates once lost). Its deadline is armed by then and falls inside the park.
            assertTrue("the Ask did not reach the socket", late.entered.await(5, TimeUnit.SECONDS))
            val save = rig.parkWorker()
            try {
                assertTrue("the deadline waited for the parked account worker",
                    late.cancelled.await(5, TimeUnit.SECONDS))
                late.release.countDown()
                assertNull("a late Ask reached the relay", rig.heard.poll(500, TimeUnit.MILLISECONDS))
            } finally {
                save.countDown()
            }
            assertEquals(rig.line, rig.closed.poll(5, TimeUnit.SECONDS))
            assertNull(rig.heard.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** A write that comes back from the socket after its deadline (the timer had not yet run)
     *  is the cancelled attempt, never Written: the line is retired. */
    @Test
    fun anAskWhoseWriteReturnsAfterItsDeadlineIsNotTakenAsWritten() {
        val late = LateWire()
        ReplyWire(backend, wire = late::wrap).use { rig ->
            rig.open()
            late.arm.set(true)
            val by = rig.now + 60_000
            rig.writeByMs = by
            rig.sendReply()
            assertTrue("the Ask did not reach the socket", late.entered.await(5, TimeUnit.SECONDS))
            rig.now = by + 1
            late.release.countDown()
            assertEquals("a write past its deadline was taken as written", rig.line, rig.closed.poll(5, TimeUnit.SECONDS))
        }
    }

    /** A socket whose next armed write waits until it is let go, or fails if it is cancelled first. */
    internal class LateWire {
        val arm = java.util.concurrent.atomic.AtomicBoolean()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)

        fun wrap(real: okio.Socket): okio.Socket = object : okio.Socket by real {
            override val sink = object : okio.ForwardingSink(real.sink) {
                override fun write(source: okio.Buffer, byteCount: Long) {
                    if (arm.compareAndSet(true, false)) {
                        entered.countDown()
                        while (!release.await(10, TimeUnit.MILLISECONDS)) {
                            if (cancelled.count == 0L) throw java.io.IOException("cancelled while held")
                        }
                        if (cancelled.count == 0L) throw java.io.IOException("cancelled while held")
                    }
                    super.write(source, byteCount)
                }
            }

            override fun cancel() {
                try { real.cancel() } finally { cancelled.countDown() }
            }
        }
    }

    @Test
    fun thePeerPauseNeedsEveryConditionOfItsOwnLine() {
        for (bits in 0 until 128) {
            fun set(bit: Int) = bits and (1 shl bit) != 0
            assertEquals("conditions $bits", bits == 63, keepSteeredPause(
                peerPaused = set(0), serviceForeground = set(1), sameLine = set(2),
                sameSession = set(3), linked = set(4), online = set(5), inCall = set(6),
            ))
        }
    }

    @Test
    fun aPeerPauseOutlivesTheReplyHoldAndEndsAtTheServiceExit() {
        ReplyWire(backend).use { rig ->
            rig.open()
            val foreground = java.util.concurrent.atomic.AtomicBoolean(true)
            rig.pause(serviceForeground = foreground::get)
            assertTrue(rig.live.canStartSteeredPause(rig.line))
            rig.now += 60_000
            rig.configure()
            assertEquals("18446744073709551615", rig.deadline().toString())
            rig.sendReply()
            assertEquals(rig.answer, rig.heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))

            foreground.set(false)
            assertEquals(true, rig.serviceChecks.poll(EVENT_SECONDS, TimeUnit.SECONDS))
            assertEquals(JsonNull, rig.deadline())
            assertEquals(rig.line, rig.closed.poll(EVENT_SECONDS, TimeUnit.SECONDS))
            assertFalse(rig.live.canStartSteeredPause(rig.line))
            foreground.set(true)
            assertFalse(rig.live.canStartSteeredPause(rig.line))
        }
    }

    @Test
    fun aPauseDuringAnExistingCallOnlyKeepsItsReply() {
        ReplyWire(backend).use { rig ->
            rig.open()
            // Communication mode is already active. It did not take playback focus,
            // and its callback had no existing hold to clear.
            val call = java.util.concurrent.atomic.AtomicBoolean(true)
            rig.pause(serviceForeground = { true }, inCall = call::get)
            rig.sendReply()
            assertEquals(rig.answer, rig.heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))
            assertEquals(JsonPrimitive(rig.now + 10_000), rig.deadline())
            assertFalse(rig.live.canStartSteeredPause(rig.line))

            call.set(false)
            rig.now += 15_000
            rig.configure()
            assertEquals(JsonNull, rig.deadline())
            assertFalse(rig.live.canStartSteeredPause(rig.line))
        }
    }

    @Test
    fun aCallThatStartsAfterPauseEndsTheHoldWithoutRearmingIt() {
        ReplyWire(backend).use { rig ->
            rig.open()
            val call = java.util.concurrent.atomic.AtomicBoolean(false)
            rig.pause(serviceForeground = { true }, inCall = call::get)
            assertTrue(rig.live.canStartSteeredPause(rig.line))

            call.set(true)
            assertFalse(rig.live.canStartSteeredPause(rig.line))
            call.set(false)
            rig.now += 15_000
            rig.configure()
            assertEquals(JsonNull, rig.deadline())
            assertFalse(rig.live.canStartSteeredPause(rig.line))
        }
    }

    @Test
    fun aLocalActionAndAnOldLineEachDiscardThePeerPause() {
        ReplyWire(backend).use { rig ->
            rig.open()
            rig.pause { true }
            val oldLine = rig.line
            rig.now += 60_000
            assertTrue(rig.live.forgetSteeredPause())
            rig.configure()
            assertEquals(JsonNull, rig.deadline())

            rig.playing(true)
            rig.pause { true }
            rig.open(2)
            assertFalse(rig.live.canStartSteeredPause(oldLine))
            assertFalse(rig.live.canStartSteeredPause(rig.line))
            rig.pause { true }
            rig.configure(generation = 2)
            assertFalse(rig.live.canStartSteeredPause(rig.line))
        }
    }

    @Test
    fun frequentCommandsHitTheCapAndALocalPauseDoesNotArmTheNextLine() {
        ReplyWire(backend).use { rig ->
            rig.open()
            rig.pause()
            val pausedAt = rig.now
            for (seconds in 9L..29L) {
                rig.now = pausedAt + seconds * 1_000
                rig.noOp()
                assertEquals(JsonPrimitive(pausedAt + minOf(seconds + 2, 30) * 1_000), rig.deadline())
            }
            rig.now = pausedAt + 30_000
            rig.noOp()
            rig.configure()
            assertEquals(JsonNull, rig.deadline())

            val retired = rig.line
            rig.playing(true)
            rig.open(2)
            rig.live.withSteeredReply(retired, rig::configure) { rig.playing(false); 1 }
            rig.configure()
            assertEquals(JsonNull, rig.deadline())

            rig.playing(true)
            rig.pause()
            rig.now += 9_000
            rig.live.withSteeredReply(rig.line, rig::configure) { rig.playing(true); 1 }
            assertEquals("18446744073709551615", rig.deadline().toString())
            rig.pause()
            assertEquals(JsonPrimitive(rig.now + 10_000), rig.deadline())
            rig.configure(generation = 2)
            assertEquals(JsonNull, rig.deadline())
        }
    }

    @Test
    fun aOneHostPeerPauseKeepsItsLineAndDefersInstallationUntilTheServiceLeaves() {
        ReplyWire(backend, oneHost = true).use { rig ->
            val foreground = java.util.concurrent.atomic.AtomicBoolean(true)
            rig.open()
            rig.pause(serviceForeground = foreground::get)
            rig.now += 65_000
            rig.configure()

            assertTrue(rig.live.canStartSteeredPause(rig.line))
            assertTrue(rig.live.peerPauseForUpdate())
            assertEquals("18446744073709551615", rig.deadline().toString())
            rig.sendReply()
            assertEquals(rig.answer, rig.heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))

            foreground.set(false)
            assertTrue(rig.serviceChecks.poll(EVENT_SECONDS, TimeUnit.SECONDS) == true)
            assertFalse(rig.live.canStartSteeredPause(rig.line))
            assertFalse(rig.live.peerPauseForUpdate())
            assertTrue(rig.deadline().toString().toLong() in (rig.now + 1)..(rig.now + 3_000))

            foreground.set(true)
            assertFalse(rig.live.canStartSteeredPause(rig.line))
        }
    }

    @Test
    fun aLockedPeerPausedHostCanOpenASecondLineAfterTheOrdinaryDeadline() {
        ReplyWire(backend, oneHost = true).use { rig ->
            rig.open()
            rig.pause { true }
            val first = rig.line
            rig.now += 65_000
            rig.live.cancelSocket()
            assertEquals(first, rig.closed.poll(EVENT_SECONDS, TimeUnit.SECONDS))
            rig.configure()

            assertEquals("18446744073709551615", rig.deadline().toString())
            assertTrue(rig.live.peerPauseForUpdate())
            rig.open(2, startPlaying = false)
            assertTrue(rig.live.canStartHostPause())
            assertTrue(rig.live.canStartSteeredPause(rig.line))
            assertFalse(rig.live.canStartSteeredPause(first))
        }
    }

    @Test
    fun aPeerPausedHostsServiceDestructionWritesLeavingBeforeClosing() {
        judging = true
        uses.set(LiveUse(foreground = false, playing = true, steering = true, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        driver.hostReport(report(77, sounding = true))
        sound { it.long("act") == 77L }
        val line = checkNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS)).getValue("line").jsonObject

        uses.set(uses.get().copy(playing = false, quietSince = elapsed()))
        driver.peerPaused(line, { true }, { false })
        driver.hostReport(report(77, sounding = false))
        sound { it.long("act") == 77L && it["sounding"] == JsonPrimitive(false) }
        uses.set(uses.get().copy(quietSince = elapsed() - 65_000))
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertTrue(driver.canStartHostPause())

        // PlaybackService.onDestroy ends the hold through this call, before the watcher runs.
        driver.forgetSteeredPause(serviceEnding = true)
        val leaving = sound { it["leaving"] == JsonPrimitive(true) }
        assertEquals(1, leaving.first)
        assertEquals("closed", next())
    }


    @Test
    fun aRivalHostEndsTheExtraAllowanceAndLeavesTheOrdinaryPausedDeadline() {
        ReplyWire(backend, oneHost = true).use { rig ->
            rig.open()
            rig.pause { true }
            val pausedAt = rig.now
            rig.now += 22_000

            rig.live.hostNamedElsewhere(1uL)
            rig.configure()
            assertFalse(rig.live.canStartHostPause())
            assertFalse(rig.live.peerPauseForUpdate())
            assertEquals(JsonPrimitive(pausedAt + LiveUse.PAUSED_LINE_MILLIS), rig.deadline())
            rig.sendReply()
            assertEquals(rig.answer, rig.heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))
        }
    }

    @Test
    fun aRivalWordEndsThePauseEvenWhenNobodyFollowsItInTheSameDrain() = rivalWordEndsPause(cancel = false)

    @Test
    fun aRivalWordEndsThePauseEvenWhenCancelFollowsItInTheSameDrain() = rivalWordEndsPause(cancel = true)

    private fun rivalWordEndsPause(cancel: Boolean) = runTest {
        manualWords = true
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() }, clock = ::elapsed,
            dispatcher = StandardTestDispatcher(testScheduler), oneHost = true)
        uses.set(LiveUse(foreground = false, playing = true, steering = true, oneHost = true))
        begin(enabled = true, oneHost = true, link = link)
        assertEquals("opened", next())
        val original = awaitLineText(READY)
        testScheduler.runCurrent()

        uses.set(uses.get().copy(playing = false, quietSince = elapsed()))
        driver.peerPaused(original, { true }, { false })
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertTrue("the paused service initially keeps the allowance", driver.peerPauseForUpdate())
        uses.set(uses.get().copy(quietSince = elapsed() - 65_000))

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

    private fun awaitLineText(expected: String): JsonObject {
        val (body, line) = checkNotNull(lineTexts.poll(8, TimeUnit.SECONDS)) { "No line text reached the account worker" }
        assertEquals(expected, body)
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        return line
    }

    internal class ReplyWire(
        private val backend: BackendStandIn, private val oneHost: Boolean = false,
        wire: ((okio.Socket) -> okio.Socket)? = null,
    ) : AutoCloseable {
        private val uses = AtomicReference(LiveUse(foreground = false, playing = true, steering = true, oneHost = oneHost))
        private val worker = Executors.newSingleThreadScheduledExecutor()
        private val upgraded = LinkedBlockingQueue<JsonObject>()
        private val configured = AtomicReference<JsonObject>()
        val heard = LinkedBlockingQueue<String>()
        val closed = LinkedBlockingQueue<JsonObject>()
        val serviceChecks = LinkedBlockingQueue<Boolean>()
        val answer = """{"peer":{"to":"${"01".repeat(16)}","nonce":"${"02".repeat(16)}","kind":"answer","number":7,"payload":{"changed":true}}}"""
        @Volatile var now = 100_000L
        /** C49: the grant is an Ask's, with this write deadline beside its text. */
        @Volatile var writeByMs: Long? = null
        /** Runs on the writer once the grant is given, before the socket write. */
        @Volatile var granted: () -> Unit = {}
        var line = id(1)
            private set
        private val origin = backend.address.toHttpUrl()

        init {
            backend.answer = {
                MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) { heard.add(text) }
                }).build()
            }
        }

        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { OkHttpClient() }, now = { now },
            whenReadable = { it() },
            event = { event ->
                val configure = event["configure"] ?: event["host"]?.jsonObject?.get("configure")
                configure?.jsonObject?.let(configured::set)
                event["upgraded"]?.jsonObject?.get("line")?.jsonObject?.let(upgraded::add)
                event["closed"]?.jsonObject?.get("line")?.jsonObject?.let(closed::add)
            },
            grant = { permit ->
                if (permit["serial"] == JsonPrimitive(1)) Json.parseToJsonElement(
                    """{"upgrade":{"method":"GET","url":"wss://${origin.host}:${origin.port}/nexus/api/live","authorization":"Bearer ${"ab".repeat(32)}","headers":[["X-Nexus-Speaks","1,1"],["X-Nexus-Restore","0"]${if (oneHost) """,["X-Nexus-Host","1"]""" else ""}]}}""",
                ).jsonObject else buildJsonObject {
                    put("text", answer)
                    writeByMs?.let { put("write_by_ms", it) }
                }.also { granted() }
            },
            oneHost = oneHost,
            wireForTests = wire,
            pausedServiceExited = {
                configureHere(1)
                serviceChecks.add(true)
            },
        )

        private fun id(number: Int) = buildJsonObject {
            put("account_generation", 1)
            put("line_generation", number)
        }

        private fun effect(name: String, serial: Int) = buildJsonObject {
            put("effects", buildJsonArray { add(buildJsonObject {
                put(name, buildJsonObject { put("permit", buildJsonObject {
                    put("line", line)
                    put("serial", serial)
                }) })
            }) })
        }

        fun open(number: Int = 1, startPlaying: Boolean = true) {
            line = id(number)
            if (startPlaying) playing(true)
            configure()
            worker.submit { live.apply(live.receive(effect("open", 1))) }.get(5, TimeUnit.SECONDS)
            assertEquals(line, upgraded.poll(5, TimeUnit.SECONDS))
        }

        private fun configureHere(generation: Int) {
            live.configure(AppSession(AppScope(buildJsonObject { put("generation", generation) }), false, true), origin)
        }

        fun configure(generation: Int) {
            worker.submit { configureHere(generation) }.get(5, TimeUnit.SECONDS)
        }

        fun configure() = configure(generation = 1)

        fun sendReply() {
            worker.submit { live.apply(live.receive(effect("send", 2))) }.get(5, TimeUnit.SECONDS)
        }

        /** The account worker busy (a durable save) until the latch is let go. */
        fun parkWorker(): CountDownLatch {
            val save = CountDownLatch(1)
            val parked = CountDownLatch(1)
            worker.execute { parked.countDown(); save.await(10, TimeUnit.SECONDS) }
            check(parked.await(5, TimeUnit.SECONDS))
            return save
        }

        fun playing(playing: Boolean) {
            uses.set(LiveUse(foreground = false, playing = playing, steering = true, oneHost = oneHost,
                quietSince = now.takeIf { !playing && oneHost }))
        }

        fun pause(inCall: () -> Boolean = { false }, serviceForeground: (() -> Boolean)? = null) =
            live.withSteeredReply(line, ::configure) {
                playing(false)
                serviceForeground?.let { live.peerPaused(line, it, inCall) }
                1
            }

        fun noOp() = live.withSteeredReply(line, ::configure) { 2 }

        fun deadline() = configured.get().getValue("eligible_until_ms")

        override fun close() {
            worker.submit(live::stop).get(5, TimeUnit.SECONDS)
            worker.shutdownNow()
        }
    }

    @Test
    fun aLifeOnlyChangeKeepsTheHostReportAndAnotherAccountGetsTheQuietOne() {
        // Review of P34 round 2, MUST 2: a history deletion anywhere moves the account's life.
        // The same account's line keeps the activation it has reported; only another account
        // starts from the quiet report (as Windows' Driver::set_scope).
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        fun scope(account: String, life: Int) = AppSession(AppScope(buildJsonObject {
            put("generation", 1); put("account", account); put("session", "s-$account"); put("life", life)
        }), false, true)
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") },
            now = { 100_000L }, whenReadable = { it() }, event = { events.add(it) }, grant = { null }, oneHost = true,
        )
        fun configured() = events.removeLast().getValue("host").jsonObject.getValue("configure").jsonObject
        try {
            uses.set(LiveUse(foreground = true, playing = true, steering = false, oneHost = true))
            live.configure(scope("wren", 1), null)
            val report = buildJsonObject {
                put("act", 77); put("sounding", true); put("holding", false); put("car", false)
                put("deliberate", false); put("leaving", false); put("started_at_ms", 90_000)
            }
            live.report(report)
            live.configure(scope("wren", 2), null)
            assertEquals("the same account's report stands", report, configured().getValue("report"))
            live.configure(scope("gannet", 1), null)
            assertEquals(JsonNull, configured().getValue("report").jsonObject.getValue("act"))
        } finally {
            live.stop()
            worker.shutdownNow()
        }
    }

    @Test
    fun anAppThePersonClosedStaysOffTheLineUntilInFrontOrPlaying() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        val session = AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true)
        val now = 100_000L
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") },
            now = { now }, whenReadable = { it() }, event = { events.add(it) }, grant = { null }, oneHost = true,
        )
        fun until() = events.removeLast().getValue("host").jsonObject.getValue("configure").jsonObject.getValue("eligible_until_ms")
        try {
            uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = now - 1_000, oneHost = true))
            live.configure(session, null)
            assertEquals(JsonPrimitive(now - 1_000 + LiveUse.PAUSED_LINE_MILLIS), until())
            // Swiped away: the paused phone's thirty seconds are not used to come back.
            var done = false
            live.leaveNow(2_000, closing = true) { done = true }
            assertTrue(done)
            uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = now - 500, oneHost = true))
            live.configure(session, null)
            assertEquals(JsonNull, until())
            // Back in front: the line again.
            uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
            live.configure(session, null)
            assertEquals("18446744073709551615", until().toString())
        } finally {
            live.stop()
            worker.shutdownNow()
        }
    }

    @Test
    fun steerModeIgnoresReportsAndKeepsItsOrdinaryConfiguration() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        val session = AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true)
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") },
            now = { 0 }, whenReadable = { it() }, event = { events.add(it) }, grant = { null },
        )
        try {
            // A deadline handed to a steer driver is not used: today's eligibility exactly.
            uses.set(LiveUse(foreground = false, playing = false, steering = true, quietSince = 0, oneHost = false))
            live.configure(session, null)
            assertEquals(setOf("configure"), events.single().keys)
            assertEquals(JsonNull, events.single().getValue("configure").jsonObject.getValue("eligible_until_ms"))
            live.report(buildJsonObject { put("act", 1) })
            assertEquals(1, events.size)
        } finally {
            live.stop()
            worker.shutdownNow()
        }
    }

    @Test
    fun aCompletedReportReachesCoreAfterALaterKeepFails() {
        val (gate, permit) = startReportPausedAfterWriting()
        try {
            val normal = checkNotNull(backend.answer)
            backend.answer = { request ->
                if (request.url.encodedPath == "/nexus/api/change-password") {
                    val reply = Core.nexusStandIn(buildJsonObject {
                        put("kind", "password_changed")
                        put("backend", BackendStandIn.BACKEND_ID)
                    })
                    val oldChange = """"change":1"""
                    val newChange = """"change":2"""
                    val body = reply.bytes.decodeToString().replace(oldChange, newChange)
                    assertTrue(body.contains(newChange))
                    MockResponse.Builder().code(reply.status).body(body).build()
                } else normal(request)
            }
            failKeep.set(true)
            driver.press(buildJsonObject {
                put("change_password", buildJsonObject {
                    put("current", "a made-up test password")
                    put("new", "Another made-up password")
                    put("again", "Another made-up password")
                })
            })
            assertTrue("the account keep did not fail", keepFailed.await(5, TimeUnit.SECONDS))
            gate.release.countDown()
            assertTrue("the written permit was lost at the keep fence", sawReceipt(permit))
        } finally {
            gate.release.countDown()
        }
    }

    @Test
    fun aCompletedReportReachesCoreWhenStopComesBeforeItsReceipt() {
        val (gate, permit) = startReportPausedAfterWriting()
        val blocked = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        try {
            driver.workers.first().execute {
                blocked.countDown()
                unblock.await(5, TimeUnit.SECONDS)
            }
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            driver.stop()
            gate.release.countDown()
            unblock.countDown()
            assertTrue("the written permit was lost during teardown", sawReceipt(permit))
        } finally {
            gate.release.countDown()
            unblock.countDown()
        }
    }

    private fun sawReceipt(permit: JsonObject): Boolean {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (true) {
            val event = writtenToCore.poll((limit - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                ?: return false
            if (event == permit) return true
        }
    }

    private fun startReportPausedAfterWriting(): Pair<ReceiptGate, JsonObject> {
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

    @Test
    fun oneHostReportsEveryCompletedWriteWithItsExactPermit() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val delivered = LinkedBlockingQueue<JsonObject>()
        val heard = LinkedBlockingQueue<String>()
        val header = AtomicReference<String?>()
        backend.answer = { request ->
            header.set(request.headers["X-Nexus-Host"])
            MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    wire.add("opened")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    heard.add(text)
                }
            }).build()
        }
        val origin = backend.address.toHttpUrl()
        val id = Json.parseToJsonElement("""{"account_generation":1,"line_generation":1}""").jsonObject
        fun permit(serial: Int) = buildJsonObject { put("line", id); put("serial", serial) }
        var now = 1_000L
        val grants = LinkedBlockingQueue<JsonObject>()
        grants.add(Json.parseToJsonElement(
            """{"upgrade":{"method":"GET","url":"wss://${origin.host}:${origin.port}/nexus/api/live","authorization":"Bearer ${"ab".repeat(32)}","headers":[["X-Nexus-Speaks","1,1"],["X-Nexus-Restore","0"],["X-Nexus-Host","1"]]}}""",
        ).jsonObject)
        fun report(serial: Int, body: String, by: Long, terminal: Boolean) = buildJsonObject {
            put("report", buildJsonObject {
                put("body", body)
                put("write", buildJsonObject {
                    put("permit", permit(serial)); put("seq", serial)
                    put("report", JsonObject(emptyMap()))
                    put("write_by_ms", by)
                    put("close_by_ms", if (terminal) JsonPrimitive(by) else JsonNull)
                })
            })
        }
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { OkHttpClient() }, now = { now },
            whenReadable = { it() }, event = { delivered.add(it) }, grant = { grants.poll() }, oneHost = true,
        )
        fun send(serial: Int) = worker.submit {
            live.apply(live.receive(buildJsonObject {
                put("effects", buildJsonArray { add(buildJsonObject { put("send", buildJsonObject { put("permit", permit(serial)) }) }) })
            }))
        }.get(5, TimeUnit.SECONDS)
        fun handedBack(): Pair<String, JsonObject>? {
            while (true) {
                val event = delivered.poll(EVENT_SECONDS, TimeUnit.SECONDS) ?: return null
                val host = event["host"]?.jsonObject ?: continue
                val (kind, body) = host.entries.single()
                if (kind == "written" || kind == "not_written") return kind to body.jsonObject
            }
        }
        try {
            worker.submit {
                live.configure(AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true), origin)
                live.apply(live.receive(buildJsonObject {
                    put("effects", buildJsonArray { add(buildJsonObject { put("open", buildJsonObject { put("permit", permit(1)) }) }) })
                }))
            }.get(5, TimeUnit.SECONDS)
            assertEquals("opened", next())
            assertEquals("1", header.get())
            // The server can call onOpen before the client's socket is installed. Production
            // core only issues the report grant after the driver's upgraded event.
            var upgraded: JsonObject? = null
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(EVENT_SECONDS)
            while (upgraded == null) {
                val event = delivered.poll((end - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                checkNotNull(event) { "the client's line never upgraded" }
                upgraded = event["upgraded"]?.jsonObject
            }
            assertEquals(id, upgraded.getValue("line"))

            // An ordinary report is credited on socket completion too.
            val sound = """{"sound":{"seq":1,"act":77,"sounding":true,"age_ms":5,"car":false,"deliberate":false,"holding":false,"leaving":false}}"""
            grants.add(report(2, sound, by = now + 2_000, terminal = false))
            send(2)
            assertEquals(sound, heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))
            assertEquals("written" to permit(2), handedBack()?.let { (kind, body) -> kind to body.getValue("permit").jsonObject })

            // A grant whose deadline has passed is handed back unwritten.
            grants.add(report(3, sound.replace("\"seq\":1", "\"seq\":2"), by = now, terminal = false))
            send(3)
            assertEquals("not_written" to permit(3), handedBack()?.let { (kind, body) -> kind to body.getValue("permit").jsonObject })
            assertNull(heard.poll(200, TimeUnit.MILLISECONDS))

            // "Leaving", written: core is told so that it closes the line at once.
            val leaving = sound.replace("\"seq\":1", "\"seq\":3").replace("\"leaving\":false", "\"leaving\":true")
            grants.add(report(4, leaving, by = now + 2_000, terminal = true))
            send(4)
            assertEquals(leaving, heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))
            assertEquals("written" to permit(4), handedBack()?.let { (kind, body) -> kind to body.getValue("permit").jsonObject })
        } finally {
            worker.submit(live::stop).get(5, TimeUnit.SECONDS)
            worker.shutdownNow()
        }
    }

    @Test
    fun oneHostRefusesAnOpeningWithoutExactlyTheHostHeader() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val origin = backend.address.toHttpUrl()
        val id = Json.parseToJsonElement("""{"account_generation":1,"line_generation":1}""").jsonObject
        val permit = buildJsonObject { put("line", id); put("serial", 1) }
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { OkHttpClient() }, now = { 0 },
            whenReadable = { it() }, event = {},
            grant = {
                Json.parseToJsonElement(
                    """{"upgrade":{"method":"GET","url":"wss://${origin.host}:${origin.port}/nexus/api/live","authorization":"Bearer ${"ab".repeat(32)}","headers":[["X-Nexus-Speaks","1,1"],["X-Nexus-Restore","0"]]}}""",
                ).jsonObject
            },
            oneHost = true,
        )
        try {
            worker.submit {
                live.configure(AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true), origin)
                live.apply(live.receive(buildJsonObject {
                    put("effects", buildJsonArray { add(buildJsonObject { put("open", buildJsonObject { put("permit", permit) }) }) })
                }))
            }.get(5, TimeUnit.SECONDS)
            assertNull(wire.poll(500, TimeUnit.MILLISECONDS))
            assertEquals(0, backend.asked.count { it == "GET /nexus/api/live" })
        } finally {
            worker.submit(live::stop).get(5, TimeUnit.SECONDS)
            worker.shutdownNow()
        }
    }

    /** Design D2 section 6, P23 (the third review's B1). A paused phone not in front enters its
     * leaving window. (1) The write is held back before its permit is used and playback resumes
     * meanwhile: the unsent "leaving" is checked again against what the phone may now do, and is
     * not sent; the line stays. (2) "Leaving" already written when the new Play comes: the line
     * finishes closing, and the new activation is reported on the reopened line. */
    @Test
    fun resuming_during_terminal_leave_keeps_or_reopens_the_line() {
        judging = true
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        driver.hostReport(report(77, sounding = true))
        assertEquals(77L, sound { it.long("act") == 77L }.second.long("act"))

        // (1) Paused and sent away: the deadline 2.5 s from now, "leaving" due in 0.5 s.
        driver.hostReport(report(77, sounding = false))
        uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = elapsed() - 27_500, oneHost = true))
        driver.liveUseChanged()
        val gate = java.util.concurrent.CountDownLatch(1)
        driver.workers.first().submit { gate.await(5, TimeUnit.SECONDS) }
        Thread.sleep(900)
        uses.set(LiveUse(foreground = false, playing = true, steering = false, oneHost = true))
        driver.liveUseChanged()
        driver.hostReport(report(78, sounding = true))
        gate.countDown()
        val resumed = sound { it.long("act") == 78L }
        assertEquals(1, resumed.first)
        Thread.sleep(3_000)
        val seen = generateSequence { frames.poll() }.mapNotNull { (line, frame) -> frame["sound"]?.jsonObject?.let { line to it } }.toList()
        assertTrue("no leaving was sent: $seen", seen.none { it.second["leaving"] == JsonPrimitive(true) })
        assertNull("the line stayed", wire.poll(100, TimeUnit.MILLISECONDS))

        // (2) Paused and away again; "leaving" is written, and then the new Play comes.
        driver.hostReport(report(78, sounding = false))
        uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = elapsed() - 27_500, oneHost = true))
        driver.liveUseChanged()
        val leaving = sound { it["leaving"] == JsonPrimitive(true) }
        assertEquals(1, leaving.first)
        uses.set(LiveUse(foreground = false, playing = true, steering = false, oneHost = true))
        driver.liveUseChanged()
        // What the app's own deadline timer used to hand over afterwards (review MUST 1): a
        // "leaving" state while the phone plays again. It must not keep the line shut.
        driver.hostReport(report(79, sounding = true, leaving = true))
        assertEquals("closed", next())
        assertEquals("opened", next())
        val reopened = sound { it.long("act") == 79L }
        assertEquals(2, reopened.first)
        assertEquals(JsonPrimitive(true), reopened.second["sounding"])
        assertEquals(JsonPrimitive(false), reopened.second["leaving"])
    }

    /** Review MUST 4: sign-out says "leaving" on the line, written by core's own path, before
     * the session ends and the line closes; bounded, so the sign-out still finishes. */
    @Test
    fun signOutWritesLeavingBeforeTheLineCloses() = runBlocking {
        judging = true
        uses.set(LiveUse(foreground = true, playing = true, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        driver.hostReport(report(77, sounding = true))
        sound { it.long("act") == 77L }
        driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        val leaving = sound { it["leaving"] == JsonPrimitive(true) }
        assertEquals(77L, leaving.second.long("act"))
        assertEquals("closed", next())
        withTimeout(8_000) { driver.appSession.first { it == null } }
        Unit
    }

    /** Round-two review, later point 2: the person closes the app and opens it again within
     * the two seconds of its leave: the line is back, not shut until something else changes. */
    @Test
    fun openingTheAppAgainDuringItsLeaveBringsTheLineBack() {
        judging = true
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        driver.hostReport(report(77, sounding = false))
        sound { it.long("act") == 77L }
        uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = elapsed(), oneHost = true))
        driver.liveUseChanged()
        driver.leaveNow(closing = true)
        Thread.sleep(300)
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        val back = elapsed()
        driver.liveUseChanged()
        // The leave has closed the line; it opens again at once, not when the leave's own
        // deadline (two seconds) has passed.
        assertEquals("closed", next())
        assertEquals("opened", next())
        val reopened = elapsed() - back
        println("REOPENED_MS $reopened")
        assertTrue("reopened ${reopened} ms after coming back", reopened < 1_500)
    }

    private fun report(act: Long, sounding: Boolean, leaving: Boolean = false) = buildJsonObject {
        put("act", act); put("sounding", sounding); put("holding", false); put("car", false)
        put("deliberate", false); put("leaving", leaving); put("started_at_ms", 1)
    }

    private fun sound(match: (JsonObject) -> Boolean): Pair<Int, JsonObject> {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (System.nanoTime() < end) {
            val (line, frame) = frames.poll(200, TimeUnit.MILLISECONDS) ?: continue
            val sound = frame["sound"]?.jsonObject ?: continue
            if (match(sound)) return line to sound
        }
        error("No matching report reached the server")
    }

    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()

    private fun state(value: String) = runBlocking {
        withTimeout(8_000) { driver.liveStatus!!.first { it?.state == value } }
    }

    private fun next() = wire.poll(EVENT_SECONDS, TimeUnit.SECONDS)

    private fun begin(enabled: Boolean, oneHost: Boolean = false, watchResume: Boolean = false, link: PhoneLink? = null) {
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
    private fun restart(enabled: Boolean = true) {
        driver.stop()
        make(enabled)
        runBlocking { withTimeout(8_000) { driver.appSession.first { it?.verified == true } } }
    }

    private fun make(enabled: Boolean, oneHost: Boolean = false, watchResume: Boolean = false, link: PhoneLink? = null) {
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

    private class ReceiptGate {
        val permits = LinkedBlockingQueue<JsonObject>()
        val release = CountDownLatch(1)
    }

    private companion object {
        /** The longest a wait for something that must come may last: a hang detector, not a
         *  measure. Five seconds ran out once with the machine loaded (P36). */
        const val EVENT_SECONDS = 30L

        fun word(n: Int, seen: Long) = """{"host":{"n":$n,"device":null,"act":null,"away":false,"car":false,"seen":$seen}}"""
        val DEN_PLACE = "02".repeat(16)
        const val READY = """{"ready":{"place":"01010101010101010101010101010101","places":[{"place":"01010101010101010101010101010101","device":1,"name":"Test phone","kind":"phone","speaks":[1,1]}],"revisions":{"record":0,"queue":0,"recent":0}}}"""
    }
}
