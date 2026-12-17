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
    private fun settleNexusWorker(nexus: Nexus) {
        val calls = Nexus::class.java.getDeclaredField("calls").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ThreadPoolExecutor
        val worker = Nexus::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(nexus) as java.util.concurrent.ScheduledExecutorService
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
    private val said = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()

    /** What the next answers (not the looks) are answered with; then the history opens. */
    private val refusals = java.util.concurrent.ConcurrentLinkedQueue<() -> MockResponse>()

    private fun answersOf(body: JsonObject) = body["answer"] as? JsonObject

    private fun heldServer(has: List<String> = NEW) = answers(has) { request ->
        when (request.url.encodedPath) {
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
}
