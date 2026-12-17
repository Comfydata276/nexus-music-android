package org.medianexus.music.nexus

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.graph
import org.medianexus.music.requests.ServerBatch
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.requests.RequestsPage
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.search.LyricSearch
import org.medianexus.music.ui.search.lyricCopy
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Requests through the real bridge and driver, against the stand-in backend: a search's two
 * lookups go to the server together; requests never hold more than two of core's app calls
 * in flight, so with two lookups held and two other app calls out (as sharing's posts), a
 * Request waits at the door and goes, never refused on the phone (P33, review MUST).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class RequestsSideBySideTest {
    @get:org.junit.Rule val composeAwake = ComposeAwake()
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)

    @Before
    fun start() {
        // (No public service is asked from here: MusicBrainz's part of a search fails at once.)
        org.medianexus.music.core.CoreHttp.dress = { it.addInterceptor { throw java.io.IOException("no public services in this test") } }
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        org.medianexus.music.core.CoreHttp.dress = {}
        runCatching { app.graph.nexus?.stop() }
        standIn.stop()
    }

    private fun <T : Any> until(what: () -> T?): T = runBlocking {
        withTimeout(30_000) {
            while (true) {
                what()?.let { return@withTimeout it }
                kotlinx.coroutines.delay(10)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }

    private fun ask(request: RecordedRequest): String? =
        Regex("\"ask\"\\s*:\\s*\"([a-z_]+)\"").find(request.body?.utf8().orEmpty())?.groupValues?.get(1)

    @Test
    fun lyricsUseTheCheckedHelloAndOneAccountPost() {
        val calls = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            when (val path = request.url.encodedPath) {
                "/nexus/api/hello" -> lyricHello(request)
                "/nexus/api/lyrics-search" -> {
                    calls += path
                    MockResponse.Builder().setHeader("Content-Type", "application/json")
                        .body("""{"hits":[{"id":"chime","line":"Saffron bells drift west"}]}""").build()
                }
                else -> standIn.there(request)
            }
        }
        standIn.signIn(app)
        val nexus = checkNotNull(app.graph.nexus)
        val session = until { nexus.appSession.value?.takeIf { it.verified } }
        assertTrue(session.lyricsSearch)
        val song = org.medianexus.music.net.Song(id = "chime", title = "West wind")
        val source = LyricSearch(lyricCopy(listOf(song)), session.scope, { nexus.featureOnline(session.scope) }) { post, allowed ->
            nexus.postFeature(session.scope, post, allowed)
        }
        val hits = runBlocking(Dispatchers.Default) { source.lookup("saffron bells") }
        assertEquals(listOf(song.id), checkNotNull(hits).rows(emptyList()).all.map { it.id })
        assertEquals(listOf("/nexus/api/lyrics-search"), calls.toList())
    }

    @Test
    fun typingBeforeLyricHeadersKeepsTheServerConnectedAndTheNextReadFree() {
        val sent = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            when (val path = request.url.encodedPath) {
                "/nexus/api/hello" -> lyricHello(request)
                "/nexus/api/lyrics-search" -> {
                    sent += path
                    MockResponse.Builder().setHeader("Content-Type", "application/json")
                        .body("""{"hits":[{"id":"chime"}]}""").build()
                }
                else -> standIn.there(request)
            }
        }
        standIn.signIn(app)
        val nexus = checkNotNull(app.graph.nexus)
        val session = until { nexus.appSession.value?.takeIf { it.verified && it.lyricsSearch } }
        val connected = "Nexus server: connected"
        until { nexus.shown.value?.takeIf { it.row == connected } }
        val hellos = standIn.backendAnswered.count { it == "/nexus/api/hello" }
        val model = org.medianexus.music.ui.search.SearchModel(null, search = { org.medianexus.music.net.Found() })
        model.type("silver rain")
        val original = model.submissionKey
        val song = org.medianexus.music.net.Song(id = "chime", title = "West wind")
        val admitted = AtomicBoolean()
        val source = LyricSearch(lyricCopy(listOf(song)), session.scope, { nexus.featureOnline(session.scope) }) { post, allowed ->
            nexus.postFeature(session.scope, post, allowed = {
                // Admit the first call. Change the words on the transport's next check,
                // before Compose cancels the effect. AskCancelled reaches core first.
                if (admitted.getAndSet(true) && model.submissionKey == original) model.type("saffron bells")
                allowed()
            })
        }
        val old = runBlocking(Dispatchers.Default) { source.lookup("silver rain", 0) { model.submissionKey == original } }
        assertNull(old)
        assertEquals("saffron bells", model.state.value.query)
        assertTrue(sent.isEmpty())
        assertEquals(connected, nexus.shown.value?.row)
        assertTrue(nexus.featureOnline(session.scope))
        val next = runBlocking(Dispatchers.Default) { source.lookup("saffron bells", 0) }
        assertEquals(listOf(song.id), checkNotNull(next).rows(emptyList()).all.map { it.id })
        assertEquals(listOf("/nexus/api/lyrics-search"), sent.toList())
        assertEquals(hellos, standIn.backendAnswered.count { it == "/nexus/api/hello" })
    }

    private fun lyricHello(request: RecordedRequest): MockResponse {
        val plain = standIn.there(request)
        val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
        val has = body.getValue("has").jsonArray + JsonPrimitive("lyrics_search")
        return MockResponse.Builder().setHeader("Content-Type", "application/json")
            .body(JsonObject(body + ("has" to JsonArray(has))).toString()).build()
    }

    @Test
    fun lyricsStayOffWhenTheVerifiedHelloDoesNotOfferThem() = checkLyricPage(capable = false)

    @Test
    fun offlineSearchMakesNoLyricCallEvenOnACapableServer() = checkLyricPage(capable = true)

    private fun checkLyricPage(capable: Boolean) {
        val calls = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            when (val path = request.url.encodedPath) {
                "/nexus/api/hello" -> if (capable) lyricHello(request) else standIn.there(request)
                "/nexus/api/lyrics-search" -> {
                    calls += path
                    MockResponse.Builder().setHeader("Content-Type", "application/json")
                        .body("""{"hits":[{"id":"s3"}]}""").build()
                }
                else -> standIn.there(request)
            }
        }
        standIn.signIn(app)
        val graph = app.graph
        val nexus = checkNotNull(graph.nexus)
        until { nexus.appSession.value?.takeIf { it.verified && it.lyricsSearch == capable } }
        val account = until { graph.accounts.state.value }
        runBlocking { account.copy.check() }
        val whole = checkNotNull(account.copy.ready)
        graph.resumed.value = true
        val ui = Ui(graph, Navigator.fresh()).also {
            it.account = account
            it.navigator.select(org.medianexus.music.ui.shell.Tab.SEARCH)
        }
        val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val field = androidx.compose.foundation.text.input.TextFieldState("paper lanterns")
        val main = shadowOf(Looper.getMainLooper())
        var available: Boolean? = null
        fun shows(node: SemanticsNode, text: String): Boolean =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } ||
                node.children.any { shows(it, text) }
        try {
            screen.get().setContent {
                CompositionLocalProvider(LocalUi provides ui) {
                    NexusTheme(THEMES[0]) {
                        // Check the source gate too. The transport also refuses an unsupported call.
                        available = org.medianexus.music.ui.search.rememberLyricSearch(whole) != null
                        org.medianexus.music.ui.search.SearchPage(null, field, null) { _, _ -> }
                    }
                }
            }
            screen.get().awaitFrame { shows(screen.get().layoutRequests().semanticsOwner.rootSemanticsNode, "Song 1") }
            if (capable) screen.get().awaitFrame { available == true }
            assertEquals(capable, available)
            if (capable) {
                // Positive control with this very page and account before turning Offline on.
                screen.get().awaitFrame { calls.isNotEmpty() }
                assertEquals(listOf("/nexus/api/lyrics-search"), calls.toList())
                graph.switchOffline(true)
                screen.get().awaitFrame { graph.watch.offline && available == false }
                calls.clear()
                field.edit { replace(0, length, "saffron bells") }
                screen.get().awaitFrame { shows(screen.get().layoutRequests().semanticsOwner.rootSemanticsNode,
                    app.getString(org.medianexus.music.R.string.search_nothing_phone, "saffron bells")) }
            }
            // The quiet wait runs on Dispatchers.Default, outside the paused main clock.
            runBlocking { kotlinx.coroutines.delay(org.medianexus.music.ui.search.SearchModel.WAIT_MILLIS * 2) }
            main.idleFor(100, TimeUnit.MILLISECONDS)
            assertTrue(calls.isEmpty())
        } finally {
            screen.pause().stop().destroy()
            main.idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun returningToRequestsShowsTheSecondListsRefusalOnceEvenAfterTheFirstFinishes() {
        val graph = app.graph
        standIn.signIn(app)
        val account = until { graph.accounts.state.value }
        val scope = until { graph.nexus!!.appSession.value?.takeIf { it.verified }?.scope }
        val restore = scope.wire.getValue("restore").jsonPrimitive.content
        val file = account.account.dirs.data.resolve("nexus-requests-batches-$restore.json")
        val songs = (0..3).joinToString(",") { """{"artist":"Wren Hollow","album":"","song":"S$it"}""" }
        // The first list has a lookup ready to send. Hold its lines until a second list is submitted.
        file.writeText("""[{"request":4242,"session":${scope.wire.getValue("session")},"singles":false,"lines":[$songs],"job":9,"resolutions":{"0":{"Ready":{"release":null,"sends":0}}}}]""")
        val reading = CountDownLatch(1)
        val submitted = CountDownLatch(1)
        val beginning = CountDownLatch(1)
        val away = CountDownLatch(1)
        val answered = AtomicBoolean()
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (val call = ask(request)) {
                "status" -> standIn.feature("requests_ready")
                "queue" -> standIn.feature("requests_queue_empty")
                "after" -> standIn.feature(if (answered.get()) "batch_done" else "batch_working")
                "batch_lines" -> if (answered.get()) standIn.feature("batch_lines_ended") else {
                    reading.countDown()
                    check(submitted.await(20, TimeUnit.SECONDS))
                    standIn.feature("batch_lines_open")
                }
                "begin" -> {
                    beginning.countDown()
                    check(away.await(20, TimeUnit.SECONDS))
                    standIn.feature("requests_denied")
                }
                "resolve_batch_line" -> {
                    check(answered.compareAndSet(false, true))
                    standIn.feature("batch_late")
                }
                else -> error("unexpected requests call $call")
            }
        }
        val page = graph.requestsRouter.requestsPage
        page.value = true
        graph.resumed.value = true
        graph.requestsRouter.refresh()
        val pages = checkNotNull(account.requestsPages)
        try {
            assertTrue(reading.await(20, TimeUnit.SECONDS))
            assertNull(pages.submitBatch("Other Artist | Other Album | Other Song", false))
            submitted.countDown()
            assertTrue(beginning.await(20, TimeUnit.SECONDS))
            assertTrue(pages.serverBatch.state.value.working)
            page.value = false
            away.countDown()
            until { pages.serverBatch.state.value.takeIf { it.finished } }
            assertTrue(answered.get())
            val errors = mutableListOf<String>()
            repeat(2) {
                page.value = true
                runBlocking {
                    // Drain already buffered errors up to the first suspension, just as the page opens.
                    launch(start = CoroutineStart.UNDISPATCHED) { pages.followBatches { errors += it } }.cancelAndJoin()
                }
                assertEquals(listOf("You can't make that request."), errors)
                page.value = false
            }
        } finally {
            submitted.countDown()
            away.countDown()
        }
    }

    @Test
    fun reopeningOnHomeFinishesAnAnswerKeptBeforeProcessDeathWithoutOpeningRequests() {
        // Home is in front. No RequestsPage, no call of followBatches and no new submit.
        val graph = app.graph
        standIn.signIn(app)
        val account = until { graph.accounts.state.value }
        val scope = until { graph.nexus!!.appSession.value?.takeIf { it.verified }?.scope }
        val restore = scope.wire.getValue("restore").jsonPrimitive.content
        val file = account.account.dirs.data.resolve("nexus-requests-batches-$restore.json")
        val songs = (0..3).joinToString(",") { """{"artist":"Wren Hollow","album":"","song":"S$it"}""" }
        file.writeText("""[{"request":4242,"session":${scope.wire.getValue("session")},"singles":false,"lines":[$songs],"job":9,"resolutions":{"0":{"Ready":{"release":null,"sends":0}}}}]""")
        val sent = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (val call = ask(request)) {
                "status" -> standIn.feature("requests_ready")
                "queue" -> standIn.feature("requests_queue_empty")
                "after" -> standIn.feature(if (sent.isEmpty()) "batch_working" else "batch_done")
                "batch_lines" -> standIn.feature(if (sent.isEmpty()) "batch_lines_open" else "batch_lines_ended")
                "resolve_batch_line" -> {
                    sent += call
                    // The server has just closed the line. Never send the answer again.
                    standIn.feature("batch_late")
                }
                else -> error("unexpected requests call $call")
            }
        }
        assertFalse(graph.requestsRouter.requestsPage.value)
        graph.resumed.value = true
        graph.requestsRouter.refresh()
        until { graph.requestsRouter.liveEndpoint.value }
        until { Unit.takeIf { !file.exists() } }
        assertEquals(listOf("resolve_batch_line"), sent.toList())
        assertFalse(graph.requestsRouter.requestsPage.value)
        assertEquals(9L, until { account.requestsPages!!.serverBatch.state.value.takeIf { it.finished } }.job!!.content.toLong())
    }

    @Test
    fun p105LockWhileBeginIsInFlightKeepsItsJobWithoutPollingInTheBackground() {
        val graph = app.graph
        standIn.signIn(app)
        val changes = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> standIn.feature("album_offer")
                "begin" -> {
                    changes += "begin"
                    graph.resumed.value = false
                    standIn.feature("batch_begun")
                }
                "after" -> {
                    changes += "after"
                    standIn.feature("batch_working")
                }
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val place = Core.placeOpen()
        try {
            val at = org.medianexus.music.core.LidarrAt.server(endpoint, endpoint.identity, null)
            val answer = runBlocking {
                withTimeout(30_000) { Core.request(at, place, "5e1f0000-0000-4000-8000-000000000101").done.await() }
            }
            assertEquals(listOf("begin"), changes.toList())
            assertEquals(9L, (answer as? org.medianexus.music.core.Outcome.Got)?.value?.follow)
        } finally { Core.placeClose(place) }
    }

    @Test
    fun p102bFullCoreRefusesQueueAndBatchAsBusyBeforeEitherLeaves() {
        standIn.signIn(app)
        val nexus = app.graph.nexus!!
        val endpoint = FeatureEndpoint(nexus, until { nexus.appSession.value?.takeIf { it.verified }?.scope })
        val status = AtomicReference<String>()
        val held = CountDownLatch(RequestsDoor.CORE_APP_FLIGHT_MAX)
        val release = CountDownLatch(1)
        val sent = CopyOnWriteArrayList<String>()
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (val name = ask(request)) {
                "status" -> {
                    if (!status.compareAndSet(null, request.body!!.utf8())) {
                        held.countDown()
                        release.await(20, TimeUnit.SECONDS)
                    }
                    standIn.feature("requests_ready")
                }
                else -> {
                    sent += checkNotNull(name)
                    standIn.feature("requests_queue_empty")
                }
            }
        }
        runBlocking {
            Core.nexusRequestsStatus(endpoint, "server")
            // Use real app posts outside the Requests door. All looking workers are still free.
            val post = FeaturePost("/nexus/api/requests", checkNotNull(status.get()))
            val others = List(RequestsDoor.CORE_APP_FLIGHT_MAX) {
                async(Dispatchers.IO) { nexus.postFeature(endpoint.scope, post, endpoint::active) }
            }
            try {
                assertTrue("all four posts reached the server", held.await(10, TimeUnit.SECONDS))
                assertEquals(FeatureResult.NoRoom, nexus.postFeature(endpoint.scope, post, endpoint::active))
                for (step in listOf("queue", "batch_queue", "status")) {
                    val refused = runCatching { Core.nexusRequest(endpoint, step) {} }.exceptionOrNull()
                    assertTrue("$step should report a local refusal", refused is CoreHttp.Busy)
                }
                assertTrue("no refused read left the phone", sent.isEmpty())
            } finally { release.countDown() }
            others.forEach { assertTrue(it.await() is FeatureResult.Checked) }
            Core.nexusRequestsQueue(endpoint)
            assertEquals(listOf("queue"), sent.toList())
        }
    }

    // Robolectric does not draw the window. Run the layout pass that would compose
    // the visible lazy rows on the device before reading its viewport or semantics.
    private fun ComponentActivity.layoutRequests(): ViewRootForTest {
        fun root(view: View): ViewRootForTest? = when (view) {
            is ViewRootForTest -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { root(view.getChildAt(it)) }
            else -> null
        }
        return checkNotNull(root(window.decorView)).also { it.measureAndLayoutForTest() }
    }

    private fun ComponentActivity.awaitFrame(ready: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val started = System.nanoTime()
        do {
            main.idleFor(40, TimeUnit.MILLISECONDS)
            layoutRequests()
            if (ready()) return
            Thread.sleep(10)
        } while (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(30))
        error("Requests did not show the expected result")
    }

    private fun savedResults(older: Int, newer: Int): Triple<Ui, File, File> {
        standIn.signIn(app)
        val graph = app.graph
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else standIn.feature(if (ask(request) == "queue") "requests_queue_empty" else "requests_ready")
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val scope = until { graph.requestsRouter.access.value.takeIf { it.reachable }?.scope }
        val folder = account.account.dirs.data.resolve("nexus-requests-results-${scope.wire["restore"]}-${scope.wire["session"]}")
        folder.mkdirs()
        fun result(job: Int, size: Int) = folder.resolve("$job.json").apply {
            val rows = (1..size).joinToString(",") { n ->
                val outcome = if (n % 3 == 0) "Look-up failed" else "On the list"
                """{"title":"Song $job-$n","detail":"Artist $n · Band · $outcome"}"""
            }
            writeText("""{"job":$job,"notice":"Result $job","rows":[$rows]}""")
        }
        val ui = Ui(graph, Navigator.fresh()).also { it.account = account; it.open(Route.Requests) }
        val first = result(1, older)
        val last = result(2, newer)
        // Finish restoring both files before driving the paused Compose frame clock.
        val endpoint = checkNotNull(graph.requestsRouter.access.value.endpoint)
        runBlocking { account.requestsPages!!.serverBatch.show(endpoint, null, false) }
        return Triple(ui, first, last)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun p102bRequestsOnlyRetiresANoticeInView() {
        val (ui, earlier, latest) = savedResults(1, 1)
        val height = mutableStateOf(200.dp)
        val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val main = shadowOf(Looper.getMainLooper())
        try {
            lateinit var window: WindowInfo
            screen.get().setContent {
                window = LocalWindowInfo.current
                CompositionLocalProvider(LocalUi provides ui) {
                    NexusTheme(THEMES[0]) { Box(Modifier.height(height.value)) { RequestsPage() } }
                }
            }
            // Attach the Compose view before dispatching its first window focus event.
            main.idleFor(80, TimeUnit.MILLISECONDS)
            fun focus(hasFocus: Boolean) {
                screen.windowFocusChanged(hasFocus)
                main.idleFor(120, TimeUnit.MILLISECONDS)
                assertEquals("Compose received the focus change", hasFocus, window.isWindowFocused)
            }
            focus(true)
            // The two notices bracket the first song. Only the top notice fits at first.
            screen.get().awaitFrame { !latest.exists() }
            assertTrue("the other notice was still below the fold", earlier.exists())
            // Another window takes focus while the page is still resumed underneath.
            focus(false)
            height.value = 600.dp
            main.idleFor(300, TimeUnit.MILLISECONDS)
            screen.get().layoutRequests()
            main.idleFor(120, TimeUnit.MILLISECONDS)
            assertTrue("the notice was under another window", earlier.exists())
            focus(true)
            screen.get().awaitFrame { !earlier.exists() }
        } finally {
            screen.pause().stop().destroy()
            main.idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun p102bThirtySongsStayOpenAndLongerResultsOnlyComposeSongsOnRequest() {
        val (ui, _, latest) = savedResults(30, 31)
        val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val main = shadowOf(Looper.getMainLooper())
        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        fun nodes() = all(screen.get().layoutRequests().semanticsOwner.rootSemanticsNode)
        fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        fun press(label: String) {
            val button = nodes().single { label in words(it) }
            assertEquals(Role.Button, button.config[SemanticsProperties.Role])
            assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
            main.idleFor(300, TimeUnit.MILLISECONDS)
        }
        try {
            lateinit var window: WindowInfo
            screen.get().setContent {
                window = LocalWindowInfo.current
                CompositionLocalProvider(LocalUi provides ui) { NexusTheme(THEMES[0]) { RequestsPage() } }
            }
            main.idleFor(80, TimeUnit.MILLISECONDS)
            screen.windowFocusChanged(true)
            main.idleFor(120, TimeUnit.MILLISECONDS)
            assertTrue("result window focused", window.isWindowFocused)
            screen.get().awaitFrame { "Result 2" in nodes().flatMap(::words) }
            val closed = nodes().flatMap(::words)
            assertTrue("the next notice and its first song fit", "Song 1-1" in closed)
            assertFalse(closed.any { it.startsWith("Song 2-") })
            assertTrue("On the list (21) · Look-up failed (10)" in closed)
            assertFalse("Show 30 songs" in closed)
            screen.get().awaitFrame { !latest.exists() }
            press("Show 31 songs")
            screen.get().awaitFrame { "Hide songs" in nodes().flatMap(::words) }
            assertTrue("expanded songs should begin with the first row", "Song 2-1" in nodes().flatMap(::words))
            press("Hide songs")
            screen.get().awaitFrame { "Show 31 songs" in nodes().flatMap(::words) }
            assertFalse(nodes().flatMap(::words).any { it.startsWith("Song 2-") })
        } finally {
            screen.pause().stop().destroy()
            main.idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    /** Drive what Requests collects, leaving file restoration and the real list in place. */
    private fun longBatchScreen(check: (
        MutableStateFlow<ServerBatch.View>,
        () -> List<String>, (String) -> Unit, (String) -> Unit,
    ) -> Unit) {
        val (ui, _, _) = savedResults(1, 31)
        val batch = ui.account!!.requestsPages!!.serverBatch
        val flow = batch.state as MutableStateFlow
        val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val main = shadowOf(Looper.getMainLooper())
        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        fun nodes() = all(screen.get().layoutRequests().semanticsOwner.rootSemanticsNode)
        fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        fun shown() = nodes().flatMap(::words)
        fun await(label: String) = screen.get().awaitFrame { label in shown() }
        fun press(label: String) {
            val button = nodes().single { label in words(it) }
            assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
        }
        try {
            screen.get().setContent {
                CompositionLocalProvider(LocalUi provides ui) { NexusTheme(THEMES[0]) { RequestsPage() } }
            }
            main.idleFor(80, TimeUnit.MILLISECONDS)
            screen.windowFocusChanged(true)
            await("Show 31 songs")
            // The saved results have no live job. Take the follower's turn before
            // driving the view so an empty pass cannot pause it between frames.
            val turn = ServerBatch::class.java.getDeclaredField("turn").apply { isAccessible = true }.get(batch) as Mutex
            runBlocking { turn.withLock { check(flow, ::shown, ::await, ::press) } }
        } finally {
            screen.pause().stop().destroy()
            main.idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun p102bWatchingSongsKeepsThemOpenWhenTheBatchEnds() = longBatchScreen { flow, shown, await, press ->
        val result = flow.value
        flow.value = result.copy(notice = "Working", finished = false, working = true)
        await("Song 2-1")
        flow.value = result
        await("Result 2")
        assertTrue("the working rows folded away: ${shown()}", "Song 2-1" in shown())
        press("Hide songs")
        await("Show 31 songs")
        assertFalse("Song 2-1" in shown())
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun p102bShowingSongsFollowsOnlyThatJobWhenAnotherResultTakesItsPlace() = longBatchScreen { flow, shown, await, press ->
        val first = flow.value.copy(ended = emptyList())
        press("Show 31 songs")
        await("Song 2-1")
        flow.value = first.copy(job = JsonPrimitive(3), notice = "Result 3", ended = listOf(first),
            rows = first.rows.map { it.copy(title = "New song") } + first.rows.first())
        await("Result 3")
        val words = shown()
        assertTrue("new job starts closed: $words", "Show 32 songs" in words && "New song" !in words)
        assertTrue("older job stays open: $words", "Hide songs" in words && "Show 31 songs" !in words)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun p105AnOpenSeenResultStaysWhenSubmissionRetiresItsReceipt() = longBatchScreen { flow, shown, await, press ->
        val first = flow.value
        press("Show 31 songs")
        await("Song 2-1")
        // Live submission drops a seen result from the store, unlike the saved pair above.
        flow.value = first.copy(job = JsonPrimitive(3), working = true, finished = false,
            notice = "Working", rows = emptyList(), ended = emptyList())
        await("Working")
        assertTrue("the seen result disappeared: ${shown()}", "Hide songs" in shown())
        press("Hide songs")
        await("Show 31 songs")
        flow.value = flow.value.copy(working = false, finished = true, notice = "Result 3")
        await("Result 3")
        assertTrue("the hidden result disappeared: ${shown()}", "Show 31 songs" in shown())
    }

    @Test
    fun aSearchsTwoLookupsGoTogetherARequestWaitsItsTurnAndNothingIsRefusedOnThePhone() {
        val graph = app.graph
        standIn.signIn(app)
        val person = until { graph.nexus?.appSession?.value?.takeIf { it.verified }?.scope?.person }
        val lookups = CopyOnWriteArrayList<String>()
        val begins = CopyOnWriteArrayList<String>()
        val statusBody = AtomicReference<String>()
        val holdStatus = AtomicBoolean()
        val heldStatus = CountDownLatch(2)
        val bothIn = CountDownLatch(2)
        val letLookupsGo = CountDownLatch(1)
        val letOthersGo = CountDownLatch(1)
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/requests") {
                when (val ask = ask(request)) {
                    "find_artists", "find_releases", "find_any" -> {
                        lookups += ask
                        bothIn.countDown()
                        // (Held: as Lidarr holds a term it has not looked up before.)
                        letLookupsGo.await(20, TimeUnit.SECONDS)
                        standIn.feature("requests_ready")
                    }
                    "status" -> {
                        statusBody.compareAndSet(null, request.body?.utf8())
                        if (holdStatus.get()) {
                            heldStatus.countDown()
                            letOthersGo.await(20, TimeUnit.SECONDS)
                        }
                        standIn.feature("requests_ready")
                    }
                    "begin" -> {
                        begins += ask
                        standIn.feature("batch_begun")
                    }
                    else -> standIn.feature("requests_ready")
                }
            } else standIn.there(request)
        }
        graph.resumed.value = true
        val endpoint = until { graph.requestsRouter.forPerson(person) }
        val pages = until { graph.accounts.state.value?.requestsPages }
        val nexus = graph.nexus!!
        val door = nexus.requestsDoor
        // A requests call as the phone writes it, to hold two of core's app calls with (they go
        // past the door, as sharing's posts do).
        runBlocking { Core.nexusRequestsStatus(endpoint, "server") }
        val body = until { statusBody.get() }
        runBlocking {
            val first = async(Dispatchers.IO) { pages.search("iron kite") }
            // Both of the search's lookups reach the server while the other is held.
            assertTrue("the second lookup waited for the first: $lookups", bothIn.await(10, TimeUnit.SECONDS))
            // Two more app calls out, past the door: all four of core's places taken.
            holdStatus.set(true)
            val others = List(2) { async(Dispatchers.IO) { nexus.postFeature(endpoint.scope, FeaturePost("/nexus/api/requests", body), endpoint::active) } }
            assertTrue("the two other calls are out", heldStatus.await(10, TimeUnit.SECONDS))
            // A Request now waits at the door: it is not sent as a fifth, which core refuses.
            val request = async(Dispatchers.IO) {
                Core.nexusRequest(endpoint, "batch_begin") {
                    put("request", 5L)
                    put("singles", false)
                    put("lines", JsonArray(listOf(buildJsonObject { put("artist", "Marrow Lake"); put("album", "Iron Kite"); put("song", "Tin Lantern") })))
                }
            }
            until { door.waiting().takeIf { it == 1 } }
            // A second search's lookups wait behind it.
            val second = async(Dispatchers.IO) { pages.search("saltwater hours") }
            until { door.waiting().takeIf { it == 3 } }
            assertEquals("no third lookup went out beside two held: $lookups", 2, lookups.size)
            assertTrue("the Request waits, unsent: $begins", begins.isEmpty())
            assertFalse(request.isCompleted)
            // A lookup ends: the Request goes first, and is begun.
            letLookupsGo.countDown()
            val answer = withTimeout(30_000) { request.await() }
            assertEquals("the Request was begun, not refused on the phone: $answer", JsonPrimitive(9), answer["job"])
            assertEquals(1, begins.size)
            letOthersGo.countDown()
            others.forEach { assertTrue("an app call out beside them went through: ${it.await()}", withTimeout(30_000) { it.await() } is FeatureResult.Checked) }
            withTimeout(60_000) { first.await(); second.await() }
            assertTrue("the second search's lookups went out once there was room: $lookups", lookups.size >= 4)
        }
    }
}
