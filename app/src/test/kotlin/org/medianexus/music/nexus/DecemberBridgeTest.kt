package org.medianexus.music.nexus

import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.DatabasesClosed
import org.medianexus.music.Graph
import org.medianexus.music.core.Core
import org.medianexus.music.graph
import org.medianexus.music.store.SecretBox
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * PHONE-7D-BRIDGE (unit 1) tests: shared LBQ December selection, verbatim core `DecemberView`
 * projection, `heard_30s`-only lookback POST, every withdrawal hook (session change, sign-out,
 * calendar rollback/rekey, delete completed, hide/restore after Off->On, pending SwitchOff vs
 * comparison-only press), and end-to-end `recap_wanted` / `recap_unwanted` demand refcounting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class DecemberBridgeTest {
    @get:Rule val databasesClosed = DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()

        private const val CHOICE = "/nexus/api/events/recap/choice"
        private const val STATS = "/nexus/api/events/stats"
        private const val LOOKBACK = "/nexus/api/events/lookback"
        private const val OVERVIEW = "/nexus/api/events/overview"
        private const val SEND = "/nexus/api/events/send"
        private val NOON_BRISBANE: Instant = Instant.parse("2027-01-02T02:00:00Z") // 12:00:00 +10:00
        private val BRISBANE: ZoneId = ZoneId.of("Australia/Brisbane")
        private val CHOSEN = Regex("\"choice\"\\s*:\\s*(null|\"([a-z_]+)\")")
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val lookbackBodies = CopyOnWriteArrayList<JsonObject>()
    private val choiceCalls = CopyOnWriteArrayList<String>()
    private val choiceReadNanos = CopyOnWriteArrayList<Long>()
    private val overviewCount = AtomicInteger(0)

    @Volatile private var recording = "on"
    @Volatile private var inComparisons = true
    @Volatile private var life = 1L
    @Volatile private var holdSwitchOff: CountDownLatch? = null
    @Volatile private var switchOffArrived: CountDownLatch? = null
    @Volatile private var holdStats: CountDownLatch? = null
    @Volatile private var statsArrived: CountDownLatch? = null

    @Before
    fun start() {
        standIn.backendThere = true
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        holdSwitchOff?.countDown()
        holdStats?.countDown()
        try {
            retire(app.graph)
        } finally {
            standIn.stop()
            File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
        }
    }

    private fun retire(graph: Graph) {
        graph.nexus?.listening?.shutdown()
        graph.nexus?.stop()
        graph.http.dispatcher.cancelAll()
        val closing = graph.accounts.state.value?.close()
        runBlocking {
            withTimeout(30_000) {
                graph.scope.coroutineContext[Job]?.cancelAndJoin()
                closing?.join()
            }
        }
        graph.http.connectionPool.evictAll()
    }

    private fun plainGraph(): Graph {
        retire(app.graph)
        return Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }
    }

    private fun helloWithDecember(): MockResponse {
        val plain = standIn.feature("hello_recap")
        val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
        val extra = listOf("recap_choice_1", "stats_overview", "stats_lookback", "held_history_1").map(::JsonPrimitive)
        val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + extra)))
        return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
    }

    private fun wireServer() {
        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> helloWithDecember()
                "/nexus/api/events/held" -> standIn.feature("history_open", life = life)
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice", life = life)
                CHOICE -> {
                    val word = CHOSEN.find(request.body!!.utf8())?.groupValues?.get(2).orEmpty()
                    if (word == "off") {
                        switchOffArrived?.countDown()
                        holdSwitchOff?.await(30, TimeUnit.SECONDS)
                    }
                    val kind = word.ifEmpty { "read" }
                    if (kind == "read") choiceReadNanos += System.nanoTime()
                    choiceCalls += kind
                    when (word) {
                        "off" -> { recording = "off"; inComparisons = false }
                        "on" -> { recording = "on"; inComparisons = true }
                        "leave_comparisons" -> inComparisons = false
                        "rejoin_comparisons" -> inComparisons = true
                    }
                    standIn.recapState(recording, life, inComparisons)
                }
                STATS -> {
                    statsArrived?.countDown()
                    holdStats?.await(30, TimeUnit.SECONDS)
                    standIn.feature("stats", life = life, change = 5L)
                }
                LOOKBACK -> {
                    val query = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("query").jsonObject
                    lookbackBodies += query
                    val kind = if (query["rule"]?.jsonPrimitive?.content == "heard_30s") "lookback_first_heard" else "lookback"
                    standIn.feature(kind, life = life, change = 5L, day = "2026-12-08")
                }
                OVERVIEW -> {
                    overviewCount.incrementAndGet()
                    standIn.feature("overview", life = life, change = 5L)
                }
                SEND -> {
                    val events = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("events").jsonArray
                    standIn.feature("events_taken", life = life, ids = events.map { (it.jsonObject.getValue("id") as JsonPrimitive).content })
                }
                "$SEND/recap" -> {
                    val events = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("events").jsonArray
                    standIn.feature("recap_events_taken", life = life, ids = events.map { (it.jsonObject.getValue("id") as JsonPrimitive).content })
                }
                "/nexus/api/grant" -> standIn.feature("granted", life = life)
                "/nexus/api/delete-listening-data" -> {
                    life += 1
                    standIn.feature("signed_out", life = life)
                }
                else -> standIn.there(request)
            }
        }
    }

    private fun <T : Any> waitFor(what: String, seconds: Long = 4, look: () -> T?): T = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var v = look()
            while (v == null) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                delay(20)
                v = look()
            }
            v
        } ?: throw AssertionError("timed out waiting for $what; asked=${standIn.asked.toList()}")
    }

    private fun lookbackSummary(): String = lookbackBodies.joinToString(prefix = "[", postfix = "]") {
        "${it["rule"]?.jsonPrimitive?.content}:${it["from_date"]?.jsonPrimitive?.content}..${it["through_date"]?.jsonPrimitive?.content}@${it["fallback_offset_min"]?.jsonPrimitive?.content}"
    }

    private fun signedInDecember(
        clock: AtomicReference<Instant> = AtomicReference(NOON_BRISBANE),
        zone: AtomicReference<ZoneId> = AtomicReference(BRISBANE),
    ): Pair<Nexus, AccountListening> {
        val graph = plainGraph()
        graph.resumed.value = true
        wireServer()
        standIn.signIn(app, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = checkNotNull(graph.nexus)
        waitFor("recording notice", seconds = 10) { nexus.shown.value?.notice }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        waitFor("verified lookback session", seconds = 10) { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }
        waitFor("journal scope", seconds = 10) { graph.recording.scope() }
        waitFor("recap choice on", seconds = 10) { nexus.recapChoice.value?.takeIf { it.switchOn == true && !it.working } }
        // Sign-in on a resumed graph launches Today prefetch (Graph.kt:469 -> all_starts lookback).
        // Wait for it to finish and drain HTTP/worker threads before clearing recorded bodies.
        waitFor("sign-in prefetch lookback", seconds = 10) {
            lookbackBodies.firstOrNull { it["rule"]?.jsonPrimitive?.content == "all_starts" }
        }
        settleWorker(nexus)
        val listening = nexus.listening
        listening.clockNowForTests = { clock.get() }
        listening.zoneNowForTests = { zone.get() }
        lookbackBodies.clear()
        overviewCount.set(0)
        return nexus to listening
    }

    @Test
    fun decemberOpenProjectsCoreViewVerbatimAndPostsOnlyHeard30s() {
        val clock = AtomicReference(NOON_BRISBANE.minusMillis(1))
        val (nexus, listening) = signedInDecember(clock)
        // A late sign-in reply can queue app_taken behind settleWorker's marker.
        // Sample both instants in one worker turn so sessionChanged cannot supersede
        // either refresh between its native decision and the immediate flow read.
        val (before, noon) = accountWorker(nexus).submit<Pair<DecemberEntryState, DecemberEntryState>> {
            listening.refreshDecemberEntry()
            val early = listening.decemberEntry.value
            clock.set(NOON_BRISBANE)
            listening.refreshDecemberEntry()
            early to listening.decemberEntry.value
        }.get(10, TimeUnit.SECONDS)
        assertFalse("entry hidden one millisecond before noon", before.shown)
        assertEquals("next boundary is noon", NOON_BRISBANE.toEpochMilli(), before.nextBoundaryMs)
        assertTrue("entry shown at noon", noon.shown)
        assertEquals("Your December 2026", noon.label)

        listening.openDecember()
        val ready = waitFor("december ready") {
            listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null }
        }
        val view = checkNotNull(ready.viewJson)
        assertEquals("Your December 2026", view["title"]?.jsonPrimitive?.content)
        assertEquals("ready", view["status"]?.jsonPrimitive?.content)
        assertNotNull(view["about"] as? JsonObject)
        assertTrue("blocks non-empty", (view["blocks"] as? JsonArray).orEmpty().isNotEmpty())
        assertEquals("no overview fallback; bodies=${lookbackSummary()}", 0, overviewCount.get())
        assertTrue("lookback posted; bodies=${lookbackSummary()}", lookbackBodies.isNotEmpty())
        assertTrue("only heard_30s lookback; bodies=${lookbackSummary()}", lookbackBodies.all { it["rule"]?.jsonPrimitive?.content == "heard_30s" })
        assertTrue("fixed Dec dates; bodies=${lookbackSummary()}", lookbackBodies.all {
            it["from_date"]?.jsonPrimitive?.content == "2026-12-01" &&
                it["through_date"]?.jsonPrimitive?.content == "2026-12-31"
        })
        assertNull("parent stats firstMs untouched by December", listening.state.value.firstMs)
    }

    @Test
    fun decemberWithdrawalHook_sessionChangeAndSignOut() {
        val (nexus, listening) = signedInDecember()
        listening.openDecember()
        waitFor("december ready") { listening.decemberState.value.takeIf { it.status == "ready" } }
        val session = checkNotNull(nexus.appSession.value)

        // Lost stats_lookback withdraws synchronously.
        listening.sessionChanged(session.copy(statsLookback = false))
        assertEquals("cleared", listening.decemberState.value.status)
        assertNull(listening.decemberState.value.viewJson)
        assertTrue("withdrawn on lost stats_lookback", listening.decemberState.value.withdrawn)

        // Fresh open, then sign-out (sessionChanged(null)) withdraws synchronously.
        listening.openDecember()
        waitFor("december ready again") { listening.decemberState.value.takeIf { it.status == "ready" } }
        listening.sessionChanged(null)
        assertEquals("cleared", listening.decemberState.value.status)
        assertNull(listening.decemberState.value.viewJson)
        assertTrue("withdrawn on sign-out", listening.decemberState.value.withdrawn)
        assertFalse("entry hidden after sign-out", listening.decemberEntry.value.shown)
    }

    @Test
    fun decemberWithdrawalHook_calendarRollbackAndOffsetRekey() {
        val clock = AtomicReference(NOON_BRISBANE)
        val zone = AtomicReference(BRISBANE)
        val (_, listening) = signedInDecember(clock, zone)
        listening.openDecember()
        waitFor("december ready") { listening.decemberState.value.takeIf { it.status == "ready" } }

        // Timezone offset change while still after noon rekeys lookback with new offset.
        val beforePosts = lookbackBodies.size
        zone.set(ZoneId.of("UTC+02:00"))
        clock.set(Instant.parse("2027-01-02T11:00:00Z")) // 13:00 +02:00
        listening.calendarChanged()
        waitFor("rekeyed lookback with +120") {
            lookbackBodies.drop(beforePosts).firstOrNull { it["fallback_offset_min"]?.jsonPrimitive?.content == "120" }
        }

        // Clock rollback before 2 Jan 2027 noon withdraws synchronously.
        zone.set(BRISBANE)
        clock.set(NOON_BRISBANE.minusSeconds(60))
        listening.calendarChanged()
        assertEquals("cleared", listening.decemberState.value.status)
        assertNull(listening.decemberState.value.viewJson)
        assertTrue("withdrawn on rollback before noon", listening.decemberState.value.withdrawn)
        assertFalse(listening.decemberEntry.value.shown)
        assertNotNull("hidden entry keeps nextBoundaryMs for noon", listening.decemberEntry.value.nextBoundaryMs)
    }

    private fun <T> clockRunning(work: suspend () -> T): T {
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val ticker = Thread {
            try {
                while (running.get()) {
                    ShadowSystemClock.advanceBy(Duration.ofMillis(250))
                    Thread.sleep(25)
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        try {
            return runBlocking { work() }
        } finally {
            running.set(false)
            ticker.interrupt()
            ticker.join()
        }
    }

    @Test
    fun decemberWithdrawalHook_deleteCompleted() {
        val (nexus, listening) = signedInDecember()
        listening.openDecember()
        waitFor("december ready") { listening.decemberState.value.takeIf { it.status == "ready" } }
        val scope = checkNotNull(nexus.appSession.value?.scope)

        val res = clockRunning { listening.delete(scope, "a password long enough") }
        assertTrue(
            "delete completed: $res; session=${nexus.appSession.value}; asked=${standIn.asked.toList()}",
            res is ListeningResult.Done,
        )
        assertEquals("cleared", listening.decemberState.value.status)
        assertNull(listening.decemberState.value.viewJson)
        assertTrue("withdrawn after delete completed", listening.decemberState.value.withdrawn)
    }

    @Test
    fun decemberWithdrawalHook_hideAndRestoreBlockedAfterOffOn() {
        val (nexus, listening) = signedInDecember()
        listening.openDecember()
        waitFor("december ready") { listening.decemberState.value.takeIf { it.status == "ready" } }

        // Normal hide -> restore while still eligible restores cleanly.
        listening.hide()
        assertEquals("cleared", listening.decemberState.value.status)
        assertNull(listening.decemberState.value.viewJson)
        assertFalse("hide alone is not withdrawal", listening.decemberState.value.withdrawn)
        listening.restoreDecember()
        waitFor("restored ready") { listening.decemberState.value.takeIf { it.status == "ready" } }

        // Hide, flip Off -> On while hidden, then restoreDecember(): must withdraw, never revive!
        listening.hide()
        val jScope = checkNotNull(nexus.recapChoice.value?.scope)
        nexus.recapChoose(jScope, RecapPress.SWITCH_OFF)
        waitFor("switched off") { nexus.recapChoice.value?.takeIf { it.switchOn == false && !it.working } }
        nexus.recapChoose(jScope, RecapPress.SWITCH_ON)
        waitFor("switched back on") { nexus.recapChoice.value?.takeIf { it.switchOn == true && !it.working } }
        settleWorker(nexus)
        val postsBeforeRestore = lookbackBodies.size
        listening.restoreDecember()
        settleWorker(nexus)
        assertEquals("cleared", listening.decemberState.value.status)
        assertNull(listening.decemberState.value.viewJson)
        assertTrue("Off->On while hidden must withdraw on restore", listening.decemberState.value.withdrawn)
        assertEquals("no lookback sent for dead visit; bodies=${lookbackSummary()}", postsBeforeRestore, lookbackBodies.size)
    }

    @Test
    fun decemberWithdrawalHook_accessChangedOnSwitchOffAndComparisonKeepsOpen() {
        val (nexus, listening) = signedInDecember()
        listening.openDecember()
        waitFor("december ready") { listening.decemberState.value.takeIf { it.status == "ready" } }
        val jScope = checkNotNull(nexus.recapChoice.value?.scope)

        // Comparison-only press keeps December open.
        nexus.recapChoose(jScope, RecapPress.LEAVE_COMPARISONS)
        waitFor("left comparisons") { nexus.recapChoice.value?.takeIf { it.comparisons == false && !it.working } }
        assertEquals("ready", listening.decemberState.value.status)
        assertFalse("comparison press must not withdraw", listening.decemberState.value.withdrawn)

        // Pending SwitchOff held at server withdraws December immediately before reply returns.
        val arrived = CountDownLatch(1)
        val hold = CountDownLatch(1)
        switchOffArrived = arrived
        holdSwitchOff = hold
        nexus.recapChoose(jScope, RecapPress.SWITCH_OFF)
        assertTrue("switch-off request reached server", arrived.await(10, TimeUnit.SECONDS))
        waitFor("withdrawn while switch-off pending") {
            listening.decemberState.value.takeIf { it.status == "cleared" && it.withdrawn }
        }
        assertNull(listening.decemberState.value.viewJson)
        hold.countDown()
    }

    private fun accountWorker(nexus: Nexus) =
        Nexus::class.java.getDeclaredField("worker").apply { isAccessible = true }.get(nexus) as ScheduledExecutorService

    /** Wait for HTTP calls and a worker marker. A reply can still enqueue work behind that marker. */
    private fun settleWorker(nexus: Nexus) {
        val calls = Nexus::class.java.getDeclaredField("calls").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ThreadPoolExecutor
        val worker = accountWorker(nexus)
        runBlocking {
            withTimeout(15_000) {
                while (true) {
                    while (calls.activeCount > 0 || calls.queue.isNotEmpty()) delay(10)
                    worker.submit {}.get(10, TimeUnit.SECONDS)
                    if (calls.activeCount == 0 && calls.queue.isEmpty()) break
                }
            }
        }
    }

    private fun wakeNexus(nexus: Nexus) {
        val worker = accountWorker(nexus)
        val wake = Nexus::class.java.getDeclaredMethod("wakeAccount").apply { isAccessible = true }
        worker.submit { wake.invoke(nexus) }.get(10, TimeUnit.SECONDS)
    }

    @Test
    fun recapWantedDemandRefcountsAcrossSettingsAndDecemberEndToEnd() {
        val (nexus, _) = signedInDecember()
        // Drain sign-in/prefetch HTTP calls before advancing ShadowSystemClock so no in-flight
        // request expires past CALL_WITHIN_MS + DISPATCH_ROOM_MS (22 s) and invalidates origin.
        settleWorker(nexus)
        val inputs = CopyOnWriteArrayList<String>()
        nexus.onRecapInputForTests = { inputs += it }

        nexus.recapWanted(Nexus.RecapDemand.SETTINGS)
        waitFor("first wanted") { inputs.takeIf { it.count { e -> e == "recap_wanted" } == 1 } }
        settleWorker(nexus)

        nexus.recapWanted(Nexus.RecapDemand.DECEMBER)
        // Leaving Settings while December still demands recap must NOT send recap_unwanted.
        nexus.recapUnwanted(Nexus.RecapDemand.SETTINGS)
        settleWorker(nexus)
        assertEquals("unwanted must stay 0 while DECEMBER still holds demand", 0, inputs.count { it == "recap_unwanted" })

        // Core's in_view stays true so advancing past 15 s and waking performs a live choice poll.
        val readsBefore = choiceCalls.count { it == "read" }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
        wakeNexus(nexus)
        waitFor("live recap read while DECEMBER holds demand") {
            choiceCalls.takeIf { it.count { c -> c == "read" } > readsBefore }
        }
        settleWorker(nexus)

        // Releasing the last holder sends recap_unwanted, cancels wake, and starts zero reads after.
        nexus.recapUnwanted(Nexus.RecapDemand.DECEMBER)
        waitFor("unwanted once last holder leaves") { inputs.takeIf { it.count { e -> e == "recap_unwanted" } == 1 } }
        settleWorker(nexus)
        val releasedAtNanos = System.nanoTime()
        val readsAfter = choiceCalls.count { it == "read" }
        val hellosAfter = standIn.asked.count { it == "GET /nexus/api/hello" }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        wakeNexus(nexus)
        runBlocking { delay(300) }
        settleWorker(nexus)
        assertEquals("no origin re-verify after release; asked=${standIn.asked.toList()}", hellosAfter, standIn.asked.count { it == "GET /nexus/api/hello" })
        assertEquals("no more choice reads after last holder leaves; calls=$choiceCalls; asked=${standIn.asked.toList()}", readsAfter, choiceCalls.count { it == "read" })
        assertEquals("zero choice reads started after release", 0, choiceReadNanos.count { it > releasedAtNanos })
    }

    private fun runEntryRace(listening: AccountListening, whilePaused: () -> Unit) {
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bg = Thread { listening.refreshDecemberEntry() }.apply { isDaemon = true }
        listening.aroundEntryPublishForTests = { state, publish ->
            // Never block the account worker that must process Switch Off.
            if (state.shown && Thread.currentThread() === bg) {
                paused.countDown()
                assertTrue("entry race release timed out", release.await(10, TimeUnit.SECONDS))
            }
            publish()
        }
        bg.start()
        try {
            assertTrue("old shown entry result reached publish barrier", paused.await(10, TimeUnit.SECONDS))
            whilePaused()
            assertFalse("entry hidden immediately after invalidation", listening.decemberEntry.value.shown)
        } finally {
            release.countDown()
            bg.join(10_000)
            listening.aroundEntryPublishForTests = null
        }
        assertFalse("bg entry thread finished", bg.isAlive)
    }

    @Test
    fun lateEntryResultCannotReappearAfterSignOutSwitchOffOrIneligibleReplacement() {
        val (nexus, listening) = signedInDecember()
        val sessionA = checkNotNull(nexus.appSession.value)
        val jScope = checkNotNull(nexus.recapChoice.value?.scope)

        // (1) Replacement by an ineligible account B while an older A=shown result is paused before publish.
        val ineligibleB = sessionA.copy(
            scope = AppScope(JsonObject(sessionA.scope.wire + ("account" to JsonPrimitive("ffffffffffffffff")))),
            statsLookback = false,
        )
        // These two notifications are synthetic. Nexus is still signed in as A, so its
        // worker may legitimately republish A at any time. Give only this test the right
        // to deliver session changes to this adapter. Keeping A as the live scope means
        // the old publication must be rejected by its token, even without a scope change.
        val isolated = AccountListening(nexus, clearHistory = {}, say = {})
        try {
            isolated.clockNowForTests = listening.clockNowForTests
            isolated.zoneNowForTests = listening.zoneNowForTests
            isolated.sessionChanged(sessionA)
            assertTrue("entry shown before replacement", isolated.decemberEntry.value.shown)
            runEntryRace(isolated) { isolated.sessionChanged(ineligibleB) }
            assertFalse("late A=shown must not reappear after ineligible replacement B", isolated.decemberEntry.value.shown)

            // (2) Sign-out while an older A=shown result is paused before publish.
            isolated.sessionChanged(sessionA)
            assertTrue("entry restored for sign-out check", isolated.decemberEntry.value.shown)
            runEntryRace(isolated) { isolated.sessionChanged(null) }
            assertFalse("late A=shown must not reappear after sign-out", isolated.decemberEntry.value.shown)
        } finally {
            isolated.shutdown()
        }

        // (3) Switch Off while an older A=shown result is paused before publish.
        listening.refreshDecemberEntry()
        assertTrue("entry restored for switch-off check", listening.decemberEntry.value.shown)
        runEntryRace(listening) {
            nexus.recapChoose(jScope, RecapPress.SWITCH_OFF)
            waitFor("switched off") { nexus.recapChoice.value?.takeIf { it.switchOn == false && !it.working } }
            settleWorker(nexus)
        }
        assertFalse("late A=shown must not reappear after Switch Off", listening.decemberEntry.value.shown)

        // (4) shutdown() clears any shown entry synchronously.
        nexus.recapChoose(jScope, RecapPress.SWITCH_ON)
        waitFor("switched back on") { nexus.recapChoice.value?.takeIf { it.switchOn == true && !it.working } }
        settleWorker(nexus)
        listening.refreshDecemberEntry()
        assertTrue("entry shown before shutdown", listening.decemberEntry.value.shown)
        listening.shutdown()
        assertFalse("shutdown() must clear decemberEntry", listening.decemberEntry.value.shown)
    }

    @Test
    fun openingDecemberAfterAMonthTurnStartsWithBrowseZero() {
        val (_, listening) = signedInDecember()
        listening.open(4) // Three months, ending in January 2027.
        val stats = waitFor("three-month chart") {
            listening.state.value.takeIf { it.status == "ready" && it.view != null }
        }
        val previous = checkNotNull(stats.view!!.habits.first().previous)
        listening.chooseMonth(stats, previous.token)
        val turned = waitFor("previous month displayed") {
            listening.state.value.takeIf { it.browse == 1L }
        }
        assertEquals(stats.generation, turned.generation)

        listening.openDecember()
        val december = waitFor("December after the month turn") {
            listening.decemberState.value.takeIf { it.status == "ready" && !it.withdrawn }
        }
        assertEquals(turned.owner, december.owner)
        assertEquals(turned.source, december.source)
        assertTrue(december.generation > turned.generation)
        assertEquals(JsonPrimitive("ready"), december.viewJson?.get("status"))

        // DecemberScreenState has no browse field. Re-emit the same native show at
        // the same candidate revision to inspect the stamp without changing pages.
        val out = Core.nexusStats(buildJsonObject {
            put("step", "candidates")
            put("owner", december.owner)
            put("source", december.source)
            put("revision", december.revision)
        }).jsonObject
        val show = out.getValue("effects").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("show"), show["kind"])
        assertEquals(JsonPrimitive(december.generation), show["generation"])
        assertEquals(JsonPrimitive(december.sequence), show["sequence"])
        assertEquals(JsonPrimitive(0L), show["browse"])
    }

    @Test
    fun staleStatsProjectAndHiddenTerminalCannotWithdrawLiveDecember() {
        val (nexus, listening) = signedInDecember()

        // (a) Pause a Stats Project on Default before native `project`, tap December, release Stats Project,
        // then force-refresh December (opening_visit=false): visit must remain bound and fetch ready.
        val statsArmed = java.util.concurrent.atomic.AtomicBoolean(true)
        val statsPaused = CountDownLatch(1)
        val statsRelease = CountDownLatch(1)
        val statsDone = CountDownLatch(1)
        listening.beforeProjectForTests = { page, _, proceed ->
            if (page == "stats" && statsArmed.compareAndSet(true, false)) {
                statsPaused.countDown()
                assertTrue("stats project release timed out", statsRelease.await(10, TimeUnit.SECONDS))
                try {
                    proceed()
                } finally {
                    statsDone.countDown()
                }
            } else {
                proceed()
            }
        }
        try {
            listening.open(0)
            assertTrue("stats project reached barrier", statsPaused.await(10, TimeUnit.SECONDS))
            listening.openDecember()
            waitFor("december ready while stats project held") {
                listening.decemberState.value.takeIf { it.status == "ready" && !it.withdrawn }
            }
        } finally {
            statsRelease.countDown()
        }
        assertTrue("stale stats project completed", statsDone.await(10, TimeUnit.SECONDS))
        listening.beforeProjectForTests = null

        val postsBeforeRefresh = lookbackBodies.size
        listening.refresh(force = true)
        assertFalse(
            "stale Stats project must not wipe december_visit and withdraw December",
            listening.decemberState.value.withdrawn,
        )
        waitFor("fresh december lookback after stale stats project") {
            lookbackBodies.drop(postsBeforeRefresh).firstOrNull { it["rule"]?.jsonPrimitive?.content == "heard_30s" }
        }
        waitFor("december ready after refresh") {
            listening.decemberState.value.takeIf { it.status == "ready" && !it.withdrawn }
        }

        // (b) Hold a December summary call on the wire, hide(), release it so native driver_done returns
        // selected=false at gen_hide, pause before dispatchEffects, restoreDecember() to gen_resumed,
        // then release the held gen_hide response: live gen_resumed December must NOT be withdrawn.
        val arrived = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val dispArmed = java.util.concurrent.atomic.AtomicBoolean(true)
        val dispPaused = CountDownLatch(1)
        val dispRelease = CountDownLatch(1)
        val dispDone = CountDownLatch(1)
        val heldGen = java.util.concurrent.atomic.AtomicLong(-1L)
        statsArrived = arrived
        holdStats = hold
        listening.aroundDispatchForTests = { out, dispatch ->
            if (out["selected"]?.jsonPrimitive?.booleanOrNull == false && dispArmed.compareAndSet(true, false)) {
                heldGen.set(out["generation"]?.jsonPrimitive?.longOrNull ?: -1L)
                dispPaused.countDown()
                assertTrue("hidden dispatch release timed out", dispRelease.await(10, TimeUnit.SECONDS))
                try {
                    dispatch()
                } finally {
                    dispDone.countDown()
                }
            } else {
                dispatch()
            }
        }
        try {
            listening.refresh(force = true)
            assertTrue("december summary arrived at server", arrived.await(10, TimeUnit.SECONDS))
            listening.hide()
            statsArrived = null
            holdStats = null
            hold.countDown()
            assertTrue("hidden terminal driver_done paused before dispatch", dispPaused.await(10, TimeUnit.SECONDS))
            listening.aroundDispatchForTests = null
            listening.restoreDecember()
            val resumed = waitFor("december restored ready at newer gen") {
                listening.decemberState.value.takeIf { it.status == "ready" && !it.withdrawn && it.generation > heldGen.get() }
            }
            assertTrue("resumed gen (${resumed.generation}) > held hidden gen (${heldGen.get()})", resumed.generation > heldGen.get())
            dispRelease.countDown()
            assertTrue("held hidden dispatch finished", dispDone.await(10, TimeUnit.SECONDS))
            assertEquals("held hidden terminal must not withdraw resumed December", "ready", listening.decemberState.value.status)
            assertFalse("resumed December must not be withdrawn", listening.decemberState.value.withdrawn)
            assertEquals("resumed generation preserved", resumed.generation, listening.decemberState.value.generation)
        } finally {
            statsArrived = null
            holdStats = null
            hold.countDown()
            dispRelease.countDown()
            listening.aroundDispatchForTests = null
        }
        settleWorker(nexus)
    }
}
