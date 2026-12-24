package org.medianexus.music.ui.stats

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.allowHardware
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancelAndJoin
import kotlin.coroutines.CoroutineContext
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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
import org.medianexus.music.library.CopyStamp
import org.medianexus.music.library.LibraryCopy
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Found
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AccountListening
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.nexus.Listening
import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.ListeningResult
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.PlayBegan
import org.medianexus.music.nexus.PlayOrigin
import org.medianexus.music.nexus.PlaySound
import org.medianexus.music.nexus.StatsCalendar
import org.medianexus.music.nexus.StatsScreenState
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.playback.PlayerConnection
import org.medianexus.music.playback.PlayingFrom
import org.medianexus.music.store.SecretBox
import org.medianexus.music.store.SongTable
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.lists.GenrePage
import org.medianexus.music.ui.parts.CoverArt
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StatsPageTest {
    @get:Rule val databasesClosed = DatabasesClosed()
    @get:Rule val composeAwake = ComposeAwake()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val controllers = mutableListOf<ActivityController<ComponentActivity>>()

    @Before
    fun start() {
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        try {
            RuntimeEnvironment.setFontScale(1f)
            for (controller in controllers) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
            frames()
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

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    /** Robolectric does not drive Android's ViewRootImpl traversal on post-mount Compose
     *  requestLayout() calls, so Compose tests run measureAndLayoutForTest() after frames()
     *  (matching StatsLookbackTest, ShellRotationTest, RequestsLargeTextTest, etc.). */
    private fun settle(activity: ComponentActivity, millis: Long = 100) {
        frames(millis)
        composeRoot(activity.window.decorView)?.measureAndLayoutForTest()
    }

    private fun <T : Any> found(what: String, seconds: Long = 15, diag: () -> String = { "" }, look: () -> T?): T = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var got = look()
            while (got == null) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                delay(20)
                got = look()
            }
            got
        } ?: throw AssertionError("not found: $what" + diag().takeIf(String::isNotEmpty)?.let { " ($it)" }.orEmpty())
    }

    private class StatsFixture(
        val ui: Ui,
        val route: Route.Stats,
        val overview: java.util.concurrent.atomic.AtomicReference<ListeningOverview>,
        val change: java.util.concurrent.atomic.AtomicLong,
        val failNext: java.util.concurrent.atomic.AtomicBoolean,
    )

    private fun overviewWire(overview: ListeningOverview): JsonObject {
        fun rankList(rows: List<ListeningOverview.Rank>) = JsonArray(rows.map { r ->
            buildJsonObject {
                put("key", r.key)
                put("name", r.name)
                put("detail", r.detail)
                put("album", r.album)
                put("starts", r.starts.substringBefore(' ').toLongOrNull() ?: 1L)
            }
        })
        return buildJsonObject {
            put("starts", overview.starts)
            overview.firstMs?.let { put("first_ms", it) }
            put("unique_songs", if (overview.starts == 0L) 0L else 2L)
            put("unique_artists", if (overview.starts == 0L) 0L else 2L)
            put("heard_ms", if (overview.starts == 0L) 0L else 45L * 60_000L)
            put("partial", overview.partial != null)
            put("songs", rankList(overview.songs))
            put("artists", rankList(overview.artists))
            put("albums", rankList(overview.albums))
            put("playlists", rankList(overview.playlists))
            put("genres", rankList(overview.genres))
        }
    }

    private fun signedInWithStatsFixture(overview: ListeningOverview): StatsFixture {
        retire(app.graph)
        val graph = Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }

        val currentOverview = java.util.concurrent.atomic.AtomicReference(overview)
        val currentChange = java.util.concurrent.atomic.AtomicLong(1L)
        val failNext = java.util.concurrent.atomic.AtomicBoolean(false)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    val plain = standIn.feature("hello_recap")
                    val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
                    val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + JsonPrimitive("stats_overview"))))
                    MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
                }
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> if (failNext.get()) {
                    MockResponse.Builder().code(503).build()
                } else {
                    standIn.feature("stats", change = currentChange.get())
                }
                "/nexus/api/events/overview" -> if (failNext.get()) {
                    MockResponse.Builder().code(503).build()
                } else {
                    standIn.feature("overview_custom", change = currentChange.get(), overview = overviewWire(currentOverview.get()))
                }
                else -> standIn.there(request)
            }
        }
        graph.resumed.value = true
        standIn.account = 11
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus: Nexus = graph.nexus!!
        found("recording notice") { nexus.shown.value?.notice }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview } }

        val account = found("account graph") { graph.accounts.state.value }
        // Wait for AccountGraph's startup copy.open() -> checkCopy() -> likes.refresh() to finish
        // against standIn before seeding our test snapshot, so it cannot overwrite our fixture.
        found("startup library copy and likes settled") {
            Unit.takeIf {
                account.copy.read.value &&
                    account.copy.fetching.value == null &&
                    account.copy.state.value != null &&
                    account.likes.known.value
            }
        }
        val table = SongTable.Builder().apply {
            add(Song(id = "song-1", title = "Library Title", artist = "Lantern Crew", displayArtist = "Lantern Crew", album = "Harbour Lights", duration = 221))
        }.build()
        val snapshot = LibrarySnapshot(
            songs = table,
            albums = listOf(
                Album(id = "alb-unique", name = "Harbour Lights", artist = "Lantern Crew", displayArtist = "Lantern Crew"),
                Album(id = "alb-dup-1", name = "Echoes", artist = "Twin Name", displayArtist = "Twin Name"),
                Album(id = "alb-dup-2", name = "Echoes", artist = "Twin Name", displayArtist = "Twin Name"),
            ),
            artists = listOf(
                Artist(id = "art-unique", name = "Lantern Crew"),
                Artist(id = "art-dup-1", name = "Twin Name"),
                Artist(id = "art-dup-2", name = "Twin Name"),
            ),
            stamp = CopyStamp(1, "", 1),
            complete = true,
        )
        @Suppress("UNCHECKED_CAST")
        val copyState = LibraryCopy::class.java.getDeclaredField("current").apply { isAccessible = true }
            .get(account.copy) as MutableStateFlow<LibrarySnapshot?>
        copyState.value = snapshot

        val ui = Ui(graph, Navigator.fresh())
        ui.account = account
        ui.navigator.open(Route.Stats())
        val route = ui.navigator.visible.last().route as Route.Stats
        return StatsFixture(ui, route, currentOverview, currentChange, failNext)
    }

    private fun signedInWithStats(overview: ListeningOverview): Pair<Ui, Route.Stats> =
        signedInWithStatsFixture(overview).let { it.ui to it.route }

    private fun composeRoot(view: View): ViewRootForTest? = when (view) {
        is ViewRootForTest -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }

    private fun sampleOverview(partial: String? = "Showing the latest 32,000 song starts in this period.") = ListeningOverview(
        starts = 12,
        firstMs = 1_700_000_000_000L,
        figures = listOf("45" to "minutes listened", "12" to "song starts", "2" to "different songs", "2" to "artists"),
        partial = partial,
        songs = listOf(
            ListeningOverview.Rank(key = "song-1", name = "Recorded Foghorn", detail = "Lantern Crew", album = "Harbour Lights", starts = "7 starts"),
            ListeningOverview.Rank(key = "song-gone", name = "Vanished Sea Shanty", detail = "Old Sailor", album = "Lost Tape", starts = "5 starts"),
        ),
        artists = listOf(
            ListeningOverview.Rank(key = "", name = "Lantern Crew", detail = "", album = "", starts = "7 starts"),
            ListeningOverview.Rank(key = "", name = "Twin Name", detail = "", album = "", starts = "5 starts"),
        ),
        albums = listOf(
            ListeningOverview.Rank(key = "", name = "Harbour Lights", detail = "Lantern Crew", album = "", starts = "7 starts"),
            ListeningOverview.Rank(key = "", name = "Echoes", detail = "Twin Name", album = "", starts = "5 starts"),
        ),
        playlists = listOf(
            ListeningOverview.Rank(key = "pl-missing", name = "", detail = "", album = "", starts = "3 starts"),
        ),
        genres = listOf(
            ListeningOverview.Rank(key = "", name = "Chamber Pop", detail = "", album = "", starts = "8 starts"),
        ),
    )

    @Test
    fun pureHelpersMatchWindowsRules() {
        assertEquals("only", uniqueMatch(listOf("only", "other")) { it == "only" })
        assertNull(uniqueMatch(listOf("dup", "dup")) { it == "dup" })
        assertNull(uniqueMatch(listOf("other")) { it == "missing" })

        val albumWithArtist = StatsView.Rank(key = "", name = "Harbour Lights", detail = "Lantern Crew", starts = "7 starts")
        val albumNoArtist = StatsView.Rank(key = "", name = "Harbour Lights", detail = "", starts = "7 starts")
        assertEquals("7 starts • Lantern Crew", statsAlbumSubtitle(albumWithArtist))
        assertEquals("7 starts", statsAlbumSubtitle(albumNoArtist))

        val scope = AppScope(buildJsonObject { put("backend", "aa"); put("account", 1); put("restore", 1); put("life", 1) })
        val screen = StatsScreenState(scope = scope, period = 0, firstMs = 1_700_000_000_000L)
        assertEquals(1_700_000_000_000L, statsFirstMs(screen, scope, online = true, capable = true, held = false))
        assertNull(statsFirstMs(screen, scope, online = false, capable = true, held = false))

        val sampleView = StatsView.fromOverview(sampleOverview())
        assertEquals("Err", statsNotice("Err", sampleView))
        assertEquals("Showing the latest 32,000 song starts in this period.", statsNotice(null, sampleView))
        assertEquals("Err", statsNotice("Err", StatsView.empty))
        assertEquals(StatsWords.empty(0), statsEmpty("Err", StatsView.empty, 0))
        assertEquals("Checking", statsEmpty("Checking", null, 0))
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun matchesWindowsSectionOrderNoticeAboveFiguresFormattingAndUniqueMatching() {
        val (ui, route) = signedInWithStats(sampleOverview())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(360.dp).height(2400.dp)) {
                        StatsPage(route)
                    }
                }
            }
        }
        // Prove the layout diagnosis directly: capture the published ready state BEFORE the first
        // measureAndLayoutForTest(), assert status/period/starts/figure count, then settle() and
        // assert semantics on that same root.
        val published = found("ready legacy overview state published before measure") {
            frames(100)
            ui.graph.nexus!!.listening.state.value.takeIf { it.status == "ready" && it.view != null }
        }
        assertEquals("ready", published.status)
        assertEquals(0, published.period)
        assertEquals(12L, published.view!!.starts)
        assertEquals(4, published.view!!.figures.size)

        val all = found("stats page with matched library") {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> "3:41" in words(n) } && it.any { n -> words(n) == "About" } }
        }

        val partial = all.first { "Showing the latest 32,000 song starts" in words(it) }
        val figures = all.first { "45" in words(it) && "minutes listened" in words(it) }
        val topArtists = all.first { words(it) == StatsWords.groups[1] }
        val topSongs = all.first { words(it) == StatsWords.groups[0] }
        val topAlbums = all.first { words(it) == StatsWords.groups[2] }
        val topPlaylists = all.first { words(it) == StatsWords.groups[3] }
        val topGenres = all.first { words(it) == StatsWords["top_genres"] }
        val aboutHeading = all.first { words(it) == "About" }
        val aboutBody = all.first { StatsWords["about"] in words(it) }

        // Notice sits ABOVE the four summary figures, matching Windows.
        assertTrue("partial notice above figures", partial.boundsInRoot.bottom <= figures.boundsInRoot.top)
        // Exact Windows section order: Top artists -> Top songs -> Top albums -> Top playlists -> Top genres -> About.
        assertTrue("Top artists before Top songs", topArtists.boundsInRoot.top < topSongs.boundsInRoot.top)
        assertTrue("Top songs before Top albums", topSongs.boundsInRoot.top < topAlbums.boundsInRoot.top)
        assertTrue("Top albums before Top playlists", topAlbums.boundsInRoot.top < topPlaylists.boundsInRoot.top)
        assertTrue("Top playlists before Top genres", topPlaylists.boundsInRoot.top < topGenres.boundsInRoot.top)
        assertTrue("Top genres before About heading", topGenres.boundsInRoot.top < aboutHeading.boundsInRoot.top)
        assertTrue("About heading above About body", aboutHeading.boundsInRoot.top < aboutBody.boundsInRoot.top)

        // Album subtitle matches Windows: "<starts> • <artist>".
        val uniqueAlbum = all.first { "Harbour Lights" in words(it) && "7 starts • Lantern Crew" in words(it) }
        assertNotNull("unique album is clickable", uniqueAlbum.config.getOrNull(SemanticsActions.OnClick))

        // Ambiguous artist ("Twin Name") and ambiguous album ("Echoes") are inert (unique match required).
        val dupArtist = all.first { "Twin Name" in words(it) && "5 starts" in words(it) && "Echoes" !in words(it) }
        val dupAlbum = all.first { "Echoes" in words(it) && "5 starts • Twin Name" in words(it) }
        assertNull("ambiguous artist is not clickable", dupArtist.config.getOrNull(SemanticsActions.OnClick))
        assertNull("ambiguous album is not clickable", dupAlbum.config.getOrNull(SemanticsActions.OnClick))

        // Top songs: matched song shows recorded title, rank, duration, starts, and has More options; unmatched song is visible and inert.
        val matchedSong = all.first { "Recorded Foghorn" in words(it) }
        val unmatchedSong = all.first { "Vanished Sea Shanty" in words(it) }
        assertTrue("matched song shows rank, duration, starts", "1" in words(matchedSong) && "3:41" in words(matchedSong) && "7 starts" in words(matchedSong))
        assertNotNull("matched song is playable", matchedSong.config.getOrNull(SemanticsActions.OnClick))
        val moreButtons = all.filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d -> d.startsWith("More options for ") }
        }
        assertEquals("only matched song has More options", 1, moreButtons.size)
        assertNull("unmatched song has no click action", unmatchedSong.config.getOrNull(SemanticsActions.OnClick))

        // Unmatched playlist falls back to "Playlist name unavailable" and is inert.
        val missingPlaylist = all.first { StatsWords["unnamed_playlist"] in words(it) }
        assertNull("missing playlist is inert", missingPlaylist.config.getOrNull(SemanticsActions.OnClick))

        // Tapping unique artist opens Route.Artist.
        val uniqueArtist = all.first { "Lantern Crew" in words(it) && "7 starts" in words(it) && "Harbour Lights" !in words(it) && "Recorded Foghorn" !in words(it) }
        uniqueArtist.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(Route.Artist("art-unique", "Lantern Crew", ""), ui.navigator.visible.last().route)
        ui.navigator.back()

        // Tapping unique album opens Route.Album with the artist name (not "7 starts • ...").
        uniqueAlbum.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(Route.Album("alb-unique", "Harbour Lights", "Lantern Crew", ""), ui.navigator.visible.last().route)
        ui.navigator.back()
    }

    @Test
    fun refreshFailureReplacesPartialCapNoticeAboveFiguresAndKeepsEmptyMessage() {
        val fixture = signedInWithStatsFixture(sampleOverview())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides fixture.ui) {
                    Box(Modifier.width(360.dp).height(1200.dp)) {
                        StatsPage(fixture.route)
                    }
                }
            }
        }
        found("initial figures and partial cap notice loaded") {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> "45" in words(n) } && it.any { n -> "Showing the latest 32,000" in words(n) } }
        }
        val listening = fixture.ui.graph.nexus!!.listening
        val beforeRefresh = listening.state.value
        assertEquals("initial state must be ready before forced refresh", "ready", beforeRefresh.status)
        assertEquals("initial state must be period 0", 0, beforeRefresh.period)

        // Fail the next refresh (empty 503 -> Invalid -> stopped -> StatsWords["unreachable"]) and
        // trigger explicit refresh: cached figures stay, and error replaces partial cap notice
        // (matching Windows src/pages.rs:32-34).
        fixture.failNext.set(true)
        listening.refresh(force = true)
        found("newer same-period error state with cached view") {
            settle(controller.get(), 100)
            listening.state.value.takeIf { s ->
                s.period == beforeRefresh.period &&
                    (s.generation > beforeRefresh.generation || (s.generation == beforeRefresh.generation && s.sequence > beforeRefresh.sequence)) &&
                    s.status == "error" &&
                    s.words == StatsWords["unreachable"] &&
                    s.view != null
            }
        }
        val all = found("refresh error replaces partial cap notice above figures") {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> StatsWords["unreachable"] in words(n) } }
        }
        val error = all.first { StatsWords["unreachable"] in words(it) }
        val figures = all.first { "45" in words(it) && "minutes listened" in words(it) }
        assertTrue("error notice sits above figures", error.boundsInRoot.bottom <= figures.boundsInRoot.top)
        assertFalse("partial cap note is hidden while refresh error stands", all.any { "Showing the latest 32,000" in words(it) })
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun holdsAtSmallPhoneWidthWithLargeType() {
        RuntimeEnvironment.setFontScale(1.3f)
        val (ui, route) = signedInWithStats(sampleOverview(partial = null))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(360.dp).height(2400.dp)) {
                        StatsPage(route)
                    }
                }
            }
        }
        val all = found("stats page at large type") {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> "Recorded Foghorn" in words(n) } && it.any { n -> StatsWords["about"] in words(n) } }
        }
        val fig1 = all.first { "45" in words(it) && "minutes listened" in words(it) }
        val fig2 = all.first { "12" in words(it) && "song starts" in words(it) }
        val fig3 = all.first { "2" in words(it) && "different songs" in words(it) }
        val matchedSong = all.first { "Recorded Foghorn" in words(it) }
        val aboutBody = all.first { StatsWords["about"] in words(it) }

        // At 360 dp wide, figures lay out 2x2 and stay inside the phone width.
        assertEquals("first two figures share a row", fig1.boundsInRoot.top, fig2.boundsInRoot.top, 1f)
        assertTrue("third figure wraps to row 2", fig3.boundsInRoot.top > fig1.boundsInRoot.bottom)
        assertTrue("figures stay within 360dp", fig2.boundsInRoot.right <= 360.5f)
        assertTrue("song row stays within 360dp", matchedSong.boundsInRoot.right <= 360.5f)
        assertTrue("about stays within 360dp", aboutBody.boundsInRoot.right <= 360.5f)
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-mdpi")
    fun holdsOnItsSideWithAllFourFiguresOnOneRow() {
        val (ui, route) = signedInWithStats(sampleOverview(partial = null))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(640.dp).height(1400.dp)) {
                        StatsPage(route)
                    }
                }
            }
        }
        val all = found("landscape figures loaded") {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf {
                it.any { n -> "45" in words(n) && "minutes listened" in words(n) } &&
                    it.any { n -> "2" in words(n) && "artists" in words(n) }
            }
        }
        val fig1 = all.first { "45" in words(it) && "minutes listened" in words(it) }
        val fig4 = all.first { "2" in words(it) && "artists" in words(it) }
        assertEquals("all four figures fit on one row at 640dp landscape", fig1.boundsInRoot.top, fig4.boundsInRoot.top, 1f)
        assertTrue("figures stay within 640dp", fig4.boundsInRoot.right <= 640.5f)
    }

    @Test
    fun listeningJournalFromIsUnchangedAndPlayingHighlightIsScopedPerPeriod() {
        val baseline = PlayOrigin.from("stats")
        val song = Song(id = "song-1", title = "Harbour Fog", artist = "Lantern Crew", album = "Harbour Lights")
        val baselineFrom = Listening.Start(song, baseline, PlayBegan.HERE, PlaySound.STREAM, 0L)
            .wire().getValue("start").jsonObject.getValue("from")
        for (period in listOf(0, 1, 2, 3, 4, 5, 6, 2025, 2026)) {
            val key = statsSourceKey(period)
            val origin = PlayOrigin.from(key)
            assertEquals("PlayOrigin for $key must match stats", baseline, origin)
            val wireFrom = Listening.Start(song, origin, PlayBegan.HERE, PlaySound.STREAM, 0L)
                .wire().getValue("start").jsonObject.getValue("from")
            assertEquals("wire from for $key must match stats", baselineFrom, wireFrom)
            assertEquals(JsonPrimitive("queue"), wireFrom.jsonObject["kind"])
        }

        val ids = listOf("song-1", "song-2")
        val from = PlayingFrom(source = statsSourceKey(0), origin = 0, songId = "song-1")
        assertTrue(from.placedOnPage(statsSourceKey(0), ids.size) { ids[it] }.isRow(statsSourceKey(0), 0, "song-1"))
        assertFalse(from.placedOnPage(statsSourceKey(3), ids.size) { ids[it] }.isRow(statsSourceKey(3), 0, "song-1"))
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun tappingTopGenreOpensGenrePageAndRemovedGenreShowsEmptyState() {
        val overview = sampleOverview(partial = null).copy(
            genres = listOf(
                ListeningOverview.Rank(key = "", name = "Chamber Pop", detail = "", album = "", starts = "8 starts"),
                ListeningOverview.Rank(key = "", name = "Removed Genre", detail = "", album = "", starts = "2 starts"),
            ),
        )
        val (ui, route) = signedInWithStats(overview)
        val mockServer = BackendStandIn::class.java.getDeclaredField("server").apply { isAccessible = true }
            .get(standIn) as MockWebServer
        val baseDispatcher = mockServer.dispatcher
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.encodedPath.substringAfterLast('/').removeSuffix(".view") == "getAlbumList2" &&
                    request.url.queryParameter("genre") == "Removed Genre"
                ) {
                    MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
                        .body("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.64.2","openSubsonic":true,"albumList2":{}}}""")
                        .build()
                } else baseDispatcher.dispatch(request)
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(360.dp).height(2400.dp)) {
                        StatsPage(route)
                    }
                }
            }
        }
        val all = found("genre tiles composed") {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> "Chamber Pop" in words(n) } && it.any { n -> "Removed Genre" in words(n) } }
        }

        val genreTile = all.first { "Chamber Pop" in words(it) && "8 starts" in words(it) }
        assertNotNull("top genre tile is tappable", genreTile.config.getOrNull(SemanticsActions.OnClick))
        genreTile.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(Route.Genre("Chamber Pop"), ui.navigator.visible.last().route)
        ui.navigator.back()

        // Tapping a recorded genre no longer in the library opens GenrePage and shows its empty state (no dead tap).
        val removedTile = all.first { "Removed Genre" in words(it) && "2 starts" in words(it) }
        assertNotNull("removed genre tile is tappable", removedTile.config.getOrNull(SemanticsActions.OnClick))
        removedTile.config[SemanticsActions.OnClick].action!!.invoke()
        val opened = ui.navigator.visible.last().route as Route.Genre
        assertEquals(Route.Genre("Removed Genre"), opened)

        val genreController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += genreController
        genreController.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    GenrePage(opened)
                }
            }
        }
        found("removed genre empty state") {
            settle(genreController.get(), 100)
            val genreRoot = composeRoot(genreController.get().window.decorView)?.semanticsOwner?.rootSemanticsNode
                ?: return@found null
            val texts = nodes(genreRoot).map(::words)
            Unit.takeIf { texts.any { "Removed Genre" in it } && texts.any { "No albums are tagged with this genre." in it } }
        }
    }

    @Test
    @OptIn(DelicateCoilApi::class)
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun newPlayWhileOpenDoesNotBlinkMatches() {
        val fixture = signedInWithStatsFixture(sampleOverview(partial = null))
        val ui = fixture.ui
        val route = fixture.route
        // Seed cover art, a liked heart, and an active playing highlight on song-1 and alb-unique.
        val song1 = Song(
            id = "song-1",
            title = "Library Title",
            artist = "Lantern Crew",
            displayArtist = "Lantern Crew",
            album = "Harbour Lights",
            duration = 221,
            coverArt = "cov-song-1",
        )
        val table = SongTable.Builder().apply { add(song1) }.build()
        @Suppress("UNCHECKED_CAST")
        val copyState = LibraryCopy::class.java.getDeclaredField("current").apply { isAccessible = true }
            .get(ui.account!!.copy) as MutableStateFlow<LibrarySnapshot?>
        copyState.value = LibrarySnapshot(
            songs = table,
            albums = listOf(
                Album(id = "alb-unique", name = "Harbour Lights", artist = "Lantern Crew", displayArtist = "Lantern Crew", coverArt = "cov-alb-1"),
            ),
            artists = listOf(
                Artist(id = "art-unique", name = "Lantern Crew", coverArt = "cov-art-1"),
            ),
            stamp = CopyStamp(2, "", 1),
            complete = true,
        )
        ui.account!!.likes.heard(Found(songs = listOf(song1)), askedAt = Long.MAX_VALUE)
        @Suppress("UNCHECKED_CAST")
        val playingFromFlow = PlayerConnection::class.java.getDeclaredField("fromNow").apply { isAccessible = true }
            .get(ui.player) as MutableStateFlow<PlayingFrom>
        playingFromFlow.value = PlayingFrom(source = statsSourceKey(0), origin = 0, songId = "song-1")

        val queued = ArrayDeque<Runnable>()
        val controlled = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued.addLast(block)
            }
        }
        fun drainMatches() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        val coverRequests = CopyOnWriteArrayList<CoverArt>()
        val artistPreviewStarted = CompletableDeferred<Unit>()
        val loader = ImageLoader.Builder(controller.get()).allowHardware(false).diskCache(null).components {
            add(Fetcher.Factory<CoverArt> { art, _, _ ->
                coverRequests += art
                if (art.id == "cov-art-1" && art.preview) artistPreviewStarted.complete(Unit)
                object : Fetcher {
                    override suspend fun fetch(): FetchResult {
                        // Hold the artist primary fetch until its local preview has started so
                        // the preview + primary request list before the play is deterministic.
                        if (art.id == "cov-art-1" && !art.preview) artistPreviewStarted.await()
                        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.BLUE)
                        return ImageFetchResult(bitmap.asImage(), isSampled = false, dataSource = DataSource.MEMORY)
                    }
                }
            })
        }.build()
        SingletonImageLoader.setUnsafe(loader)
        try {
            controller.get().setContent {
                NexusTheme(THEMES[0]) {
                    CompositionLocalProvider(LocalUi provides ui, LocalStatsMatchDispatcher provides controlled) {
                        Box(Modifier.width(360.dp).height(2400.dp)) {
                            StatsPage(route)
                        }
                    }
                }
            }
            var lastDiag = ""
            found("initial matched song with heart, duration, playing highlight, album, and covers", diag = { lastDiag }) {
                settle(controller.get(), 100)
                drainMatches()
                settle(controller.get(), 100)
                val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
                val list = nodes(root)
                val song = list.firstOrNull { "Recorded Foghorn" in words(it) && "3:41" in words(it) }
                val liked = song?.config?.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Liked" }
                val playing = song?.config?.getOrNull(SemanticsProperties.StateDescription) == "Playing"
                val album = list.firstOrNull { "Harbour Lights" in words(it) && "7 starts • Lantern Crew" in words(it) }
                val albumReady = album?.config?.getOrNull(SemanticsActions.OnClick) != null
                val primariesStarted = coverRequests.any { it.id == "cov-song-1" && !it.preview } &&
                    coverRequests.any { it.id == "cov-alb-1" && !it.preview } &&
                    coverRequests.any { it.id == "cov-art-1" && !it.preview }
                val artistPreviewReady = coverRequests.any { it.id == "cov-art-1" && it.preview }
                lastDiag = "song=${song != null} liked=$liked playing=$playing album=${album != null} albumReady=$albumReady primaries=$primariesStarted artistPreview=$artistPreviewReady covers=$coverRequests queued=${queued.size} words=${list.map(::words).filter(String::isNotBlank)}"
                Unit.takeIf { song != null && liked && playing && albumReady && primariesStarted && artistPreviewReady }
            }
            settle(controller.get(), 100)
            val requestsBeforePlay = coverRequests.toList()

            // A new play arrives while Your stats stays open: overview updates from 7 starts to 8 starts
            // through the real LBQ refresh path at an advanced change mark.
            val nexus = ui.graph.nexus!!
            val updated = sampleOverview(partial = null).copy(
                starts = 13,
                songs = sampleOverview(partial = null).songs.mapIndexed { idx, row ->
                    if (idx == 0) row.copy(starts = "8 starts") else row
                },
            )
            fixture.overview.set(updated)
            fixture.change.incrementAndGet()
            nexus.listening.eventsSent()
            // Wait until the real LBQ projection delivers the updated 8-starts view to Compose
            // while the background library rematch is still queued on `controlled`.
            found("updated 8 starts view arrived with rematch still pending") {
                settle(controller.get(), 100)
                val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
                val list = nodes(root)
                Unit.takeIf { queued.isNotEmpty() && list.any { "Recorded Foghorn" in words(it) && "8 starts" in words(it) } }
            }
            assertTrue("rematch should still be pending on the background dispatcher", queued.isNotEmpty())
            val rootWhileRematching = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.rootSemanticsNode
            val allWhileRematching = nodes(rootWhileRematching)
            val seenWords = allWhileRematching.map(::words).filter(String::isNotBlank)
            val songWhileRematching = allWhileRematching.firstOrNull { "Recorded Foghorn" in words(it) }
                ?: throw AssertionError("song row missing while rematching; saw: $seenWords")
            assertTrue("updated start count is already drawn", "8 starts" in words(songWhileRematching))
            assertTrue("matched song duration must not blink away while rematching", "3:41" in words(songWhileRematching))
            assertTrue(
                "liked heart must not blink away while rematching",
                songWhileRematching.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Liked" },
            )
            assertEquals(
                "playing highlight must not blink away while rematching",
                "Playing",
                songWhileRematching.config.getOrNull(SemanticsProperties.StateDescription),
            )
            assertNotNull("matched song stays playable while rematching", songWhileRematching.config.getOrNull(SemanticsActions.OnClick))
            val albumWhileRematching = allWhileRematching.firstOrNull { "Harbour Lights" in words(it) && "7 starts • Lantern Crew" in words(it) }
                ?: throw AssertionError("Harbour Lights album card missing while rematching; saw: $seenWords")
            assertNotNull("matched album stays clickable while rematching", albumWhileRematching.config.getOrNull(SemanticsActions.OnClick))
            assertEquals("covers must not restart while rematching", requestsBeforePlay, coverRequests.toList())

            drainMatches()
            settle(controller.get(), 100)
            val rootAfter = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.rootSemanticsNode
            val allAfter = nodes(rootAfter)
            val songAfter = allAfter.firstOrNull { "Recorded Foghorn" in words(it) }
                ?: throw AssertionError("song row missing after rematch")
            assertTrue("3:41" in words(songAfter) && "8 starts" in words(songAfter))
            assertTrue(songAfter.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Liked" })
            assertEquals("Playing", songAfter.config.getOrNull(SemanticsProperties.StateDescription))
            assertEquals("covers must stay steady with no re-fetch after rematch", requestsBeforePlay, coverRequests.toList())
        } finally {
            artistPreviewStarted.complete(Unit)
            SingletonImageLoader.reset()
        }
    }

    @Test
    fun keepStatsMatchesKeepsSameAccountAndPeriodAndDropsOnSwitch() {
        val scopeA = AppScope(buildJsonObject {
            put("backend", "backend-a")
            put("account", 11)
            put("restore", 1)
            put("life", 1)
        })
        val scopeB = AppScope(buildJsonObject {
            put("backend", "backend-b")
            put("account", 22)
            put("restore", 1)
            put("life", 1)
        })
        val song = Song(id = "song-1", title = "Library Title", artist = "Lantern Crew", album = "Harbour Lights", duration = 221)
        val artist = Artist(id = "art-unique", name = "Lantern Crew")
        val album = Album(id = "alb-unique", name = "Harbour Lights", artist = "Lantern Crew", displayArtist = "Lantern Crew")
        val held = StatsMatches(
            scope = scopeA,
            period = 0,
            songsByKey = mapOf("song-1" to song),
            playableTracks = listOf(song),
            playableIndexByKey = mapOf("song-1" to 0),
            artistsByName = mapOf("Lantern Crew" to artist),
            albumsById = mapOf("alb-unique" to album),
            albumsByRank = mapOf(("Harbour Lights" to "Lantern Crew") to album),
        )

        // Same account and same period: keep showing current matches while rematching.
        assertEquals(held, keepStatsMatches(held, scope = scopeA, period = 0))

        // Another account: drop every match from the old account immediately.
        assertEquals(StatsMatches(scope = scopeB, period = 0), keepStatsMatches(held, scope = scopeB, period = 0))

        // Another period: drop the previous period's matches and playable queue immediately.
        assertEquals(StatsMatches(scope = scopeA, period = StatsWords.all), keepStatsMatches(held, scope = scopeA, period = StatsWords.all))

        // No account (signed out): drop everything.
        assertEquals(StatsMatches(), keepStatsMatches(held, scope = null, period = 0))
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun tappingTopSongPlaysMatchedQueueFromChosenIndexWithPeriodSourceKey() {
        val overview = sampleOverview(partial = null).copy(
            songs = listOf(
                ListeningOverview.Rank(key = "song-1", name = "Recorded Foghorn", detail = "Lantern Crew", album = "Harbour Lights", starts = "7 starts"),
                ListeningOverview.Rank(key = "song-gone", name = "Vanished Sea Shanty", detail = "Old Sailor", album = "Lost Tape", starts = "5 starts"),
                ListeningOverview.Rank(key = "song-3", name = "Third Foghorn", detail = "Lantern Crew", album = "Harbour Lights", starts = "3 starts"),
            ),
        )
        val (ui, _) = signedInWithStats(overview)
        // Add song-3 to the library snapshot and seed both Today (0) and All time (3).
        val table = SongTable.Builder().apply {
            add(Song(id = "song-1", title = "Library Title 1", artist = "Lantern Crew", displayArtist = "Lantern Crew", album = "Harbour Lights", duration = 221))
            add(Song(id = "song-3", title = "Library Title 3", artist = "Lantern Crew", displayArtist = "Lantern Crew", album = "Harbour Lights", duration = 195))
        }.build()
        @Suppress("UNCHECKED_CAST")
        val copyState = LibraryCopy::class.java.getDeclaredField("current").apply { isAccessible = true }
            .get(ui.account!!.copy) as MutableStateFlow<LibrarySnapshot?>
        copyState.value = LibrarySnapshot(table, emptyList(), emptyList(), CopyStamp(2, "", 1), complete = true)

        data class Played(val ids: List<String>, val start: Int, val context: String, val source: String)
        val played = mutableListOf<Played>()

        ui.navigator.open(Route.Stats(period = StatsWords.all))
        val route = ui.navigator.visible.last().route as Route.Stats
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(360.dp).height(2400.dp)) {
                        StatsPage(route) { songs, start, context, source ->
                            played += Played(songs.map { it.id }, start, context, source)
                        }
                    }
                }
            }
        }
        val allTimeNodes = found("all-time matched songs") {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> "3:15" in words(n) } && it.any { n -> "3:41" in words(n) } }
        }
        // Tap rank #3 ("Third Foghorn"): unmatched #2 is skipped, so start index in matched queue is 1.
        val thirdSong = allTimeNodes.first { "Third Foghorn" in words(it) }
        thirdSong.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(
            Played(listOf("song-1", "song-3"), start = 1, context = StatsWords.groups[0], source = statsSourceKey(StatsWords.all)),
            played.last(),
        )

        // Switch to Today (period 0) and tap rank #1 ("Recorded Foghorn").
        allTimeNodes.first { words(it) == StatsWords.periods[0] }.config[SemanticsActions.OnClick].action!!.invoke()
        val todayNodes = found("today matched songs") {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> "3:41" in words(n) } }
        }
        todayNodes.first { "Recorded Foghorn" in words(it) }.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(
            Played(listOf("song-1", "song-3"), start = 0, context = StatsWords.groups[0], source = statsSourceKey(0)),
            played.last(),
        )
    }

    /**
     * R-PS5 round 2 must-fix #1: known years from a loaded period on the same scope must stay
     * mounted in the All-time filter row while a different period is held in Loading, stay
     * mounted if that period fails, and disappear once the account's history life changes.
     */
    /** PHONE-FIX3 E: the app begun with no way to its server. "Getting your stats" stood beside
     *  "Can't reach server" while core tried again every few seconds; and the page still fills by itself. */
    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun withTheServerOutOfReachItIsNotSaidToBeGettingTheStats() {
        signedInWithStatsFixture(sampleOverview())
        val there = standIn.answer
        retire(app.graph)
        standIn.answer = { MockResponse.Builder().code(503).build() }
        standIn.failing += "ping"
        val graph = Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }
        graph.resumed.value = true
        graph.started()
        val account = found("the account, kept on the phone") { graph.accounts.state.value }
        val ui = Ui(graph, Navigator.fresh())
        ui.account = account
        ui.navigator.open(Route.Stats())
        val route = ui.navigator.visible.last().route as Route.Stats
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    org.medianexus.music.ui.shell.WithOfflinePill { StatsPage(route) }
                }
            }
        }
        fun said(): List<String> {
            settle(controller.get(), 100)
            return composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode?.let(::nodes).orEmpty().map(::words)
        }
        fun session() = graph.nexus?.appSession?.value
        val pill = app.getString(org.medianexus.music.R.string.cant_reach_server_short)
        found("the pill, while core tries again", diag = { "${session()} ${graph.watch.state.value} ${said()}" }) {
            Unit.takeIf { pill in said() && session()?.let { !it.verified && it.checking } == true }
        }
        repeat(20) {
            val words = said()
            if (pill in words && session()?.verified == false) {
                assertFalse("getting them, and out of reach: $words", StatsWords["checking"] in words)
                assertTrue("it says why nothing is there: $words", StatsWords["unreachable"] in words)
            }
        }
        assertEquals("still trying by itself", true, session()?.checking)

        standIn.failing -= "ping"
        standIn.answer = there
        found("the figures, nothing pressed", seconds = 25, diag = { "${session()} ${said()}" }) { Unit.takeIf { said().any { "45" in it } } }
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun knownYearsStayMountedAcrossHeldAndFailedFilterChangeAndClearOnLifeMove() {
        retire(app.graph)
        val graph = Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }

        val first2024Ms = 1_718_452_800_000L // 2024-06-15T12:00:00Z -> known years include 2024, 2025
        val currentOverview = java.util.concurrent.atomic.AtomicReference(
            sampleOverview(partial = null).copy(firstMs = first2024Ms),
        )
        val currentLife = java.util.concurrent.atomic.AtomicLong(1L)
        val currentChange = java.util.concurrent.atomic.AtomicLong(1L)
        val holdNext = java.util.concurrent.atomic.AtomicBoolean(false)
        val failNext = java.util.concurrent.atomic.AtomicBoolean(false)
        val heldArrived = java.util.concurrent.atomic.AtomicReference(java.util.concurrent.CountDownLatch(0))
        val releaseHeld = java.util.concurrent.atomic.AtomicReference(java.util.concurrent.CountDownLatch(0))
        val uploadHeld = java.util.concurrent.CountDownLatch(1)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    val plain = standIn.feature("hello_recap")
                    val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
                    val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + JsonPrimitive("stats_overview"))))
                    MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
                }
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    if (holdNext.get()) {
                        heldArrived.get().countDown()
                        releaseHeld.get().await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    if (failNext.get()) {
                        MockResponse.Builder().code(503).build()
                    } else {
                        standIn.feature("stats", life = currentLife.get(), change = currentChange.get())
                    }
                }
                "/nexus/api/events/overview" -> {
                    if (failNext.get()) {
                        MockResponse.Builder().code(503).build()
                    } else {
                        standIn.feature(
                            "overview_custom",
                            life = currentLife.get(),
                            change = currentChange.get(),
                            overview = overviewWire(currentOverview.get()),
                        )
                    }
                }
                "/nexus/api/grant" -> standIn.feature("granted", life = currentLife.get())
                "/nexus/api/delete-listening-data" -> {
                    currentLife.set(2L)
                    currentChange.incrementAndGet()
                    standIn.feature("signed_out", life = 2L)
                }
                "/nexus/api/events/send" -> {
                    uploadHeld.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    MockResponse.Builder().code(503).build()
                }
                else -> standIn.there(request)
            }
        }

        try {
            graph.resumed.value = true
            standIn.account = 12
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus: Nexus = graph.nexus!!
            found("recording notice") { nexus.shown.value?.notice }
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
            val scope1 = found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview }?.scope }
            val account = found("account graph") { graph.accounts.state.value }

            val ui = Ui(graph, Navigator.fresh())
            ui.account = account
            ui.navigator.open(Route.Stats(period = 0))
            val route = ui.navigator.visible.last().route as Route.Stats
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controllers += controller
            controller.get().setContent {
                NexusTheme(THEMES[0]) {
                    CompositionLocalProvider(LocalUi provides ui) {
                        Box(Modifier.width(360.dp).height(2400.dp)) {
                            StatsPage(route)
                        }
                    }
                }
            }

            fun mountedFilterRowChips(): List<String> {
                settle(controller.get(), 50)
                val filterNames = setOf("Everything", "Last 3 months", "Last 6 months", "Last 12 months", "2026", "2025", "2024")
                fun filterRow(): SemanticsNode =
                    nodes(composeRoot(controller.get().window.decorView)!!.semanticsOwner.rootSemanticsNode)
                        .first { node ->
                            node.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) != null &&
                                nodes(node).any { words(it) in filterNames }
                        }
                // Rewind to start, walk across the full 360dp horizontal LazyRow to its end, then rewind.
                filterRow().config[SemanticsActions.ScrollBy].action!!.invoke(-10_000f, 0f)
                settle(controller.get(), 50)
                val seen = LinkedHashSet<String>()
                var reachedEnd = false
                repeat(16) {
                    val row = filterRow()
                    for (child in nodes(row)) {
                        val text = words(child)
                        if (text.isNotEmpty()) seen += text
                    }
                    val range = row.config[SemanticsProperties.HorizontalScrollAxisRange]
                    if (range.value() >= range.maxValue()) {
                        reachedEnd = true
                        return@repeat
                    }
                    row.config[SemanticsActions.ScrollBy].action!!.invoke(180f, 0f)
                    settle(controller.get(), 50)
                }
                assertTrue("Filter ChipRow must scroll to its end; saw $seen", reachedEnd)
                filterRow().config[SemanticsActions.ScrollBy].action!!.invoke(-10_000f, 0f)
                settle(controller.get(), 50)
                return seen.toList()
            }

            fun stateDiag(): String {
                val st = nexus.listening.state.value
                val sess = nexus.appSession.value
                return "status=${st.status} period=${st.period} scopeEq=${st.scope == sess?.scope} firstMs=${st.firstMs} stateFilters=${st.filters}"
            }

            // Phase A: Today loads with firstMs in 2024.
            found("today ready with 2024 firstMs") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view?.firstMs == first2024Ms }
            }
            val todayNodes = found("today rendered") {
                settle(controller.get(), 50)
                val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
                nodes(root).takeIf { list -> list.any { "45" in words(it) } }
            }

            // Phase B: Hold the All-time fetch in Loading and tap All time.
            val arrived = java.util.concurrent.CountDownLatch(1)
            val gate = java.util.concurrent.CountDownLatch(1)
            heldArrived.set(arrived)
            releaseHeld.set(gate)
            holdNext.set(true)
            todayNodes.first { words(it) == StatsWords.periods[StatsWords.all] }
                .config[SemanticsActions.OnClick].action!!.invoke()

            assertTrue("All-time summary request arrived and held", arrived.await(10, java.util.concurrent.TimeUnit.SECONDS))
            found("All-time state is loading") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.period == StatsWords.all && it.status == "loading" }
            }
            val loadingChips = mountedFilterRowChips()
            val loadingDiag = stateDiag()
            assertTrue("Year 2024 must stay mounted while All time is loading ($loadingDiag); chips=$loadingChips", "2024" in loadingChips)
            assertTrue("Year 2025 must stay mounted while All time is loading ($loadingDiag); chips=$loadingChips", "2025" in loadingChips)

            // Phase C: Fail the held All-time read; known years must still stay mounted.
            failNext.set(true)
            holdNext.set(false)
            gate.countDown()
            found("All-time state is error") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.period == StatsWords.all && it.status == "error" && it.view == null }
            }
            val failedChips = mountedFilterRowChips()
            val failedDiag = stateDiag()
            assertTrue("Year 2024 must stay mounted after All time fails ($failedDiag); chips=$failedChips", "2024" in failedChips)
            assertTrue("Year 2025 must stay mounted after All time fails ($failedDiag); chips=$failedChips", "2025" in failedChips)

            // Phase D: Move history life to 2 (empty history) -> mounted page reopens All time on
            // its own; scroll to end and verify old years are gone and core's empty state is shown.
            failNext.set(false)
            currentOverview.set(ListeningOverview.empty)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            nexus.network(true)
            val deleted = kotlinx.coroutines.runBlocking { nexus.listening.delete(scope1, "a password long enough") }
            val deletedScope = (deleted as? ListeningResult.Done)?.value
            assertNotNull("delete moved history life to 2: $deleted", deletedScope)
            val afterState = found("life-2 empty All-time ready") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf {
                    it.scope == deletedScope && it.scope?.life == JsonPrimitive(2) &&
                        it.period == StatsWords.all && it.status == "ready" && it.view?.starts == 0L
                }
            }
            assertNull("firstMs must be null after life change", afterState.firstMs)
            val afterLifeChips = mountedFilterRowChips()
            val afterLifeDiag = stateDiag()
            assertEquals(
                "Only ordinary filters must remain after life change ($afterLifeDiag)",
                listOf("Everything", "Last 3 months", "Last 6 months", "Last 12 months"),
                afterLifeChips,
            )
            assertFalse("Year 2024 must clear after life change ($afterLifeDiag); chips=$afterLifeChips", "2024" in afterLifeChips)
            assertFalse("Year 2025 must clear after life change ($afterLifeDiag); chips=$afterLifeChips", "2025" in afterLifeChips)
            val emptyLabels = nodes(composeRoot(controller.get().window.decorView)!!.semanticsOwner.rootSemanticsNode).map(::words)
            assertTrue(
                "Core empty message must render after life change ($afterLifeDiag); saw $emptyLabels",
                StatsWords.empty(StatsWords.all) in emptyLabels,
            )
        } finally {
            holdNext.set(false)
            releaseHeld.get().countDown()
            uploadHeld.countDown()
        }
    }

    /**
     * PHONE-S5-FOLLOW Item A (R-PS5 round 2): returning to the foreground while Now Playing covers
     * Your stats must send NO stats request; uncovering Now Playing and returning while visible must
     * restore the page normally.
     */
    @Test
    fun foregroundReturnBehindNowPlayingSendsNoStatsRequestAndVisibleReturnRestores() {
        val graph = app.graph
        val statsPosts = java.util.concurrent.atomic.AtomicInteger(0)
        val uploadHeld = java.util.concurrent.CountDownLatch(1)
        val overview = sampleOverview(partial = null)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    val plain = standIn.feature("hello_recap")
                    val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
                    val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + JsonPrimitive("stats_overview"))))
                    MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
                }
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    statsPosts.incrementAndGet()
                    standIn.feature("stats", life = 1L, change = 1L)
                }
                "/nexus/api/events/overview" -> {
                    statsPosts.incrementAndGet()
                    standIn.feature("overview_custom", life = 1L, change = 1L, overview = overviewWire(overview))
                }
                "/nexus/api/events/lookback" -> {
                    statsPosts.incrementAndGet()
                    MockResponse.Builder().code(404).build()
                }
                "/nexus/api/events/send" -> {
                    uploadHeld.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    MockResponse.Builder().code(503).build()
                }
                else -> standIn.there(request)
            }
        }

        try {
            graph.resumed.value = true
            standIn.account = 13
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus: Nexus = graph.nexus!!
            found("recording notice") { nexus.shown.value?.notice }
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview } }
            val account = found("account graph") { graph.accounts.state.value }

            val ui = Ui(graph, Navigator.fresh())
            ui.account = account
            ui.navigator.open(Route.Stats(period = 0))
            val route = ui.navigator.visible.last().route as Route.Stats
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controllers += controller
            controller.get().setContent {
                NexusTheme(THEMES[0]) {
                    CompositionLocalProvider(LocalUi provides ui) {
                        Box(Modifier.width(360.dp).height(1200.dp)) {
                            StatsPage(route)
                        }
                    }
                }
            }

            // Phase 1: Visible Your stats loads initially.
            found("initial Today ready") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
            }

            // Phase 2: Cover Your stats with Now Playing, background, and return while still covered.
            ui.nowPlaying = true
            found("hidden while covered by Now Playing") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.status == "cleared" }
            }
            Thread.sleep(150)
            settle(controller.get(), 50)
            val postsWhileCovered = statsPosts.get()

            graph.resumed.value = false
            settle(controller.get(), 50)
            Thread.sleep(100)
            graph.resumed.value = true
            repeat(6) {
                Thread.sleep(60)
                settle(controller.get(), 50)
            }
            assertEquals(
                "Returning to foreground while Now Playing covers Your stats must send NO stats request",
                postsWhileCovered,
                statsPosts.get(),
            )
            assertEquals("State must stay cleared behind Now Playing", "cleared", nexus.listening.state.value.status)

            // Phase 3: Uncover Now Playing -> Your stats restores and shows current figures.
            ui.nowPlaying = false
            found("restored after uncovering Now Playing") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
            }
            assertTrue("Uncovering Now Playing must send stats restore requests", statsPosts.get() > postsWhileCovered)

            // Phase 4: Background and return while Your stats IS visible -> restores as today.
            val postsBeforeVisibleBg = statsPosts.get()
            graph.resumed.value = false
            found("cleared when visible page backgrounds") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.status == "cleared" }
            }
            graph.resumed.value = true
            found("restored when visible page returns to foreground") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
            }
            assertTrue("Foreground return while visible must restore stats", statsPosts.get() > postsBeforeVisibleBg)
        } finally {
            uploadHeld.countDown()
        }
    }

    /**
     * PHONE-S5-FOLLOW Item C (R-PS5 round 2): a decodable server refusal (e.g. `denied`) on a
     * refresh of Your stats must render `StatsWords["unavailable"]` above cached figures and
     * replace the partial cap notice (exercising the real page path alongside `unreachable`).
     */
    @Test
    fun decodableServerRefusalShowsUnavailableNoticeAboveCachedFigures() {
        val graph = app.graph
        val refuseNext = java.util.concurrent.atomic.AtomicBoolean(false)
        val uploadHeld = java.util.concurrent.CountDownLatch(1)
        val overview = sampleOverview()

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    val plain = standIn.feature("hello_recap")
                    val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
                    val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + JsonPrimitive("stats_overview"))))
                    MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
                }
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> {
                    if (refuseNext.get()) standIn.feature("denied")
                    else standIn.feature("stats", life = 1L, change = 1L)
                }
                "/nexus/api/events/overview" -> {
                    if (refuseNext.get()) standIn.feature("denied")
                    else standIn.feature("overview_custom", life = 1L, change = 1L, overview = overviewWire(overview))
                }
                "/nexus/api/events/send" -> {
                    uploadHeld.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    MockResponse.Builder().code(503).build()
                }
                else -> standIn.there(request)
            }
        }

        try {
            graph.resumed.value = true
            standIn.account = 14
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus: Nexus = graph.nexus!!
            found("recording notice") { nexus.shown.value?.notice }
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview } }
            val account = found("account graph") { graph.accounts.state.value }

            val ui = Ui(graph, Navigator.fresh())
            ui.account = account
            ui.navigator.open(Route.Stats(period = 0))
            val route = ui.navigator.visible.last().route as Route.Stats
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controllers += controller
            controller.get().setContent {
                NexusTheme(THEMES[0]) {
                    CompositionLocalProvider(LocalUi provides ui) {
                        Box(Modifier.width(360.dp).height(1200.dp)) {
                            StatsPage(route)
                        }
                    }
                }
            }

            found("initial figures and partial cap notice loaded") {
                settle(controller.get(), 100)
                val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
                val list = nodes(root)
                list.takeIf { it.any { n -> "45" in words(n) } && it.any { n -> "Showing the latest 32,000" in words(n) } }
            }
            val listening = nexus.listening
            val beforeRefresh = listening.state.value
            assertEquals("ready", beforeRefresh.status)

            // Return a real core-encoded refusal (`Reply::Refused(NotAllowed::Denied)`) on forced refresh.
            refuseNext.set(true)
            listening.refresh(force = true)
            found("newer same-period error state with unavailable words") {
                settle(controller.get(), 100)
                listening.state.value.takeIf { s ->
                    s.period == beforeRefresh.period &&
                        (s.generation > beforeRefresh.generation || (s.generation == beforeRefresh.generation && s.sequence > beforeRefresh.sequence)) &&
                        s.status == "error" &&
                        s.words == StatsWords["unavailable"] &&
                        s.view != null
                }
            }
            val all = found("unavailable notice replaces partial cap notice above figures") {
                settle(controller.get(), 100)
                val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
                val list = nodes(root)
                list.takeIf { it.any { n -> StatsWords["unavailable"] in words(n) } }
            }
            val error = all.first { StatsWords["unavailable"] in words(it) }
            val figures = all.first { "45" in words(it) && "minutes listened" in words(it) }
            assertTrue("unavailable notice sits above figures", error.boundsInRoot.bottom <= figures.boundsInRoot.top)
            assertFalse("partial cap note is hidden while refusal error stands", all.any { "Showing the latest 32,000" in words(it) })
        } finally {
            uploadHeld.countDown()
        }
    }

    /**
     * R-PS5F SHOULD 1: if `graph.resumed` flips false -> true with NO recomposition in between
     * (e.g. a quick power-button lock/unlock where Graph's Default collector calls `hide()` while
     * Compose only sees `visible == true -> true`), the visible Your stats page must still restore
     * to Ready instead of sticking at "Checking...".
     */
    @Test
    fun pausedThenResumedWithoutRecompositionRestoresVisibleStatsPage() {
        val graph = app.graph
        val uploadHeld = java.util.concurrent.CountDownLatch(1)
        val overview = sampleOverview(partial = null)

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    val plain = standIn.feature("hello_recap")
                    val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
                    val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + JsonPrimitive("stats_overview"))))
                    MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
                }
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats", life = 1L, change = 1L)
                "/nexus/api/events/overview" -> standIn.feature("overview_custom", life = 1L, change = 1L, overview = overviewWire(overview))
                "/nexus/api/events/send" -> {
                    uploadHeld.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    MockResponse.Builder().code(503).build()
                }
                else -> standIn.there(request)
            }
        }

        try {
            graph.resumed.value = true
            standIn.account = 15
            standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
            val nexus: Nexus = graph.nexus!!
            found("recording notice") { nexus.shown.value?.notice }
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
            found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview } }
            val account = found("account graph") { graph.accounts.state.value }

            val ui = Ui(graph, Navigator.fresh())
            ui.account = account
            ui.navigator.open(Route.Stats(period = 0))
            val route = ui.navigator.visible.last().route as Route.Stats
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controllers += controller
            controller.get().setContent {
                NexusTheme(THEMES[0]) {
                    CompositionLocalProvider(LocalUi provides ui) {
                        Box(Modifier.width(360.dp).height(1200.dp)) {
                            StatsPage(route)
                        }
                    }
                }
            }

            found("initial Today ready") {
                settle(controller.get(), 50)
                nexus.listening.state.value.takeIf { it.period == 0 && it.status == "ready" && it.view != null }
            }

            // Flip resumed false -> wait for Graph's Default collector to hide() WITHOUT calling
            // settle()/frames() so Compose never observes the paused edge -> flip resumed true.
            graph.resumed.value = false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (nexus.listening.state.value.status != "cleared" && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertEquals("Graph collector must have hidden stats on pause", "cleared", nexus.listening.state.value.status)
            graph.resumed.value = true

            // Now pump Compose frames: visible stats page MUST restore to Ready (not stay cleared/Checking).
            val restored = runBlocking {
                withTimeoutOrNull(3_000) {
                    while (true) {
                        settle(controller.get(), 50)
                        val st = nexus.listening.state.value
                        if (st.period == 0 && st.status == "ready" && st.view != null) return@withTimeoutOrNull st
                        delay(40)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    null
                }
            }
            assertNotNull(
                "Visible Your stats must restore to Ready after pause->resume with no intermediate recomposition; state=${nexus.listening.state.value}",
                restored,
            )
        } finally {
            uploadHeld.countDown()
        }
    }
}
