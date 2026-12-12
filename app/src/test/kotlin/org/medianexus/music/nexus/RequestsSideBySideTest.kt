package org.medianexus.music.nexus

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.dp
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.graph
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.requests.RequestsPage
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Ui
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

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun p102bRequestsOnlyRetiresANoticeInView() {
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
        fun result(job: Int) = folder.resolve("$job.json").apply {
            writeText("""{"job":$job,"notice":"Result $job","rows":[{"title":"Song $job","detail":"On the list"}]}""")
        }
        val earlier = result(1)
        val latest = result(2)
        val ui = Ui(graph, Navigator.fresh()).also { it.account = account; it.open(Route.Requests) }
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
            until { main.idleFor(40, TimeUnit.MILLISECONDS); true.takeIf { !latest.exists() } }
            assertTrue("the other notice was still below the fold", earlier.exists())
            // Another window takes focus while the page is still resumed underneath.
            focus(false)
            height.value = 600.dp
            main.idleFor(300, TimeUnit.MILLISECONDS)
            assertTrue("the notice was under another window", earlier.exists())
            focus(true)
            until { main.idleFor(40, TimeUnit.MILLISECONDS); true.takeIf { !earlier.exists() } }
        } finally {
            screen.pause().stop().destroy()
            main.idleFor(100, TimeUnit.MILLISECONDS)
        }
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
