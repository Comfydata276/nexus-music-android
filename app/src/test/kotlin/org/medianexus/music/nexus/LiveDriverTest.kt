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
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.medianexus.music.core.Core
import org.medianexus.music.store.SecretBox
class LiveDriverTest : LiveDriverRig(warp = 1) {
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

    /** Drain any retries already triggered while `refuseOpening` was still true, then return the
     *  next event (expected: "opened"). */
    private fun nextAfterRefusals(limitSeconds: Long = 75): String? {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(limitSeconds)
        while (true) {
            val left = end - System.nanoTime()
            if (left <= 0) return null
            val seen = wire.poll(left, TimeUnit.NANOSECONDS) ?: return null
            if (seen != "refused") return seen
        }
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
        assertEquals("opened", nextAfterRefusals())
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
        assertEquals("opened", nextAfterRefusals())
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
        // `LiveDriverSeriesTest.inTheLongPhaseCheckingFollowsTheSeriesAndThePersonsPressAsksAtOnce`.)
        val start = hellos()
        withTimeout(20_000) { while (hellos() <= start) kotlinx.coroutines.delay(20) }
        val before = hellos()
        driver.cameToFront()
        withTimeout(2_000) { while (driver.waitingTold.get() < 1) kotlinx.coroutines.delay(20) }
        withTimeout(16_000) { while (hellos() <= before) kotlinx.coroutines.delay(20) }
        assertEquals(1, driver.rechecksTold.get())
        // Verified, signed out or Offline: coming to the front says nothing.
    }

    @Test
    fun replacingAnAvailableRouteAfterARefusalDoesNotRequestAnotherTicket() {
        refuseOpening = true
        uses.updateAndGet { it.copy(route = 1) }
        begin(enabled = true)
        assertEquals("refused", next())
        // (C27: a refused first attempt is asked for again on the back-off: "reopening".)
        state("reopening")

        // (Core's first back-off is 1000 ms less up to 25% jitter = 750..1000 ms after the refusal
        // reached the driver, so never before `due`: everything is checked before then, and a
        // loaded machine that ran past `due` skips rather than mistaking the legal retry for a
        // route-triggered ticket.)
        val due = refusedAt.first() + 750
        uses.updateAndGet { it.copy(route = 2) }
        driver.liveRouteChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        val extra = wire.poll((due - 100 - elapsed()).coerceIn(0, 500), TimeUnit.MILLISECONDS)
        val asked = backend.asked.count { it == "GET /nexus/api/live" }
        val detail = "extra=$extra asked=$asked elapsed=${elapsed()} due=$due backend=${backend.asked}"
        assumeTrue("the back-off was due before the check (${elapsed() - due} ms late; $detail)", elapsed() < due)
        assertNull(detail, extra)
        assertEquals(detail, 1, asked)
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

            // Paused and not in front with no open line: never authorizes opening one.
            uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
            live.configure(session, null)
            assertEquals(JsonNull, configured().getValue("eligible_until_ms"))

            // Every state the link hands over goes to the line as it is.
            val report = buildJsonObject {
                put("act", 77); put("sounding", true); put("holding", false); put("car", false)
                put("deliberate", false); put("leaving", false); put("started_at_ms", 90_000)
            }
            live.report(report)
            val sent = events.removeFirst().getValue("host").jsonObject.getValue("report").jsonObject
            assertEquals(session.scope.wire, sent.getValue("scope"))
            assertEquals(report, sent.getValue("report"))

            // A new configuration carries the latest report, and leaving foreground with no open line sends null.
            now += 30_000L
            uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
            live.configure(session, null)
            assertEquals(report, configured().getValue("report"))
            uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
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

        driver.peerPaused(line, { true }, { false })
        uses.set(uses.get().copy(playing = false))
        driver.hostReport(report(77, sounding = false))
        sound { it.long("act") == 77L && it["sounding"] == JsonPrimitive(false) }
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
    fun aRivalHostEndsTheExtraAllowanceAndLeavesImmediately() {
        ReplyWire(backend, oneHost = true).use { rig ->
            rig.open()
            rig.pause { true }
            rig.now += 22_000

            rig.live.hostNamedElsewhere(1uL)
            rig.configure()
            assertFalse(rig.live.canStartHostPause())
            assertFalse(rig.live.peerPauseForUpdate())
            assertEquals(JsonPrimitive(rig.now + 2_025L), rig.deadline())
            rig.sendReply()
            assertEquals(rig.answer, rig.heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))
        }
    }

    @Test
    fun aRivalWordEndsThePauseEvenWhenNobodyFollowsItInTheSameDrain() = rivalWordEndsPause(cancel = false)

    @Test
    fun aRivalWordEndsThePauseEvenWhenCancelFollowsItInTheSameDrain() = rivalWordEndsPause(cancel = true)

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
            uses.set(LiveUse(foreground = false, playing = playing, steering = true, oneHost = oneHost))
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
            uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
            live.configure(session, null)
            assertEquals("18446744073709551615", until().toString())
            // Swiped away: the paused phone's thirty seconds are not used to come back.
            var done = false
            live.leaveNow(2_000, closing = true) { done = true }
            assertTrue(done)
            uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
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
            uses.set(LiveUse(foreground = false, playing = false, steering = true, oneHost = false))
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

        // (1) Paused and sent away while the worker is busy; playback resumes before the leave runs:
        // no "leaving" is sent and the line stays.
        driver.hostReport(report(77, sounding = false))
        val gate = java.util.concurrent.CountDownLatch(1)
        driver.workers.first().submit { gate.await(5, TimeUnit.SECONDS) }
        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
        driver.liveUseChanged()
        Thread.sleep(200)
        uses.set(LiveUse(foreground = false, playing = true, steering = false, oneHost = true))
        driver.liveUseChanged()
        driver.hostReport(report(78, sounding = true))
        gate.countDown()
        val resumed = sound { it.long("act") == 78L }
        assertEquals(1, resumed.first)
        Thread.sleep(2_500)
        val seen = generateSequence { frames.poll() }.mapNotNull { (line, frame) -> frame["sound"]?.jsonObject?.let { line to it } }.toList()
        assertTrue("no leaving was sent: $seen", seen.none { it.second["leaving"] == JsonPrimitive(true) })
        assertNull("the line stayed", wire.poll(100, TimeUnit.MILLISECONDS))

        // (2) Paused and away again; "leaving" is written, and then the new Play comes.
        driver.hostReport(report(78, sounding = false))
        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
        driver.liveUseChanged()
        val leaving = sound { it["leaving"] == JsonPrimitive(true) }
        assertEquals(1, leaving.first)
        uses.set(LiveUse(foreground = false, playing = true, steering = false, oneHost = true))
        driver.liveUseChanged()
        // What the app's own deadline timer used to hand over afterwards (review MUST 1): a
        // "leaving" state while the phone plays again. It must not keep the line shut.
        driver.hostReport(report(79, sounding = true, leaving = true))
        // Core emits Cancel(1) and Open(2) in one turn; LiveDriver cancels socket 1 before
        // opening socket 2, but MockWebServer's per-socket close and open callbacks run on
        // separate threads and can arrive in either order on `wire`.
        assertEquals(setOf("closed", "opened"), setOf(next(), next()))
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
        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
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
}
