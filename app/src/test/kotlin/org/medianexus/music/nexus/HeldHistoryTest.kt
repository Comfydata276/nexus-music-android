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
         *  one before it). The phone makes use of the first alone. */
        private val NEW = listOf("held_history_1", "jams2", "jams", "lyrics_search")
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
        heldServer(has = listOf("jams2", "lyrics_search"))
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

    /** An answer that gets no answer says so, and can be given again. */
    @Test
    fun h1pAnAnswerThatDoesNotArriveCanBeGivenAgain() {
        heldServer()
        refusals += { MockResponse.Builder().code(502).build() }
        val nexus = signedIn()
        held(nexus)
        nexus.heldKeep()
        val status = found("not reached") { nexus.held.value?.takeIf { it.words != null && !it.working } }
        assertEquals("Couldn't reach your Nexus server. Try again.", status.words)
        nexus.heldKeep()
        found("kept") { Unit.takeIf { nexus.held.value == null } }
    }

    /** Whether the server offers Jams is known for what a deletion takes with it, by core's word
     *  for it today, and of the server signed in to only. */
    @Test
    fun h1pWhetherTheServerOffersJamsIsKnown() {
        history = "history_open"
        heldServer(has = listOf("jams2"))
        val nexus = signedIn()
        found("offered") { Unit.takeIf { nexus.offersJams.value } }
        nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        found("with nobody signed in, no server offers anything") { Unit.takeIf { !nexus.offersJams.value } }
    }

    @Test
    fun h1pAServerWithoutJamsOffersNone() {
        history = "history_open"
        heldServer(has = listOf("jams", "held_history_1"))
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
