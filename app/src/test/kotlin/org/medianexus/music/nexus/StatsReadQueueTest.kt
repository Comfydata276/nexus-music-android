package org.medianexus.music.nexus

import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.Graph
import org.medianexus.music.core.Core
import org.medianexus.music.store.SecretBox
import org.medianexus.music.ui.parts.CardKind
import org.medianexus.music.ui.stats.StatsSection
import org.medianexus.music.ui.stats.StatsView
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * Stage 2 PHONE-S5 tests for the shared LBQ `ReadQueue` adapter, `stats_write` combined grant,
 * prefetch fault cures, midnight rollover, `NoRoom` handling, timer handoffs, legacy isolation,
 * and verbatim `StatsView` JSON decoding (including S6-reserved `habits` / `habits_note` and
 * separate `key` vs `open_id`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class StatsReadQueueTest {
    private lateinit var app: App
    private lateinit var standIn: BackendStandIn
    private val graphs = mutableListOf<Graph>()

    @Before
    fun start() {
        app = RuntimeEnvironment.getApplication() as App
        BackendStandIn.trust()
        standIn = BackendStandIn(BackendStandIn.Broken.ABSENT).apply {
            backendThere = true
            start()
        }
    }

    @After
    fun finish() {
        graphs.forEach { graph ->
            graph.nexus?.listening?.shutdown()
            graph.nexus?.stop()
        }
        graphs.clear()
        standIn.stop()
        File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
        BackendStandIn.untrust()
    }

    private fun closeDirectSource(
        machine: Long,
        owner: Long,
        source: Long,
        prepares: List<JsonObject>,
    ) {
        if (owner > 0L && source > 0L) {
            runCatching {
                Core.nexusStats(buildJsonObject {
                    put("step", "close")
                    put("owner", owner)
                    put("source", source)
                })
            }
        }
        for (prep in prepares) {
            val gen = prep["generation"]?.jsonPrimitive?.longOrNull ?: continue
            val call = prep["call"]?.jsonPrimitive?.longOrNull ?: continue
            val attempt = prep["attempt"]?.jsonPrimitive?.longOrNull ?: continue
            runCatching {
                Core.nexusStats(buildJsonObject {
                    put("step", "driver_done")
                    put("machine", machine)
                    put("owner", owner)
                    put("source", source)
                    put("generation", gen)
                    put("call", call)
                    put("attempt", attempt)
                    put("now_ms", 9_999L)
                    put("offline_here", false)
                    put("check_published", false)
                    put("transport", "stopped")
                    put("live", JsonNull)
                })
            }
        }
    }

    private fun <T : Any> awaitValue(seconds: Long = 3, look: () -> T?): T? = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var got = look()
            while (got == null) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                delay(20)
                got = look()
            }
            got
        }
    }

    private fun <T : Any> found(what: String, seconds: Long = 15, diag: () -> String = { "" }, look: () -> T?): T =
        awaitValue(seconds, look)
            ?: throw AssertionError("not found: $what" + diag().takeIf(String::isNotEmpty)?.let { " ($it)" }.orEmpty())

    private fun makeGraph(): Graph = Graph(app, object : SecretBox {
        override fun seal(plain: ByteArray) = plain
        override fun open(sealed: ByteArray): ByteArray? = sealed
    }).also {
        graphs += it
        App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it)
    }

    private fun requestedDay(body: String): String {
        val parsed = try { Json.parseToJsonElement(body).jsonObject } catch (_: Exception) { null }
        val query = parsed?.get("query") as? JsonObject ?: parsed
        return (query?.get("through_date") as? JsonPrimitive)?.contentOrNull
            ?: (query?.get("from_date") as? JsonPrimitive)?.contentOrNull
            ?: java.time.LocalDate.now().toString()
    }

    private fun helloWith(vararg caps: String): MockResponse {
        val plain = standIn.feature("hello_recap")
        val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
        val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + caps.map(::JsonPrimitive))))
        return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
    }

    /**
     * Real-app prefetch fault #1: a start-up prefetch whose 503 failure is delivered into
     * `driver_done` inside the app AFTER "Your stats" has attached (via a custom `postStats`
     * override that holds the prefetch reply past `open(0)` without OkHttp cancellation) must
     * NEVER stamp error words onto the visible page — verified both at the held point after the
     * late 503 settles (while visible Today is still held in Loading) and across every collected
     * state emission through Ready.
     */
    @Test
    fun lateFailedStartupPrefetchCannotStampErrorOntoLoadedPage() {
        val graph = makeGraph()
        val prefetchEntered = CountDownLatch(1)
        val releasePrefetch = CountDownLatch(1)
        val visibleSummaryEntered = CountDownLatch(1)
        val releaseVisibleSummary = CountDownLatch(1)
        val lookbackCalls = AtomicInteger(0)
        val statsCallNum = AtomicInteger(0)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/lookback" -> {
                    lookbackCalls.incrementAndGet()
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        var adapter: AccountListening? = null
        val badStates = CopyOnWriteArrayList<Pair<String, String?>>()
        var collectorJob: kotlinx.coroutines.Job? = null
        try {
            graph.resumed.value = false
            standIn.account = 31
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            val session = found("verified session") {
                nexus.appSession.value?.takeIf { it.verified && it.statsLookback }
            }
            adapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt ->
                    if (req.path == "/nexus/api/events/stats") {
                        when (statsCallNum.incrementAndGet()) {
                            1 -> {
                                // Call 1: startup prefetch summary — hold past open(0), then return 503.
                                prefetchEntered.countDown()
                                releasePrefetch.await(10, TimeUnit.SECONDS)
                                FeatureResult.Checked(503, "")
                            }
                            2 -> {
                                // Call 2: visible Today summary — hold here so we can assert state
                                // directly at the held point AFTER call 1's late 503 has settled.
                                visibleSummaryEntered.countDown()
                                releaseVisibleSummary.await(10, TimeUnit.SECONDS)
                                nexus.postFeature(scope, req, stats = attempt)
                            }
                            else -> nexus.postFeature(scope, req, stats = attempt)
                        }
                    } else {
                        nexus.postFeature(scope, req, stats = attempt)
                    }
                },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
            )

            // Collect every state emission from before open(0) through Ready.
            val collectorScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            collectorJob = collectorScope.launch {
                adapter.state.collect { st ->
                    val allowedLoadingWords = st.status == "loading" && st.words == StatsWords["checking"]
                    if (st.status == "error" || (st.words != null && !allowedLoadingWords)) {
                        badStates += st.status to st.words
                    }
                }
            }

            // Start-up prefetch enters postStats and holds inside the app while the user opens Your stats.
            adapter.prefetch(session.scope)
            assertTrue("startup prefetch entered postStats", prefetchEntered.await(5, TimeUnit.SECONDS))
            adapter.open(0)

            // Release the held prefetch so its 503 enters native driver_done strictly AFTER open(0)
            // advanced the generation. Once call 2 enters postStats, call 1's late 503 has settled.
            releasePrefetch.countDown()
            assertTrue("visible Today summary entered postStats after late prefetch 503 settled", visibleSummaryEntered.await(5, TimeUnit.SECONDS))

            // HELD-POINT ASSERTION: while visible Today is still held and after the late 503 has
            // settled, state must be Loading with checking words (never Error / error words).
            val atHeldPoint = awaitValue(seconds = 3) {
                adapter.state.value.takeIf { it.status == "loading" && it.words == StatsWords["checking"] }
            }
            assertNotNull("state at held point must be loading with checking words; saw ${adapter.state.value}", atHeldPoint)
            Thread.sleep(150)
            val stillAtHeldPoint = adapter.state.value
            assertEquals("held point status must remain loading after late 503 settled", "loading", stillAtHeldPoint.status)
            assertEquals("held point words must remain checking after late 503 settled", StatsWords["checking"], stillAtHeldPoint.words)
            assertNull("held point has no view yet", stillAtHeldPoint.view)

            // Release visible Today summary and verify clean transition to Ready with words == null.
            releaseVisibleSummary.countDown()
            val ready = awaitValue(seconds = 5) {
                adapter.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
            }
            assertNotNull("visible Today page loaded cleanly after late prefetch 503", ready)
            assertTrue("late prefetch 503 stamped unexpected error/words: $badStates", badStates.isEmpty())
            assertNull("ready page has no error words", ready!!.words)
            assertEquals("loaded page retains all 6 look-back figures", 6, ready.view!!.figures.size)
            assertTrue("lookback endpoint was queried for visible page", lookbackCalls.get() >= 1)
        } finally {
            releasePrefetch.countDown()
            releaseVisibleSummary.countDown()
            collectorJob?.cancel()
            adapter?.shutdown()
        }
    }

    /**
     * Control for `lateFailedStartupPrefetchCannotStampErrorOntoLoadedPage` in the exact same
     * custom `postStats` harness: delivering `FeatureResult.Checked(503, "")` to the CURRENT
     * visible generation (since a non-visible prefetch can never publish to `screenState` on its
     * own; see `AccountListening.kt:671-677`, `isVisibleRoute`) MUST surface `status == "error"`
     * and error words.
     */
    @Test
    fun currentGenerationSummary503StampsErrorInSameHarnessControl() {
        val graph = makeGraph()
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                else -> standIn.there(request)
            }
        }
        var adapter: AccountListening? = null
        try {
            graph.resumed.value = false
            standIn.account = 54
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") {
                nexus.appSession.value?.takeIf { it.verified && it.statsLookback }
            }
            adapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { _, req, _ ->
                    if (req.path == "/nexus/api/events/stats") FeatureResult.Checked(503, "")
                    else FeatureResult.Stopped
                },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
            )

            adapter.open(0)
            val errored = awaitValue(seconds = 5) {
                adapter.state.value.takeIf { it.period == 0 && it.status == "error" && it.words != null }
            }
            assertNotNull("control 503 on current generation must surface status=error; saw ${adapter.state.value}", errored)
            assertEquals("error", errored!!.status)
            assertEquals(StatsWords["unreachable"], errored.words)
        } finally {
            adapter?.shutdown()
        }
    }

    /**
     * Real-app prefetch fault #2: a slow/stalled start-up prefetch must NOT hold up a tapped
     * period when the user opens "Your stats" and taps "This week" (or any other chip).
     */
    @Test
    fun slowStartupPrefetchCannotHoldUpTappedPeriod() {
        val graph = makeGraph()
        val prefetchArrived = CountDownLatch(1)
        val stallPrefetch = CountDownLatch(1)
        val heldFirst = AtomicBoolean(true)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats", "/nexus/api/events/overview" -> {
                    if (heldFirst.compareAndSet(true, false)) {
                        prefetchArrived.countDown()
                        // Simulate a slow start-up prefetch held for 30s unless cancelled.
                        stallPrefetch.await(30, TimeUnit.SECONDS)
                        MockResponse.Builder().code(503).build()
                    } else if (request.url.encodedPath == "/nexus/api/events/stats") {
                        standIn.feature("stats")
                    } else {
                        standIn.feature("overview")
                    }
                }
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        try {
            graph.resumed.value = true
            standIn.account = 32
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") {
                nexus.appSession.value?.takeIf { it.verified && it.statsOverview }
            }
            assertTrue("slow startup prefetch arrived", prefetchArrived.await(10, TimeUnit.SECONDS))

            // User opens Your stats and immediately taps "This week" (period 1) while prefetch is still stalled.
            nexus.listening.open(0)
            nexus.listening.selectPeriod(1)

            // The tapped period MUST complete promptly (well under the 30s prefetch stall!).
            val weekReady = awaitValue(seconds = 3) {
                nexus.listening.state.value.takeIf { it.period == 1 && it.status == "ready" && it.view != null }
            }
            assertNotNull("tapped This week loaded without waiting on slow prefetch", weekReady)
            assertNull("no error words stamped", weekReady!!.words)
            assertEquals("This week view loaded", 6, weekReady.view!!.figures.size)
        } finally {
            stallPrefetch.countDown()
        }
    }

    /**
     * `NoRoom` is preserved as its own typed result (not mapped to network failure), retries on
     * room wait without ever falling back to legacy 4-figure overview, and cancels immediately
     * when the user taps another chip.
     */
    @Test
    fun noRoomRetriesWithoutOverviewFallbackAndChipChangeCancelsWait() {
        val graph = makeGraph()
        val askedPaths = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            askedPaths += request.url.encodedPath
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        // Direct-JNI test: disable startup prefetch so AccountListening does not occupy flight.
        graph.resumed.value = false
        standIn.account = 33
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview } }

        // Drive native no_room directly against the real owner/machine to verify room wait + chip cancellation.
        val machine = nexus.statsMachine()
        val scope = nexus.appSession.value!!.scope
        var owner = 0L
        var source = 0L
        val outstandingPrepares = mutableListOf<JsonObject>()
        try {
            val attached = Core.nexusStats(buildJsonObject {
                put("step", "attach")
                put("machine", machine)
                put("offline_here", false)
                put("published_scope", scope.wire)
            }).jsonObject
            owner = attached.getValue("owner").jsonPrimitive.longOrNull!!
            source = attached.getValue("source").jsonPrimitive.longOrNull!!
            assertTrue("attached real owner", owner > 0L && source > 0L)

            val live0 = StatsCalendar(Instant.parse("2026-12-20T09:00:00Z"), ZoneId.of("Australia/Brisbane")).live(0)
            val opened = Core.nexusStats(buildJsonObject {
                put("step", "restore")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", live0)
            }).jsonObject
            val prepare = opened.getValue("effects").jsonArray.map { it.jsonObject }.firstOrNull { it["kind"]?.jsonPrimitive?.content == "prepare" }
            assertNotNull("restore emits prepare effect", prepare)
            outstandingPrepares += prepare!!
            val gen = prepare.getValue("generation").jsonPrimitive.longOrNull!!
            val call = prepare.getValue("call").jsonPrimitive.longOrNull!!
            val attempt = prepare.getValue("attempt").jsonPrimitive.longOrNull!!

            val admitted = Core.nexusStats(buildJsonObject {
                put("step", "admit")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("generation", gen)
                put("call", call)
                put("attempt", attempt)
                put("now_ms", 1_000L)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", live0)
            }).jsonObject
            assertEquals(true, admitted["allowed"]?.jsonPrimitive?.booleanOrNull)

            val roomed = Core.nexusStats(buildJsonObject {
                put("step", "no_room")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("generation", gen)
                put("call", call)
                put("attempt", attempt)
                put("now_ms", 1_010L)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", live0)
            }).jsonObject
            val waitEffect = roomed.getValue("effects").jsonArray.map { it.jsonObject }.firstOrNull { it["kind"]?.jsonPrimitive?.content == "wait" }
            assertNotNull("no_room schedules a room retry wait", waitEffect)
            val waitToken = waitEffect!!.getValue("token").jsonPrimitive.longOrNull!!

            // Tapping another chip cancels the room wait immediately and prepares the new chip's summary (never legacy overview).
            val live1 = StatsCalendar(Instant.parse("2026-12-20T09:00:01Z"), ZoneId.of("Australia/Brisbane")).live(1)
            val switched = Core.nexusStats(buildJsonObject {
                put("step", "want")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", live1)
            }).jsonObject
            val switchedEffects = switched.getValue("effects").jsonArray.map { it.jsonObject }
            switchedEffects.filter { it["kind"]?.jsonPrimitive?.content == "prepare" }.forEach { outstandingPrepares += it }
            assertTrue(
                "chip switch cancels previous room wait token",
                switchedEffects.any { it["kind"]?.jsonPrimitive?.content == "cancel_timer" && it["token"]?.jsonPrimitive?.longOrNull == waitToken },
            )
            assertTrue(
                "chip switch prepares new summary",
                switchedEffects.any { it["kind"]?.jsonPrimitive?.content == "prepare" && it["path"]?.jsonPrimitive?.content == "/nexus/api/events/stats" },
            )
            assertFalse("never fell back to legacy overview", askedPaths.contains("/nexus/api/events/overview"))
        } finally {
            closeDirectSource(machine, owner, source, outstandingPrepares)
        }
    }

    /**
     * Midnight rollover across both hidden and visible states replaces Today's figures cleanly
     * without leaving yesterday's numbers on screen.
     */
    @Test
    fun midnightRolloverAcrossHiddenAndVisibleReplacesTodayFigures() {
        val graph = makeGraph()
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/lookback" -> standIn.feature("lookback", day = requestedDay(request.body?.utf8().orEmpty()))
                else -> standIn.there(request)
            }
        }
        // Direct-JNI test: disable startup prefetch so AccountListening does not occupy flight.
        graph.resumed.value = false
        standIn.account = 34
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview } }

        val machine = nexus.statsMachine()
        val scope = nexus.appSession.value!!.scope
        var owner = 0L
        var source = 0L
        val outstandingPrepares = mutableListOf<JsonObject>()
        try {
            val attached = Core.nexusStats(buildJsonObject {
                put("step", "attach")
                put("machine", machine)
                put("offline_here", false)
                put("published_scope", scope.wire)
            }).jsonObject
            owner = attached.getValue("owner").jsonPrimitive.longOrNull!!
            source = attached.getValue("source").jsonPrimitive.longOrNull!!

            val day1 = StatsCalendar(Instant.parse("2026-12-20T13:59:59Z"), ZoneId.of("Australia/Brisbane")).live(0)
            val day2 = StatsCalendar(Instant.parse("2026-12-20T14:00:01Z"), ZoneId.of("Australia/Brisbane")).live(0) // +10:00 -> 2026-12-21 00:00:01

            val opened = Core.nexusStats(buildJsonObject {
                put("step", "restore")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", day1)
            }).jsonObject
            opened.getValue("effects").jsonArray.map { it.jsonObject }.filter { it["kind"]?.jsonPrimitive?.content == "prepare" }
                .forEach { outstandingPrepares += it }
            val gen1 = opened.getValue("generation").jsonPrimitive.longOrNull!!

            // Visible midnight rollover via boundary advances generation and emits Cleared/Loading.
            val rolled = Core.nexusStats(buildJsonObject {
                put("step", "boundary")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("generation", gen1)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", day2)
            }).jsonObject
            rolled.getValue("effects").jsonArray.map { it.jsonObject }.filter { it["kind"]?.jsonPrimitive?.content == "prepare" }
                .forEach { outstandingPrepares += it }
            val gen2 = rolled.getValue("generation").jsonPrimitive.longOrNull!!
            assertTrue("visible midnight boundary advances generation", gen2 > gen1)

            // Hide then restore after midnight clears first and restores on day2.
            val hidden = Core.nexusStats(buildJsonObject {
                put("step", "hide")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("offline_here", false)
            }).jsonObject
            assertTrue(
                "hide clears displayed state",
                hidden.getValue("effects").jsonArray.any { it.jsonObject["status"]?.jsonPrimitive?.content == "cleared" },
            )
            val restored = Core.nexusStats(buildJsonObject {
                put("step", "restore")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", day2)
            }).jsonObject
            restored.getValue("effects").jsonArray.map { it.jsonObject }.filter { it["kind"]?.jsonPrimitive?.content == "prepare" }
                .forEach { outstandingPrepares += it }
            assertTrue("restore advances generation after hide", restored.getValue("generation").jsonPrimitive.longOrNull!! > hidden.getValue("generation").jsonPrimitive.longOrNull!!)
        } finally {
            closeDirectSource(machine, owner, source, outstandingPrepares)
        }
    }

    /**
     * Reversed timer installations cannot displace the current wait token.
     */
    @Test
    fun reversedTimerInstallationsDoNotDisplaceCurrentWait() {
        val graph = makeGraph()
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                else -> standIn.there(request)
            }
        }
        // Direct-JNI test: disable startup prefetch so AccountListening does not occupy flight.
        graph.resumed.value = false
        standIn.account = 35
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview } }

        val machine = nexus.statsMachine()
        val scope = nexus.appSession.value!!.scope
        var owner = 0L
        var source = 0L
        val outstandingPrepares = mutableListOf<JsonObject>()
        try {
            val attached = Core.nexusStats(buildJsonObject {
                put("step", "attach")
                put("machine", machine)
                put("offline_here", false)
                put("published_scope", scope.wire)
            }).jsonObject
            owner = attached.getValue("owner").jsonPrimitive.longOrNull!!
            source = attached.getValue("source").jsonPrimitive.longOrNull!!

            val live0 = StatsCalendar(Instant.parse("2026-12-20T09:00:00Z"), ZoneId.of("Australia/Brisbane")).live(0)
            val first = Core.nexusStats(buildJsonObject {
                put("step", "restore")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", live0)
            }).jsonObject
            val p1 = first.getValue("effects").jsonArray.map { it.jsonObject }.firstOrNull { it["kind"]?.jsonPrimitive?.content == "prepare" }
            assertNotNull("first restore must emit prepare effect", p1)
            outstandingPrepares += p1!!
            val r1 = Core.nexusStats(buildJsonObject {
                put("step", "no_room")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("generation", p1.getValue("generation"))
                put("call", p1.getValue("call"))
                put("attempt", p1.getValue("attempt"))
                put("now_ms", 100L)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", live0)
            }).jsonObject
            val w1 = r1.getValue("effects").jsonArray.map { it.jsonObject }.firstOrNull { it["kind"]?.jsonPrimitive?.content == "wait" }
            assertNotNull("first no_room must emit wait effect", w1)

            // Switch chip and get a newer wait token w2; then check installable(w1) MUST be false while installable(w2) is true!
            val live1 = StatsCalendar(Instant.parse("2026-12-20T09:00:01Z"), ZoneId.of("Australia/Brisbane")).live(1)
            val second = Core.nexusStats(buildJsonObject {
                put("step", "want")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", live1)
            }).jsonObject
            val p2 = second.getValue("effects").jsonArray.map { it.jsonObject }.firstOrNull { it["kind"]?.jsonPrimitive?.content == "prepare" }
            assertNotNull("second want must emit prepare effect", p2)
            outstandingPrepares += p2!!
            val r2 = Core.nexusStats(buildJsonObject {
                put("step", "no_room")
                put("machine", machine)
                put("owner", owner)
                put("source", source)
                put("generation", p2.getValue("generation"))
                put("call", p2.getValue("call"))
                put("attempt", p2.getValue("attempt"))
                put("now_ms", 200L)
                put("offline_here", false)
                put("published_scope", scope.wire)
                put("live", live1)
            }).jsonObject
            val w2 = r2.getValue("effects").jsonArray.map { it.jsonObject }.firstOrNull { it["kind"]?.jsonPrimitive?.content == "wait" }
            assertNotNull("second no_room must emit wait effect", w2)

            val checkW2 = Core.nexusStats(buildJsonObject {
                put("step", "installable")
                put("owner", owner)
                put("token", w2!!.getValue("token"))
                put("due_ms", w2.getValue("due_ms"))
            }).jsonObject
            val checkW1 = Core.nexusStats(buildJsonObject {
                put("step", "installable")
                put("owner", owner)
                put("token", w1!!.getValue("token"))
                put("due_ms", w1.getValue("due_ms"))
            }).jsonObject
            assertEquals(true, checkW2["allowed"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, checkW1["allowed"]?.jsonPrimitive?.booleanOrNull)
        } finally {
            closeDirectSource(machine, owner, source, outstandingPrepares)
        }
    }

    /**
     * Fresh re-entry after a real sign-out sends exactly one summary for the reopened period.
     */
    @Test
    fun freshReentryAfterSignOutSendsOneSummary() {
        val graph = makeGraph()
        val armed = AtomicBoolean(false)
        val heldFirst = AtomicBoolean(true)
        val firstStatsArrived = CountDownLatch(1)
        val releaseFirstStats = CountDownLatch(1)
        val firstStatsReturned = CountDownLatch(1)
        val summaryCount = AtomicInteger(0)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    summaryCount.incrementAndGet()
                    if (armed.get() && heldFirst.compareAndSet(true, false)) {
                        firstStatsArrived.countDown()
                        releaseFirstStats.await(10, TimeUnit.SECONDS)
                        firstStatsReturned.countDown()
                    }
                    standIn.feature("stats")
                }
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        try {
            // Disable foreground startup prefetch so the summary latch can only catch open(2).
            graph.resumed.value = false
            standIn.account = 37
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") {
                nexus.appSession.value?.takeIf { it.verified && it.statsOverview }
            }
            assertEquals("no startup prefetch summary before open", 0, summaryCount.get())

            armed.set(true)
            nexus.listening.open(2)
            assertTrue("first stats summary granted and arrived on wire", firstStatsArrived.await(5, TimeUnit.SECONDS))
            assertEquals("exactly one granted summary on wire", 1, summaryCount.get())

            // Perform an actual sign-out while the granted HTTP call is still on the wire.
            nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
            found("signed out while granted summary in flight") {
                Unit.takeIf { nexus.appSession.value == null && nexus.shown.value?.screen == "sign_in" }
            }
            nexus.listening.leave()

            // Release the old wire call so driver_done + transport_ended join and drain the owner.
            releaseFirstStats.countDown()
            assertTrue("old granted summary returned", firstStatsReturned.await(5, TimeUnit.SECONDS))

            // Sign back in to the same account (still no startup prefetch) and open This week.
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            found("re-signed-in verified session") {
                nexus.appSession.value?.takeIf { it.verified && it.statsOverview }
            }
            val summariesBeforeReentry = summaryCount.get()
            nexus.listening.open(1)

            val ready = awaitValue(seconds = 5) {
                nexus.listening.state.value.takeIf { it.period == 1 && it.status == "ready" && it.view != null }
            }
            assertNotNull("re-entered This week settled cleanly after sign-out wire end", ready)
            assertNull("no stale error", ready!!.words)
            assertEquals("re-entered period loaded 6 figures", 6, ready.view!!.figures.size)
            Thread.sleep(200)
            assertEquals(
                "fresh re-entry after sign-out must issue exactly one summary",
                1,
                summaryCount.get() - summariesBeforeReentry,
            )
        } finally {
            releaseFirstStats.countDown()
        }
    }

    /**
     * R-PS5F S3: leaving while a granted summary is still on the wire and immediately re-entering
     * (`leave() -> open(1) -> release`) retains the slot until the old wire end joins, then issues
     * exactly one replacement summary for the re-entered period.
     */
    @Test
    fun grantThenLeaveAndImmediateReentryJoinsWireEndOnce() {
        val graph = makeGraph()
        val armed = AtomicBoolean(false)
        val heldFirst = AtomicBoolean(true)
        val firstStatsArrived = CountDownLatch(1)
        val releaseFirstStats = CountDownLatch(1)
        val summaryCount = AtomicInteger(0)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    summaryCount.incrementAndGet()
                    if (armed.get() && heldFirst.compareAndSet(true, false)) {
                        firstStatsArrived.countDown()
                        releaseFirstStats.await(10, TimeUnit.SECONDS)
                    }
                    standIn.feature("stats")
                }
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        try {
            graph.resumed.value = false
            standIn.account = 53
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") {
                nexus.appSession.value?.takeIf { it.verified && it.statsOverview }
            }
            assertEquals("no startup prefetch summary before open", 0, summaryCount.get())

            armed.set(true)
            nexus.listening.open(2)
            assertTrue("first stats summary granted and arrived on wire", firstStatsArrived.await(5, TimeUnit.SECONDS))
            assertEquals("exactly one granted summary on wire", 1, summaryCount.get())

            // Leave and immediately re-enter This week while the granted HTTP call is still held.
            nexus.listening.leave()
            nexus.listening.open(1)
            Thread.sleep(150)
            val summariesBeforeRelease = summaryCount.get()
            assertEquals("slot stays held by old wire call until release", 1, summariesBeforeRelease)

            // Release old wire call so driver_done + transport_ended join and start the replacement.
            releaseFirstStats.countDown()
            val ready = awaitValue(seconds = 5) {
                nexus.listening.state.value.takeIf { it.period == 1 && it.status == "ready" && it.view != null }
            }
            assertNotNull("re-entered This week settled cleanly after old wire end joined", ready)
            assertNull("no stale error", ready!!.words)
            assertEquals("re-entered period loaded 6 figures", 6, ready.view!!.figures.size)
            Thread.sleep(200)
            assertEquals(
                "immediate leave -> open(1) -> release must issue exactly one replacement summary",
                1,
                summaryCount.get() - summariesBeforeRelease,
            )
        } finally {
            releaseFirstStats.countDown()
        }
    }

    /**
     * An old server offering only `stats_overview` (never `stats_lookback`) makes ZERO calls to
     * `/nexus/api/events/lookback` and keeps `legacyOverview == true` with 4 figures.
     */
    @Test
    fun legacyServerNeverPostsLookbackAndKeepsFourFigureLegacyFlag() {
        val graph = makeGraph()
        val askedPaths = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            askedPaths += request.url.encodedPath
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/overview" -> standIn.feature("overview")
                else -> standIn.there(request)
            }
        }
        graph.resumed.value = true
        standIn.account = 36
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        found("verified legacy overview session") {
            nexus.appSession.value?.takeIf { it.verified && it.statsOverview && !it.statsLookback }
        }
        nexus.listening.open(0)
        val ready = awaitValue(seconds = 2) {
            nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
        }
        assertNotNull("legacy overview loaded through LBQ", ready)
        assertTrue("legacyOverview flag stays true for old server", ready!!.view!!.legacyOverview)
        assertEquals("legacy server keeps exact 4 figures", 4, ready.view.figures.size)
        assertNull("legacy server has no first song", ready.view.firstSong)
        assertFalse("zero calls to /nexus/api/events/lookback", askedPaths.contains("/nexus/api/events/lookback"))
    }

    /**
     * Verbatim decoder check for core's `lookback::StatsView` JSON:
     * - `figures` as 2-element JSON arrays `[["12","song starts"], …]`
     * - `first_song` ready-to-place runs (`lead`, `title`, `artist`, `time`, `text`)
     * - separate recorded `key` vs resolved `open_id` (remapped artist, null deleted playlist, genre `open_id`)
     * - S6-reserved `habits` and `habits_note` preserved verbatim (including on empty `starts == 0`)
     */
    @Test
    fun decodesCoreStatsViewVerbatimIncludingKeyVsOpenIdAndReservedHabitsAndNote() {
        val raw = buildJsonObject {
            put("first_ms", 1_788_098_400_000L)
            put("starts", 14L)
            put("empty", "")
            put("figures", buildJsonArray {
                add(buildJsonArray { add(JsonPrimitive("1.2")); add(JsonPrimitive("hours listened")) })
                add(buildJsonArray { add(JsonPrimitive("14")); add(JsonPrimitive("song starts")) })
                add(buildJsonArray { add(JsonPrimitive("9")); add(JsonPrimitive("different songs")) })
                add(buildJsonArray { add(JsonPrimitive("4")); add(JsonPrimitive("artists")) })
                add(buildJsonArray { add(JsonPrimitive("3")); add(JsonPrimitive("albums")) })
                add(buildJsonArray { add(JsonPrimitive("2")); add(JsonPrimitive("playlists")) })
            })
            put("first_song", buildJsonObject {
                put("lead", "First song today: ")
                put("title", "Harbour Fog")
                put("artist", " by Lantern Crew")
                put("time", ", about 7:42 am")
                put("text", "First song today: Harbour Fog by Lantern Crew, about 7:42 am")
            })
            put("about", "Core about text with 30-second note.")
            put("notice", "")
            put("sections", buildJsonArray {
                add(buildJsonObject {
                    put("kind", "artists")
                    put("title", "Top artists")
                    put("rows", buildJsonArray {
                        add(buildJsonObject {
                            put("key", "art-recorded-stale")
                            put("open_id", "art-resolved-unique")
                            put("title", "Lantern Crew")
                            put("subtitle", "7 starts")
                            put("count_label", "7 starts")
                            put("artist", "")
                            put("album", "")
                        })
                    })
                })
                add(buildJsonObject {
                    put("kind", "playlists")
                    put("title", "Top playlists")
                    put("rows", buildJsonArray {
                        add(buildJsonObject {
                            put("key", "pl-deleted")
                            put("open_id", JsonNull)
                            put("title", "Night Drive")
                            put("subtitle", "4 starts")
                            put("count_label", "4 starts")
                            put("artist", "")
                            put("album", "")
                        })
                    })
                })
                add(buildJsonObject {
                    put("kind", "genres")
                    put("title", "Top genres")
                    put("rows", buildJsonArray {
                        add(buildJsonObject {
                            put("key", "")
                            put("open_id", "Chamber Pop")
                            put("title", "Chamber Pop")
                            put("subtitle", "8 starts")
                            put("count_label", "8 starts")
                            put("artist", "")
                            put("album", "")
                        })
                    })
                })
            })
            put("habits", buildJsonArray {
                add(buildJsonObject {
                    put("title", "Song starts by day")
                    put("range", "31 Aug 2026")
                    put("scale", "Full height · 2 starts")
                    put("previous", JsonNull)
                    put("next", buildJsonObject {
                        put("label", "Next month")
                        put("token", "2026-09")
                    })
                    put("bars", buildJsonArray {
                        add(buildJsonObject {
                            put("tick", "31")
                            put("text", "Mon 31 Aug 2026 · 1 start")
                            put("height", 32)
                            put("today", false)
                        })
                    })
                })
            })
            put("habits_note", "Some listening times are estimates.")
        }

        val view = StatsView.fromCoreJson(raw, legacyOverview = false)
        assertEquals(14L, view.starts)
        assertEquals(1_788_098_400_000L, view.firstMs)
        assertFalse(view.legacyOverview)
        assertEquals(6, view.figures.size)
        assertEquals("1.2" to "hours listened", view.figures[0])
        assertEquals("First song today: ", view.firstSong?.leadIn)
        assertEquals("Harbour Fog", view.firstSong?.title)
        assertEquals(" by Lantern Crew", view.firstSong?.artist)
        assertEquals(", about 7:42 am", view.firstSong?.time)
        assertEquals("First song today: Harbour Fog by Lantern Crew, about 7:42 am", view.firstSong?.sentence)
        assertEquals("Core about text with 30-second note.", view.about)

        val artists = view.sections[0] as StatsSection.Shelf
        assertEquals(CardKind.ARTIST, artists.kind)
        assertEquals("art-recorded-stale", artists.rows[0].key)
        assertEquals("art-resolved-unique", artists.rows[0].openId)

        val playlists = view.sections[1] as StatsSection.Shelf
        assertEquals("pl-deleted", playlists.rows[0].key)
        assertNull("deleted playlist keeps key and has null openId", playlists.rows[0].openId)
        assertEquals("Night Drive", playlists.rows[0].name)

        val genres = view.sections[2] as StatsSection.Shelf
        assertEquals("", genres.rows[0].key)
        assertEquals("Chamber Pop", genres.rows[0].openId)

        assertEquals(1, view.habits.size)
        assertEquals("Song starts by day", view.habits[0].title)
        assertEquals("31 Aug 2026", view.habits[0].range)
        assertNull(view.habits[0].previous)
        assertEquals("2026-09", view.habits[0].next?.token)
        assertEquals(32, view.habits[0].bars[0].height)
        assertEquals("Some listening times are estimates.", view.habitsNote)

        // S6 reservation: habits_note survives even when starts == 0!
        val emptyWithNote = buildJsonObject {
            put("first_ms", JsonNull)
            put("starts", 0L)
            put("empty", "No song starts recorded today.")
            put("figures", buildJsonArray {})
            put("first_song", JsonNull)
            put("about", "")
            put("notice", "")
            put("sections", buildJsonArray {})
            put("habits", buildJsonArray {})
            put("habits_note", "Some records couldn’t be read. These figures may be incomplete.")
        }
        val decodedEmpty = StatsView.fromCoreJson(emptyWithNote, legacyOverview = false)
        assertEquals(0L, decodedEmpty.starts)
        assertEquals("No song starts recorded today.", decodedEmpty.empty)
        assertEquals("Some records couldn’t be read. These figures may be incomplete.", decodedEmpty.habitsNote)
    }

    /**
     * Regression guard for the `live?.let { put("live", it) } ?: put("live", JsonNull)` overwrite:
     * `AccountListening.open(0)` must serialize a non-null `"live"` route across `admit`,
     * `stats_write`, `transport_ended`, and `driver_done` so the summary + look-back reach the
     * server and publish a ready 6-figure view.
     */
    @Test
    fun adapterPreservesLiveRouteAcrossAdmitAndWriteCallbacks() {
        val graph = makeGraph()
        val statsCalls = AtomicInteger(0)
        val lookbackCalls = AtomicInteger(0)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    statsCalls.incrementAndGet()
                    standIn.feature("stats")
                }
                "/nexus/api/events/lookback" -> {
                    lookbackCalls.incrementAndGet()
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        // Disable startup prefetch so this test isolates the C1 `live: null` overwrite alone.
        graph.resumed.value = false
        standIn.account = 38
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview && it.statsLookback } }

        nexus.listening.open(0)
        val ready = awaitValue(seconds = 3) {
            nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
        }
        assertNotNull("adapter must preserve live route across admit/stats_write and load Today", ready)
        assertTrue("summary request reached server", statsCalls.get() >= 1)
        assertTrue("lookback request reached server", lookbackCalls.get() >= 1)
        assertEquals("loaded Today view has 6 figures", 6, ready!!.view!!.figures.size)
        assertNull("no error words stamped", ready.words)
    }

    /**
     * Second-read risk #1 (prefetch handoff, Order A): `driver_done` commits in native BEFORE
     * `transport_ended` runs (explicitly gated via a single-threaded worker barrier and latch,
     * no sleep). The visible This week open must publish cleanly without suppressing `show` or
     * reselecting Today.
     */
    @Test
    fun prefetchHandoffToVisibleWeekDriverDoneBeforeTransportEnded() {
        val graph = makeGraph()
        val prefetchArrived = CountDownLatch(1)
        val releasePrefetch = CountDownLatch(1)
        val driverExited = CountDownLatch(1)
        val transportEndedEntered = CountDownLatch(1)
        val allowTransportEnd = CountDownLatch(1)
        val terminalOrder = CopyOnWriteArrayList<String>()
        val heldFirst = AtomicBoolean(true)
        val firstPost = AtomicBoolean(true)
        val workerExec = Executors.newSingleThreadExecutor()
        var adapter: AccountListening? = null

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    if (heldFirst.compareAndSet(true, false)) {
                        prefetchArrived.countDown()
                        releasePrefetch.await(10, TimeUnit.SECONDS)
                        standIn.feature("stats")
                    } else {
                        standIn.feature("stats")
                    }
                }
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        try {
            graph.resumed.value = false
            standIn.account = 39
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            val session = found("verified session (order A)") {
                nexus.appSession.value?.takeIf { it.verified && it.statsLookback }
            }
            assertEquals("order A signed in as account 39", 39L, session.scope.wire["account"]?.jsonPrimitive?.longOrNull)

            adapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt ->
                    if (firstPost.compareAndSet(true, false)) {
                        val wrapped = StatsAttempt(
                            owner = attempt.owner,
                            source = attempt.source,
                            generation = attempt.generation,
                            call = attempt.call,
                            attempt = attempt.attempt,
                            onAdmit = attempt.onAdmit,
                            onWrite = attempt.onWrite,
                            onTransportEnded = { ask, _ ->
                                transportEndedEntered.countDown()
                                allowTransportEnd.await(5, TimeUnit.SECONDS)
                                terminalOrder += "transport_ended"
                                attempt.onTransportEnded(ask, attempt)
                            },
                        )
                        try {
                            nexus.postFeature(scope, req, stats = wrapped)
                        } finally {
                            terminalOrder += "driver_done_next"
                            driverExited.countDown()
                        }
                    } else {
                        nexus.postFeature(scope, req, stats = attempt)
                    }
                },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
                workerDispatcher = workerExec.asCoroutineDispatcher(),
            )

            adapter.prefetch(session.scope)
            assertTrue("prefetch arrived on wire (order A)", prefetchArrived.await(5, TimeUnit.SECONDS))

            // Open This week (period 1) while prefetch is granted on wire: revoke completes
            // postStats -> sendDriverDoneOnce on the single worker thread FIRST.
            adapter.open(1)
            assertTrue("prefetch postStats exited after revoke (order A)", driverExited.await(5, TimeUnit.SECONDS))
            val driverDoneCommitted = CountDownLatch(1)
            workerExec.execute { driverDoneCommitted.countDown() }
            assertTrue("driver_done committed on worker thread before transport_ended", driverDoneCommitted.await(5, TimeUnit.SECONDS))

            // Now release the socket and allow transport_ended to run SECOND.
            releasePrefetch.countDown()
            assertTrue("transport_ended reached explicit gate (order A)", transportEndedEntered.await(5, TimeUnit.SECONDS))
            allowTransportEnd.countDown()

            val weekReady = awaitValue(seconds = 3) {
                adapter.state.value.takeIf { it.period == 1 && it.status == "ready" && it.view != null }
            }
            assertNotNull("order A (driver_done then transport_ended) published visible This week", weekReady)
            assertEquals("order A kept This week period", 1, weekReady!!.period)
            assertEquals("order A loaded 6 figures", 6, weekReady.view!!.figures.size)
            assertNull("order A stamped no error", weekReady.words)
            assertEquals(listOf("driver_done_next", "transport_ended"), terminalOrder.toList())
        } finally {
            allowTransportEnd.countDown()
            releasePrefetch.countDown()
            adapter?.shutdown()
            workerExec.shutdownNow()
            graph.nexus?.listening?.shutdown()
            graph.nexus?.stop()
            File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
        }
    }

    /**
     * Second-read risk #1 (prefetch handoff, Order B): `transport_ended` finishes in native BEFORE
     * `driver_done` starts (explicitly gated by holding `postStats` return on `transportEndedDone`,
     * no sleep). The visible This week open must publish cleanly without suppressing `show` or
     * reselecting Today.
     */
    @Test
    fun prefetchHandoffToVisibleWeekTransportEndedBeforeDriverDone() {
        val graph = makeGraph()
        val prefetchArrived = CountDownLatch(1)
        val releasePrefetch = CountDownLatch(1)
        val transportEndedDone = CountDownLatch(1)
        val terminalOrder = CopyOnWriteArrayList<String>()
        val heldFirst = AtomicBoolean(true)
        val firstPost = AtomicBoolean(true)
        var adapter: AccountListening? = null

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    if (heldFirst.compareAndSet(true, false)) {
                        prefetchArrived.countDown()
                        releasePrefetch.await(10, TimeUnit.SECONDS)
                        MockResponse.Builder().code(503).build()
                    } else {
                        standIn.feature("stats")
                    }
                }
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        try {
            graph.resumed.value = false
            standIn.account = 40
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            val session = found("verified session (order B)") {
                nexus.appSession.value?.takeIf { it.verified && it.statsLookback }
            }
            assertEquals("order B signed in as account 40", 40L, session.scope.wire["account"]?.jsonPrimitive?.longOrNull)

            adapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt ->
                    if (firstPost.compareAndSet(true, false)) {
                        val wrapped = StatsAttempt(
                            owner = attempt.owner,
                            source = attempt.source,
                            generation = attempt.generation,
                            call = attempt.call,
                            attempt = attempt.attempt,
                            onAdmit = attempt.onAdmit,
                            onWrite = attempt.onWrite,
                            onTransportEnded = { ask, _ ->
                                attempt.onTransportEnded(ask, attempt)
                                terminalOrder += "transport_ended"
                                transportEndedDone.countDown()
                            },
                        )
                        val res = nexus.postFeature(scope, req, stats = wrapped)
                        // Hold return until transport_ended has committed in native so driver_done
                        // is guaranteed to run strictly SECOND.
                        assertTrue("transport_ended committed before driver_done (order B)", transportEndedDone.await(5, TimeUnit.SECONDS))
                        terminalOrder += "driver_done_next"
                        res
                    } else {
                        nexus.postFeature(scope, req, stats = attempt)
                    }
                },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
            )

            adapter.prefetch(session.scope)
            assertTrue("prefetch arrived on wire (order B)", prefetchArrived.await(5, TimeUnit.SECONDS))

            // Open This week while prefetch is still granted on wire, then release the 503 socket:
            // transport_ended runs FIRST, then postStats returns and submits driver_done SECOND.
            adapter.open(1)
            releasePrefetch.countDown()

            val weekReady = awaitValue(seconds = 3) {
                adapter.state.value.takeIf { it.period == 1 && it.status == "ready" && it.view != null }
            }
            assertNotNull("order B (transport_ended then driver_done) published visible This week", weekReady)
            assertEquals("order B kept This week period", 1, weekReady!!.period)
            assertEquals("order B loaded 6 figures", 6, weekReady.view!!.figures.size)
            assertNull("order B stamped no error", weekReady.words)
            assertEquals(listOf("transport_ended", "driver_done_next"), terminalOrder.toList())
        } finally {
            releasePrefetch.countDown()
            transportEndedDone.countDown()
            adapter?.shutdown()
            graph.nexus?.listening?.shutdown()
            graph.nexus?.stop()
            File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
        }
    }

    /**
     * Second-read risk #2 (worker-led generation change): if the clock rolls past midnight while
     * a summary is in flight, the worker's `transport_ended`/`driver_done` callback causes core's
     * `ReadQueue` to advance from `G` to `G+1` without a UI route call. `AccountListening` must
     * adopt `G+1` under `routeLock` and publish the new day's projection rather than dropping it.
     */
    @Test
    fun workerLedMidnightBoundaryAdvancesGenerationAndPublishesNewDay() {
        val graph = makeGraph()
        val armed = AtomicBoolean(false)
        val heldFirst = AtomicBoolean(true)
        val firstArrived = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    if (armed.get() && heldFirst.compareAndSet(true, false)) {
                        firstArrived.countDown()
                        releaseFirst.await(10, TimeUnit.SECONDS)
                    }
                    standIn.feature("stats")
                }
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        val zone = ZoneId.of("Australia/Brisbane")
        // Start at noon (+10:00) so armMidnight() schedules a 12-hour delay and CANNOT fire during
        // the 5-second wait to rescue the worker-led boundary advance.
        val clock = AtomicReference(Instant.parse("2026-12-20T02:00:00Z")) // 2026-12-20 12:00:00 +10:00
        assertTrue(
            "midnight delay must be hours away so timer cannot rescue worker-led advance",
            StatsCalendar(clock.get(), zone).nextMidnightDelayMs() > 10_000_000L,
        )
        var customListening: AccountListening? = null
        try {
            graph.resumed.value = false
            standIn.account = 41
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

            customListening = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt -> nexus.postFeature(scope, req, stats = attempt) },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
                clockNow = { clock.get() },
                zoneNow = { zone },
            )
            armed.set(true)
            customListening.open(0)
            assertTrue("Dec 20 summary reached wire", firstArrived.await(5, TimeUnit.SECONDS))
            val genBeforeMidnight = customListening.state.value.generation
            assertTrue("initial generation recorded", genBeforeMidnight > 0L)

            // Roll clock past midnight WITHOUT calling boundary() or open(): only the worker's
            // transport_ended/driver_done callback sees 2026-12-21 and advances core to G+1!
            clock.set(Instant.parse("2026-12-20T14:00:05Z")) // 2026-12-21 00:00:05 +10:00
            releaseFirst.countDown()

            val rolledReady = awaitValue(seconds = 5) {
                customListening.state.value.takeIf {
                    it.period == 0 && it.status == "ready" && it.view != null &&
                        it.range?.get("day")?.jsonPrimitive?.contentOrNull == "2026-12-21"
                }
            }
            assertNotNull("worker-led midnight generation advance must publish Dec 21 view", rolledReady)
            assertTrue("generation advanced past Dec 20", rolledReady!!.generation > genBeforeMidnight)
            assertEquals("Dec 21 view has 6 figures", 6, rolledReady.view!!.figures.size)
        } finally {
            releaseFirst.countDown()
            customListening?.shutdown()
        }
    }

    /**
     * Second-read risk #3 (shutdown): cancelling `AccountListening` via `shutdown()` while a
     * retained `prepare` is queued or suspended must submit `driver_done(Stopped)` exactly once so
     * the native `ReadQueue` slot drains and a subsequent adapter on the same account loads cleanly.
     */
    @Test
    fun shutdownRetiresRetainedAttemptSoReentryLoadsCleanly() {
        val graph = makeGraph()
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        var firstAdapter: AccountListening? = null
        var secondAdapter: AccountListening? = null
        try {
            graph.resumed.value = false
            standIn.account = 42
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

            // Use a queued manual dispatcher so `open(0)` retains the native `prepare` and
            // `shutdown()` cancels `workers` deterministically BEFORE the coroutine body starts.
            val queued = ConcurrentLinkedQueue<Runnable>()
            val pausedDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    queued.add(block)
                }
            }
            firstAdapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt -> nexus.postFeature(scope, req, stats = attempt) },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
                workerDispatcher = pausedDispatcher,
            )
            firstAdapter.open(0)
            assertTrue("both midnight and prepare runnables were queued before shutdown (size=${queued.size})", queued.size >= 2)

            // Shut down synchronously WITHOUT draining `queued`: this isolates shutdown()'s
            // synchronous retirement from the CoroutineStart.ATOMIC worker finally fallback.
            firstAdapter.shutdown()
            firstAdapter = null

            // A fresh adapter on the same account MUST load cleanly while firstAdapter's queued
            // worker runnables have still NEVER executed.
            secondAdapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt -> nexus.postFeature(scope, req, stats = attempt) },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
            )
            secondAdapter.open(0)
            val ready = awaitValue(seconds = 5) {
                secondAdapter.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
            }
            assertNotNull("re-entry adapter must load cleanly BEFORE queued worker runnables drain", ready)
            assertEquals("re-entry loaded 6 figures", 6, ready!!.view!!.figures.size)
            assertNull("no error words stamped", ready.words)

            // Now drain the cancelled queued runnables and verify they are no-ops and do not disturb secondAdapter.
            while (true) {
                val task = queued.poll() ?: break
                task.run()
            }
            Thread.sleep(150)
            val afterDrain = secondAdapter.state.value
            assertEquals("secondAdapter stays ready after draining cancelled runnables", "ready", afterDrain.status)
            assertEquals("secondAdapter keeps 6 figures after drain", 6, afterDrain.view?.figures?.size)
            assertNull("secondAdapter has no error after drain", afterDrain.words)
        } finally {
            firstAdapter?.shutdown()
            secondAdapter?.shutdown()
        }
    }

    /**
     * R-PS5 round 2 must-fix #2a: an older Partial projection paused immediately after native
     * `current` guard succeeds must not overwrite a newer Ready projection (same generation)
     * and drop the first-song line.
     */
    @Test
    fun olderPartialProjectionCannotOverwriteNewerReadyWithFirstSong() {
        val graph = makeGraph()
        val firstHeardGate = CountDownLatch(1)
        val partialPassedGuard = CountDownLatch(1)
        val releasePartial = CountDownLatch(1)
        val partialFinished = CountDownLatch(1)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) {
                        firstHeardGate.await(10, TimeUnit.SECONDS)
                        standIn.feature("lookback_first_heard", day = day)
                    } else {
                        standIn.feature("lookback", day = day)
                    }
                }
                else -> standIn.there(request)
            }
        }
        try {
            graph.resumed.value = false
            standIn.account = 43
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

            nexus.listening.aroundPublishForTests = { _, _, _, _, _, status, publish ->
                if (status == "partial") {
                    partialPassedGuard.countDown()
                    firstHeardGate.countDown()
                    releasePartial.await(10, TimeUnit.SECONDS)
                    publish()
                    partialFinished.countDown()
                } else {
                    publish()
                }
            }

            nexus.listening.open(0)
            assertTrue("Partial projection passed current guard", partialPassedGuard.await(10, TimeUnit.SECONDS))
            val ready = awaitValue(seconds = 10) {
                nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view?.firstSong != null }
            }
            assertNotNull("Ready with first-song line published while Partial was paused", ready)

            releasePartial.countDown()
            assertTrue("Paused Partial projection finished", partialFinished.await(10, TimeUnit.SECONDS))

            val after = nexus.listening.state.value
            assertEquals("Newer Ready status must stand after stale Partial resumes", "ready", after.status)
            assertNotNull("First-song line must stand after stale Partial resumes", after.view?.firstSong)
        } finally {
            firstHeardGate.countDown()
            releasePartial.countDown()
            graph.nexus?.listening?.aroundPublishForTests = null
        }
    }

    /**
     * R-PS5 round 2 must-fix #2b: an older candidate-revision projection paused immediately after
     * native `current` guard succeeds must not overwrite a newer library-match projection at the
     * same sequence and revert the resolved artist openId.
     */
    @Test
    fun olderCandidateProjectionCannotOverwriteNewerLibraryMatchAtSameSequence() {
        val graph = makeGraph()
        val rev0PassedGuard = CountDownLatch(1)
        val releaseRev0 = CountDownLatch(1)
        val rev0Finished = CountDownLatch(1)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        try {
            graph.resumed.value = false
            standIn.account = 44
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

            nexus.listening.aroundPublishForTests = { _, _, _, _, rev, status, publish ->
                if (status == "ready" && rev == 0L) {
                    rev0PassedGuard.countDown()
                    releaseRev0.await(10, TimeUnit.SECONDS)
                    publish()
                    rev0Finished.countDown()
                } else {
                    publish()
                }
            }

            nexus.listening.open(0, StatsCandidates())
            assertTrue("rev-0 Ready projection passed current guard", rev0PassedGuard.await(10, TimeUnit.SECONDS))

            // Library loads while rev-0 is paused after guard -> bumps activeCandidatesRev to 1 at same sequence.
            nexus.listening.updateCandidates(StatsCandidates(artists = listOf("art-lantern" to "Lantern Crew")))
            val rev1 = awaitValue(seconds = 10) {
                nexus.listening.state.value.takeIf { s ->
                    s.period == 0 && s.status == "ready" && s.revision == 1L &&
                        s.view?.sections?.filterIsInstance<org.medianexus.music.ui.stats.StatsSection.Shelf>()
                            ?.flatMap { it.rows }?.any { it.openId == "art-lantern" } == true
                }
            }
            assertNotNull("Newer rev-1 projection with resolved artist openId published", rev1)

            releaseRev0.countDown()
            assertTrue("Paused rev-0 projection finished", rev0Finished.await(10, TimeUnit.SECONDS))

            val after = nexus.listening.state.value
            assertEquals("Newer candidate revision must stand", 1L, after.revision)
            val openIds = after.view?.sections.orEmpty()
                .filterIsInstance<org.medianexus.music.ui.stats.StatsSection.Shelf>()
                .flatMap { it.rows }.mapNotNull { it.openId }
            assertTrue("Resolved artist openId must not revert; saw $openIds", "art-lantern" in openIds)
        } finally {
            releaseRev0.countDown()
            graph.nexus?.listening?.aroundPublishForTests = null
        }
    }

    /**
     * R-PS5 round 2 must-fix #2c: an older Loading projection paused immediately after native
     * `current` guard succeeds must not overwrite a newer Ready projection and put Loading back
     * over figures.
     */
    @Test
    fun olderLoadingProjectionCannotOverwriteNewerReadyFigures() {
        val graph = makeGraph()
        val summaryGate = CountDownLatch(1)
        val loadingPassedGuard = CountDownLatch(1)
        val releaseLoading = CountDownLatch(1)
        val loadingFinished = CountDownLatch(1)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    summaryGate.await(10, TimeUnit.SECONDS)
                    standIn.feature("stats")
                }
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        try {
            graph.resumed.value = false
            standIn.account = 45
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

            nexus.listening.aroundPublishForTests = { _, _, _, _, _, status, publish ->
                if (status == "loading") {
                    loadingPassedGuard.countDown()
                    summaryGate.countDown()
                    releaseLoading.await(10, TimeUnit.SECONDS)
                    publish()
                    loadingFinished.countDown()
                } else {
                    publish()
                }
            }

            nexus.listening.open(0)
            assertTrue("Loading projection passed current guard", loadingPassedGuard.await(10, TimeUnit.SECONDS))
            val ready = awaitValue(seconds = 10) {
                nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null && it.view.starts > 0L }
            }
            assertNotNull("Ready figures published while Loading was paused", ready)

            releaseLoading.countDown()
            assertTrue("Paused Loading projection finished", loadingFinished.await(10, TimeUnit.SECONDS))

            val after = nexus.listening.state.value
            assertEquals("Ready status must stand after stale Loading resumes", "ready", after.status)
            assertNotNull("Figures must remain visible after stale Loading resumes", after.view)
        } finally {
            summaryGate.countDown()
            releaseLoading.countDown()
            graph.nexus?.listening?.aroundPublishForTests = null
        }
    }

    /**
     * R-PS5 round 2 must-fix #3a: a history-life change while stats is visible must not leave a
     * queued reopen of the old period that undoes a subsequent chip tap.
     */
    @Test
    fun staleSessionReopenCannotUndoTappedPeriodAfterLifeChange() {
        val graph = makeGraph()
        val life = java.util.concurrent.atomic.AtomicLong(1L)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats", life = life.get())
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", life = life.get(), day = day)
                    else standIn.feature("lookback", life = life.get(), day = day)
                }
                "/nexus/api/grant" -> standIn.feature("granted", life = life.get())
                "/nexus/api/delete-listening-data" -> {
                    life.set(2L)
                    standIn.feature("signed_out", life = 2L)
                }
                else -> standIn.there(request)
            }
        }
        var adapter: AccountListening? = null
        try {
            graph.resumed.value = false
            standIn.account = 46
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            val scope1 = found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback }?.scope }

            val pauseWorkers = AtomicBoolean(false)
            val queued = ConcurrentLinkedQueue<Runnable>()
            val toggleDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    if (pauseWorkers.get()) queued.add(block) else Dispatchers.IO.dispatch(context, block)
                }
            }
            adapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt -> nexus.postFeature(scope, req, stats = attempt) },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
                workerDispatcher = toggleDispatcher,
            )

            // Open Today (period 0) at life 1 and wait until loaded.
            adapter.open(0)
            val loadedLife1 = awaitValue(seconds = 10) {
                adapter.state.value.takeIf { it.period == 0 && it.status == "ready" && it.scope == scope1 && it.view != null }
            }
            assertNotNull("Today loaded at life 1", loadedLife1)

            // Move the session's history life to 2 (as if from another device).
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            nexus.network(true)
            val deleted = runBlocking { nexus.listening.delete(scope1, "a password long enough") }
            assertTrue("fixture delete moved life to 2: $deleted", deleted is ListeningResult.Done)
            val session2 = found("life-2 session") { nexus.appSession.value?.takeIf { it.scope.life == JsonPrimitive(2) } }

            // Pause worker dispatch across sessionChanged so any queued reopen is captured deterministically.
            pauseWorkers.set(true)
            adapter.sessionChanged(session2)
            val capturedReopens = mutableListOf<Runnable>()
            while (true) {
                capturedReopens += queued.poll() ?: break
            }

            // Person taps This week (period 1) for the new session, then any paused reopen runs.
            pauseWorkers.set(false)
            adapter.open(1)
            capturedReopens.forEach(Runnable::run)
            assertEquals("Selected period must remain 1, not revert to 0", 1, adapter.state.value.period)

            val loadedWeek = awaitValue(seconds = 10) {
                adapter.state.value.takeIf { it.period == 1 && it.status == "ready" && it.scope == session2.scope && it.view != null }
            }
            assertNotNull("Tapped period 1 must load at life 2; state=${adapter.state.value}", loadedWeek)
            assertEquals("Selected period must remain 1, not revert to 0", 1, adapter.state.value.period)
        } finally {
            adapter?.shutdown()
        }
    }

    /**
     * R-PS5 round 2 must-fix #3b: a history-life change followed by leaving the page must not
     * allow a paused reopen to re-attach a new owner/source or issue requests after leave.
     */
    @Test
    fun staleSessionReopenCannotAttachAfterLeave() {
        val graph = makeGraph()
        val life = java.util.concurrent.atomic.AtomicLong(1L)
        val statsRequests = AtomicInteger(0)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    statsRequests.incrementAndGet()
                    standIn.feature("stats", life = life.get())
                }
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", life = life.get(), day = day)
                    else standIn.feature("lookback", life = life.get(), day = day)
                }
                "/nexus/api/grant" -> standIn.feature("granted", life = life.get())
                "/nexus/api/delete-listening-data" -> {
                    life.set(2L)
                    standIn.feature("signed_out", life = 2L)
                }
                else -> standIn.there(request)
            }
        }
        var adapter: AccountListening? = null
        try {
            graph.resumed.value = false
            standIn.account = 47
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            val scope1 = found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback }?.scope }

            val pauseWorkers = AtomicBoolean(false)
            val queued = ConcurrentLinkedQueue<Runnable>()
            val toggleDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    if (pauseWorkers.get()) queued.add(block) else Dispatchers.IO.dispatch(context, block)
                }
            }
            adapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt -> nexus.postFeature(scope, req, stats = attempt) },
                machineId = nexus::statsMachine,
                offlineFlag = nexus::statsOffline,
                revokeCall = nexus::revokeStats,
                workerDispatcher = toggleDispatcher,
            )

            adapter.open(0)
            assertNotNull(
                "Today loaded at life 1",
                awaitValue(seconds = 10) { adapter.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null } },
            )

            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            nexus.network(true)
            val deleted = runBlocking { nexus.listening.delete(scope1, "a password long enough") }
            assertTrue("fixture delete moved life to 2: $deleted", deleted is ListeningResult.Done)
            val session2 = found("life-2 session") { nexus.appSession.value?.takeIf { it.scope.life == JsonPrimitive(2) } }

            pauseWorkers.set(true)
            adapter.sessionChanged(session2)
            val capturedReopens = mutableListOf<Runnable>()
            while (true) {
                capturedReopens += queued.poll() ?: break
            }

            // Person leaves Your stats before any paused reopen runs.
            adapter.leave()
            val requestsAfterLeave = statsRequests.get()
            pauseWorkers.set(false)
            capturedReopens.forEach(Runnable::run)

            assertEquals("No owner must be attached after leave", 0L, adapter.state.value.owner)
            assertEquals("No source must be attached after leave", 0L, adapter.state.value.source)
            assertEquals("No stats request may fire after leave", requestsAfterLeave, statsRequests.get())
        } finally {
            adapter?.shutdown()
        }
    }

    /**
     * R-PS5 round 2 must-fix #3c: after `sessionChanged` resets on offline/unverified, recovering
     * the exact same scope and calling `open(period)` must reselect immediately (invalidating the
     * `alreadySelected` shortcut) without waiting for a 20-second tick.
     */
    @Test
    fun sameScopeRecoveryAfterResetReopensWithoutWaitingForTick() {
        val graph = makeGraph()
        val offline = AtomicBoolean(false)
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/lookback" -> {
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }
        var adapter: AccountListening? = null
        try {
            graph.resumed.value = false
            standIn.account = 48
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            val onlineSession = found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

            adapter = AccountListening(
                currentScope = { nexus.appSession.value?.scope },
                post = { scope, req -> nexus.postFeature(scope, req) },
                clearHistory = {},
                coreScope = nexus::coreSession,
                postStats = { scope, req, attempt -> nexus.postFeature(scope, req, stats = attempt) },
                machineId = nexus::statsMachine,
                offlineFlag = { offline.get() || nexus.statsOffline() },
                revokeCall = nexus::revokeStats,
            )

            adapter.open(0)
            assertNotNull(
                "Today loaded before offline reset",
                awaitValue(seconds = 10) { adapter.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null } },
            )

            // Same scope goes offline -> native reset clears queue selection.
            offline.set(true)
            adapter.sessionChanged(onlineSession.copy(offline = true))
            assertEquals("cleared", adapter.state.value.status)

            // Same scope recovers online -> open(0) must restore immediately (no tick/refresh).
            offline.set(false)
            adapter.sessionChanged(onlineSession)
            adapter.open(0)
            val recovered = awaitValue(seconds = 5) {
                adapter.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
            }
            assertNotNull("Same-scope recovery must reopen without waiting for a tick; state=${adapter.state.value}", recovered)
        } finally {
            adapter?.shutdown()
        }
    }

    /**
     * PHONE-S5-FOLLOW Item B(i) (R-PS5 round 2): backgrounding straight after a foreground sign-in
     * must retire the prefetch-only owner so an in-flight Summary cannot trigger follow-on stats
     * reads (/events/lookback or /events/overview) while paused.
     */
    @Test
    fun backgroundAfterForegroundSignInRetiresPrefetchAndSendsNoFollowOnReadsWhilePaused() {
        val graph = makeGraph()
        val summaryArrived = CountDownLatch(1)
        val releaseSummary = CountDownLatch(1)
        val heldFirstSummary = AtomicBoolean(true)
        val followOnReads = AtomicInteger(0)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    if (heldFirstSummary.compareAndSet(true, false)) {
                        summaryArrived.countDown()
                        releaseSummary.await(10, TimeUnit.SECONDS)
                    }
                    standIn.feature("stats")
                }
                "/nexus/api/events/lookback", "/nexus/api/events/overview" -> {
                    followOnReads.incrementAndGet()
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if (request.url.encodedPath == "/nexus/api/events/lookback") {
                        if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                        else standIn.feature("lookback", day = day)
                    } else {
                        standIn.feature("overview")
                    }
                }
                else -> standIn.there(request)
            }
        }
        try {
            graph.resumed.value = true
            standIn.account = 51
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus = graph.nexus!!
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

            // Foreground sign-in starts Today prefetch Summary; before it answers, user backgrounds.
            assertTrue("startup prefetch summary reached wire", summaryArrived.await(10, TimeUnit.SECONDS))
            graph.resumed.value = false
            // Allow Graph.resumed collector to call appBackgrounded() before releasing Summary.
            Thread.sleep(150)
            releaseSummary.countDown()

            // Wait while paused: completing the Summary must NOT launch follow-on lookback/overview reads.
            Thread.sleep(500)
            assertEquals(
                "Backgrounding after foreground sign-in must send no follow-on prefetch reads while paused",
                0,
                followOnReads.get(),
            )
        } finally {
            releaseSummary.countDown()
        }
    }

    /**
     * PHONE-S5-FOLLOW Item B(ii) (R-PS5 round 2): signing out and back in to the same account
     * without ever opening Your stats must retire the prefetch-only owner on sign-out so the
     * second foreground sign-in still gets its warm-up prefetch.
     */
    @Test
    fun signOutAndBackInWithoutOpeningStatsStillGetsNextWarmUpPrefetch() {
        val graph = makeGraph()
        val statsSummaryCalls = AtomicInteger(0)
        val lookbackCalls = AtomicInteger(0)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWith("stats_overview", "stats_lookback")
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    statsSummaryCalls.incrementAndGet()
                    standIn.feature("stats")
                }
                "/nexus/api/events/lookback" -> {
                    lookbackCalls.incrementAndGet()
                    val body = request.body?.utf8().orEmpty()
                    val day = requestedDay(body)
                    if ("\"heard_30s\"" in body) standIn.feature("lookback_first_heard", day = day)
                    else standIn.feature("lookback", day = day)
                }
                else -> standIn.there(request)
            }
        }

        graph.resumed.value = true
        standIn.account = 52
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        found("first verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

        // First foreground sign-in completes warm-up prefetch without ever opening Your stats.
        found("first warm-up prefetch completed") {
            Unit.takeIf { statsSummaryCalls.get() >= 1 && lookbackCalls.get() >= 2 }
        }
        val summaryAfterFirst = statsSummaryCalls.get()
        val lookbackAfterFirst = lookbackCalls.get()

        // Sign out without opening Your stats.
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        found("signed out") { Unit.takeIf { nexus.appSession.value == null && nexus.shown.value?.screen == "sign_in" } }
        Thread.sleep(150)

        // Sign back in to the same account in the foreground: must get a fresh warm-up prefetch.
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        found("second verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }

        val secondPrefetchRan = awaitValue(seconds = 5) {
            Unit.takeIf { statsSummaryCalls.get() > summaryAfterFirst && lookbackCalls.get() > lookbackAfterFirst }
        }
        assertNotNull(
            "Second foreground sign-in after sign-out without opening Your stats must still run warm-up prefetch " +
                "(summary $summaryAfterFirst -> ${statsSummaryCalls.get()}, lookback $lookbackAfterFirst -> ${lookbackCalls.get()})",
            secondPrefetchRan,
        )
    }

    @Test
    fun missingBarsAreRejectedRatherThanInventingAnEmptyChart() {
        val missing = Json.parseToJsonElement(
            """{"starts":4,"habits":[{"title":"Days","range":"April","scale":"4 starts"}]}""",
        ).jsonObject
        val error = runCatching { StatsView.fromCoreJson(missing) }.exceptionOrNull()
        // RED checkpoint line 1800 missing bars rejected
        assertTrue("missing bars rejected", error is kotlinx.serialization.SerializationException)
        val legacy = StatsView.fromCoreJson(buildJsonObject {}, legacyOverview = true)
        assertTrue(legacy.habits.isEmpty())
        assertEquals("", legacy.habitsNote)
        val note = StatsView.fromCoreJson(buildJsonObject { put("habits_note", "Incomplete") })
        assertEquals(0L, note.starts)
        assertEquals("Incomplete", note.habitsNote)
    }
}
