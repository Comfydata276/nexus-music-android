package org.medianexus.music.nexus

import android.app.Notification
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaSession
import java.io.File
import java.time.Duration
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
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
import org.medianexus.music.graph
import org.medianexus.music.playback.PlaybackService
import org.medianexus.music.store.SecretBox
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.held.openHeld
import org.medianexus.music.ui.settings.HistorySetting
import org.medianexus.music.ui.shell.ConfirmWords
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.stats.StatsPage
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * **A listening history the server holds** (H1), as the app's own driver of the shared core meets
 * it, over HTTPS to the stand-in backend: what is asked of the server and when, what the person's
 * answers send, and what the pages that show the history say meanwhile.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class HeldHistoryTest {
    @get:Rule val databasesClosed = DatabasesClosed()
    @get:Rule val composeAwake = ComposeAwake()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()

        /** What a server of the line says it can do (Jams in the word of today's core, and in the
         *  ones before it). The phone makes use of the first alone. */
        private val NEW = listOf("held_history_1", "jams3", "jams2", "jams", "lyrics_search")
        private const val HELD = "/nexus/api/events/held"
        private const val SEND = "/nexus/api/events/send"
        private const val PASSWORD = "a made up password"
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)

    @Before
    fun start() {
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        try {
            for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
            retire(app.graph)
        } finally {
            standIn.stop()
            File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
        }
    }

    private fun retire(graph: Graph) {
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

    /** The app's objects made again, sealing with a box the test runner can open. */
    private fun plainGraph(): Graph {
        retire(app.graph)
        return Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }
    }

    /** Waits until [look] returns a value without advancing Robolectric's fake clock, so tests that
     *  control [ShadowSystemClock] explicitly (or wait on a real OkHttp timeout) cannot drift. */
    private fun <T : Any> waitUntil(what: String, seconds: Long = 20, look: () -> T?): T = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var found = look()
            while (found == null) {
                delay(20)
                found = look()
            }
            found
        } ?: throw AssertionError("not found: $what; asked ${standIn.asked.toList()}")
    }

    /** Drains [nexus]'s HTTP executor and single-threaded worker so every in-flight reply (and its
     *  [WakeTimer] replacement) has finished running on core before the test advances the clock. */
    private fun settleNexusWorker(nexus: Nexus, heldCalls: Int = 0) {
        val calls = Nexus::class.java.getDeclaredField("calls").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ThreadPoolExecutor
        val worker = Nexus::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ScheduledExecutorService
        runBlocking {
            withTimeout(15_000) {
                while (true) {
                    while (calls.activeCount > heldCalls || calls.queue.isNotEmpty()) delay(10)
                    worker.submit {}.get(10, TimeUnit.SECONDS)
                    if (calls.activeCount <= heldCalls && calls.queue.isEmpty()) break
                }
            }
        }
    }

    /** Builds a genuine core-signed [BackendStandIn.feature] response whose headers are delayed
     *  past the answer call limit, so reading it would NOT enter reconciliation without a timeout. */
    private fun delayedFeature(kind: String, delayMs: Long): MockResponse {
        val base = standIn.feature(kind)
        val bytes = okio.Buffer().also { base.body!!.writeTo(it) }.readByteArray()
        return MockResponse.Builder().apply {
            code(base.code)
            for (i in 0 until base.headers.size) setHeader(base.headers.name(i), base.headers.value(i))
            headersDelay(delayMs, TimeUnit.MILLISECONDS)
            body(okio.Buffer().write(bytes))
        }.build()
    }

    /** Looks until it is so, the app's clock going on meanwhile. */
    private fun <T : Any> found(what: String, seconds: Long = 15, look: () -> T?): T = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var found = look()
            while (found == null) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                delay(20)
                found = look()
            }
            found
        } ?: throw AssertionError("not found: $what; asked ${standIn.asked.toList()}")
    }

    private fun hello(has: List<String>): MockResponse {
        val plain = standIn.feature("hello_recap")
        val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
        val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + has.map(::JsonPrimitive))))
        return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
    }

    /** The server's answers, but for what a test gives itself. */
    private fun answers(has: List<String>, own: (RecordedRequest) -> MockResponse? = { null }) {
        standIn.answer = { request ->
            own(request) ?: when (request.url.encodedPath) {
                "/nexus/api/hello" -> hello(has)
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                // (A server that can't take them now, unless a test says it can.)
                SEND -> if (takes) taking(request) else MockResponse.Builder().code(503).build()
                else -> standIn.there(request)
            }
        }
    }

    /** The server takes the plays it is sent (but none while it holds the history, as it does): whose (by the session they came with) and what
     *  each was ("Song 1 (pressed_here)"), in the order they came. */
    @Volatile private var takes = false
    private val taken = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()

    private fun taking(request: RecordedRequest): MockResponse {
        if (history == "history_held") return standIn.feature("denied")
        val events = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("events").jsonArray.map { it.jsonObject }
        fun words(value: kotlinx.serialization.json.JsonElement?) = (value as JsonPrimitive).content
        for (event in events) {
            val what = event.getValue("event").jsonObject
            if (words(what["kind"]) == "start") taken += request.headers["Authorization"]!! to "${words(what["title"])} (${words(what["began"])})"
        }
        return standIn.feature("events_taken", ids = events.map { words(it["id"]) })
    }

    private fun signedIn(): Nexus {
        plainGraph()
        return signsIn("tester", 7)
    }

    private val known = mutableSetOf<Long>()

    /** A person signs in on this phone, and accepts what the server records. */
    private fun signsIn(name: String, account: Long): Nexus {
        val graph = app.graph
        graph.resumed.value = true
        standIn.account = account
        standIn.signIn(app, name, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        // (Asked of each person once on this phone.)
        if (known.add(account)) {
            found("the notice") { nexus.shown.value?.notice }
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        }
        found("signed in") { nexus.appSession.value?.takeIf { it.verified } }
        found("the journal's account") { graph.recording.scope() }
        return nexus
    }

    private fun askedOf(words: Regex) = standIn.asked.filter { words.containsMatchIn(it) }

    // ---- the stand-in's held history ------------------------------------------------------------

    /** What the server says of the history now, and every body sent to that call, in order. */
    @Volatile private var history = "history_held"
    @Volatile private var signInMusicResult: String? = null
    private val said = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()

    /** What the next answers (not the looks) are answered with; then the history opens. */
    private val refusals = java.util.concurrent.ConcurrentLinkedQueue<() -> MockResponse>()

    private fun answersOf(body: JsonObject) = body["answer"] as? JsonObject

    private fun heldServer(has: List<String> = NEW) = answers(has) { request ->
        when (request.url.encodedPath) {
            "/nexus/api/signin" -> signInMusicResult?.let { musicState ->
                val base = standIn.there(request)
                val parsed = Json.parseToJsonElement(okio.Buffer().also { base.body!!.writeTo(it) }.readUtf8()).jsonObject
                val done = parsed.getValue("done").jsonObject
                val result = JsonObject(done.getValue("result").jsonObject + ("music" to JsonPrimitive(musicState)))
                val updated = JsonObject(parsed + ("done" to JsonObject(done + ("result" to result))))
                MockResponse.Builder().code(base.code).setHeader("Content-Type", "application/json").body(updated.toString()).build()
            }
            "/nexus/api/music-login" -> signInMusicResult?.let { musicState ->
                val base = standIn.there(request)
                val parsed = Json.parseToJsonElement(okio.Buffer().also { base.body!!.writeTo(it) }.readUtf8()).jsonObject
                val done = parsed.getValue("done").jsonObject
                val updated = JsonObject(parsed + ("done" to JsonObject(done + ("result" to JsonPrimitive(musicState)))))
                MockResponse.Builder().code(base.code).setHeader("Content-Type", "application/json").body(updated.toString()).build()
            }
            HELD -> {
                val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                said += body
                if (answersOf(body) == null) standIn.feature(history)
                else refusals.poll()?.invoke() ?: run { history = "history_open"; standIn.feature(history) }
            }
            else -> null
        }
    }

    private fun looks() = said.count { answersOf(it) == null }
    private fun answered() = said.mapNotNull(::answersOf)

    private fun song(n: Int) = app.graph.recording.capture(Listening.Start("s$n", "Song $n", "Paper Lanterns", "First Light",
        PlayOrigin.from("album:al-1"), PlayBegan.HERE, PlaySound.STREAM, 0))

    private fun held(nexus: Nexus) = found("the history held") { nexus.held.value?.takeIf { it.ask } }

    /** The clock runs on for this long. */
    private fun pass(seconds: Int) = runBlocking {
        repeat(seconds) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            delay(15)
        }
    }

    /** Against a server of the line the phone asks once what the history is, and beyond that
     *  makes no call it did not make before: nothing of Jams or of lyrics, with plays waiting and
     *  the connection made anew. */
    @Test
    fun h1pTheServerIsAskedOnceWhatTheHistoryIsAndNothingElseIsNew() {
        history = "history_open"
        heldServer()
        val nexus = signedIn()
        song(1)
        found("the plays tried") { askedOf(Regex("events/send")).firstOrNull() }
        found("asked what the history is") { Unit.takeIf { looks() > 0 } }
        pass(5)
        // (This server turns the plays away, and the connection is made anew while the first look is
        // out: its answer is not of this one, and it is asked again. Once answered, never again.)
        val asked = said.size
        assertTrue("asked once a connection at most: $asked", asked <= askedOf(Regex("events/recap/notice")).size)
        pass(90)
        assertEquals("asked no more", asked, said.size)
        assertEquals("only looked", emptyList<JsonObject>(), answered())
        assertNull(nexus.held.value)
        assertEquals("new calls", emptyList<String>(), askedOf(Regex("jam|lyric", RegexOption.IGNORE_CASE)))
    }

    /** A server from before this is asked nothing about it. */
    @Test
    fun h1pAServerThatDoesNotOfferItIsNeverAsked() {
        heldServer(has = listOf("jams3", "jams2", "lyrics_search"))
        val nexus = signedIn()
        song(1)
        found("the plays tried") { askedOf(Regex("events/send")).firstOrNull() }
        pass(90)
        assertEquals(0, said.size)
        assertNull(nexus.held.value)
    }

    /** Record the account timer's deadline on the frozen clock. getDelay()
     * on its future uses real time. Forward every schedule unchanged. */
    private class AccountWake(private val worker: ScheduledExecutorService) : ScheduledExecutorService by worker {
        private var scheduled: ScheduledFuture<*>? = null
        private var due = 0L

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            due = android.os.SystemClock.elapsedRealtime() + unit.toMillis(delay)
            return worker.schedule(command, delay, unit).also { scheduled = it }
        }

        fun deadline(): Long? = due.takeIf { scheduled?.isCancelled == false }
    }

    private fun observeWake(nexus: Nexus): AccountWake {
        val worker = ReflectionHelpers.getField<ScheduledExecutorService>(nexus, "worker")
        val observer = AccountWake(worker)
        worker.submit {
            val live = ReflectionHelpers.getField<LiveDriver?>(nexus, "live")
            val timer = if (live == null) ReflectionHelpers.getField<WakeTimer>(nexus, "unlinkedWake")
                else ReflectionHelpers.getField<WakeTimer>(live, "wakeTimer")
            ReflectionHelpers.setField(timer, "worker", observer)
        }.get(10, TimeUnit.SECONDS)
        return observer
    }

    /** Start again with two committed plays. Hold each unstamped look until all the other
     * calls, including any upload and its 503, have reached the real account worker. */
    private fun interruptedLook(freshHistory: String): Nexus {
        heldServer()
        held(signedIn())
        assertNotNull(song(1))
        val last = checkNotNull(song(2))
        val recording = app.graph.recording
        val scope = checkNotNull(recording.scope())
        assertEquals(last, runBlocking { withTimeout(10_000) { recording.continuation(scope, "s2") } })

        val graph = plainGraph()
        val release = List(2) { java.util.concurrent.CountDownLatch(1) }
        val looks = java.util.concurrent.atomic.AtomicInteger()
        val busy = java.util.concurrent.atomic.AtomicInteger()
        val expired = java.util.concurrent.atomic.AtomicBoolean()
        val wake = java.util.concurrent.atomic.AtomicReference<AccountWake>()
        answers(NEW) { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    if (wake.get() == null) wake.set(observeWake(checkNotNull(graph.nexus)))
                    null // Let the stand-in answer as usual.
                }
                HELD -> {
                    val i = looks.getAndIncrement()
                    if (i < release.size && !release[i].await(15, TimeUnit.SECONDS)) expired.set(true)
                    if (i > 0) history = freshHistory
                    standIn.feature(history)
                }
                SEND -> if (history == "history_open") taking(request) else {
                    busy.incrementAndGet()
                    MockResponse.Builder().code(503).build()
                }
                else -> null
            }
        }
        try {
            graph.resumed.value = true
            graph.started()
            val nexus = waitUntil("cold start") { graph.nexus }
            // The requests call can lose confirmation just before the upload's
            // grant. Deliver the paced recheck while keeping the first look out.
            val worker = ReflectionHelpers.getField<ScheduledExecutorService>(nexus, "worker")
            val journal = graph.recording
            waitUntil("first look") { Unit.takeIf { looks.get() == 1 } }
            val limit = android.os.SystemClock.elapsedRealtime() + 60_000
            val trace = mutableListOf<String>()
            while (busy.get() == 0) {
                settleNexusWorker(nexus, heldCalls = 1)
                runBlocking { withTimeout(10_000) { journal.recent(checkNotNull(journal.scope())) } }
                settleNexusWorker(nexus, heldCalls = 1)
                if (busy.get() > 0) break
                worker.submit {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val next = wake.get().deadline()
                    trace += "$now -> $next"
                    check(next != null && next > now && next <= limit) {
                        "no upload within 60 s of scheduled wakes: $trace, asked ${standIn.asked.toList()}"
                    }
                    ShadowSystemClock.advanceBy(Duration.ofMillis(next - now))
                    ReflectionHelpers.callInstanceMethod<Void>(nexus, "wakeAccount")
                }.get(10, TimeUnit.SECONDS)
            }
            assertEquals("first look still out after $trace", 1, looks.get())
            assertTrue("first upload refused after $trace", busy.get() > 0)
            settleNexusWorker(nexus, heldCalls = 1)
            release[0].countDown()
            settleNexusWorker(nexus)
            assertNull("the unstamped first answer is stale", nexus.held.value)

            // Step past the paced server check. The second look must get its own turn.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
            // Deliver the timer's wake on its worker, without a press or another play.
            worker.submit { ReflectionHelpers.callInstanceMethod<Void>(nexus, "wakeAccount") }.get(10, TimeUnit.SECONDS)
            waitUntil("replacement look") { Unit.takeIf { looks.get() == 2 } }
            // A read issued alongside the look runs on the same serial reader as recent().
            runBlocking { withTimeout(10_000) { journal.recent(checkNotNull(journal.scope())) } }
            settleNexusWorker(nexus, heldCalls = 1)
            assertEquals("no second 503 ahead of the replacement look", 1, busy.get())
            release[1].countDown()
            settleNexusWorker(nexus)
            assertFalse("both replies were released by the test", expired.get())
            return nexus
        } finally {
            release.forEach { it.countDown() }
        }
    }

    @Test
    fun busyUploadCannotStarveTheHeldQuestion() {
        val nexus = interruptedLook("history_held")
        val question = waitUntil("the held question despite every upload returning 503") {
            nexus.held.value?.takeIf { it.ask }
        }
        assertFalse(question.working)
        assertTrue(taken.isEmpty())
    }

    @Test
    fun busyUploadReleasesBothWaitingPlaysWhenTheFreshLookSaysOpen() {
        val nexus = interruptedLook("history_open")
        waitUntil("both waiting plays sent") { Unit.takeIf { taken.size >= 2 } }
        settleNexusWorker(nexus)
        assertNull(nexus.held.value)
        assertEquals(listOf("Song 1 (pressed_here)", "Song 2 (pressed_here)"), taken.map { it.second })
    }

    /** The proxy loses the devices page as an upload connects. A new hello must
     * release the unwritten play without another song, press or restart. */
    @Test
    fun aGatewayErrorBeforeTheUploadGrantDoesNotStrandThePlay() {
        history = "history_open"
        takes = true
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val writes = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val failDevices = java.util.concurrent.atomic.AtomicBoolean(false)
        val replied = java.util.concurrent.CountDownLatch(1)
        answers(NEW) { request ->
            when (request.url.encodedPath) {
                SEND -> {
                    writes += attempts.get()
                    taking(request)
                }
                HELD -> standIn.feature(history)
                "/nexus/api/devices" -> if (failDevices.getAndSet(false)) {
                    replied.countDown()
                    MockResponse.Builder().code(502).build()
                } else null
                else -> null
            }
        }
        val nexus = signedIn()
        settleNexusWorker(nexus)
        val hellos = askedOf(Regex("/hello")).size
        val prepared = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val expired = java.util.concurrent.atomic.AtomicBoolean(false)
        val beforeWrite: (String) -> Unit = { path ->
            if (path == SEND) {
                attempts.incrementAndGet()
                prepared.countDown()
                if (!release.await(10, TimeUnit.SECONDS)) expired.set(true)
            }
        }
        ReflectionHelpers.setField(nexus, "afterHttpPreparedForTests", beforeWrite)
        try {
            assertNotNull(song(1))
            assertTrue("upload connected", prepared.await(10, TimeUnit.SECONDS))
            assertTrue(nexus.appSession.value?.verified == true)
            failDevices.set(true)
            nexus.press(buildJsonObject { put("open_devices", buildJsonObject {}) })
            assertTrue("the devices call got the gateway error", replied.await(10, TimeUnit.SECONDS))
            // Only the prepared upload is still out after the worker has seen the 502.
            settleNexusWorker(nexus, heldCalls = 1)
            release.countDown()
            settleNexusWorker(nexus)
            assertFalse("the test released the upload", expired.get())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(16))
            val worker = ReflectionHelpers.getField<ScheduledExecutorService>(nexus, "worker")
            worker.submit { ReflectionHelpers.callInstanceMethod<Void>(nexus, "wakeAccount") }.get(10, TimeUnit.SECONDS)
            settleNexusWorker(nexus)
            val journal = app.graph.recording
            runBlocking { withTimeout(10_000) { journal.recent(checkNotNull(journal.scope())) } }
            settleNexusWorker(nexus)
            assertTrue(askedOf(Regex("/hello")).size > hellos)
            assertEquals(listOf("Song 1 (pressed_here)"), taken.map { it.second })
            assertEquals("only the second preparation reached the server", listOf(2), writes)
        } finally {
            release.countDown()
            ReflectionHelpers.setField(nexus, "afterHttpPreparedForTests", null)
        }
    }

    /** While it is held the plays stay on the phone; "Keep it" answers at once, and they go. */
    @Test
    fun h1pKeepItAnswersAndThePlaysKeptMeanwhileGo() {
        heldServer()
        val nexus = signedIn()
        val status = held(nexus)
        assertFalse(status.working)
        assertNull(status.words)
        val sends = askedOf(Regex("events/send")).size
        song(1)
        song(2)
        pass(60)
        assertEquals("nothing is sent while it is held", sends, askedOf(Regex("events/send")).size)
        assertEquals("nothing was answered for the person", emptyList<JsonObject>(), answered())
        nexus.heldKeep()
        found("the answer taken") { Unit.takeIf { nexus.held.value == null } }
        assertEquals(listOf("{\"keep\":{}}"), answered().map { it.toString() })
        found("the plays go") { Unit.takeIf { askedOf(Regex("events/send")).size > sends } }
    }

    /** "Delete it again": a wrong password says so and can be tried again; the right one ends it.
     *  Back from the password takes away what was said. The password is nowhere on the phone. */
    @Test
    fun h1pDeleteItAgainAsksForTheRightPassword() {
        heldServer()
        refusals += { standIn.feature("wrong_login") }
        val nexus = signedIn()
        held(nexus)
        nexus.heldDeleteAgain("not it")
        val refused = found("refused") { nexus.held.value?.takeIf { it.words != null } }
        assertTrue("it can be tried again", refused.ask && !refused.working)
        nexus.heldTurned()
        found("what was said goes") { Unit.takeIf { nexus.held.value?.words == null } }
        nexus.heldDeleteAgain(PASSWORD)
        found("deleted again") { Unit.takeIf { nexus.held.value == null } }
        assertEquals(listOf("not it", PASSWORD), answered().map { (it.getValue("delete_again").jsonObject.getValue("password") as JsonPrimitive).content })
        val numbers = answered().map { it.getValue("delete_again").jsonObject.getValue("request_id") }
        assertEquals("each try is a request of its own", 2, numbers.toSet().size)
        val keeping = listOf(app.filesDir, app.noBackupFilesDir, app.cacheDir, app.dataDir).flatMap { it.walk().filter(File::isFile).toList() }
            .filter { PASSWORD in it.readBytes().toString(Charsets.ISO_8859_1) }
        assertEquals("the password in a file", emptyList<File>(), keeping)
    }

    /** "Later" is for as long as the app runs: not asked again by itself, also after the
     *  connection was lost; opened by the person it is asked again. */
    @Test
    fun h1pLaterIsNotAskedAgainUntilThePersonOpensIt() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        nexus.heldLater()
        found("put off, and still held") { nexus.held.value?.takeIf { !it.ask } }
        nexus.network(false)
        nexus.network(true)
        pass(60)
        assertEquals("not asked by itself", false, nexus.held.value?.ask)
        nexus.openHeld()
        held(nexus)
    }

    /** With Offline on nothing is asked; with it off again, it is. */
    @Test
    fun h1pOfflineTakesTheQuestionAwayAndBringsItBack() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        nexus.offline(true)
        found("no question Offline") { Unit.takeIf { nexus.held.value?.ask != true } }
        nexus.offline(false)
        held(nexus)
    }

    private fun signsOut(nexus: Nexus) {
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        found("signed out") { Unit.takeIf { nexus.shown.value?.screen == "sign_in" && app.graph.accounts.state.value == null } }
    }

    /** What is played while the question waits belongs to the person who played it: it waits in
     *  their own place through a sign-out and another person's time on the phone, and goes to
     *  their account alone, once each, when they are back and have answered. */
    @Test
    fun h1pPlaysMadeWhileHeldWaitForTheirOwnPersonsAnswer() {
        heldServer()
        takes = true
        var nexus = signedIn()
        held(nexus)
        val first = "Bearer ${standIn.session}"
        song(1)
        song(2)
        pass(10)
        signsOut(nexus)
        nexus = signsIn("tester", 7)
        held(nexus)
        pass(10)
        signsOut(nexus)
        assertEquals("nothing goes while it is held", emptyList<Any>(), taken.toList())

        history = "history_open"
        nexus = signsIn("other", 8)
        val second = "Bearer ${standIn.session}"
        song(3)
        found("the other person's play goes") { Unit.takeIf { taken.isNotEmpty() } }
        pass(30)
        assertNull("they are asked nothing", nexus.held.value)
        assertEquals("and it alone, as theirs", listOf(second to "Song 3 (pressed_here)"), taken.toList())
        signsOut(nexus)

        history = "history_held"
        nexus = signsIn("tester", 7)
        held(nexus)
        pass(10)
        assertEquals("still not answered", 1, taken.size)
        nexus.heldKeep()
        found("the first person's plays go") { Unit.takeIf { taken.size >= 3 } }
        pass(60)
        assertEquals("once each, in order, as their own",
            listOf(second to "Song 3 (pressed_here)", first to "Song 1 (pressed_here)", first to "Song 2 (pressed_here)"), taken.toList())
    }

    /** A song chosen in the car while the question waits (nobody is asked there) is kept and sent
     *  as any other. Through the player's own service, up to Media3's word that it sounds. */
    @Test
    fun h1pAPlayFromTheCarWhileTheQuestionWaitsIsKeptAndSent() {
        heldServer()
        takes = true
        val nexus = signedIn()
        held(nexus)
        val auto = "com.google.android.projection.gearhead"
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = auto
            applicationInfo = ApplicationInfo().apply { packageName = auto; uid = 20_123 }
        })
        shadowOf(app.packageManager).setPackagesForUid(20_123, auto)
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        try {
            service.foreground = object : PlaybackService.Foreground {
                var inIt = false
                override fun isIn() = inIt
                override fun enter(notification: Notification) { inIt = true }
                override fun leave() { inIt = false }
            }
            val inside = service.inside()
            frames()
            val car = MediaSession.ControllerInfo.createTestOnlyControllerInfo(auto, 4_321, 20_123,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true)
            val chosen = inside.callback.onSetMediaItems(inside.session, car,
                listOf(MediaItem.Builder().setMediaId("track/1/s2/album/al-1").build()), C.INDEX_UNSET, C.TIME_UNSET)
            val start = found("what the car chose") { frames(50); chosen.takeIf { it.isDone }?.get() }
            assertEquals("Song 2", start.mediaItems[start.startIndex].mediaMetadata.title.toString())
            inside.session.player.setMediaItems(start.mediaItems, start.startIndex, start.startPositionMs)
            frames()
            // (Media3's word that the sound goes: no sound is made here.)
            val entry = ReflectionHelpers.callInstanceMethod<Long?>(service, "entryOf", ClassParameter.from(MediaItem::class.java, inside.exo.currentMediaItem))!!
            ReflectionHelpers.callInstanceMethod<Any?>(service, "observeSounding", ClassParameter.from(java.lang.Long.TYPE, entry))
            frames()
            pass(30)
            assertEquals("kept while it is held", emptyList<Any>(), taken.toList())
            assertTrue("the question waits", nexus.held.value?.ask == true)
            nexus.heldKeep()
            found("it goes") { Unit.takeIf { taken.isNotEmpty() } }
            pass(30)
            assertEquals(listOf("Bearer ${standIn.session}" to "Song 2 (car)"), taken.toList())
        } finally {
            service.onDestroy()
            frames()
        }
    }

    /** "Answer now" pressed just as the history opened (answered on another device, say): there
     *  is no question to open, and a later one waits for the plain window as any does. */
    @Test
    fun h1pPressedAsTheHistoryOpensNothingIsLeftOpened() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        nexus.heldKeep()
        found("answered") { Unit.takeIf { nexus.held.value == null } }
        openHeld(app.graph)
        assertFalse("opened with nothing held", app.graph.heldPlace.opened)
    }

    /** Signed out, nothing is left of it. */
    @Test
    fun h1pSigningOutTakesItAway() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        found("nothing held with nobody signed in") { Unit.takeIf { nexus.held.value == null && nexus.shown.value?.screen == "sign_in" } }
    }

    /** A written answer whose reply is lost (unstamped 502) stays working while core checks the
     *  server up to the reconciliation limit; stepping the clock explicitly after each settled look
     *  prevents load-induced drift past core's 2 s freshness window, checks exact 2 s spacing, and
     *  confirms "That didn't go through. Try again." (never "Couldn't reach") before retry. */
    @Test
    fun h1pAnAnswerThatDoesNotArriveCanBeGivenAgain() {
        val lookTimes = java.util.concurrent.CopyOnWriteArrayList<Long>()
        answers(NEW) { request ->
            when (request.url.encodedPath) {
                HELD -> {
                    val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    said += body
                    if (answersOf(body) == null) {
                        lookTimes += android.os.SystemClock.elapsedRealtime()
                        standIn.feature(history)
                    } else {
                        refusals.poll()?.invoke() ?: run { history = "history_open"; standIn.feature(history) }
                    }
                }
                else -> null
            }
        }
        refusals += { MockResponse.Builder().code(502).build() }
        val nexus = signedIn()
        val statuses = java.util.concurrent.CopyOnWriteArrayList<HeldStatus?>()
        val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            .launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                nexus.held.collect { statuses += it }
            }
        try {
            held(nexus)
            // Clear core's 1 s HELLO_FLOOR_MS from sign-in so invalidation on 502 re-checks at once.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            statuses.clear()
            lookTimes.clear()
            nexus.heldKeep()
            waitUntil("first reconciliation look arrives") { Unit.takeIf { lookTimes.size >= 1 } }
            settleNexusWorker(nexus)
            assertTrue("stays working while reconciling", nexus.held.value?.working == true)
            for (step in 2..5) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(2_000))
                waitUntil("reconciliation look #$step arrives") { Unit.takeIf { lookTimes.size >= step } }
                settleNexusWorker(nexus)
                assertTrue("stays working after look #$step", nexus.held.value?.working == true)
            }
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_000))
            val status = waitUntil("reconciliation ends still held") {
                nexus.held.value?.takeIf { it.words != null && !it.working }
            }
            assertEquals("five looks across 10 s reconciliation: $lookTimes", 5, lookTimes.size)
            assertEquals("looks spaced by core's 2 s gap", listOf(2_000L, 2_000L, 2_000L, 2_000L),
                lookTimes.zipWithNext { a, b -> b - a })
            assertTrue("entered working during reconciliation: $statuses", statuses.any { it?.working == true })
            assertFalse("never showed Couldn't reach: $statuses",
                statuses.any { it?.words?.contains("Couldn't reach") == true })
            assertEquals("That didn't go through. Try again.", status.words)
            assertTrue(status.ask)
            nexus.heldKeep()
            found("kept") { Unit.takeIf { nexus.held.value == null } }
        } finally {
            watching.cancel()
        }
    }

    /** A written "Keep it" that commits on the server and then times out stays working, reconciles
     *  via a fresh look, settles with core's words (never "Couldn't reach"), and releases plays
     *  made while the question was up. Only the answer call is given a short timeout, and its
     *  delayed reply carries a genuine server receipt so reading it would not trigger reconciliation. */
    @Test
    fun h1pWrittenKeepWithLostReplyReconcilesAndReleasesWaitingPlays() {
        takes = true
        val toasts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val statuses = java.util.concurrent.CopyOnWriteArrayList<HeldStatus?>()
        heldServer()
        val nexus = signedIn()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val collecting = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            app.graph.toasts.shown.collect { toasts += it }
        }
        val watching = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            nexus.held.collect { statuses += it }
        }
        try {
            held(nexus)
            statuses.clear()
            song(1)
            song(2)
            pass(5)
            assertEquals("nothing sent while held", emptyList<Any>(), taken.toList())
            val looksBefore = looks()
            Nexus.withinForTests = 1_500L
            refusals += {
                // Restore core's full 15 s limit for the follow-up hello, look, and play flush.
                Nexus.withinForTests = null
                history = "history_open"
                delayedFeature("history_open", 4_000L)
            }
            nexus.heldKeep()
            waitUntil("settled via reconciliation look", seconds = 20) { Unit.takeIf { nexus.held.value == null } }
            waitUntil("settled toast delivered", seconds = 5) {
                toasts.firstOrNull { it == "That has been answered. Your listening is being added to your history again." }
            }
            assertTrue("entered working before settling: $statuses", statuses.any { it?.working == true })
            assertTrue("asked the server again to reconcile", looks() > looksBefore)
            assertFalse("never showed Couldn't reach in held status: $statuses",
                statuses.any { it?.words?.contains("Couldn't reach") == true })
            assertFalse("never dropped working before settling: $statuses",
                statuses.dropWhile { it?.working != true }.any { it != null && !it.working })
            assertFalse("never claimed unreached in toasts: $toasts", toasts.any { "Couldn't reach" in it })
            found("waiting plays released", seconds = 15) { Unit.takeIf { taken.size >= 2 } }
            assertEquals(listOf("Song 1 (pressed_here)", "Song 2 (pressed_here)"), taken.map { it.second })
        } finally {
            Nexus.withinForTests = null
            collecting.cancel()
            watching.cancel()
        }
    }

    /** A written answer whose reply is lost and whose reconciliation looks all fail ends with
     *  core's long unconfirmed sentence (never "Couldn't reach"); a later press enters working and
     *  waits for a trusted look (held until the retry is processed) before settling without sending
     *  a second answer once the server reports Open. */
    @Test
    fun h1pWrittenAnswerWithFailingLooksEndsUnconfirmedAndSettlesOnLaterLook() {
        val failLooks = java.util.concurrent.atomic.AtomicBoolean(false)
        val holdFollowUp = java.util.concurrent.CountDownLatch(1)
        val followUpArrived = java.util.concurrent.CountDownLatch(1)
        val gateFollowUp = java.util.concurrent.atomic.AtomicBoolean(false)
        val lookTimes = java.util.concurrent.CopyOnWriteArrayList<Long>()
        answers(NEW) { request ->
            when (request.url.encodedPath) {
                HELD -> {
                    val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    said += body
                    if (answersOf(body) == null) {
                        lookTimes += android.os.SystemClock.elapsedRealtime()
                        when {
                            failLooks.get() -> MockResponse.Builder().code(502).build()
                            gateFollowUp.get() -> {
                                followUpArrived.countDown()
                                holdFollowUp.await(15, TimeUnit.SECONDS)
                                standIn.feature(history)
                            }
                            else -> standIn.feature(history)
                        }
                    } else {
                        refusals.poll()?.invoke() ?: run { history = "history_open"; standIn.feature(history) }
                    }
                }
                else -> null
            }
        }
        val nexus = signedIn()
        val toasts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val statuses = java.util.concurrent.CopyOnWriteArrayList<HeldStatus?>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val collecting = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            app.graph.toasts.shown.collect { toasts += it }
        }
        val watching = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            nexus.held.collect { statuses += it }
        }
        try {
            held(nexus)
            // Clear core's 1 s HELLO_FLOOR_MS from sign-in so invalidation on 502 re-checks at once.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            val reconcileStart = android.os.SystemClock.elapsedRealtime()
            statuses.clear()
            lookTimes.clear()
            refusals += {
                failLooks.set(true)
                MockResponse.Builder().code(502).build()
            }
            val answersBefore = answered().size
            nexus.heldKeep()
            waitUntil("first failing reconciliation look") { Unit.takeIf { lookTimes.size >= 1 } }
            settleNexusWorker(nexus)
            assertTrue("working after failing look #1", nexus.held.value?.working == true)
            for (step in 2..5) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(2_000))
                waitUntil("failing reconciliation look #$step") { Unit.takeIf { lookTimes.size >= step } }
                settleNexusWorker(nexus)
                assertTrue("working after failing look #$step", nexus.held.value?.working == true)
            }
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_000))
            val status = waitUntil("unconfirmed after reconciliation bound") {
                nexus.held.value?.takeIf { it.words != null && !it.working }
            }
            settleNexusWorker(nexus)
            // Core's failing-look rule (core/src/nexus/client/held_history.rs:292,369,383,402,433,471,490):
            // during reconciliation [started, started + RECONCILE_MS (10 s)), each failed look sets
            // next_ms = now + RECONCILE_GAP_MS (2 s), so at least 1 and at most 5 looks leave inside
            // the 10 s window and no two looks are closer than 2 s. Once end_held_reconcile clears
            // checked = None at deadline (line 402), held_look_due (line 471) may also fire a
            // post-deadline background look at t >= deadline, so total failed looks are not fixed at 5.
            val failedLooks = lookTimes.toList()
            val inWindow = failedLooks.filter { it < reconcileStart + 10_000L }
            assertTrue("every failing look occurred at or after reconciliation start: $failedLooks",
                failedLooks.all { it >= reconcileStart })
            assertTrue("at least 1 and at most 5 failing looks inside the 10 s limit: $inWindow (all=$failedLooks)",
                inWindow.isNotEmpty() && inWindow.size <= 5)
            assertTrue("no two failing looks closer than core's 2 s gap: $failedLooks",
                failedLooks.zipWithNext { a, b -> b - a }.all { it >= 2_000L })
            assertTrue("entered working before unconfirmed: $statuses", statuses.any { it?.working == true })
            assertEquals(
                "Your Nexus server didn't answer in time, so your choice may or may not have gone through. Try again in a moment.",
                status.words,
            )
            assertTrue(status.ask)
            assertEquals("only the first answer was sent", answersBefore + 1, answered().size)

            // Hold the Open follow-up look until the retry press has been processed and entered
            // working, proving the press itself waited for a trusted look instead of sending again.
            // Clear any 1 s HELLO_FLOOR_MS left by a post-deadline failing background look.
            history = "history_open"
            gateFollowUp.set(true)
            failLooks.set(false)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            nexus.heldKeep()
            waitUntil("retry press entered working while follow-up look is held") {
                nexus.held.value?.takeIf { it.working }
            }
            assertTrue("follow-up look reached server", followUpArrived.await(10, TimeUnit.SECONDS))
            assertEquals("retry waited for the look rather than sending a second answer", answersBefore + 1, answered().size)
            assertTrue("still working while follow-up look is held", nexus.held.value?.working == true)
            holdFollowUp.countDown()
            waitUntil("settled on held look before retry", seconds = 15) { Unit.takeIf { nexus.held.value == null } }
            waitUntil("settled toast delivered", seconds = 5) {
                toasts.firstOrNull { it == "That has been answered. Your listening is being added to your history again." }
            }
            assertEquals("no second answer sent", answersBefore + 1, answered().size)
        } finally {
            holdFollowUp.countDown()
            collecting.cancel()
            watching.cancel()
        }
    }

    /** The password branch keeps its own refusal words and reconciles a committed timeout cleanly. */
    @Test
    fun h1pPasswordBranchKeepsItsOwnWordsAndReconcilesLostReply() {
        heldServer()
        val nexus = signedIn()
        val toasts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val statuses = java.util.concurrent.CopyOnWriteArrayList<HeldStatus?>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val collecting = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            app.graph.toasts.shown.collect { toasts += it }
        }
        val watching = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            nexus.held.collect { statuses += it }
        }
        try {
            held(nexus)
            refusals += { standIn.feature("wrong_login") }
            nexus.heldDeleteAgain("not it")
            val wrong = found("wrong password words") { nexus.held.value?.takeIf { it.words != null && !it.working } }
            assertEquals("That password didn't match. Try again.", wrong.words)

            // Clear core's 1 s HELLO_FLOOR_MS from sign-in so timeout invalidation re-checks at once.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            statuses.clear()
            val looksBefore = looks()
            Nexus.withinForTests = 1_500L
            refusals += {
                // Restore core's full 15 s limit for follow-up hello and reconciliation look.
                Nexus.withinForTests = null
                history = "history_open"
                delayedFeature("history_open", 4_000L)
            }
            nexus.heldDeleteAgain(PASSWORD)
            waitUntil("password branch settled via look", seconds = 20) { Unit.takeIf { nexus.held.value == null } }
            waitUntil("settled toast delivered", seconds = 5) {
                toasts.firstOrNull { it == "That has been answered. Your listening is being added to your history again." }
            }
            assertTrue("entered working before settling: $statuses", statuses.any { it?.working == true })
            assertTrue("reconciled via look", looks() > looksBefore)
            assertFalse("never showed Couldn't reach in held status: $statuses",
                statuses.any { it?.words?.contains("Couldn't reach") == true })
            assertFalse("never dropped working before settling: $statuses",
                statuses.dropWhile { it?.working != true }.any { it != null && !it.working })
            assertFalse("never claimed unreached in toasts: $toasts", toasts.any { "Couldn't reach" in it })
        } finally {
            Nexus.withinForTests = null
            collecting.cancel()
            watching.cancel()
        }
    }

    /** Leaving the app (activity paused/stopped) while an answer is working does not lose the
     *  answer: reconciliation finishes in the background, waiting plays go, and returning sees the
     *  question gone with the settled toast queued for display. */
    @Test
    fun h1pLeavingAppWhileWorkingDoesNotLoseTheAnswer() {
        takes = true
        heldServer()
        val nexus = signedIn()
        held(nexus)
        val statuses = java.util.concurrent.CopyOnWriteArrayList<HeldStatus?>()
        val watching = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            .launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                nexus.held.collect { statuses += it }
            }
        song(1)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                org.medianexus.music.ui.parts.ToastHost(app.graph.toasts)
            }
        }
        frames()
        val holdReply = java.util.concurrent.CountDownLatch(1)
        val received = java.util.concurrent.CountDownLatch(1)
        try {
            // Clear core's 1 s HELLO_FLOOR_MS from sign-in so invalidation on 502 re-checks at once.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            statuses.clear()
            refusals += {
                history = "history_open"
                received.countDown()
                holdReply.await(15, TimeUnit.SECONDS)
                MockResponse.Builder().code(502).build()
            }
            nexus.heldKeep()
            assertTrue("server received Keep", received.await(10, TimeUnit.SECONDS))
            assertTrue("working while reply held", nexus.held.value?.working == true)
            // Leave the app / lock screen while working.
            app.graph.resumed.value = false
            controller.pause().stop()
            frames()
            holdReply.countDown()
            waitUntil("settled while stopped", seconds = 20) { Unit.takeIf { nexus.held.value == null } }
            found("play released while stopped", seconds = 15) { Unit.takeIf { taken.isNotEmpty() } }
            assertTrue("entered working before settling while stopped: $statuses", statuses.any { it?.working == true })
            assertFalse("never showed Couldn't reach while stopped: $statuses",
                statuses.any { it?.words?.contains("Couldn't reach") == true })
            assertFalse("never dropped working before settling while stopped: $statuses",
                statuses.dropWhile { it?.working != true }.any { it != null && !it.working })
            // Return to the app: toast was kept while stopped and now presents to the user.
            controller.start().resume()
            app.graph.resumed.value = true
            frames()
            assertNull("question is gone on return", nexus.held.value)
            assertEquals(
                "That has been answered. Your listening is being added to your history again.",
                app.graph.toasts.presentation.value?.toast?.text,
            )
        } finally {
            holdReply.countDown()
            watching.cancel()
        }
    }

    /** Whether the server offers Jams is known for what a deletion takes with it, by core's word
     *  for it today, and of the server signed in to only. */
    @Test
    fun h1pWhetherTheServerOffersJamsIsKnown() {
        history = "history_open"
        heldServer(has = listOf("jams3"))
        val nexus = signedIn()
        found("offered") { Unit.takeIf { nexus.offersJams.value } }
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        found("with nobody signed in, no server offers anything") { Unit.takeIf { !nexus.offersJams.value } }
    }

    @Test
    fun h1pAServerWithoutJamsOffersNone() {
        history = "history_open"
        heldServer(has = listOf("jams2", "jams", "held_history_1"))
        val nexus = signedIn()
        found("asked what the history is") { Unit.takeIf { looks() > 0 } }
        assertFalse(nexus.offersJams.value)
    }

    // ---- the pages that show the history --------------------------------------------------------

    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    private fun draw(content: @Composable () -> Unit): View {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent { NexusTheme(THEMES[0]) { content() } }
        frames()
        return controller.get().window.decorView
    }

    private fun frames(millis: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
    private fun roots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun texts(view: View) = roots(view).flatMap { nodes(it.semanticsOwner.unmergedRootSemanticsNode) }
        .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
    private fun press(view: View, words: String) = roots(view).flatMap { nodes(it.semanticsOwner.rootSemanticsNode) }
        .first { node -> node.config.getOrNull(SemanticsActions.OnClick) != null && node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == words } == true }
        .config[SemanticsActions.OnClick].action!!.invoke()
    private fun dialog() = (ShadowDialog.getLatestDialog() as? ComponentDialog)?.takeIf { it.isShowing }?.window?.decorView

    /** "Your stats" says what is held with the way to the question, reads nothing meanwhile, and
     *  reads by itself once it is answered. */
    @Test
    fun h1pTheStatisticsSayWhatIsHeldAndLeadToTheQuestion() {
        heldServer(has = NEW + "stats_overview")
        val nexus = signedIn()
        held(nexus)
        nexus.heldLater()
        found("put off") { nexus.held.value?.takeIf { !it.ask } }
        val graph = app.graph
        val ui = Ui(graph, Navigator.fresh())
        ui.navigator.open(Route.Stats())
        val route = ui.navigator.visible.last().route as Route.Stats
        val reads = askedOf(Regex("events/stats|overview")).size
        val page = draw { CompositionLocalProvider(LocalUi provides ui) { StatsPage(route) } }
        assertTrue("what is held: ${texts(page)}", HeldWords.stats in texts(page))
        assertTrue("the way to it: ${texts(page)}", HeldWords.answer in texts(page))
        repeat(50) { frames(1_000) }
        assertEquals("nothing is read while it is held", reads, askedOf(Regex("events/stats|overview")).size)
        press(page, HeldWords.answer)
        assertTrue("opened by the person", graph.heldPlace.opened)
        held(nexus)
        nexus.heldKeep()
        found("answered") { Unit.takeIf { nexus.held.value == null } }
        frames()
        assertFalse(HeldWords.stats in texts(page))
        assertFalse(HeldWords.answer in texts(page))
        found("read by itself") { frames(50); Unit.takeIf { askedOf(Regex("events/stats|overview")).size > reads } }
    }

    /** Settings' "Delete history": while a history is held, it opens that question and not its
     *  own; with nothing held it asks its own, which says what goes of Jams. */
    @Test
    fun h1pDeleteHistoryOpensTheQuestionWhileOneIsHeld() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        nexus.heldLater()
        found("put off") { nexus.held.value?.takeIf { !it.ask } }
        val graph = app.graph
        val settings = draw { HistorySetting(graph) }
        press(settings, StatsWords["delete_history"])
        frames()
        assertTrue("the question is opened", graph.heldPlace.opened)
        assertNull("and no other one", dialog())
        held(nexus)
        nexus.heldKeep()
        found("answered") { Unit.takeIf { nexus.held.value == null } }
        frames()
        press(settings, StatsWords["delete_history"])
        frames()
        val asked = texts(dialog()!!)
        assertTrue("$asked", ConfirmWords.history(jams = true).detail in asked)
    }

    // ---- result-sentence scoping and real-outstanding-answer lifecycle (N1-held2) ---------------

    private fun mountToastHost(): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                org.medianexus.music.ui.parts.ToastHost(app.graph.toasts)
            }
        }
        frames()
        return controller
    }

    private fun mountHeldAndToast(bundle: Bundle? = null): ActivityController<ComponentActivity> {
        val controller = if (bundle == null) Robolectric.buildActivity(ComponentActivity::class.java).setup()
        else Robolectric.buildActivity(ComponentActivity::class.java).setup(bundle)
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                val shown = app.graph.nexus?.shown?.collectAsState()?.value
                org.medianexus.music.ui.held.HeldHistoryQuestion(app.graph, shown, formUp = false)
                org.medianexus.music.ui.parts.ToastHost(app.graph.toasts)
            }
        }
        frames()
        return controller
    }

    private fun signOutNow(nexus: Nexus) {
        app.graph.signOutPressed()
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        found("signed out") {
            Unit.takeIf {
                nexus.requestsScope.value == null &&
                    app.graph.session.state.value is org.medianexus.music.SessionState.SignedOut
            }
        }
        frames()
    }

    private fun dataPutBackResponse(): MockResponse {
        val base = standIn.feature("session_ended")
        val body = okio.Buffer().also { base.body!!.writeTo(it) }.readUtf8().replace("session_ended", "data_put_back")
        return MockResponse.Builder().code(401).setHeader("Content-Type", "application/json").body(body).build()
    }

    /** A held-history result sentence currently showing at sign-out comes down immediately and does
     *  not appear on the sign-in screen or after signing in as another account. */
    @Test
    fun h1pResultShowingAtSignOutComesDownAndDoesNotAppearOnNextAccount() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        mountToastHost()
        nexus.heldDeleteAgain(PASSWORD)
        waitUntil("deleted-again toast showing") {
            app.graph.toasts.presentation.value?.takeIf { it.toast.text == "Your listening history was deleted again." }
        }
        frames()
        assertEquals("Your listening history was deleted again.", app.graph.toasts.presentation.value?.toast?.text)
        signOutNow(nexus)
        waitUntil("held result must come down at sign-out") { Unit.takeIf { app.graph.toasts.presentation.value == null } }

        history = "history_open"
        signsIn("other", 8)
        frames()
        assertNull("old account's held result must not appear after next account signs in", app.graph.toasts.presentation.value)
    }

    /** A held-history result sentence queued behind another message (even one that crosses sign-out)
     *  is dropped at sign-out and never appears on the sign-in screen or on the next account. */
    @Test
    fun h1pResultQueuedBehindAnotherMessageIsDroppedAtSignOutAndNotShownToNextAccount() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        mountToastHost()
        val arrived = java.util.concurrent.CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            .launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                app.graph.toasts.shown.collect { arrived += it }
            }
        try {
            // Put an across-accounts message ahead so the held result sits queued behind it.
            app.graph.toasts.show(StatsWords.PHONE_NOT_CLEARED, acrossAccounts = true)
            assertEquals(StatsWords.PHONE_NOT_CLEARED, app.graph.toasts.presentation.value?.toast?.text)

            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            refusals += {
                history = "history_open"
                MockResponse.Builder().code(502).build()
            }
            nexus.heldKeep()
            waitUntil("settled while queued behind first message") { Unit.takeIf { nexus.held.value == null } }
            waitUntil("settled sentence queued") {
                arrived.firstOrNull { it == "That has been answered. Your listening is being added to your history again." }
            }
            assertEquals(StatsWords.PHONE_NOT_CLEARED, app.graph.toasts.presentation.value?.toast?.text)

            signOutNow(nexus)
            // The across-accounts message ahead still survives sign-out; finishing it reveals
            // nothing behind it because the queued held result was dropped at sign-out.
            val head = checkNotNull(app.graph.toasts.presentation.value)
            assertEquals(StatsWords.PHONE_NOT_CLEARED, head.toast.text)
            assertTrue(app.graph.toasts.finish(head))
            assertNull("queued held result must be dropped at sign-out", app.graph.toasts.presentation.value)

            history = "history_open"
            signsIn("other", 8)
            frames()
            assertNull("dropped held result must not reappear for another account", app.graph.toasts.presentation.value)
        } finally {
            collecting.cancel()
        }
    }

    /** A put-back sign-out still explains itself on the sign-in screen (it travels through
     *  Nexus.shown.signIn as StartAgain, keeping the music login playing while prompting Nexus
     *  sign-in — not the account-scoped held-result toast path). */
    @Test
    fun h1pPutBackSignOutMessageStillAppearsOnSignInScreen() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        refusals += { dataPutBackResponse() }
        nexus.heldKeep()
        found("signed out of Nexus on data put back") {
            Unit.takeIf {
                nexus.shown.value?.screen == "sign_in" &&
                    nexus.shown.value?.signIn?.state == "start_again"
            }
        }
        val signInView = draw { org.medianexus.music.ui.signin.SignInScreen(app.graph) }
        val shownTexts = texts(signInView)
        assertTrue("put-back sign-out sentence missing from sign-in screen: $shownTexts",
            shownTexts.any { "Your Nexus server needs you to sign in again." in it })
        assertNull("no held toast on put-back sign-out", app.graph.toasts.presentation.value)
    }

    /** Should-know 4 (screen recreation): a real outstanding answer keeps working across activity
     *  recreation without resending, and settles cleanly on the recreated activity. */
    @Test
    fun h1pScreenRecreationWhileAnswerIsInFlightKeepsWorkingAndSettlesOnNewActivity() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        openHeld(app.graph)
        val first = mountHeldAndToast()
        val received = java.util.concurrent.CountDownLatch(1)
        val holdReply = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        // Counted down on the stand-in's own thread once it has let the held reply go: the
        // flag above is read only after it (read straight after the release, it raced that thread:
        // a gate failed at 2.4 s with 15 to spare).
        val letGo = java.util.concurrent.CountDownLatch(1)
        try {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            val answersBefore = answered().size
            refusals += {
                history = "history_open"
                received.countDown()
                released.set(holdReply.await(15, TimeUnit.SECONDS))
                letGo.countDown()
                MockResponse.Builder().code(502).build()
            }
            nexus.heldKeep()
            assertTrue("server received Keep", received.await(10, TimeUnit.SECONDS))
            frames()
            assertTrue("working on first activity", HeldWords.working in texts(dialog()!!))

            val saved = Bundle()
            first.saveInstanceState(saved).pause().stop().destroy()
            mountHeldAndToast(saved)
            assertNotNull("held dialog stays up on recreated activity", dialog())
            assertTrue("still working on recreated activity", HeldWords.working in texts(dialog()!!))
            assertEquals("no duplicate answer on recreation", answersBefore + 1, answered().size)

            holdReply.countDown()
            waitUntil("settled on recreated activity") { Unit.takeIf { nexus.held.value == null } }
            settleNexusWorker(nexus)
            assertTrue("test released held reply before timeout", letGo.await(10, TimeUnit.SECONDS) && released.get())
            waitUntil("settled toast presented on recreated activity") {
                app.graph.toasts.presentation.value?.takeIf {
                    it.toast.text == "That has been answered. Your listening is being added to your history again."
                }
            }
            frames()
            assertNull("dialog closed on recreated activity", dialog())
            assertEquals("still only one answer sent", answersBefore + 1, answered().size)
        } finally {
            holdReply.countDown()
        }
    }

    /** Should-know 4 (process death, server committed): dying mid-answer never replays the choice;
     *  on return, a fresh look sees Open, does not re-open the dialog, and releases waiting plays. */
    @Test
    fun h1pProcessDeathMidAnswerCommittedDoesNotReplayAndReleasesPlays() {
        takes = true
        heldServer()
        val nexus1 = signedIn()
        held(nexus1)
        val started1 = checkNotNull(song(1))
        val received1 = java.util.concurrent.CountDownLatch(1)
        val hold1 = java.util.concurrent.CountDownLatch(1)
        val released1 = java.util.concurrent.atomic.AtomicBoolean(false)
        // Counted down on the stand-in's own thread once it has let the held reply go: the
        // flag above is read only after it (read straight after the release, it raced that thread:
        // a gate failed at 2.4 s with 15 to spare).
        val letGo1 = java.util.concurrent.CountDownLatch(1)
        try {
            val answersBefore1 = answered().size
            refusals += {
                history = "history_open"
                received1.countDown()
                released1.set(hold1.await(15, TimeUnit.SECONDS))
                letGo1.countDown()
                MockResponse.Builder().code(502).build()
            }
            nexus1.heldKeep()
            assertTrue("server received Keep before death #1", received1.await(10, TimeUnit.SECONDS))
            val looksBeforeRestart1 = looks()
            // This stand-in for death leaves the old journal writer running; a real kill would lose a start still
            // in its queue (the app's accepted limit, measured in briefs/pj1-report.md). So the play is on disk first.
            val recording1 = app.graph.recording
            assertEquals(started1, runBlocking { withTimeout(10_000) { recording1.continuation(checkNotNull(recording1.scope()), "s1") } })
            // Simulate process death and cold launch from sealed sign-in.
            val fresh1 = plainGraph()
            hold1.countDown()
            fresh1.resumed.value = true
            fresh1.started()
            val reborn1 = found("reborn nexus #1") { fresh1.nexus }
            found("fresh look after process death #1") { Unit.takeIf { looks() > looksBeforeRestart1 } }
            settleNexusWorker(reborn1)
            assertTrue("test released held reply #1 before timeout", letGo1.await(10, TimeUnit.SECONDS) && released1.get())
            assertNull("committed history does not re-open dialog", reborn1.held.value)
            assertEquals("never replayed Keep on restart #1", answersBefore1 + 1, answered().size)
            found("waiting play released after restart #1") { Unit.takeIf { taken.isNotEmpty() } }
        } finally {
            hold1.countDown()
        }
    }

    /** Should-know 4 (process death, server uncommitted): dying mid-answer never replays the choice;
     *  on return, a fresh look sees Held and presents a fresh non-working question. */
    @Test
    fun h1pProcessDeathMidAnswerUncommittedDoesNotReplayAndShowsFreshQuestion() {
        takes = true
        heldServer()
        val nexus2 = signedIn()
        held(nexus2)
        val received2 = java.util.concurrent.CountDownLatch(1)
        val hold2 = java.util.concurrent.CountDownLatch(1)
        val released2 = java.util.concurrent.atomic.AtomicBoolean(false)
        // Counted down on the stand-in's own thread once it has let the held reply go: the
        // flag above is read only after it (read straight after the release, it raced that thread:
        // a gate failed at 2.4 s with 15 to spare).
        val letGo2 = java.util.concurrent.CountDownLatch(1)
        try {
            val answersBefore2 = answered().size
            refusals += {
                received2.countDown()
                released2.set(hold2.await(15, TimeUnit.SECONDS))
                letGo2.countDown()
                MockResponse.Builder().code(502).build()
            }
            nexus2.heldKeep()
            assertTrue("server received Keep before death #2", received2.await(10, TimeUnit.SECONDS))
            val looksBeforeRestart2 = looks()
            val fresh2 = plainGraph()
            hold2.countDown()
            fresh2.resumed.value = true
            fresh2.started()
            val reborn2 = found("reborn nexus #2") { fresh2.nexus }
            found("fresh look after process death #2") { Unit.takeIf { looks() > looksBeforeRestart2 } }
            val shown = found("uncommitted history returns fresh question") { reborn2.held.value?.takeIf { it.ask } }
            assertTrue("test released held reply #2 before timeout", letGo2.await(10, TimeUnit.SECONDS) && released2.get())
            assertFalse("fresh question is not stuck working", shown.working)
            assertNull("fresh question has no stale error words", shown.words)
            assertEquals("never replayed Keep on restart #2", answersBefore2 + 1, answered().size)
        } finally {
            hold2.countDown()
        }
    }

    /** Should-know 4 (swipe-away): destroying the activity without saved state while an answer is
     *  in flight lets reconciliation finish in the background and presents the result toast on a
     *  fresh launch for the same signed-in account. */
    @Test
    fun h1pSwipeAwayMidAnswerSettlesInBackgroundAndPresentsToastOnFreshLaunch() {
        takes = true
        heldServer()
        val nexus = signedIn()
        held(nexus)
        song(1)
        openHeld(app.graph)
        val first = mountHeldAndToast()
        val received = java.util.concurrent.CountDownLatch(1)
        val holdReply = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        // Counted down on the stand-in's own thread once it has let the held reply go: the
        // flag above is read only after it (read straight after the release, it raced that thread:
        // a gate failed at 2.4 s with 15 to spare).
        val letGo = java.util.concurrent.CountDownLatch(1)
        val service = Robolectric.buildService(PlaybackService::class.java).create().get()
        try {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            val answersBefore = answered().size
            refusals += {
                history = "history_open"
                received.countDown()
                released.set(holdReply.await(15, TimeUnit.SECONDS))
                letGo.countDown()
                MockResponse.Builder().code(502).build()
            }
            nexus.heldKeep()
            assertTrue("server received Keep", received.await(10, TimeUnit.SECONDS))
            assertTrue("working before swipe-away", nexus.held.value?.working == true)

            // Swipe away: activity destroyed without saved state and PlaybackService receives onTaskRemoved.
            app.graph.resumed.value = false
            first.pause().stop().destroy()
            service.onTaskRemoved(null)
            frames()

            holdReply.countDown()
            waitUntil("settled in background after swipe-away") { Unit.takeIf { nexus.held.value == null } }
            settleNexusWorker(nexus)
            assertTrue("test released held reply before timeout", letGo.await(10, TimeUnit.SECONDS) && released.get())
            found("waiting play sent in background") { Unit.takeIf { taken.isNotEmpty() } }

            // Fresh launch (no savedInstanceState): dialog gone, settled toast presents.
            app.graph.resumed.value = true
            mountHeldAndToast()
            assertNull("dialog is gone on fresh launch", dialog())
            waitUntil("settled toast presented on fresh launch") {
                app.graph.toasts.presentation.value?.takeIf {
                    it.toast.text == "That has been answered. Your listening is being added to your history again."
                }
            }
            assertEquals("only one answer sent", answersBefore + 1, answered().size)
        } finally {
            holdReply.countDown()
            runCatching { service.onDestroy() }
        }
    }

    /** Should-know 4 (Offline mid-answer): switching Offline on while a written answer is in flight
     *  hides the dialog (`ask == false`); if its reply is lost while Offline, core immediately ends
     *  unconfirmed without polling (`HELD_UNCONFIRMED`, never "Couldn't reach"), and returning
     *  online settles via a fresh look without sending a second answer. */
    @Test
    fun h1pOfflineMidAnswerHidesDialogEndsUnconfirmedAndSettlesWhenBackOnline() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        val toasts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            .launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                app.graph.toasts.shown.collect { toasts += it }
            }
        val received = java.util.concurrent.CountDownLatch(1)
        val holdReply = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        // Counted down on the stand-in's own thread once it has let the held reply go: the
        // flag above is read only after it (read straight after the release, it raced that thread:
        // a gate failed at 2.4 s with 15 to spare).
        val letGo = java.util.concurrent.CountDownLatch(1)
        try {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            val answersBefore = answered().size
            refusals += {
                history = "history_open"
                received.countDown()
                released.set(holdReply.await(15, TimeUnit.SECONDS))
                letGo.countDown()
                MockResponse.Builder().code(502).build()
            }
            nexus.heldKeep()
            assertTrue("server received Keep before Offline", received.await(10, TimeUnit.SECONDS))
            assertTrue("working before Offline", nexus.held.value?.working == true)

            app.graph.settings.update { it.copy(offline = true) }
            waitUntil("dialog hidden when Offline switched on") { nexus.held.value?.takeIf { !it.ask } }
            val looksWhileOffline = looks()

            holdReply.countDown()
            val unconfirmed = waitUntil("reconciliation ends unconfirmed while Offline") {
                nexus.held.value?.takeIf { !it.working && it.words != null }
            }
            settleNexusWorker(nexus)
            assertTrue("test released held reply before timeout", letGo.await(10, TimeUnit.SECONDS) && released.get())
            assertFalse("still hidden while Offline", unconfirmed.ask)
            assertEquals(
                "Your Nexus server didn't answer in time, so your choice may or may not have gone through. Try again in a moment.",
                unconfirmed.words,
            )
            assertEquals("no reconciliation look sent while Offline", looksWhileOffline, looks())

            // Back online: fresh look settles with HELD_SETTLED and never sends a second answer.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            app.graph.settings.update { it.copy(offline = false) }
            waitUntil("settled via fresh look once back online") { Unit.takeIf { nexus.held.value == null } }
            waitUntil("settled toast delivered once back online", seconds = 5) {
                toasts.firstOrNull { it == "That has been answered. Your listening is being added to your history again." }
            }
            assertTrue("checked server once back online", looks() > looksWhileOffline)
            assertEquals("no second answer sent", answersBefore + 1, answered().size)
        } finally {
            holdReply.countDown()
            app.graph.settings.update { it.copy(offline = false) }
            collecting.cancel()
        }
    }

    /** Should-know 4 (account change mid-answer): signing out and signing in as another account
     *  while Account A's answer is in flight drops Account A's late reply and never leaks its
     *  result sentence onto the sign-in screen or Account B. */
    @Test
    fun h1pAccountChangeMidAnswerDropsOldResultAndNeverLeaksToSecondAccount() {
        heldServer()
        val nexus = signedIn()
        held(nexus)
        mountToastHost()
        val toastsAfterSignOut = java.util.concurrent.CopyOnWriteArrayList<String>()
        val signedOutFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            .launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                app.graph.toasts.shown.collect { if (signedOutFlag.get()) toastsAfterSignOut += it }
            }
        val received = java.util.concurrent.CountDownLatch(1)
        val holdReply = java.util.concurrent.CountDownLatch(1)
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        // Counted down on the stand-in's own thread once it has let the held reply go: the
        // flag above is read only after it (read straight after the release, it raced that thread:
        // a gate failed at 2.4 s with 15 to spare).
        val letGo = java.util.concurrent.CountDownLatch(1)
        val acct7Reply = standIn.feature("history_open")
        try {
            refusals += {
                received.countDown()
                released.set(holdReply.await(15, TimeUnit.SECONDS))
                letGo.countDown()
                acct7Reply
            }
            nexus.heldKeep()
            assertTrue("server received Account A's Keep", received.await(10, TimeUnit.SECONDS))
            assertTrue("Account A working mid-answer", nexus.held.value?.working == true)

            signedOutFlag.set(true)
            signOutNow(nexus)
            assertNull("held status cleared on sign-out", nexus.held.value)
            assertNull("no held toast on sign-in screen", app.graph.toasts.presentation.value)

            history = "history_open"
            signsIn("other", 8)
            holdReply.countDown()
            settleNexusWorker(nexus)
            assertTrue("test released held reply before timeout", letGo.await(10, TimeUnit.SECONDS) && released.get())
            frames()

            assertNull("Account B sees no leaked held status", nexus.held.value)
            assertNull("Account B sees no leaked held toast", app.graph.toasts.presentation.value)
            assertTrue(
                "Account A's result never leaked after sign-out: $toastsAfterSignOut",
                toastsAfterSignOut.none { "listening history" in it || "That has been answered" in it },
            )
        } finally {
            holdReply.countDown()
            collecting.cancel()
        }
    }

    /** Signs into the Nexus backend without waiting for a music session (used when the music login
     *  is absent or still being checked). */
    private fun signInNexusOnly(name: String, account: Long): Nexus {
        val graph = app.graph
        graph.resumed.value = true
        standIn.account = account
        graph.started()
        val nexus = found("nexus started") { graph.nexus?.takeIf { it.started } }
        nexus.press(buildJsonObject {
            put("sign_in", buildJsonObject {
                put("address", standIn.address)
                put("email", "$name@example.org")
                put("password", "a password long enough")
            })
        })
        if (known.add(account)) {
            found("the notice") { nexus.shown.value?.notice }
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        }
        found("nexus signed in") { nexus.appSession.value?.takeIf { it.verified } }
        return nexus
    }

    /** Must-fix 2 (music login absent): answering while signed in to Nexus with no music login
     *  still shows the held-history result sentence, drops it on sign-out, and never shows it to
     *  another person. */
    @Test
    fun h1pAnswerWhileMusicLoginUnavailableShowsResultAndDropsAtSignOut() {
        signInMusicResult = "none_set_yet"
        try {
            heldServer()
            plainGraph()
            val nexus = signInNexusOnly("tester", 7)
            assertEquals(org.medianexus.music.SessionState.SignedOut, app.graph.session.state.value)
            held(nexus)
            mountToastHost()
            assertEquals("music session must still be SignedOut before answering", org.medianexus.music.SessionState.SignedOut, app.graph.session.state.value)

            nexus.heldKeep()
            waitUntil("answered without music login") { Unit.takeIf { nexus.held.value == null } }
            settleNexusWorker(nexus)
            frames()
            assertEquals("music session must remain SignedOut after answering", org.medianexus.music.SessionState.SignedOut, app.graph.session.state.value)
            assertEquals(
                "Your listening history was kept.",
                app.graph.toasts.presentation.value?.toast?.text,
            )

            app.graph.signOutPressed()
            nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
            found("nexus signed out") { Unit.takeIf { nexus.requestsScope.value == null } }
            waitUntil("held result dropped at sign-out") { Unit.takeIf { app.graph.toasts.presentation.value == null } }

            signInMusicResult = null
            history = "history_open"
            signsIn("other", 8)
            frames()
            assertNull("old person's held result must not appear for another person", app.graph.toasts.presentation.value)
        } finally {
            signInMusicResult = null
        }
    }

    /** Must-fix 2 (music login checking -> arrives): answering while the music login is still
     *  being checked shows the result sentence, keeps it once when the music login arrives for
     *  that same person (owner key null -> account), drops it at sign-out, and never shows it to
     *  another person. */
    @Test
    fun h1pAnswerWhileMusicLoginCheckingSurvivesArrivalOnceAndDropsAtSignOut() {
        Graph.localForTests = Graph.LocalForTests(inside = true, permission = false)
        heldServer()
        plainGraph()
        val arrived = java.util.concurrent.CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
            .launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                app.graph.toasts.shown.collect { arrived += it }
            }
        try {
            val nexus = signInNexusOnly("tester", 7)
            found("music login waiting on check") { Unit.takeIf { app.graph.session.signIn.value.musicNeedsPermission } }
            assertEquals(org.medianexus.music.SessionState.SignedOut, app.graph.session.state.value)
            held(nexus)
            mountToastHost()
            assertEquals("music session must still be SignedOut before answering", org.medianexus.music.SessionState.SignedOut, app.graph.session.state.value)

            nexus.heldKeep()
            waitUntil("answered while music login checking") { Unit.takeIf { nexus.held.value == null } }
            settleNexusWorker(nexus)
            frames()
            assertEquals("music session must remain SignedOut while checking", org.medianexus.music.SessionState.SignedOut, app.graph.session.state.value)
            assertEquals(
                "Your listening history was kept.",
                app.graph.toasts.presentation.value?.toast?.text,
            )

            // Music login now arrives for the same person (toast account key moves null -> account A).
            Graph.localForTests = Graph.LocalForTests(inside = true, permission = true)
            app.graph.session.continueSignIn()
            found("music session signed in") {
                app.graph.session.state.value as? org.medianexus.music.SessionState.SignedIn
            }
            found("account graph ready") { app.graph.accounts.state.value }
            frames()
            app.graph.toasts.accountChanged()
            assertEquals(
                "held result must survive music login arrival for the same person",
                "Your listening history was kept.",
                app.graph.toasts.presentation.value?.toast?.text,
            )
            assertEquals(
                "held result must be emitted only once across music login arrival",
                1,
                arrived.count { it == "Your listening history was kept." },
            )

            signOutNow(nexus)
            waitUntil("held result dropped at sign-out") { Unit.takeIf { app.graph.toasts.presentation.value == null } }

            history = "history_open"
            signsIn("other", 8)
            frames()
            assertNull("old person's held result must not appear for another person", app.graph.toasts.presentation.value)
        } finally {
            Graph.localForTests = null
            collecting.cancel()
        }
    }
}
