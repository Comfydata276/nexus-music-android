package org.medianexus.music.ui.stats

import android.content.res.Configuration
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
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
import org.medianexus.music.library.CopyStamp
import org.medianexus.music.library.LibraryCopy
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AccountListening
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.nexus.ListeningResult
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.RecapPress
import org.medianexus.music.nexus.StatsCandidates
import org.medianexus.music.store.SecretBox
import org.medianexus.music.store.SongTable
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.parts.LocalToasts
import org.medianexus.music.ui.shell.LiveScreen
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Motion
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Shell
import org.medianexus.music.ui.shell.Tab
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.stats.DecemberView.Block
import org.medianexus.music.ui.stats.DecemberView.Row
import org.medianexus.music.ui.stats.DecemberView.Section
import org.medianexus.music.ui.stats.DecemberView.Status
import org.medianexus.music.ui.stats.DecemberView.Target
import org.medianexus.music.ui.stats.DecemberView.TargetKind
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSystemClock

/**
 * PHONE-7D-UNIT2 tests: Route.December navigation/cold-restore/withdrawal, 260 ms slide
 * page-checked `leave()`, 640x360 landscape inside the REAL `Shell` with its 80 dp rail
 * (measuring 528 dp content width and 2 figure columns), real menu + availability guard +
 * December playback source + song removed between draw and tap, About middle paragraph /
 * Albums / Playlists / Error / Empty presence guards, and StatsPage entry + Back + Refresh.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DecemberRouteTest {
    @get:Rule val databasesClosed = DatabasesClosed()
    @get:Rule val composeAwake = ComposeAwake()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()

        private const val CHOICE = "/nexus/api/events/recap/choice"
        private const val STATS = "/nexus/api/events/stats"
        private const val LOOKBACK = "/nexus/api/events/lookback"
        private const val SEND = "/nexus/api/events/send"
        private val NOON_BRISBANE: Instant = Instant.parse("2027-01-02T02:00:00Z")
        private val BRISBANE: ZoneId = ZoneId.of("Australia/Brisbane")
        private val CHOSEN = Regex("\"choice\"\\s*:\\s*(null|\"([a-z_]+)\")")
        private val THREE_PARAGRAPH_ABOUT = DecemberView.About(
            "About these figures",
            listOf(
                "This uses the history your devices have sent. Plays made offline can arrive later.",
                "A play counts once you've heard 30 seconds, so quick skips stay out of December.",
                "Where local time is missing, we estimate it. This can change which plays fall in December.",
            ),
        )
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val controllers = mutableListOf<ActivityController<ComponentActivity>>()
    private val lookbackBodies = CopyOnWriteArrayList<JsonObject>()
    private val standInErrors = AtomicInteger()
    private val standInErrorLog = CopyOnWriteArrayList<String>()
    private val accountEvents = ArrayDeque<String>()
    @Volatile private var refreshPressedNs = 0L
    @Volatile private var statsAtRefresh = 0
    @Volatile private var recording = "on"
    @Volatile private var life = 1L
    @Volatile private var change = 5L
    @Volatile private var statsEmptyToday = false

    @Before
    fun start() {
        // Pause Choreographer so endless Compose spinners (Refresh / Loading) cannot loop
        // scheduleVsync() -> ShadowSystemClock.advanceBy() inside idle() at unbounded speed.
        ShadowChoreographer.setPaused(true)
        standIn.backendThere = true
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        try {
            RuntimeEnvironment.setFontScale(1f)
            RuntimeEnvironment.setQualifiers("w360dp-h640dp-port-mdpi")
            for (c in controllers) runCatching { if (!c.get().isDestroyed) c.pause().stop().destroy() }
            frames(200)
            retire(app.graph)
        } finally {
            standIn.stop()
            File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
            ShadowChoreographer.setPaused(false)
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

    private fun frames(millis: Long = 200) {
        val looper = shadowOf(Looper.getMainLooper())
        val end = SystemClock.uptimeMillis() + millis
        val step = ((ShadowChoreographer.getFrameDelay().toNanos() + 999_999L) / 1_000_000L).coerceAtLeast(1L)
        looper.idle()
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (now >= end) break
            looper.idleFor(minOf(step, end - now), TimeUnit.MILLISECONDS)
        }
    }

    private fun composeRoot(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) composeRoot(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun layoutWindow(activity: ComponentActivity, wDp: Int, hDp: Int) {
        shadowOf(Looper.getMainLooper()).idle()
        val w = (wDp * activity.resources.displayMetrics.density).toInt()
        val h = (hDp * activity.resources.displayMetrics.density).toInt()
        val root = activity.window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
        shadowOf(Looper.getMainLooper()).idle()
        composeRoot(root)?.measureAndLayoutForTest()
    }

    private fun recordAccountCall(envelope: JsonObject) {
        val happened = envelope["happened"] as? JsonObject ?: return
        val event = happened["event"] as? JsonObject ?: return
        val atMs = (happened["at_ms"] as? JsonPrimitive)?.longOrNull
        val line = when {
            "failed" in event -> {
                val f = event["failed"] as? JsonObject
                val ask = (f?.get("ask") as? JsonPrimitive)?.longOrNull
                val how = ((f?.get("failure") as? JsonObject)?.get("how") as? JsonPrimitive)?.contentOrNull
                "failed(ask=$ask,how=$how)@$atMs"
            }
            "ask_cancelled" in event -> {
                val ask = ((event["ask_cancelled"] as? JsonObject)?.get("ask") as? JsonPrimitive)?.longOrNull
                "ask_cancelled(ask=$ask)@$atMs"
            }
            "answered" in event -> {
                val a = event["answered"] as? JsonObject
                val ask = (a?.get("ask") as? JsonPrimitive)?.longOrNull
                val status = (a?.get("status") as? JsonPrimitive)?.intOrNull
                "answered(ask=$ask,st=$status)@$atMs"
            }
            else -> return
        }
        synchronized(accountEvents) {
            if (accountEvents.size >= 12) accountEvents.removeFirst()
            accountEvents.addLast(line)
        }
    }

    private fun nodes(activity: ComponentActivity): List<SemanticsNode> {
        val owner: SemanticsOwner = composeRoot(activity.window.decorView)?.semanticsOwner ?: return emptyList()
        val out = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            out += node
            node.children.forEach(::walk)
        }
        walk(owner.rootSemanticsNode)
        return out
    }

    private fun nodeText(node: SemanticsNode): String = buildList {
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.let(::addAll)
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
    }.joinToString(" ")

    private fun <T : Any> waitFor(what: String, seconds: Long = 8, look: () -> T?): T = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var v = look()
            while (v == null) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(20))
                delay(20)
                v = look()
            }
            v
        } ?: throw AssertionError("timed out waiting for $what; asked=${standIn.asked.toList()}")
    }

    private fun <T : Any> waitUi(activity: ComponentActivity, w: Int, h: Int, what: String, seconds: Long = 8, look: () -> T?): T {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(25))
            layoutWindow(activity, w, h)
            look()?.let { return it }
            Thread.sleep(25)
        }
        val labels = nodes(activity).map(::nodeText).filter(String::isNotBlank).take(40)
        val dec = app.graph.nexus?.listening?.decemberState?.value
        val st = app.graph.nexus?.listening?.state?.value
        val sinceRefreshMs = if (refreshPressedNs == 0L) -1L else (System.nanoTime() - refreshPressedNs) / 1_000_000L
        val statsAfter = standIn.asked.count { it == "POST $STATS" } - statsAtRefresh
        val fail = Nexus.lastFailure?.let { "${it.javaClass.simpleName}:${it.message}" }
        val recentCalls = synchronized(accountEvents) { accountEvents.toList() }
        throw AssertionError(
            "timed out waiting for $what; labels=$labels; dec=${dec?.status}/g${dec?.generation}/s${dec?.sequence}/w=${dec?.withdrawn}; " +
                "stats=${st?.status}/p${st?.period}/g${st?.generation}; elapsedMs=${SystemClock.elapsedRealtime()}; sinceRefreshMs=$sinceRefreshMs; statsAfterRefresh=$statsAfter; " +
                "standInErrors=${standInErrors.get()}(${standInErrorLog.toList()}); lastFailure=$fail; accountEvents=$recentCalls; asked=${standIn.asked.toList()}",
        )
    }

    private fun settleWorker(nexus: Nexus) {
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

    private fun helloWithDecember(): MockResponse {
        val plain = standIn.feature("hello_recap")
        val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
        val extra = listOf("recap_choice_1", "stats_overview", "stats_lookback", "held_history_1").map(::JsonPrimitive)
        val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + extra)))
        return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
    }

    private fun signedInDecember(
        clock: AtomicReference<Instant> = AtomicReference(NOON_BRISBANE),
        zone: AtomicReference<ZoneId> = AtomicReference(BRISBANE),
    ): Pair<Nexus, AccountListening> {
        retire(app.graph)
        val graph = Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }
        graph.front.value = true
        graph.resumed.value = true
        standIn.answer = { request ->
            val resp = try {
                when (request.url.encodedPath) {
                    "/nexus/api/hello" -> helloWithDecember()
                    "/nexus/api/events/held" -> standIn.feature("history_open", life = life)
                    "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice", life = life)
                    CHOICE -> {
                        val word = CHOSEN.find(request.body!!.utf8())?.groupValues?.get(2).orEmpty()
                        when (word) {
                            "off" -> recording = "off"
                            "on" -> recording = "on"
                        }
                        standIn.recapState(recording, life, recording == "on")
                    }
                    STATS -> standIn.feature("stats", life = life, change = change)
                    LOOKBACK -> {
                        val query = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("query").jsonObject
                        lookbackBodies += query
                        val rule = query["rule"]?.jsonPrimitive?.content
                        val kind = when {
                            rule == "heard_30s" -> "lookback_first_heard"
                            statsEmptyToday -> "lookback_empty"
                            else -> "lookback"
                        }
                        val from = query["from_date"]?.jsonPrimitive?.content
                        val day = if (from == "2026-12-01") "2026-12-08" else from ?: "2027-01-02"
                        standIn.feature(kind, life = life, change = change, day = day)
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
            } catch (t: Throwable) {
                standInErrors.incrementAndGet()
                standInErrorLog += "${request.url.encodedPath}:${t.javaClass.simpleName}"
                throw t
            }
            if (resp.code != 200) {
                standInErrors.incrementAndGet()
                standInErrorLog += "${request.url.encodedPath}:${resp.code}"
            }
            resp
        }
        standIn.signIn(app, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(20)) })
        val nexus = checkNotNull(graph.nexus)
        synchronized(accountEvents) { accountEvents.clear() }
        Nexus::class.java.getDeclaredField("accountCallForTests").apply { isAccessible = true }
            .set(nexus, ::recordAccountCall)
        waitFor("recording notice", seconds = 10) { nexus.shown.value?.notice }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        waitFor("verified lookback session", seconds = 10) { nexus.appSession.value?.takeIf { it.verified && it.statsLookback } }
        waitFor("journal scope", seconds = 10) { graph.recording.scope() }
        waitFor("recap choice on", seconds = 10) { nexus.recapChoice.value?.takeIf { it.switchOn == true && !it.working } }
        waitFor("sign-in prefetch lookback", seconds = 10) {
            lookbackBodies.firstOrNull { it["rule"]?.jsonPrimitive?.content == "all_starts" }
        }
        settleWorker(nexus)
        val listening = nexus.listening
        listening.clockNowForTests = { clock.get() }
        listening.zoneNowForTests = { zone.get() }
        lookbackBodies.clear()
        return nexus to listening
    }

    private fun mountShell(
        w: Int, h: Int, landscape: Boolean = false,
        density: String = "mdpi", matches: CoroutineDispatcher = Dispatchers.Default,
    ): ComponentActivity {
        RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-${if (landscape) "land" else "port"}-$density")
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        val activity = controller.get()
        if (landscape) {
            val cfg = Configuration(activity.resources.configuration).apply {
                screenWidthDp = w
                screenHeightDp = h
                orientation = Configuration.ORIENTATION_LANDSCAPE
            }
            activity.onConfigurationChanged(cfg)
        }
        fill(activity, matches)
        frames(20)
        layoutWindow(activity, w, h)
        return activity
    }

    private fun fill(activity: ComponentActivity, matches: CoroutineDispatcher = Dispatchers.Default) {
        activity.setContent {
            val base = LocalDensity.current
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(
                    LocalDensity provides Density(base.density, 1f),
                    LocalStatsMatchDispatcher provides matches,
                    LocalToasts provides app.graph.toasts,
                ) {
                    Shell(app.graph)
                }
            }
        }
    }

    /** The screen as Android makes it anew in a running app (the text size changed in its
     *  settings): put away, [meanwhile], and one made from what it saved. [each]: at every frame
     *  drawn until the new one has settled. */
    private fun madeAnew(meanwhile: () -> Unit = {}, each: (ComponentActivity) -> Unit = {}): ComponentActivity {
        val old = controllers.last()
        val saved = android.os.Bundle()
        old.pause().stop().saveInstanceState(saved)
        frames(100)
        meanwhile()
        old.destroy()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup(saved)
        controllers += controller
        val activity = controller.get()
        fill(activity)
        repeat(40) {
            frames(25)
            layoutWindow(activity, 360, 640)
            each(activity)
        }
        return activity
    }

    private fun shellOf(activity: ComponentActivity): Ui = waitUi(activity, 360, 640, "live shell mounted") {
        var got: Ui? = null
        LiveScreen.act { got = it }
        got
    }

    private fun figureOn(activity: ComponentActivity) = nodes(activity).firstOrNull {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true
    }

    /** Your stats, then December from its row, with its figures drawn. */
    private fun openDecemberFromStats(activity: ComponentActivity) {
        shellOf(activity).open(Route.Stats(0))
        val entry = waitUi(activity, 360, 640, "December entry on Stats") {
            nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        entry.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "December ready with figures") { figureOn(activity) }
        frames(400)
        layoutWindow(activity, 360, 640)
    }

    /** PHONE-FIX2 A: the person makes the type bigger in Android's settings with December open. */
    @Test
    fun decemberIsStillOpenWhenItsScreenIsMadeAnew() {
        val (nexus, _) = signedInDecember()
        val first = mountShell(360, 640)
        openDecemberFromStats(first)
        val before = shellOf(first).navigator.visible.toList()

        val activity = madeAnew()
        val ui = shellOf(activity)
        assertEquals("the same pages, December on top", before, ui.navigator.visible.toList())
        waitUi(activity, 360, 640, "December's figures on the new screen") { figureOn(activity) }

        // And it is withdrawn from the new screen as from any other.
        nexus.recapChoose(checkNotNull(nexus.recapChoice.value?.scope), RecapPress.SWITCH_OFF)
        waitUi(activity, 360, 640, "Your stats once recording is off") {
            ui.navigator.visible.last().takeIf { it.route == Route.Stats(0) }
        }
    }

    @Test
    fun decemberIsNotPutBackWhenRecordingWentOffWhileItsScreenWasMadeAnew() {
        val (nexus, _) = signedInDecember()
        openDecemberFromStats(mountShell(360, 640))
        var seen = 0
        val activity = madeAnew(
            meanwhile = {
                nexus.recapChoose(checkNotNull(nexus.recapChoice.value?.scope), RecapPress.SWITCH_OFF)
                waitFor("recap switched off") { nexus.recapChoice.value?.takeIf { it.switchOn == false && !it.working } }
                settleWorker(nexus)
            },
            each = { if (figureOn(it) != null) seen++ },
        )
        assertEquals(Route.Stats(0), shellOf(activity).navigator.visible.last().route)
        assertEquals("frames with a December figure", 0, seen)
    }

    @Test
    fun decemberIsNotPutBackWhenTheHistoryWasDeletedWhileItsScreenWasMadeAnew() {
        val (nexus, listening) = signedInDecember()
        openDecemberFromStats(mountShell(360, 640))
        var seen = 0
        val activity = madeAnew(
            meanwhile = {
                val done = clockRunning { listening.delete(checkNotNull(nexus.appSession.value?.scope), "a password long enough") }
                assertTrue("deleted: $done", done is ListeningResult.Done)
                settleWorker(nexus)
            },
            each = { if (figureOn(it) != null) seen++ },
        )
        assertEquals(Route.Stats(0), shellOf(activity).navigator.visible.last().route)
        assertEquals("frames with a December figure", 0, seen)
    }

    @Test
    fun decemberIsNotPutBackWhenTheSessionWasLostWhileItsScreenWasMadeAnew() {
        val (_, listening) = signedInDecember()
        openDecemberFromStats(mountShell(360, 640))
        var seen = 0
        val activity = madeAnew(meanwhile = { listening.sessionChanged(null) }, each = { if (figureOn(it) != null) seen++ })
        assertEquals(Route.Stats(0), shellOf(activity).navigator.visible.last().route)
        assertEquals("frames with a December figure", 0, seen)
    }

    private fun fullContentView(): DecemberView {
        val albums = Block.Ranked(
            Section.ALBUMS, "Albums", "1 album", "Album plays count tracks from the same album.",
            listOf(Row("Harbour Echoes", "Juniper Static", "4 plays", Target(TargetKind.ALBUM, "al1"), "Harbour Echoes, Juniper Static, 4 plays")),
            emptyList(),
        )
        val playlists = Block.Ranked(
            Section.PLAYLISTS, "Playlists", "1 playlist", "Plays started from your playlists.",
            listOf(Row("Midnight Ferry", "", "2 plays", Target(TargetKind.PLAYLIST, "pl1"), "Midnight Ferry, 2 plays")),
            emptyList(),
        )
        return DecemberFixtures.several().copy(
            blocks = listOf(DecemberFixtures.overview(), DecemberFixtures.songs, DecemberFixtures.artists, albums, playlists, DecemberFixtures.genres, DecemberFixtures.days),
            about = THREE_PARAGRAPH_ABOUT,
        )
    }

    private fun <T> clockRunning(work: suspend () -> T): T {
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val ticker = Thread {
            try {
                while (running.get()) {
                    ShadowSystemClock.advanceBy(Duration.ofMillis(25))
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
    fun navigatorRemovesDecemberWithoutPressAndColdRestoreStripsIt() {
        val nav = Navigator.fresh()
        val presses = AtomicInteger(0)
        nav.pressed = { presses.incrementAndGet() }

        nav.select(Tab.LIBRARY)
        nav.open(Route.Stats(3))
        nav.open(Route.December)
        assertEquals("december-2026", Route.December.key)
        assertEquals(listOf(Route.Home, Route.Library, Route.Stats(3), Route.December), nav.visible.map { it.route })

        // Cold restore strips Route.December so a fresh start never wakes on a stale child route.
        val saved = with(Navigator.saver) { SaverScope { true }.save(nav) }!!
        val restored = Navigator.saver.restore(saved)!!
        assertEquals(listOf(Route.Home, Route.Library, Route.Stats(3)), restored.visible.map { it.route })

        // Programmatic withdrawal pops December with Motion.POP and without calling pressed().
        val before = presses.get()
        assertTrue("removeDecember moved from December", nav.removeDecember())
        assertEquals(Motion.POP, nav.motion)
        assertEquals(before, presses.get())
        assertEquals(listOf(Route.Home, Route.Library, Route.Stats(3)), nav.visible.map { it.route })
        assertFalse("removeDecember false when absent", nav.removeDecember())
    }

    @Test
    fun pageCheckedLeaveProtectsIncomingRouteDuring260msSlide() {
        val (_, listening) = signedInDecember()

        // Push Stats -> December: StatsPage's onDispose runs 260 ms AFTER December opens.
        listening.open(0)
        waitFor("stats ready") { listening.state.value.takeIf { it.status == "ready" && it.view != null } }
        listening.openDecember()
        waitFor("december ready") { listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null } }

        listening.leave("stats")
        assertEquals("ready", listening.decemberState.value.status)
        assertNotNull("december view kept after outgoing stats leave", listening.decemberState.value.viewJson)

        // Pop December -> Stats: DecemberRoute's onDispose runs 260 ms AFTER Stats restores.
        listening.open(0)
        waitFor("stats ready again") { listening.state.value.takeIf { it.status == "ready" && it.view != null } }
        listening.leave("december")
        assertEquals("ready", listening.state.value.status)
        assertNotNull("stats view kept after outgoing december leave", listening.state.value.view)
    }

    @Test
    fun realShellLandscape640x360With80dpRailMeasures528dpAndUsesTwoFigureColumns() {
        val (_, listening) = signedInDecember()
        val activity = mountShell(640, 360, landscape = true)
        waitUi(activity, 640, 360, "live shell mounted") {
            var mounted: Ui? = null
            LiveScreen.act { mounted = it }
            mounted
        }
        LiveScreen.act { it.open(Route.December) }
        waitUi(activity, 640, 360, "December figures in real landscape Shell") {
            if (listening.decemberState.value.status != "ready") return@waitUi null
            nodes(activity).firstOrNull {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true
            }
        }
        frames(400)
        layoutWindow(activity, 640, 360)
        val all = nodes(activity)
        // Real SideRail occupies the leading 80 dp (80 px at mdpi); content starts at x >= 80 dp.
        val railTab = all.firstOrNull { nodeText(it) == "Home" }
        assertNotNull("SideRail Home tab present at 640x360", railTab)
        assertTrue("SideRail width <= 80 dp: ${railTab!!.boundsInRoot}", railTab.boundsInRoot.right <= 80f + 1f)

        // Measure the figure tiles inside the real Shell's content column (640 - 80 rail - 32 pagePad = 528 dp).
        val titleNode = all.first { nodeText(it) == DecemberFixtures.TITLE }
        assertTrue("TitleBar starts after 80 dp rail: ${titleNode.boundsInRoot}", titleNode.boundsInRoot.left >= 80f)
        val figureNodes = all.filter {
            val d = it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull().orEmpty()
            d.endsWith("plays") || d.endsWith("minutes listened") || d.endsWith("songs") || d.endsWith("artists") || d.endsWith("albums") || d.endsWith("playlists") || d.endsWith("playlist") || d.endsWith("song") || d.endsWith("artist") || d.endsWith("album")
        }.filter { it.boundsInRoot.width > 100f }
        assertTrue("expected >= 2 figure tiles in landscape Shell, found ${figureNodes.map(::nodeText)}", figureNodes.size >= 2)
        val firstRowTop = figureNodes.minOf { it.boundsInRoot.top }
        val topRow = figureNodes.filter { abs(it.boundsInRoot.top - firstRowTop) <= 2f }
        val rowSpanDp = (topRow.maxOf { it.boundsInRoot.right } - topRow.minOf { it.boundsInRoot.left }) / activity.resources.displayMetrics.density
        assertTrue("measured figure row span in real 640x360 Shell should be ~528 dp, was $rowSpanDp dp", abs(rowSpanDp - 528f) <= 4f)
        assertEquals("at 528 dp (< 560 dp) inside 80 dp rail, figure columns must be 2", 2, topRow.size)
        assertEquals(2, decemberFigureColumns(rowSpanDp, 1f, figureNodes.size))
    }

    @Test
    fun realMenuAvailabilityGuardDecemberSourceAndRemovedSongBetweenDrawAndTap() {
        signedInDecember()
        val account = waitFor("account graph") { app.graph.accounts.state.value }
        val s1 = Song(id = "s1", title = "Glass Lantern", artist = "Juniper Static", displayArtist = "Juniper Static", album = "Paper Tracks", duration = 210)
        val s3 = Song(id = "s3", title = "Hour Two", artist = "Pale Ferry", displayArtist = "Pale Ferry", album = "Paper Tracks", duration = 180)
        @Suppress("UNCHECKED_CAST")
        val copyState = LibraryCopy::class.java.getDeclaredField("current").apply { isAccessible = true }
            .get(account.copy) as MutableStateFlow<LibrarySnapshot?>
        copyState.value = LibrarySnapshot(
            songs = SongTable.Builder().apply { add(s1); add(s3) }.build(),
            albums = listOf(Album(id = "al1", name = "Paper Tracks", artist = "Juniper Static", displayArtist = "Juniper Static")),
            artists = listOf(Artist(id = "ar1", name = "Juniper Static")),
            stamp = CopyStamp(1, "", 1),
            complete = true,
        )
        val playlists = mapOf("pl1" to Playlist(id = "pl1", name = "Night Drive", songCount = 2))
        val nav = Navigator.fresh()
        val ui = Ui(app.graph, nav).also { it.account = account }
        val played = CopyOnWriteArrayList<Triple<List<String>, Int, String>>()

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        val activity = controller.get()
        activity.setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui, LocalToasts provides app.graph.toasts) {
                    Box(Modifier.fillMaxSize()) {
                        DecemberRoute(
                            Route.December,
                            viewOverride = fullContentView(),
                            playlistsOverride = playlists,
                            onPlay = { songs, start, _, source -> played += Triple(songs.map(Song::id), start, source) },
                        )
                    }
                }
            }
        }
        fun trackRow(title: String): SemanticsNode? = nodes(activity).firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text == title &&
                it.config.getOrNull(SemanticsProperties.ContentDescription) == null
        }
        val rowS1 = waitUi(activity, 360, 2400, "Glass Lantern TrackRow") {
            trackRow("Glass Lantern")?.takeIf { it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        val onlineActions = rowS1.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }
        assertTrue("online TrackRow offers Add to queue: $onlineActions", onlineActions.any { it.contains("queue", ignoreCase = true) })
        // Tapping plays with DECEMBER_SOURCE_KEY.
        rowS1.config[SemanticsActions.OnClick].action!!.invoke()
        frames(100)
        assertEquals(1, played.size)
        assertEquals(Triple(listOf("s1", "s3"), 0, DECEMBER_SOURCE_KEY), played.last())

        // Tapping More opens the real SongMenu on ui.menu.
        val moreS1 = nodes(activity).first {
            nodeText(it).contains("More options") && abs(it.boundsInRoot.center.y - rowS1.boundsInRoot.center.y) <= 24f
        }
        moreS1.config[SemanticsActions.OnClick].action!!.invoke()
        frames(100)
        assertEquals("s1", ui.menu?.song?.id)
        ui.menu = null

        // Offline availability guard: unavailable song loses play click and Add to queue, and reports Unavailable.
        app.graph.settings.update { it.copy(offline = true) }
        val offlineRow = waitUi(activity, 360, 2400, "Glass Lantern unavailable offline") {
            trackRow("Glass Lantern")?.takeIf { it.config.getOrNull(SemanticsProperties.StateDescription) == "Unavailable" }
        }
        assertNull("offline unavailable TrackRow must not be clickable to play", offlineRow.config.getOrNull(SemanticsActions.OnClick))
        val offlineActions = offlineRow.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }
        assertFalse("offline unavailable song cannot be queued: $offlineActions", offlineActions.any { it.contains("queue", ignoreCase = true) })
        app.graph.settings.update { it.copy(offline = false) }
        val drawnRow = waitUi(activity, 360, 2400, "Glass Lantern online again") {
            trackRow("Glass Lantern")?.takeIf {
                it.config.getOrNull(SemanticsProperties.StateDescription) != "Unavailable" &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
        }

        // Remove s1 from the live library WITHOUT redrawing the row, then tap the already-drawn row & More.
        val drawnMore = nodes(activity).first {
            nodeText(it).contains("More options") && abs(it.boundsInRoot.center.y - drawnRow.boundsInRoot.center.y) <= 24f
        }
        val playsBeforeRemove = played.size
        copyState.value = LibrarySnapshot(
            songs = SongTable.Builder().apply { add(s3) }.build(),
            albums = emptyList(),
            artists = emptyList(),
            stamp = CopyStamp(2, "", 2),
            complete = true,
        )
        drawnRow.config[SemanticsActions.OnClick].action!!.invoke()
        drawnMore.config[SemanticsActions.OnClick].action!!.invoke()
        frames(100)
        assertEquals("song removed between draw and tap must play nothing", playsBeforeRemove, played.size)
        assertNull("song removed between draw and tap must open no menu", ui.menu)
    }

    @Test
    fun contentPresenceGuardsAboutMiddleParagraphAlbumsPlaylistsErrorAndEmpty() {
        val nav = Navigator.fresh()
        val ui = Ui(app.graph, nav)
        val currentView: MutableState<DecemberView> = mutableStateOf(fullContentView())

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        val activity = controller.get()
        activity.setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui, LocalToasts provides app.graph.toasts) {
                    Box(Modifier.fillMaxSize()) {
                        DecemberRoute(Route.December, viewOverride = currentView.value)
                    }
                }
            }
        }
        // Ready state: About middle paragraph, Albums section, and Playlists section must all be present.
        waitUi(activity, 360, 2400, "About middle paragraph") {
            nodes(activity).firstOrNull { nodeText(it).contains(THREE_PARAGRAPH_ABOUT.lines[1]) }
        }
        val readyTexts = nodes(activity).map(::nodeText)
        assertTrue("About middle paragraph present", readyTexts.any { it.contains(THREE_PARAGRAPH_ABOUT.lines[1]) })
        assertTrue("Albums heading present", readyTexts.any { it == "Albums" })
        assertTrue("Unique album row Harbour Echoes present", readyTexts.any { it.contains("Harbour Echoes") })
        assertTrue("Playlists heading present", readyTexts.any { it == "Playlists" })
        assertTrue("Unique playlist row Midnight Ferry present", readyTexts.any { it.contains("Midnight Ferry") })

        // Error state: status_message shown, Refresh present, blocks and About absent.
        currentView.value = DecemberFixtures.view(Status.ERROR, message = DecemberFixtures.ERROR)
        waitUi(activity, 360, 2400, "Error state message") {
            nodes(activity).firstOrNull { nodeText(it).contains(DecemberFixtures.ERROR) }
        }
        val errorTexts = nodes(activity).map(::nodeText)
        assertTrue("Error message present", errorTexts.any { it.contains(DecemberFixtures.ERROR) })
        assertTrue("Refresh action present in Error state", errorTexts.any { it == "Refresh" })
        assertFalse("Albums absent in Error state", errorTexts.any { it == "Albums" })
        assertFalse("About absent in Error state", errorTexts.any { it.contains("About these figures") })

        // Empty state: emptyMessage + emptyNotes + About (including middle paragraph) present, blocks absent.
        val emptyMsg = "No 30-second plays recorded in December 2026."
        val emptyNote = "Plays under 30 seconds stay in Your stats."
        currentView.value = DecemberFixtures.view(Status.EMPTY, empty = emptyMsg, emptyNotes = listOf(emptyNote)).copy(about = THREE_PARAGRAPH_ABOUT)
        waitUi(activity, 360, 2400, "Empty state message") {
            nodes(activity).firstOrNull { nodeText(it).contains(emptyMsg) }
        }
        val emptyTexts = nodes(activity).map(::nodeText)
        assertTrue("Empty message present", emptyTexts.any { it.contains(emptyMsg) })
        assertTrue("Empty note present", emptyTexts.any { it.contains(emptyNote) })
        assertTrue("About middle paragraph present in Empty state", emptyTexts.any { it.contains(THREE_PARAGRAPH_ABOUT.lines[1]) })
        assertFalse("Albums absent in Empty state", emptyTexts.any { it == "Albums" })
    }

    @Test
    fun statsEntryShowsOnEmptyTodayOnlyWhenConfirmedOnAndBackRestoresPeriodAndRefreshForcesReload() {
        statsEmptyToday = true
        val (nexus, listening) = signedInDecember()
        val activity = mountShell(360, 640)
        val ui = waitUi(activity, 360, 640, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }

        // Open empty Today (period 0): quiet entry row must appear above empty state when confirmed On.
        ui.open(Route.Stats(0))
        val entry = waitUi(activity, 360, 640, "December entry row on empty Today") {
            nodes(activity).firstOrNull {
                nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null
            }
        }
        // Select a non-default period chip ("This month", period 2) before opening December.
        val monthChip = waitUi(activity, 360, 640, "This month chip") {
            nodes(activity).firstOrNull { nodeText(it) == "This month" && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        monthChip.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "This month selected") {
            listening.state.value.takeIf { it.period == 2 }
        }
        val entryOnMonth = waitUi(activity, 360, 640, "December entry row on This month") {
            nodes(activity).firstOrNull {
                nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null
            }
        }
        entryOnMonth.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "December route opened and ready") {
            nodes(activity).firstOrNull { nodeText(it) == "Refresh" && it.config.getOrNull(SemanticsActions.OnClick) != null }
                ?.takeIf { listening.decemberState.value.status == "ready" }
        }
        assertEquals(Route.December, ui.navigator.visible.last().route)

        // Refresh button invokes refresh(force = true) -> posts a fresh heard_30s lookback without reopening.
        settleWorker(nexus)
        val genBefore = listening.decemberState.value.generation
        val postsBefore = lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" }
        change += 1
        statsAtRefresh = standIn.asked.count { it == "POST $STATS" }
        refreshPressedNs = System.nanoTime()
        val refreshBtn = nodes(activity).first { nodeText(it) == "Refresh" && it.config.getOrNull(SemanticsActions.OnClick) != null }
        refreshBtn.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "forced refresh heard_30s lookback") {
            lookbackBodies.takeIf { it.count { b -> b["rule"]?.jsonPrimitive?.content == "heard_30s" && b["from_date"]?.jsonPrimitive?.content == "2026-12-01" } > postsBefore }
        }
        assertEquals("Refresh uses refresh(force = true) keeping the same generation", genBefore, listening.decemberState.value.generation)

        // Upload while visible triggers automatic refresh(force = false) (plan lines 30-32).
        settleWorker(nexus)
        val postsBeforeUpload = lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" }
        change += 1
        listening.eventsSent()
        waitUi(activity, 360, 640, "upload-triggered December auto-refresh") {
            lookbackBodies.takeIf { it.count { b -> b["rule"]?.jsonPrimitive?.content == "heard_30s" && b["from_date"]?.jsonPrimitive?.content == "2026-12-01" } > postsBeforeUpload }
        }
        assertEquals("upload auto-refresh keeps the same generation", genBefore, listening.decemberState.value.generation)

        // Back returns to StatsPage with its non-default "This month" period intact after slide settles.
        val backBtn = nodes(activity).first { nodeText(it) == "Back" && it.config.getOrNull(SemanticsActions.OnClick) != null }
        backBtn.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "Back returned to StatsPage") {
            ui.navigator.visible.lastOrNull()?.route?.takeIf { it == Route.Stats(0) }
        }
        frames(400)
        layoutWindow(activity, 360, 640)
        val restoredMonth = nodes(activity).firstOrNull { nodeText(it) == "This month" }
        assertNotNull("This month chip present after Back settles", restoredMonth)
        assertEquals("This month chip still selected after Back settles", true, restoredMonth!!.config.getOrNull(SemanticsProperties.Selected))
        assertEquals("Stats period 2 preserved after Back settles", 2, listening.state.value.period)

        // Reopen December, then withdraw via sign-out: pops December via removeDecember() without calling pressed().
        ui.open(Route.December)
        waitUi(activity, 360, 640, "December ready before withdrawal") {
            listening.decemberState.value.takeIf { it.status == "ready" }
        }
        val presses = AtomicInteger(0)
        val prevPressed = ui.navigator.pressed
        ui.navigator.pressed = { presses.incrementAndGet(); prevPressed() }
        listening.sessionChanged(null)
        waitUi(activity, 360, 640, "withdrawn December popped to Stats") {
            ui.navigator.visible.lastOrNull()?.route?.takeIf { it == Route.Stats(0) }
        }
        assertEquals("withdrawal pops without calling navigator.pressed", 0, presses.get())
    }

    @Test
    fun hiddenDecemberPrunedOnOffOnAndDeleteWhileOnAnotherTabWithoutReopening() {
        val (nexus, listening) = signedInDecember()
        val activity = mountShell(360, 640)
        val ui = waitUi(activity, 360, 640, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }

        // Open Library -> Your stats -> December, then switch to Home tab (leaving December on hidden Library stack).
        ui.navigator.select(Tab.LIBRARY)
        ui.open(Route.Stats(0))
        val entry1 = waitUi(activity, 360, 640, "December entry on Library Stats") {
            nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        entry1.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "December ready on Library tab") {
            listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null }
        }
        ui.navigator.select(Tab.HOME)
        frames(400)
        layoutWindow(activity, 360, 640)
        assertTrue("December sits on hidden Library stack", ui.navigator.stack(Tab.LIBRARY).any { it.route == Route.December })

        // (1) Recap Off -> On while on Home tab: hidden Library stack must be pruned BEFORE returning, with no press and no auto-read.
        val presses = AtomicInteger(0)
        val origPressed = ui.navigator.pressed
        ui.navigator.pressed = { presses.incrementAndGet(); origPressed() }
        val jScope = checkNotNull(nexus.recapChoice.value?.scope)
        nexus.recapChoose(jScope, RecapPress.SWITCH_OFF)
        waitFor("recap switched off") { nexus.recapChoice.value?.takeIf { it.switchOn == false && !it.working } }
        settleWorker(nexus)
        layoutWindow(activity, 360, 640)
        frames(100)
        layoutWindow(activity, 360, 640)
        assertFalse("Off while on Home must prune hidden December from Library stack", ui.navigator.stack(Tab.LIBRARY).any { it.route == Route.December })
        assertTrue("unrelated Stats route preserved on Library stack", ui.navigator.stack(Tab.LIBRARY).any { it.route is Route.Stats })
        assertEquals("pruning hidden December on Off must not call pressed()", 0, presses.get())

        nexus.recapChoose(jScope, RecapPress.SWITCH_ON)
        waitFor("recap switched back on") { nexus.recapChoice.value?.takeIf { it.switchOn == true && !it.working } }
        settleWorker(nexus)
        val decPostsBeforeReturn1 = lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" }
        ui.navigator.select(Tab.LIBRARY)
        frames(400)
        layoutWindow(activity, 360, 640)
        settleWorker(nexus)
        assertEquals("returning to Library after Off->On lands on Stats, not December", Route.Stats(0), ui.navigator.visible.last().route)
        assertEquals("no automatic December read on return after Off->On", decPostsBeforeReturn1, lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" })

        // (2) Reopen December via entry tap, switch to Home, then delete listening data while away.
        val entry2 = waitUi(activity, 360, 640, "December entry restored after On") {
            nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        entry2.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "December ready before delete") {
            listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null }
        }
        ui.navigator.select(Tab.HOME)
        frames(400)
        layoutWindow(activity, 360, 640)
        assertTrue("December sits on hidden Library stack before delete", ui.navigator.stack(Tab.LIBRARY).any { it.route == Route.December })

        presses.set(0)
        val scope = checkNotNull(nexus.appSession.value?.scope)
        val del = clockRunning { listening.delete(scope, "a password long enough") }
        assertTrue("delete completed: $del", del is ListeningResult.Done)
        layoutWindow(activity, 360, 640)
        frames(100)
        layoutWindow(activity, 360, 640)
        assertFalse("delete while on Home must prune hidden December from Library stack", ui.navigator.stack(Tab.LIBRARY).any { it.route == Route.December })
        assertTrue("unrelated Stats route preserved after delete", ui.navigator.stack(Tab.LIBRARY).any { it.route is Route.Stats })
        assertEquals("pruning hidden December on delete must not call pressed()", 0, presses.get())

        val decPostsBeforeReturn2 = lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" }
        ui.navigator.select(Tab.LIBRARY)
        frames(400)
        layoutWindow(activity, 360, 640)
        settleWorker(nexus)
        assertEquals("returning to Library after delete lands on Stats, not December", Route.Stats(0), ui.navigator.visible.last().route)
        assertEquals("no automatic December read on return after delete", decPostsBeforeReturn2, lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" })
    }

    @Test
    fun predictiveBackCancelPreservesDecemberCommitReturnsToStatsAndRapidReopenSurvivesOldDispose() {
        val (_, listening) = signedInDecember()
        val activity = mountShell(360, 640)
        val ui = waitUi(activity, 360, 640, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }

        ui.open(Route.Stats(0))
        val entry = waitUi(activity, 360, 640, "December entry on Stats") {
            nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        entry.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "December ready with figures") {
            if (listening.decemberState.value.status != "ready") return@waitUi null
            nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
        }
        frames(400)
        layoutWindow(activity, 360, 640)

        // (1) Predictive Back preview -> cancel: previewed Stats must not hide/blank live December.
        activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 300f, 0f, BackEventCompat.EDGE_LEFT))
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(120f, 300f, 0.35f, BackEventCompat.EDGE_LEFT))
        layoutWindow(activity, 360, 640)
        frames(100)
        layoutWindow(activity, 360, 640)
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        layoutWindow(activity, 360, 640)
        frames(300)
        layoutWindow(activity, 360, 640)

        assertEquals("cancelling predictive Back stays on December", Route.December, ui.navigator.visible.last().route)
        assertEquals("cancelling predictive Back must keep December ready", "ready", listening.decemberState.value.status)
        assertNotNull(
            "cancelling predictive Back must keep December figures drawn",
            nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true },
        )
        assertNotNull(
            "cancelling predictive Back must keep Refresh button",
            nodes(activity).firstOrNull { nodeText(it) == "Refresh" && it.config.getOrNull(SemanticsActions.OnClick) != null },
        )

        // (2) Predictive Back preview -> commit: returns cleanly to StatsPage.
        activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 300f, 0f, BackEventCompat.EDGE_LEFT))
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(160f, 300f, 0.5f, BackEventCompat.EDGE_LEFT))
        layoutWindow(activity, 360, 640)
        activity.onBackPressedDispatcher.onBackPressed()
        waitUi(activity, 360, 640, "committed predictive Back returns to Stats ready") {
            if (ui.navigator.visible.lastOrNull()?.route != Route.Stats(0)) return@waitUi null
            listening.state.value.takeIf { it.status == "ready" }
        }
        frames(400)
        layoutWindow(activity, 360, 640)
        assertEquals("ready", listening.state.value.status)

        // (3) Rapid Back -> reopen of December within 260 ms slide (two December Places sharing page name):
        // old December Place's late dispose must NOT tear down the newly opened December Place.
        ui.open(Route.December)
        waitUi(activity, 360, 640, "first December Place ready") {
            listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null }
        }
        frames(400)
        layoutWindow(activity, 360, 640)
        ui.navigator.backPressed()
        frames(20)
        layoutWindow(activity, 360, 640)
        ui.open(Route.December)
        waitUi(activity, 360, 640, "reopened December Place ready") {
            if (listening.decemberState.value.status != "ready") return@waitUi null
            nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
        }
        frames(500)
        layoutWindow(activity, 360, 640)
        assertEquals(Route.December, ui.navigator.visible.last().route)
        assertEquals("rapid Back->reopen must survive old December Place dispose", "ready", listening.decemberState.value.status)
        assertNotNull(
            "rapid Back->reopen keeps December figures drawn",
            nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true },
        )
    }

    @Test
    fun heldAutoRefreshAndHeldOldVisitFailuresRecoverCleanlyWithoutStrandingInError() {
        val (nexus, listening) = signedInDecember()
        val baseAnswer = checkNotNull(standIn.answer)
        val holdStats = AtomicReference<Pair<CountDownLatch, CountDownLatch>?>(null)
        standIn.answer = { request ->
            val held = if (request.url.encodedPath == STATS) holdStats.get() else null
            if (held != null) {
                val (arrived, release) = held
                arrived.countDown()
                release.await(5, TimeUnit.SECONDS)
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
            } else {
                baseAnswer(request)
            }
        }

        val activity = mountShell(360, 640)
        val ui = waitUi(activity, 360, 640, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }
        ui.open(Route.Stats(0))
        val entry = waitUi(activity, 360, 640, "December entry on Stats") {
            nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        entry.config[SemanticsActions.OnClick].action!!.invoke()
        waitUi(activity, 360, 640, "initial December ready") {
            if (listening.decemberState.value.status != "ready") return@waitUi null
            nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
        }
        frames(400)
        layoutWindow(activity, 360, 640)
        settleWorker(nexus)

        // (A) Held automatic refresh(force = false) + Refresh pressed + held read fails:
        // ReadQueue must queue self.again = Some(true) and recover to Ready with forced read's figures.
        val genBeforeA = listening.decemberState.value.generation
        val postsBeforeA = lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" }
        val arrivedA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        holdStats.set(arrivedA to releaseA)
        try {
            change += 1
            listening.eventsSent()
            val deadlineA = System.nanoTime() + 5_000_000_000L
            while (!arrivedA.await(20, TimeUnit.MILLISECONDS) && System.nanoTime() < deadlineA) {
                frames(20)
            }
            assertEquals("held automatic refresh Summary arrived at stand-in", 0L, arrivedA.count)

            statsAtRefresh = standIn.asked.count { it == "POST $STATS" }
            refreshPressedNs = System.nanoTime()
            val refreshBtn = nodes(activity).first { nodeText(it) == "Refresh" && it.config.getOrNull(SemanticsActions.OnClick) != null }
            refreshBtn.config[SemanticsActions.OnClick].action!!.invoke()
            frames(20)
            layoutWindow(activity, 360, 640)
        } finally {
            holdStats.set(null)
            releaseA.countDown()
        }
        waitUi(activity, 360, 640, "forced refresh recovers after held auto-refresh failure") {
            val hasNewLookback = lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" } > postsBeforeA
            if (!hasNewLookback || listening.decemberState.value.status != "ready") return@waitUi null
            if (nodes(activity).any { nodeText(it).contains("Couldn't get your December plays") }) return@waitUi null
            nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
        }
        assertEquals("forced refresh stays on same generation", genBeforeA, listening.decemberState.value.generation)
        assertFalse(
            "page must not remain in Error after forced refresh",
            nodes(activity).any { nodeText(it).contains("Couldn't get your December plays") },
        )

        // (B) Held old-visit read across rapid Back -> reopen + old read fails after new visit opens:
        // generation check drops old visit's failure; new visit ends Ready with figures, never Error.
        frames(400)
        layoutWindow(activity, 360, 640)
        settleWorker(nexus)
        val postsBeforeB = lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" }
        val arrivedB = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        holdStats.set(arrivedB to releaseB)
        try {
            change += 1
            listening.eventsSent()
            val deadlineB = System.nanoTime() + 5_000_000_000L
            while (!arrivedB.await(20, TimeUnit.MILLISECONDS) && System.nanoTime() < deadlineB) {
                frames(20)
            }
            assertEquals("held old-visit Summary arrived at stand-in", 0L, arrivedB.count)

            ui.navigator.backPressed()
            frames(20)
            layoutWindow(activity, 360, 640)
            ui.open(Route.December)
            frames(20)
            layoutWindow(activity, 360, 640)
            assertEquals(Route.December, ui.navigator.visible.last().route)
            nodes(activity).firstOrNull { nodeText(it) == "Refresh" && it.config.getOrNull(SemanticsActions.OnClick) != null }
                ?.config?.get(SemanticsActions.OnClick)?.action?.invoke()
            frames(20)
            layoutWindow(activity, 360, 640)
        } finally {
            holdStats.set(null)
            releaseB.countDown()
        }
        waitUi(activity, 360, 640, "new December visit recovers after held old-visit failure") {
            val hasNewLookback = lookbackBodies.count { it["rule"]?.jsonPrimitive?.content == "heard_30s" && it["from_date"]?.jsonPrimitive?.content == "2026-12-01" } > postsBeforeB
            if (!hasNewLookback || listening.decemberState.value.status != "ready") return@waitUi null
            if (nodes(activity).any { nodeText(it).contains("Couldn't get your December plays") }) return@waitUi null
            nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
        }
        frames(400)
        layoutWindow(activity, 360, 640)
        assertEquals("new December visit stays ready after old Place disposes", "ready", listening.decemberState.value.status)
        assertFalse(
            "new December visit must not show Error from old visit's failed read",
            nodes(activity).any { nodeText(it).contains("Couldn't get your December plays") },
        )
    }

    @Test
    fun failedRefreshKeepsDecemberFiguresWithSingleNoticeWhileFirstLoadErrorStaysStandalone() {
        val (nexus, listening) = signedInDecember()
        val baseAnswer = checkNotNull(standIn.answer)
        val failAllStats = AtomicBoolean(false)
        standIn.answer = { request ->
            if (request.url.encodedPath == STATS && failAllStats.get()) {
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
            } else {
                baseAnswer(request)
            }
        }

        val activity = mountShell(360, 640)
        val ui = waitUi(activity, 360, 640, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }
        ui.open(Route.Stats(0))
        val entry = waitUi(activity, 360, 640, "December entry on settled Stats") {
            if (listening.state.value.status != "ready") return@waitUi null
            nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        settleWorker(nexus)

        try {
            // (1) Failed FIRST load: standalone Error with no blocks and no About (pinned until cleared).
            failAllStats.set(true)
            entry.config[SemanticsActions.OnClick].action!!.invoke()
            waitUi(activity, 360, 640, "first-load standalone Error") {
                if (listening.decemberState.value.status != "error") return@waitUi null
                nodes(activity).firstOrNull { nodeText(it) == DecemberFixtures.ERROR }
            }
            val firstErrNodes = nodes(activity)
            assertNull(
                "first-load Error must have no figures",
                firstErrNodes.firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true },
            )
            assertFalse("first-load Error must have no About", firstErrNodes.any { nodeText(it).contains("About these figures") })
            settleWorker(nexus)

            // (2) Successful upload refresh recovers from initial load Error to Ready with figures.
            failAllStats.set(false)
            listening.eventsSent()
            waitUi(activity, 360, 640, "December Ready after initial recovery") {
                if (listening.decemberState.value.status != "ready") return@waitUi null
                nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
            }
            assertFalse("error absent when Ready", nodes(activity).any { nodeText(it).contains("Couldn't get your December plays") })
            frames(400)
            layoutWindow(activity, 360, 640)
            settleWorker(nexus)

            // (3) Failed background upload/tick refresh on Ready page: figures stay drawn, error words in notice slot once above them.
            failAllStats.set(true)
            listening.eventsSent()
            waitUi(activity, 360, 640, "background refresh Error notice") {
                if (listening.decemberState.value.status != "error") return@waitUi null
                nodes(activity).firstOrNull { nodeText(it) == DecemberFixtures.ERROR }
            }
            val bgNodes = nodes(activity)
            val bgFigures = bgNodes.firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
            assertNotNull("failed background refresh must keep December figures drawn", bgFigures)
            val bgErrors = bgNodes.filter { nodeText(it) == DecemberFixtures.ERROR }
            assertEquals("error notice appears exactly once after failed background refresh", 1, bgErrors.size)
            assertTrue("error notice sits above kept figures", bgErrors.single().boundsInRoot.bottom <= bgFigures!!.boundsInRoot.top + 1f)

            // (4) Failed MANUAL Refresh on Ready page: figures still drawn, error notice still exactly once, spinner ends.
            frames(400)
            layoutWindow(activity, 360, 640)
            settleWorker(nexus)
            val seqBeforeManual = listening.decemberState.value.sequence
            val manualBtn = nodes(activity).first { nodeText(it) == "Refresh" && it.config.getOrNull(SemanticsActions.OnClick) != null }
            manualBtn.config[SemanticsActions.OnClick].action!!.invoke()
            waitUi(activity, 360, 640, "manual refresh failed sequence advance") {
                listening.decemberState.value.takeIf { it.status == "error" && it.sequence > seqBeforeManual }
            }
            frames(400)
            layoutWindow(activity, 360, 640)
            val manNodes = nodes(activity)
            val manFigures = manNodes.firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
            assertNotNull("failed manual refresh must keep December figures drawn", manFigures)
            val manErrors = manNodes.filter { nodeText(it) == DecemberFixtures.ERROR }
            assertEquals("error notice appears exactly once after failed manual refresh", 1, manErrors.size)
            assertTrue("manual error notice sits above kept figures", manErrors.single().boundsInRoot.bottom <= manFigures!!.boundsInRoot.top + 1f)
            settleWorker(nexus)

            // (5) Once the 300 ms Refresh spinner ends, a second manual Refresh succeeds, clears the error notice, and keeps figures.
            change += 1
            failAllStats.set(false)
            val statsBeforeRecover = standIn.asked.count { it == "POST $STATS" }
            waitUi(activity, 360, 640, "Refresh spinner ends and manual refresh clears error notice") {
                if (standIn.asked.count { it == "POST $STATS" } == statsBeforeRecover) {
                    nodes(activity).firstOrNull { nodeText(it) == "Refresh" && it.config.getOrNull(SemanticsActions.OnClick) != null }
                        ?.config?.get(SemanticsActions.OnClick)?.action?.invoke()
                }
                if (listening.decemberState.value.status != "ready") return@waitUi null
                if (nodes(activity).any { nodeText(it).contains("Couldn't get your December plays") }) return@waitUi null
                nodes(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("minutes listened") == true }
            }
            assertFalse("error notice cleared after successful refresh", nodes(activity).any { nodeText(it).contains("Couldn't get your December plays") })

            // (6) Kept figures on error do NOT survive withdrawal/sign-out.
            frames(400)
            layoutWindow(activity, 360, 640)
            settleWorker(nexus)
            failAllStats.set(true)
            listening.eventsSent()
            waitUi(activity, 360, 640, "error with kept figures before sign-out") {
                listening.decemberState.value.takeIf { it.status == "error" && it.viewJson != null }
            }
            listening.sessionChanged(null)
            waitUi(activity, 360, 640, "withdrawn December popped after kept-figures error") {
                ui.navigator.visible.lastOrNull()?.route?.takeIf { it == Route.Stats(0) }
            }
            assertEquals("cleared", listening.decemberState.value.status)
            assertNull("kept figures cleared on sign-out withdrawal", listening.decemberState.value.viewJson)
        } finally {
            failAllStats.set(false)
        }
    }

    private fun serveLivePlaylists(playlists: AtomicReference<List<Pair<String, String>>>) {
        val server = BackendStandIn::class.java.getDeclaredField("server").apply { isAccessible = true }
            .get(standIn) as MockWebServer
        val base = server.dispatcher
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val endpoint = request.url.encodedPath.substringAfterLast('/').removeSuffix(".view")
                if (request.url.encodedPath.startsWith("/rest/")) {
                    val items = playlists.get()
                    when (endpoint) {
                        "getPlaylists" -> {
                            val json = items.joinToString(",") { (id, name) ->
                                """{"id":"$id","name":"$name","songCount":4,"duration":720}"""
                            }
                            return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
                                .body("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.64.2","openSubsonic":true,"playlists":{"playlist":[$json]}}}""")
                                .build()
                        }
                        "getPlaylist" -> {
                            val id = request.url.queryParameter("id").orEmpty()
                            val hit = items.firstOrNull { it.first == id }
                            if (hit != null) {
                                return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
                                    .body("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.64.2","openSubsonic":true,"playlist":{"id":"${hit.first}","name":"${hit.second}","songCount":4,"duration":720,"entry":[]}}}""")
                                    .build()
                            }
                        }
                    }
                }
                return base.dispatch(request)
            }
        }
    }

    private fun latestPlaylistCandidates(listening: AccountListening): List<Pair<String, String>> {
        val field = AccountListening::class.java.getDeclaredField("latestCandidates").apply { isAccessible = true }
        return (field.get(listening) as StatsCandidates).playlists
    }

    @Test
    fun predictiveBackCancelPreservesLivePlaylistRowTarget() {
        serveLivePlaylists(AtomicReference(listOf("pl-1" to "Night Drive")))
        val (nexus, listening) = signedInDecember()
        val activity = mountShell(360, 2400)
        val ui = waitUi(activity, 360, 2400, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }

        ui.open(Route.Stats(0))
        val entry = waitUi(activity, 360, 2400, "December entry on Stats") {
            nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        entry.config[SemanticsActions.OnClick].action!!.invoke()

        // During the pop, "More options for Night Drive" is still clickable on the outgoing page.
        fun playlistRow() = nodes(activity).firstOrNull { nodeText(it) == "Night Drive, 4 plays" }
        fun clickablePlaylistRow() = playlistRow()?.takeIf { it.config.getOrNull(SemanticsActions.OnClick) != null }

        val initialRow = waitUi(activity, 360, 2400, "live clickable Night Drive playlist row on December") {
            if (listening.decemberState.value.status != "ready") return@waitUi null
            clickablePlaylistRow()
        }
        assertNotNull("Night Drive playlist row is live before predictive Back", initialRow)
        frames(400)
        layoutWindow(activity, 360, 2400)
        settleWorker(nexus)

        // (1) Preview Stats underneath via predictive Back, then cancel the gesture.
        activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 300f, 0f, BackEventCompat.EDGE_LEFT))
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(120f, 300f, 0.35f, BackEventCompat.EDGE_LEFT))
        layoutWindow(activity, 360, 2400)
        frames(100)
        layoutWindow(activity, 360, 2400)
        settleWorker(nexus)
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        layoutWindow(activity, 360, 2400)
        frames(300)
        layoutWindow(activity, 360, 2400)
        settleWorker(nexus)

        assertEquals("cancelling predictive Back stays on December", Route.December, ui.navigator.visible.last().route)
        val afterCancel = playlistRow()
        assertNotNull("Night Drive playlist row still rendered after cancelled predictive Back", afterCancel)
        val click = afterCancel!!.config.getOrNull(SemanticsActions.OnClick)
        assertNotNull("Night Drive playlist row must remain clickable after cancelled predictive Back", click)

        // (2) Non-owner visit refusal: a stale/foreign visit calling updateCandidates(empty) is refused.
        listening.updateCandidates(StatsCandidates(), visit = listening.newVisit())
        settleWorker(nexus)
        layoutWindow(activity, 360, 2400)
        assertTrue("non-owner updateCandidates must not clear latest playlist candidates", latestPlaylistCandidates(listening).isNotEmpty())
        val afterForeign = clickablePlaylistRow()
        assertNotNull("non-owner updateCandidates must leave Night Drive clickable", afterForeign)

        // (3) December visible gate: hiding December under Now Playing must not wipe playlist candidates.
        ui.nowPlaying = true
        layoutWindow(activity, 360, 2400)
        frames(60)
        layoutWindow(activity, 360, 2400)
        assertTrue("hidden December must not overwrite playlist candidates with empty list", latestPlaylistCandidates(listening).isNotEmpty())
        ui.nowPlaying = false
        val afterNowPlaying = waitUi(activity, 360, 2400, "Night Drive clickable after Now Playing closes") {
            if (listening.decemberState.value.status != "ready") return@waitUi null
            clickablePlaylistRow()
        }

        // (4) Mirror case: tap Night Drive -> Route.Playlist; predictive Back previewing December -> cancel -> commit -> Night Drive clickable again.
        afterNowPlaying.config[SemanticsActions.OnClick].action!!.invoke()
        val opened1 = waitUi(activity, 360, 2400, "Route.Playlist opened from live Night Drive row") {
            (ui.navigator.visible.lastOrNull()?.route as? Route.Playlist)?.takeIf { it.id == "pl-1" }
        }
        assertEquals(Route.Playlist("pl-1", "Night Drive"), opened1)
        frames(400)
        layoutWindow(activity, 360, 2400)
        settleWorker(nexus)

        activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 300f, 0f, BackEventCompat.EDGE_LEFT))
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(120f, 300f, 0.35f, BackEventCompat.EDGE_LEFT))
        layoutWindow(activity, 360, 2400)
        frames(100)
        layoutWindow(activity, 360, 2400)
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        layoutWindow(activity, 360, 2400)
        frames(300)
        layoutWindow(activity, 360, 2400)
        assertEquals("cancelling predictive Back from Playlist stays on Playlist", Route.Playlist("pl-1", "Night Drive"), ui.navigator.visible.last().route)

        activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 300f, 0f, BackEventCompat.EDGE_LEFT))
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(160f, 300f, 0.5f, BackEventCompat.EDGE_LEFT))
        layoutWindow(activity, 360, 2400)
        activity.onBackPressedDispatcher.onBackPressed()
        waitUi(activity, 360, 2400, "Night Drive clickable on December after committed Back from Playlist") {
            if (ui.navigator.visible.lastOrNull()?.route != Route.December || listening.decemberState.value.status != "ready") return@waitUi null
            clickablePlaylistRow()
        }
        frames(400)
        layoutWindow(activity, 360, 2400)
        settleWorker(nexus)
        // The transition can detach nodes. Press the row in the current tree.
        val rowAtTap = clickablePlaylistRow()
        assertNotNull("Night Drive must still be clickable after the Back transition", rowAtTap)
        rowAtTap!!.config[SemanticsActions.OnClick].action!!.invoke()
        val opened2 = waitUi(activity, 360, 2400, "Route.Playlist reopened after mirror Back commit") {
            (ui.navigator.visible.lastOrNull()?.route as? Route.Playlist)?.takeIf { it.id == "pl-1" }
        }
        assertEquals(Route.Playlist("pl-1", "Night Drive"), opened2)
        frames(400)
        layoutWindow(activity, 360, 2400)

        // Return to December, then preview Stats via predictive Back -> COMMIT: Stats receives its candidates and its playlist card opens Route.Playlist.
        ui.navigator.backPressed()
        waitUi(activity, 360, 2400, "returned to December before Stats commit") {
            if (ui.navigator.visible.lastOrNull()?.route != Route.December || listening.decemberState.value.status != "ready") return@waitUi null
            clickablePlaylistRow()
        }
        frames(400)
        layoutWindow(activity, 360, 2400)
        settleWorker(nexus)

        activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 300f, 0f, BackEventCompat.EDGE_LEFT))
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(160f, 300f, 0.5f, BackEventCompat.EDGE_LEFT))
        layoutWindow(activity, 360, 2400)
        frames(100)
        layoutWindow(activity, 360, 2400)
        activity.onBackPressedDispatcher.onBackPressed()
        val statsPlaylistCard = waitUi(activity, 360, 2400, "live Night Drive card on Stats after committed predictive Back") {
            if (ui.navigator.visible.lastOrNull()?.route != Route.Stats(0) || listening.state.value.status != "ready") return@waitUi null
            nodes(activity).firstOrNull { nodeText(it).contains("Night Drive") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        frames(400)
        layoutWindow(activity, 360, 2400)
        settleWorker(nexus)

        // (5) Stats visible gate: hiding Stats under Now Playing must not wipe playlist candidates.
        ui.nowPlaying = true
        layoutWindow(activity, 360, 2400)
        frames(60)
        layoutWindow(activity, 360, 2400)
        assertTrue("hidden Stats must not overwrite playlist candidates with empty list", latestPlaylistCandidates(listening).isNotEmpty())
        ui.nowPlaying = false
        val statsPlaylistAgain = waitUi(activity, 360, 2400, "Night Drive card clickable on Stats after Now Playing closes") {
            if (listening.state.value.status != "ready") return@waitUi null
            nodes(activity).firstOrNull { nodeText(it).contains("Night Drive") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        statsPlaylistAgain.config[SemanticsActions.OnClick].action!!.invoke()
        val openedFromStats = waitUi(activity, 360, 2400, "Route.Playlist opened from Stats Night Drive card") {
            (ui.navigator.visible.lastOrNull()?.route as? Route.Playlist)?.takeIf { it.id == "pl-1" }
        }
        assertEquals(Route.Playlist("pl-1", "Night Drive"), openedFromStats)
    }

    // Use the real entry decorator, hide/leave, and the short loading list at phone height.
    private inner class ScrollVisit(
        val december: Boolean, density: String = "mdpi", matches: CoroutineDispatcher = Dispatchers.Default,
    ) {
        val nexus: Nexus
        val activity: ComponentActivity
        val ui: Ui

        init {
            serveLivePlaylists(AtomicReference(listOf("pl-1" to "Night Drive")))
            nexus = signedInDecember().first
            activity = mountShell(360, 640, density = density, matches = matches)
            ui = waitUi(activity, 360, 640, "shell") {
                var screen: Ui? = null
                LiveScreen.act { screen = it }
                screen
            }
            ui.open(Route.Stats(0))
            if (december) enterDecember()
            ready()
        }

        fun enterDecember() {
            val entry = waitUi(activity, 360, 640, "December entry") {
                nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.contains(SemanticsActions.OnClick) }
            }
            assertTrue(entry.config[SemanticsActions.OnClick].action!!.invoke())
        }

        fun settle() {
            frames(450)
            layoutWindow(activity, 360, 640)
        }

        fun status() = if (december) nexus.listening.decemberState.value.status else nexus.listening.state.value.status

        fun ready() {
            waitUi(activity, 360, 640, "ready with live playlist") {
                Unit.takeIf { status() == "ready" && latestPlaylistCandidates(nexus.listening).any { it.first == "pl-1" } }
            }
            settleWorker(nexus)
            settle()
        }

        fun list() = nodes(activity).single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }

        fun firstVisible(): Pair<String, Float> {
            val list = list()
            val first = nodes(activity).first {
                it.boundsInRoot.height > 0 && it.boundsInRoot.top >= list.boundsInRoot.top &&
                    it.boundsInRoot.top < list.boundsInRoot.bottom && nodeText(it).isNotBlank()
            }
            return nodeText(first) to list.config[SemanticsProperties.VerticalScrollAxisRange].value()
        }

        fun scrollToPlaylist(): SemanticsNode {
            for (index in 1..40) {
                assertTrue(list().config[SemanticsActions.ScrollToIndex].action!!.invoke(index))
                frames(80)
                layoutWindow(activity, 360, 640)
                val row = nodes(activity).firstOrNull {
                    nodeText(it).contains("Night Drive") && it.config.contains(SemanticsActions.OnClick) && it.boundsInRoot.height > 0
                }
                if (row != null) {
                    assertTrue("past the first item", firstVisible().second > 0f)
                    return row
                }
            }
            throw AssertionError("Night Drive did not scroll into view")
        }

        fun openAndReturn(refetch: Boolean = false) {
            val row = scrollToPlaylist()
            val before = firstVisible()
            assertTrue(row.config[SemanticsActions.OnClick].action!!.invoke())
            settle()
            assertEquals(Route.Playlist("pl-1", "Night Drive"), ui.navigator.visible.last().route)
            settleWorker(nexus)
            val reads = lookbackBodies.size
            if (refetch) change++
            val answer = checkNotNull(standIn.answer)
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            standIn.answer = { request ->
                if (request.url.encodedPath == STATS) {
                    arrived.countDown()
                    release.await(12, TimeUnit.SECONDS)
                }
                answer(request)
            }
            try {
                ui.navigator.backPressed()
                waitUi(activity, 360, 640, "loading on Back with summary outstanding") {
                    Unit.takeIf { arrived.count == 0L && status() == "loading" }
                }
                settle()
                assertEquals("loading list measured at top", 0f, list().config[SemanticsProperties.VerticalScrollAxisRange].value(), 0f)
            } finally {
                release.countDown()
                standIn.answer = answer
            }
            ready()
            if (refetch) assertTrue("new lookback after change", lookbackBodies.size > reads)
            assertEquals("first visible row and scroll position on Back", before, firstVisible())
        }
    }

    /** The first chart's readings on the page, brought into view: one bar each, in order. */
    private fun ScrollVisit.bars(): List<SemanticsNode> {
        fun inView() = nodes(activity)
            .firstOrNull { it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) && it.boundsInRoot.height > 0 && it.children.size > 2 && it.children.all { bar -> bar.config.contains(SemanticsProperties.Selected) } }
            ?.children
        for (index in 0..40) {
            if (runCatching { list().config[SemanticsActions.ScrollToIndex].action!!.invoke(index) }.isFailure) break
            settle()
            inView()?.let { return it }
        }
        throw AssertionError("no chart with readings: ${nodes(activity).map(::nodeText).filter(String::isNotBlank)}")
    }

    private fun ScrollVisit.chosenBar(): Int = bars().indexOfFirst { it.config[SemanticsProperties.Selected] }

    private fun ScrollVisit.press(text: String) {
        assertTrue(list().config[SemanticsActions.ScrollToIndex].action!!.invoke(0))
        settle()
        val chip = waitUi(activity, 360, 640, "'$text' to press") {
            nodes(activity).firstOrNull { nodeText(it) == text && it.config.contains(SemanticsActions.OnClick) }
        }
        assertTrue(chip.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
    }

    /** PHONE-FIX2 B: the third bar chosen and read, an artist opened, Back; then Now Playing. */
    private fun ScrollVisit.keepsItsBar() {
        assertEquals("the first bar to begin with", 0, chosenBar())
        assertTrue(bars()[2].config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        assertEquals(2, chosenBar())

        ui.open(Route.Artist("art-1", "Lantern Crew"))
        settle()
        settleWorker(nexus)
        assertEquals("cleared", status())
        ui.navigator.backPressed()
        ready()
        assertEquals("the bar chosen before the artist was opened", 2, chosenBar())

        ui.nowPlaying = true
        settle()
        settleWorker(nexus)
        assertEquals("cleared", status())
        ui.nowPlaying = false
        ready()
        assertEquals("the bar chosen before Now Playing was opened", 2, chosenBar())
    }

    @Test fun decemberKeepsItsChosenBarThroughAnArtistAndNowPlaying() {
        val page = ScrollVisit(december = true)
        page.keepsItsBar()
        // Another visit is another reading of it.
        page.ui.navigator.backPressed()
        page.settle()
        page.enterDecember()
        page.ready()
        assertEquals("a new visit starts at the first bar", 0, page.chosenBar())
    }

    @Test fun statsKeepItsChosenBarThroughAnArtistAndNowPlayingAndAnotherPeriodStartsAtTheFirst() {
        val page = ScrollVisit(december = false)
        page.press("This month")
        page.ready()
        page.keepsItsBar()
        page.press("This week")
        page.ready()
        assertEquals("another period starts at the first bar", 0, page.chosenBar())
        page.press("This month")
        page.ready()
        assertEquals("and so does the period come back to", 0, page.chosenBar())
    }

    @Test fun statsBackKeepsFirstVisibleItem() = ScrollVisit(december = false).openAndReturn()

    /** Scrolled a little, the periods still in reach at the page's head: another one starts at
     *  its top, and so does the one come back to. */
    @Test fun anotherPeriodOfStatsStartsAtTheTop() {
        val page = ScrollVisit(december = false)
        fun place() = page.list().config[SemanticsProperties.VerticalScrollAxisRange].value()
        for (period in listOf("This month", "This week")) {
            assertTrue(page.list().config[SemanticsActions.ScrollBy].action!!.invoke(0f, 12f))
            frames(1000)
            page.settle()
            assertTrue("scrolled a little: ${place()}", place() > 0f)
            val chip = nodes(page.activity).single { nodeText(it) == period && it.config.contains(SemanticsActions.OnClick) }
            assertTrue("$period in reach", chip.boundsInRoot.height > 0)
            assertTrue(chip.config[SemanticsActions.OnClick].action!!.invoke())
            page.settle()
            page.ready()
            assertEquals("$period starts at the top", 0f, place(), 0f)
        }
    }

    @Test fun decemberBackKeepsFirstVisibleItem() = ScrollVisit(december = true).openAndReturn()

    @Test fun decemberRefetchWhileAwayKeepsFirstVisibleItem() = ScrollVisit(december = true).openAndReturn(refetch = true)

    @Test fun decemberArtistBackKeepsClippedSongWhileLibraryMatches() {
        val pending = ConcurrentLinkedQueue<Runnable>()
        val hold = AtomicBoolean()
        val matches = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (hold.get()) pending.add(block) else Dispatchers.Default.dispatch(context, block)
            }
        }
        val page = ScrollVisit(december = true, density = "xhdpi", matches = matches)
        val account = checkNotNull(page.ui.account)
        @Suppress("UNCHECKED_CAST")
        val copy = LibraryCopy::class.java.getDeclaredField("current").apply { isAccessible = true }
            .get(account.copy) as MutableStateFlow<LibrarySnapshot?>
        val song = Song(id = "song-1", title = "Harbour Fog", artist = "Lantern Crew", album = "Harbour Lights", duration = 180)
        copy.value = LibrarySnapshot(
            songs = SongTable.Builder().apply { add(song) }.build(), albums = emptyList(),
            artists = listOf(Artist(id = "art-1", name = "Lantern Crew")),
            stamp = CopyStamp(1, "", 1), complete = true,
        )
        fun track() = nodes(page.activity).firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text == song.title &&
                it.config.contains(SemanticsActions.OnClick)
        }
        fun artist() = nodes(page.activity).firstOrNull {
            nodeText(it) == "Lantern Crew, 4 plays" && it.config.contains(SemanticsActions.OnClick)
        }
        page.settle()
        for (index in 1..30) {
            assertTrue(page.list().config[SemanticsActions.ScrollToIndex].action!!.invoke(index))
            page.settle()
            if (track()?.boundsInRoot?.top == page.list().boundsInRoot.top) break
        }
        val full = checkNotNull(track()).boundsInRoot
        assertEquals(page.list().boundsInRoot.top, full.top)
        // Leave only the last 12 px visible, past the height of the unmatched row.
        assertTrue(page.list().config[SemanticsActions.ScrollBy].action!!.invoke(0f, full.height - 12f))
        frames(1000)
        page.settle()
        val clipped = checkNotNull(track()).boundsInRoot
        assertEquals(12f, clipped.height, 1f)
        val row = waitUi(page.activity, 360, 640, "live Lantern Crew artist") { artist() }
        val top = row.boundsInRoot.top
        assertTrue(row.config[SemanticsActions.OnClick].action!!.invoke())
        page.settle()
        assertEquals(Route.Artist("art-1", "Lantern Crew"), page.ui.navigator.visible.last().route)

        hold.set(true)
        try {
            page.ui.navigator.backPressed()
            page.ready()
            waitUi(page.activity, 360, 640, "library matching suspended on Back") { pending.peek() }
            page.settle()
        } finally {
            hold.set(false)
            while (true) (pending.poll() ?: break).run()
        }
        waitUi(page.activity, 360, 640, "artist matched again") { artist() }
        page.settle()
        assertEquals("artist top after Back and library matching", top, checkNotNull(artist()).boundsInRoot.top)
        assertEquals("same song and clipped offset", clipped, track()?.boundsInRoot)
    }

    /** Core's own page for a server's answer with one day of plays: the 31 days are drawn, that
     *  day's count can be read, and there are no habits (as on the PC). */
    @Test fun decemberFromCoreShowsItsDaysAndNoHabitsForOneDay() {
        val page = ScrollVisit(december = true)
        var days: SemanticsNode? = null
        for (index in 1..40) {
            // (Past the last item it throws: the page's end.)
            if (runCatching { page.list().config[SemanticsActions.ScrollToIndex].action!!.invoke(index) }.isFailure) break
            page.settle()
            assertTrue("no habits for one day", nodes(page.activity).none { nodeText(it) == "When you listened" })
            days = nodes(page.activity).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" } ?: days
            if (nodes(page.activity).any { nodeText(it) == "Tue 8 Dec, 4 plays" }) return assertNotNull("the days are drawn", days)
        }
        throw AssertionError("the 8th's four plays are nowhere to be read")
    }

    @Test fun newDecemberVisitStartsAtTop() {
        val page = ScrollVisit(december = true)
        val top = page.firstVisible()
        page.scrollToPlaylist()
        page.ui.navigator.backPressed()
        page.settle()
        page.enterDecember()
        page.ready()
        assertEquals("a new December entry starts at the top", top, page.firstVisible())
    }

    @Test
    fun sessionLossWithDecemberOpenRetiresOwnerAndMidnightTimerAndAllowsPrefetch() {
        val (nexus, listening) = signedInDecember()
        val activity = mountShell(360, 640)
        val ui = waitUi(activity, 360, 640, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }

        ui.open(Route.December)
        waitUi(activity, 360, 640, "December ready before session loss") {
            listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null }
        }
        frames(400)
        layoutWindow(activity, 360, 640)
        settleWorker(nexus)

        val ownerField = AccountListening::class.java.getDeclaredField("activeOwner").apply { isAccessible = true }
        val midnightField = AccountListening::class.java.getDeclaredField("midnightJob").apply { isAccessible = true }
        val prefetchField = AccountListening::class.java.getDeclaredField("prefetchOwner").apply { isAccessible = true }
        assertTrue("activeOwner live while December open", (ownerField.get(listening) as Long) != 0L)
        assertTrue("midnightJob armed while December open", (midnightField.get(listening) as? Job)?.isActive == true)

        val savedSession = checkNotNull(nexus.appSession.value)
        listening.sessionChanged(null)
        waitUi(activity, 360, 640, "withdrawn December popped on session loss") {
            ui.navigator.visible.lastOrNull()?.route?.takeIf { it == Route.Home }
        }
        frames(400)
        layoutWindow(activity, 360, 640)
        settleWorker(nexus)

        assertEquals("session loss with December open must retire activeOwner", 0L, ownerField.get(listening) as Long)
        val jobAfter = midnightField.get(listening) as? Job
        assertTrue("session loss with December open must disarm midnightJob", jobAfter == null || !jobAfter.isActive)

        // Racing/subsequent boundary & entry refresh while detached must not re-arm midnightJob.
        listening.boundary()
        listening.refreshDecemberEntry()
        val jobAfterBoundary = midnightField.get(listening) as? Job
        assertTrue("detached boundary/entry refresh must not install a sleeper midnightJob", jobAfterBoundary == null || !jobAfterBoundary.isActive)

        // Restore session eligibility and verify sign-in prefetch is not blocked by a retained owner.
        listening.sessionChanged(savedSession)
        listening.prefetch(savedSession.scope)
        settleWorker(nexus)
        assertTrue("prefetch after December session-loss withdrawal must succeed", (prefetchField.get(listening) as Long) != 0L)
    }

    @Test
    fun lateDeleteCleanupDoesNotDismissNewerEligibleDecemberOpenedDuringClearHistory() {
        val (nexus, listening) = signedInDecember()
        val activity = mountShell(360, 640)
        val ui = waitUi(activity, 360, 640, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }

        // Place an OLDER pre-delete December on Library tab, then switch to Home before starting delete.
        ui.navigator.select(Tab.LIBRARY)
        ui.open(Route.Stats(0))
        ui.open(Route.December)
        waitUi(activity, 360, 640, "older pre-delete December ready on Library tab") {
            listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null }
        }
        ui.navigator.select(Tab.HOME)
        frames(400)
        layoutWindow(activity, 360, 640)
        settleWorker(nexus)
        assertTrue("older December sits on hidden Library stack", ui.navigator.stack(Tab.LIBRARY).any { it.route == Route.December })

        // Hold clearHistory(atLife) so a newer eligible December visit can open (and navigate to an album) while local erasure runs.
        val clearField = AccountListening::class.java.getDeclaredField("clearHistory").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val origClear = clearField.get(listening) as suspend (org.medianexus.music.nexus.AppScope) -> Unit
        val clearArrived = CountDownLatch(1)
        val clearRelease = CountDownLatch(1)
        val wrappedClear: suspend (org.medianexus.music.nexus.AppScope) -> Unit = { scope ->
            clearArrived.countDown()
            kotlinx.coroutines.withContext(Dispatchers.IO) { clearRelease.await(10, TimeUnit.SECONDS) }
            origClear(scope)
        }
        clearField.set(listening, wrappedClear)

        val oldScope = checkNotNull(nexus.appSession.value?.scope)
        val deleteJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async {
            listening.delete(oldScope, "a password long enough")
        }
        try {
            val arrivedDeadline = System.nanoTime() + 8_000_000_000L
            while (!clearArrived.await(25, TimeUnit.MILLISECONDS) && System.nanoTime() < arrivedDeadline) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(25))
                layoutWindow(activity, 360, 640)
            }
            assertEquals("delete reached clearHistory(atLife)", 0L, clearArrived.count)

            // Wait for core session to settle on the post-delete life, open a NEW eligible December visit,
            // then open an Album from it and let December dispose (leave() forgets activePlaceId).
            waitUi(activity, 360, 640, "post-delete eligible session") {
                nexus.appSession.value?.takeIf { it.verified && it.statsLookback && it.scope != oldScope }
            }
            ui.open(Route.Stats(0))
            val entry = waitUi(activity, 360, 640, "December entry on post-delete life") {
                nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
            }
            entry.config[SemanticsActions.OnClick].action!!.invoke()
            waitUi(activity, 360, 640, "newer eligible December visit ready during clearHistory") {
                if (ui.navigator.visible.lastOrNull()?.route != Route.December) return@waitUi null
                listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null }
            }
            frames(400)
            layoutWindow(activity, 360, 640)
            ui.open(Route.Album("al-1", "First Light", "Paper Lanterns"))
            frames(400)
            layoutWindow(activity, 360, 640)
            settleWorker(nexus)
        } finally {
            clearRelease.countDown()
        }

        val result = clockRunning { deleteJob.await() }
        assertTrue("delete completed cleanly: $result", result is ListeningResult.Done)
        frames(200)
        layoutWindow(activity, 360, 640)
        settleWorker(nexus)

        assertFalse(
            "older pre-delete December on Library stack must still be pruned",
            ui.navigator.stack(Tab.LIBRARY).any { it.route == Route.December },
        )
        assertEquals(
            "Album opened from newer December stays on top when late delete cleanup lands",
            Route.Album("al-1", "First Light", "Paper Lanterns"),
            ui.navigator.visible.last().route,
        )
        assertTrue(
            "newer post-delete December underneath Album must survive late delete cleanup even after leave()",
            ui.navigator.stack(Tab.HOME).any { it.route == Route.December },
        )

        // Pressing Back from the Album must return to the newer December (not skip it to Stats) and load Ready.
        ui.navigator.backPressed()
        waitUi(activity, 360, 640, "Back from Album returns to newer December ready") {
            if (ui.navigator.visible.lastOrNull()?.route != Route.December) return@waitUi null
            listening.decemberState.value.takeIf { it.status == "ready" && it.viewJson != null }
        }
        assertEquals(Route.December, ui.navigator.visible.last().route)
        assertEquals("ready", listening.decemberState.value.status)
        assertNotNull(listening.decemberState.value.viewJson)
    }

    @Test
    fun playlistRemovedFromFeedBeforeRecompositionDoesNotOpenAtTap() {
        val served = AtomicReference(listOf("pl-1" to "Night Drive"))
        serveLivePlaylists(served)
        val (nexus, listening) = signedInDecember()
        val account = waitFor("account graph") { app.graph.accounts.state.value }
        val activity = mountShell(360, 2400)
        val ui = waitUi(activity, 360, 2400, "live shell mounted") {
            var got: Ui? = null
            LiveScreen.act { got = it }
            got
        }

        ui.open(Route.Stats(0))
        val entry = waitUi(activity, 360, 2400, "December entry on Stats") {
            nodes(activity).firstOrNull { nodeText(it).contains("Your December 2026") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        entry.config[SemanticsActions.OnClick].action!!.invoke()
        val drawnRow = waitUi(activity, 360, 2400, "live clickable Night Drive playlist row") {
            if (listening.decemberState.value.status != "ready") return@waitUi null
            nodes(activity).firstOrNull { nodeText(it).contains("Night Drive") && it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        frames(400)
        layoutWindow(activity, 360, 2400)
        settleWorker(nexus)

        // Remove Night Drive from the live playlists feed WITHOUT pumping a Compose recomposition frame,
        // then tap the already-drawn row immediately.
        served.set(emptyList())
        runBlocking { account.pages.put(account.library.playlists(), emptyList()) }
        shadowOf(Looper.getMainLooper()).idle()
        drawnRow.config[SemanticsActions.OnClick].action!!.invoke()
        frames(200)
        layoutWindow(activity, 360, 2400)

        assertEquals(
            "playlist removed from live feed before recomposition must not open former playlist at tap",
            Route.December,
            ui.navigator.visible.last().route,
        )
        assertNull(
            "removed playlist row loses click action after next-frame recomposition",
            nodes(activity).firstOrNull { nodeText(it).contains("Night Drive") }?.config?.getOrNull(SemanticsActions.OnClick),
        )
    }
}
