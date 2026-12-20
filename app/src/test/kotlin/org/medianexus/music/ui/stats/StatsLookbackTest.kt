package org.medianexus.music.ui.stats

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.StatsCalendar
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.store.SecretBox
import org.medianexus.music.store.SongTable
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.parts.CardKind
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.medianexus.music.ui.theme.Theme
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
class StatsLookbackTest {
    @get:Rule val databasesClosed = DatabasesClosed()
    @get:Rule val composeAwake = ComposeAwake()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()

        /** Matches core `stats::ABOUT_WITH_FIRST_SONG` (lookback.rs:1299 / stats.rs:57). */
        private const val LOOKBACK_ABOUT =
            "These are song starts your Nexus server recorded across your devices. Listening time uses the time heard when a device records the end of a song. The first song is the first one you listened to for 30 seconds or more."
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
            RuntimeEnvironment.setQualifiers("w360dp-h640dp-mdpi")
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
     *  (matching ShellRotationTest, RequestsLargeTextTest, HeldHistoryQuestionTest, etc.). */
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
        } ?: throw AssertionError("timed out looking for $what" + diag().takeIf(String::isNotEmpty)?.let { " (saw: $it)" }.orEmpty())
    }

    private fun composeRoot(view: View): ViewRootForTest? = when (view) {
        is ViewRootForTest -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
    private fun descriptions(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
    private fun seenWords(activity: ComponentActivity): String =
        composeRoot(activity.window.decorView)?.semanticsOwner?.rootSemanticsNode?.let { root ->
            nodes(root).map { words(it).ifEmpty { descriptions(it) } }.filter(String::isNotBlank).take(60).joinToString(" | ")
        } ?: "<no compose root>"

    private fun textLayout(node: SemanticsNode): TextLayoutResult {
        val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
            ?: throw AssertionError("no GetTextLayoutResult on node: ${words(node)}")
        val results = mutableListOf<TextLayoutResult>()
        action.invoke(results)
        return results.single()
    }

    /** Verifies via the child BasicText's real TextLayoutResult (not the merged TalkBack string)
     *  that every character of [runs.time] is painted inside layout and viewport bounds without
     *  ellipsis or clipping, and that TalkBack receives [runs.sentence]. */
    private fun assertTimePaintedInsideBounds(
        label: String,
        activity: ComponentActivity,
        runs: FirstSongRuns,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
    ): SemanticsNode {
        val owner = checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner
        val merged = nodes(owner.rootSemanticsNode)
        val accessible = merged.firstOrNull { descriptions(it) == runs.sentence }
            ?: throw AssertionError("$label: TalkBack sentence missing (${seenWords(activity)})")

        val unmerged = nodes(owner.unmergedRootSemanticsNode)
        val textNode = unmerged.firstOrNull {
            it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null && runs.leadIn in words(it)
        } ?: throw AssertionError("$label: rendered first-song BasicText missing")

        val rendered = words(textNode)
        val at = rendered.indexOf(runs.time)
        assertTrue("$label: time run '${runs.time}' must appear in rendered text '$rendered'", at >= 0)

        val layout = textLayout(textNode)
        assertFalse("$label: first-song block must not overflow vertically", layout.didOverflowHeight)
        val firstLine = layout.getLineForOffset(at)
        val lastLine = layout.getLineForOffset(at + runs.time.length - 1)
        for (line in firstLine..lastLine) {
            assertFalse("$label: time line $line must not be ellipsized", layout.isLineEllipsized(line))
            assertTrue(
                "$label: time line $line right (${layout.getLineRight(line)}) inside layout width (${layout.size.width})",
                layout.getLineRight(line) <= layout.size.width + 0.5f,
            )
            assertTrue(
                "$label: time line $line bottom (${layout.getLineBottom(line)}) inside layout height (${layout.size.height})",
                layout.getLineBottom(line) <= layout.size.height + 0.5f,
            )
        }
        for (offset in at until (at + runs.time.length)) {
            if (rendered[offset].isWhitespace()) continue
            val box = layout.getBoundingBox(offset)
            assertTrue(
                "$label: char '${rendered[offset]}' at $offset right (${box.right}) inside layout width (${layout.size.width})",
                box.right <= layout.size.width + 0.5f,
            )
            assertTrue(
                "$label: char '${rendered[offset]}' at $offset bottom (${box.bottom}) inside layout height (${layout.size.height})",
                box.bottom <= layout.size.height + 0.5f,
            )
        }
        assertTrue(
            "$label: rendered node (${textNode.boundsInRoot}) fits inside viewport width ($viewportWidthPx)",
            textNode.boundsInRoot.right <= viewportWidthPx + 0.5f,
        )
        assertTrue(
            "$label: rendered node (${textNode.boundsInRoot}) fits inside viewport height ($viewportHeightPx)",
            textNode.boundsInRoot.bottom <= viewportHeightPx + 0.5f,
        )
        assertTrue("$label: accessible node bounds non-empty", accessible.boundsInRoot.height > 0f)
        return textNode
    }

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
            put("unique_songs", 2L)
            put("unique_artists", 2L)
            put("heard_ms", 45L * 60_000L)
            put("partial", overview.partial != null)
            put("songs", rankList(overview.songs))
            put("artists", rankList(overview.artists))
            put("albums", rankList(overview.albums))
            put("playlists", rankList(overview.playlists))
            put("genres", rankList(overview.genres))
        }
    }

    private fun signedIn(
        overview: ListeningOverview? = null,
        artists: List<Artist> = defaultArtists(),
        albums: List<Album> = defaultAlbums(),
        songs: List<Song> = defaultSongs(),
        statsRequests: MutableList<String>? = null,
    ): Pair<Ui, Route.Stats> {
        retire(app.graph)
        val graph = Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }

        val wireOverview = overview?.let(::overviewWire)
        standIn.answer = { request ->
            val path = request.url.encodedPath
            if (path in listOf("/nexus/api/events/stats", "/nexus/api/events/overview", "/nexus/api/events/lookback")) {
                statsRequests?.add(path)
            }
            when (path) {
                "/nexus/api/hello" -> {
                    val plain = standIn.feature("hello_recap")
                    val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
                    val caps = body.getValue("has").jsonArray + JsonPrimitive("stats_overview")
                    val more = JsonObject(body + ("has" to JsonArray(
                        if (statsRequests == null) caps else caps + JsonPrimitive("stats_lookback"),
                    )))
                    MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
                }
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                "/nexus/api/events/lookback" -> if (statsRequests == null) standIn.there(request) else {
                    val heard = "heard_30s" in request.body?.utf8().orEmpty()
                    standIn.feature(if (heard) "lookback_first_heard" else "lookback", day = LocalDate.now().toString())
                }
                "/nexus/api/events/overview" -> if (wireOverview != null) standIn.feature("overview_custom", overview = wireOverview)
                    else standIn.feature("overview")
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
        found("startup library copy and likes settled") {
            Unit.takeIf {
                account.copy.read.value &&
                    account.copy.fetching.value == null &&
                    account.copy.state.value != null &&
                    account.likes.known.value
            }
        }
        val table = SongTable.Builder().apply { songs.forEach(::add) }.build()
        @Suppress("UNCHECKED_CAST")
        val copyState = LibraryCopy::class.java.getDeclaredField("current").apply { isAccessible = true }
            .get(account.copy) as MutableStateFlow<LibrarySnapshot?>
        copyState.value = LibrarySnapshot(
            songs = table,
            albums = albums,
            artists = artists,
            stamp = CopyStamp(1, "", 1),
            complete = true,
        )

        val ui = Ui(graph, Navigator.fresh())
        ui.account = account
        ui.navigator.open(Route.Stats(if (statsRequests == null) 0 else 4))
        val route = ui.navigator.visible.last().route as Route.Stats
        return ui to route
    }

    private fun defaultSongs() = listOf(
        Song(id = "song-lantern", title = "Glass Lantern", artist = "Juniper Static", displayArtist = "Juniper Static", album = "Glasswork", duration = 240),
        Song(id = "song-copper-1", title = "Copper One", artist = "Marrow Lane Ensemble", displayArtist = "Marrow Lane Ensemble feat. Alder Creek", album = "Copper Rooms", duration = 240),
        Song(id = "song-copper-3", title = "Copper Three", artist = "Marrow Lane Ensemble", displayArtist = "Marrow Lane Ensemble", album = "Copper Rooms", duration = 240),
    )

    private fun defaultArtists() = listOf(
        Artist(id = "art-juniper", name = "Juniper Static"),
        Artist(id = "art-marrow", name = "Marrow Lane Ensemble"),
        Artist(id = "art-alder", name = "Alder Creek"),
        // Two library artists share the name "Pine"; core supplies the credit ID, Kotlin looks up by ID.
        Artist(id = "art-pine", name = "Pine"),
        Artist(id = "art-pine-2", name = "Pine"),
    )

    private fun defaultAlbums() = listOf(
        Album(id = "alb-glasswork", name = "Glasswork", artist = "Juniper Static", displayArtist = "Juniper Static"),
        Album(id = "alb-copper", name = "Copper Rooms", artist = "Marrow Lane Ensemble", displayArtist = "Marrow Lane Ensemble"),
        Album(id = "alb-copper-deluxe", name = "Copper Rooms", artist = "Marrow Lane Ensemble", displayArtist = "Marrow Lane Ensemble"),
    )

    private fun runsOf(
        leadIn: String,
        title: String,
        artist: String?,
        time: String,
    ) = FirstSongRuns(
        leadIn = leadIn,
        title = title,
        artist = artist,
        time = time,
        sentence = leadIn + title + artist.orEmpty() + time,
    )

    /** Fake of core's final look-back view: carries ready-to-place first-song runs, core's About
     *  body, final names, final subtitles, and final section order. */
    private fun sampleLookbackView(
        period: Int = 0,
        firstSong: FirstSongRuns? = when (period) {
            0 -> runsOf("First song today: ", "Glass Lantern", " by Juniper Static", ", 9:16 am")
            StatsWords.all -> runsOf("First song recorded: ", "Glass Lantern", " by Juniper Static", ", Sat 19 Dec 2026, 9:16 am")
            else -> runsOf("First song this month: ", "Glass Lantern", " by Juniper Static", ", Sat 19 Dec, 9:16 am")
        },
        figures: List<Pair<String, String>> = listOf(
            "1" to "minute listened",
            "4" to "song starts",
            "4" to "different songs",
            "4" to "artists",
            "2" to "albums",
            "3" to "playlists",
        ),
        about: String = LOOKBACK_ABOUT,
    ): StatsView {
        val groups = StatsWords.groups
        return StatsView(
            starts = 4,
            firstMs = 1_796_074_920_000L,
            figures = figures,
            firstSong = firstSong,
            partial = null,
            about = about,
            legacyOverview = false,
            sections = listOf(
                StatsSection.Shelf(
                    id = "artists",
                    title = groups[1],
                    kind = CardKind.ARTIST,
                    rows = listOf(
                        StatsView.Rank(key = "art-juniper", name = "Juniper Static", subtitle = "2 starts"),
                        StatsView.Rank(key = "art-pine", name = "Pine", subtitle = "1 start"),
                        StatsView.Rank(key = "art-marrow", name = "Marrow Lane Ensemble", subtitle = "2 starts"),
                        StatsView.Rank(key = "art-alder", name = "Alder Creek", subtitle = "1 start"),
                    ),
                ),
                StatsSection.Songs(
                    id = "songs",
                    title = groups[0],
                    rows = listOf(
                        StatsView.Rank(key = "song-copper-1", name = "Copper One", subtitle = "Marrow Lane Ensemble feat. Alder Creek • Copper Rooms", starts = "1 start"),
                        StatsView.Rank(key = "song-copper-3", name = "Copper Three", subtitle = "Marrow Lane Ensemble • Copper Rooms", starts = "1 start"),
                        StatsView.Rank(key = "song-lantern", name = "Glass Lantern", subtitle = "Juniper Static • Glasswork", starts = "1 start"),
                    ),
                ),
                StatsSection.Shelf(
                    id = "albums",
                    title = groups[2],
                    kind = CardKind.ALBUM,
                    rows = listOf(
                        StatsView.Rank(key = "alb-copper", name = "Copper Rooms", subtitle = "2 starts • Marrow Lane Ensemble"),
                        StatsView.Rank(key = "alb-glasswork", name = "Glasswork", subtitle = "2 starts • Juniper Static"),
                    ),
                ),
                StatsSection.Shelf(
                    id = "playlists",
                    title = groups[3],
                    kind = CardKind.PLAYLIST,
                    rows = listOf(
                        // Core supplies final playlist titles (live, copied deleted name, or unavailable fallback).
                        StatsView.Rank(key = "pl-live", name = "Renamed Live Playlist", subtitle = "2 starts"),
                        StatsView.Rank(key = "pl-deleted", name = "Night Drive", subtitle = "1 start"),
                        StatsView.Rank(key = "pl-unnamed", name = StatsWords["unnamed_playlist"], subtitle = "1 start"),
                    ),
                ),
                StatsSection.Shelf(
                    id = "genres",
                    title = StatsWords["top_genres"],
                    kind = CardKind.GENRE,
                    rows = listOf(
                        StatsView.Rank(key = "", name = "Chamber Pop", subtitle = "3 starts"),
                    ),
                ),
            ),
        )
    }

    private fun sampleLegacyOverview() = ListeningOverview(
        starts = 12,
        firstMs = 1_700_000_000_000L,
        figures = listOf("45" to "minutes listened", "12" to "song starts", "2" to "different songs", "2" to "artists"),
        partial = "Showing the latest 32,000 song starts in this period.",
        songs = listOf(
            ListeningOverview.Rank("song-lantern", "Glass Lantern", "Juniper Static", "Glasswork", "7 starts"),
        ),
        artists = listOf(
            ListeningOverview.Rank("", "Juniper Static", "", "", "7 starts"),
            ListeningOverview.Rank("", "Pine", "", "", "5 starts"),
        ),
        albums = listOf(
            ListeningOverview.Rank("", "Glasswork", "Juniper Static", "", "7 starts"),
        ),
        playlists = listOf(
            ListeningOverview.Rank("pl-missing", "", "", "", "3 starts"),
        ),
        genres = listOf(
            ListeningOverview.Rank("", "Chamber Pop", "", "", "8 starts"),
        ),
    )

    @Test
    fun figureGridColumnsMatchWindowsRulesKeepLegacyFourTilesAndGuardEmpty() {
        // Empty figures list never returns 0 (guards chunked(0)).
        assertEquals(1, statsFigureColumns(availableWidthDp = 328f, count = 0))
        assertEquals(1, statsFigureColumns(availableWidthDp = 608f, count = 0))

        // Legacy 4-tile layout unchanged: 2x2 on narrow phones, 4 across once 512 dp is available.
        assertEquals(2, statsFigureColumns(availableWidthDp = 328f, count = 4))
        assertEquals(4, statsFigureColumns(availableWidthDp = 512f, count = 4))
        assertEquals(4, statsFigureColumns(availableWidthDp = 608f, count = 4))

        // Look-back 6-tile layout: 2x3 at 360 dp portrait, 3x2 in landscape (matching Windows), 6 across on wide screens.
        assertEquals(2, statsFigureColumns(availableWidthDp = 328f, count = 6))
        assertEquals(3, statsFigureColumns(availableWidthDp = 608f, count = 6))
        assertEquals(6, statsFigureColumns(availableWidthDp = 960f, count = 6))

        // Empty figures list renders cleanly without crashing for both legacy and look-back.
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                Box(Modifier.width(360.dp).height(200.dp)) {
                    Figures(emptyList(), legacy = false)
                    Figures(emptyList(), legacy = true)
                }
            }
        }
        frames(200)
    }

    @Test
    fun fitTitleToLinesShortensOnlyWhenNeededAndPreservesSurrogatePairs() {
        assertEquals("", fitTitleToLines("") { true })
        assertEquals("Glass Lantern", fitTitleToLines("Glass Lantern") { it.length <= 20 })
        assertEquals("Glass\u2026", fitTitleToLines("Glass Lantern") { it.length <= 6 })
        val withEmoji = "A\uD83D\uDE00BCDEF"
        val fitted = fitTitleToLines(withEmoji) { it.length <= 3 }
        assertEquals("A\u2026", fitted)
        assertFalse("must not end with unpaired high surrogate", Character.isHighSurrogate(fitted[fitted.length - 2]))
    }

    @Test
    fun stableRankKeysDistinguishIdsAndBlankSlots() {
        val keyA = statsRankKey(CardKind.ARTIST, 0, "art-pine", "Pine")
        val keyB = statsRankKey(CardKind.ARTIST, 0, "art-pine-2", "Pine")
        assertNotEquals("distinct credit IDs at same title produce distinct keys", keyA, keyB)
        assertNotEquals(
            "multiple unmatched cards with blank key stay distinct by rank index",
            statsRankKey(CardKind.PLAYLIST, 0, "", ""),
            statsRankKey(CardKind.PLAYLIST, 1, "", ""),
        )
    }

    @Test
    fun sixTilesFitWithoutOverlapOrCutNumbersAt360dpLargeTypeAndLandscape() {
        val bigFigures = listOf(
            "1,234,567" to "hours listened",
            "109,500" to "song starts",
            "48,920" to "different songs",
            "9,876" to "artists",
            "5,432" to "albums",
            "321" to "playlists",
        )
        data class Case(val name: String, val qualifiers: String, val widthDp: Int, val heightDp: Int, val fontScale: Float, val expectedColumns: Int)
        val cases = listOf(
            Case("360dp-1x", "w360dp-h800dp-mdpi", 360, 800, 1.0f, expectedColumns = 2),
            Case("360dp-1.3x", "w360dp-h800dp-mdpi", 360, 800, 1.3f, expectedColumns = 2),
            Case("landscape-640dp-1x", "w640dp-h360dp-mdpi", 640, 360, 1.0f, expectedColumns = 3),
            Case("landscape-640dp-1.3x", "w640dp-h360dp-mdpi", 640, 360, 1.3f, expectedColumns = 3),
        )
        for (case in cases) {
            RuntimeEnvironment.setQualifiers(case.qualifiers)
            RuntimeEnvironment.setFontScale(case.fontScale)
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controllers += controller
            controller.get().setContent {
                NexusTheme(THEMES[0]) {
                    Box(Modifier.width(case.widthDp.dp).height(case.heightDp.dp).background(Theme.colors.base)) {
                        Figures(bigFigures, legacy = false)
                    }
                }
            }
            frames(500)
            val root = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.unmergedRootSemanticsNode
            val all = nodes(root)
            val mergedRoot = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.rootSemanticsNode
            val tiles = nodes(mergedRoot).filter { node ->
                val text = words(node)
                bigFigures.any { (v, l) -> v in text && l in text }
            }
            assertEquals("${case.name}: all 6 tiles rendered", 6, tiles.size)
            val distinctColumns = tiles.map { it.boundsInRoot.left.toInt() }.distinct().size
            assertEquals("${case.name}: column count", case.expectedColumns, distinctColumns)
            val maxRightPx = case.widthDp * controller.get().resources.displayMetrics.density + 0.5f

            for ((value, label) in bigFigures) {
                val tile = tiles.first { value in words(it) && label in words(it) }
                val valueNode = all.first { words(it) == value }
                val labelNode = all.first { words(it) == label }
                val valueLayout = textLayout(valueNode)
                assertFalse("${case.name}: '$value' must not be cut/overflow horizontally", valueLayout.didOverflowWidth)
                assertFalse("${case.name}: '$value' must not overflow vertically", valueLayout.didOverflowHeight)
                assertEquals("${case.name}: '$value' stays on one line", 1, valueLayout.lineCount)
                assertTrue(
                    "${case.name}: '$value' (${valueNode.boundsInRoot}) sits strictly above '$label' (${labelNode.boundsInRoot})",
                    valueNode.boundsInRoot.bottom <= labelNode.boundsInRoot.top + 0.5f,
                )
                assertTrue(
                    "${case.name}: '$label' (${labelNode.boundsInRoot}) stays inside tile (${tile.boundsInRoot})",
                    labelNode.boundsInRoot.bottom <= tile.boundsInRoot.bottom + 0.5f,
                )
                assertTrue(
                    "${case.name}: tile (${tile.boundsInRoot}) fits inside ${case.widthDp}dp ($maxRightPx px)",
                    tile.boundsInRoot.right <= maxRightPx,
                )
            }
            controller.pause().stop().destroy()
            frames(100)
        }
    }

    @Test
    fun legacyFourFigureGridKeepsFixed28spEllipsisAndUnequalHeightsFor32000AtLargeType() {
        // 544 dp total width - 32 dp page padding = 512 dp usable width -> 4 cards x 119 dp (89 dp inner width).
        val legacyFigures = listOf(
            "32,000" to "minutes listened",
            "32,000" to "song starts",
            "4,500" to "different songs",
            "800" to "artists",
        )
        RuntimeEnvironment.setQualifiers("w544dp-h360dp-mdpi")
        RuntimeEnvironment.setFontScale(1.3f)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                Box(Modifier.width(544.dp).height(360.dp).background(Theme.colors.base)) {
                    Figures(legacyFigures, legacy = true)
                }
            }
        }
        frames(500)
        val owner = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner
        val unmerged = nodes(owner.unmergedRootSemanticsNode)
        val merged = nodes(owner.rootSemanticsNode)
        val tiles = merged.filter { node ->
            val text = words(node)
            legacyFigures.any { (v, l) -> v in text && l in text }
        }
        assertEquals("all 4 legacy tiles rendered", 4, tiles.size)
        assertEquals("4 legacy tiles sit on one row at 512 dp usable width", 4, tiles.map { it.boundsInRoot.left.toInt() }.distinct().size)

        // Fixed 28 sp value with ellipsis on the old page (no auto-size shrinking).
        val cappedNodes = unmerged.filter { words(it) == "32,000" }
        assertEquals(2, cappedNodes.size)
        for (node in cappedNodes) {
            val layout = textLayout(node)
            assertEquals("legacy value keeps fixed 28 sp without auto-sizing", 28.sp, layout.layoutInput.style.fontSize)
            assertTrue("legacy '32,000' ellipsizes at 28 sp / 1.3x in 89 dp inner width", layout.isLineEllipsized(0))
        }

        // No equalised row heights on the old page: a wrapped 2-line label does not grow its 1-line neighbour.
        val minutesTile = tiles.first { "minutes listened" in words(it) }
        val artistsTile = tiles.first { "artists" in words(it) }
        assertTrue(
            "wrapped 'minutes listened' tile (${minutesTile.boundsInRoot.height}) stays taller than 1-line 'artists' tile (${artistsTile.boundsInRoot.height})",
            minutesTile.boundsInRoot.height > artistsTile.boundsInRoot.height + 1f,
        )
    }

    @Test
    fun firstSongRunsKeepTimePaintedInsideBoundsAcrossAllCasesAt360dpAndLargeType() {
        data class Case(
            val name: String,
            val runs: FirstSongRuns,
            val expectTitleShortened: Boolean,
        )
        val longTitle = "An Unusually Long Symphonic Movement Title in D Minor (Live at the Harbour Hall) Extended Opus 99"
        val longArtist = " by The Maritime Philharmonic Chamber Orchestra Featuring Special Guest Soloists and Choir"
        val cases = listOf(
            Case(
                name = "long-title",
                runs = runsOf("First song today: ", longTitle, " by Juniper Static", ", 7:42 am"),
                expectTitleShortened = true,
            ),
            Case(
                name = "long-artist",
                runs = runsOf("First song today: ", "Glass Lantern", longArtist, ", 7:42 am"),
                expectTitleShortened = false,
            ),
            Case(
                name = "long-title-and-long-artist",
                runs = runsOf("First song today: ", longTitle, longArtist, ", 7:42 am"),
                expectTitleShortened = true,
            ),
            Case(
                name = "no-artist",
                runs = runsOf("First song today: ", "Glass Lantern", null, ", 7:42 am"),
                expectTitleShortened = false,
            ),
            Case(
                name = "about-time",
                runs = runsOf("First song today: ", longTitle, " by Juniper Static", ", about 7:42 am"),
                expectTitleShortened = true,
            ),
            Case(
                name = "all-time-long-date",
                runs = runsOf("First song recorded: ", longTitle, longArtist, ", Sat 19 Dec 2026, 9:16 am"),
                expectTitleShortened = true,
            ),
        )
        for (fontScale in listOf(1.0f, 1.3f)) {
            RuntimeEnvironment.setQualifiers("w360dp-h800dp-mdpi")
            RuntimeEnvironment.setFontScale(fontScale)
            for (case in cases) {
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                controllers += controller
                controller.get().setContent {
                    NexusTheme(THEMES[0]) {
                        Box(Modifier.width(360.dp).height(800.dp).background(Theme.colors.base)) {
                            FirstSongLine(case.runs)
                        }
                    }
                }
                frames(300)
                val density = controller.get().resources.displayMetrics.density
                val tag = "${case.name}@${fontScale}x"
                val textNode = assertTimePaintedInsideBounds(tag, controller.get(), case.runs, 360f * density, 800f * density)
                val rendered = words(textNode)
                if (case.expectTitleShortened && fontScale >= 1.3f) {
                    assertTrue("$tag: long title should be shortened with ellipsis in '$rendered'", "\u2026" in rendered)
                    assertFalse("$tag: full long title should not remain unshortened", case.runs.title in rendered)
                }
                if (!case.expectTitleShortened) {
                    assertTrue("$tag: short title kept whole in '$rendered'", case.runs.title in rendered)
                }
                if (case.runs.artist == null) {
                    assertFalse("$tag: no-artist case must not insert ' by '", " by " in rendered)
                } else {
                    assertTrue("$tag: artist run must stay whole in '$rendered'", case.runs.artist in rendered)
                }
                controller.pause().stop().destroy()
                frames(100)
            }
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun firstSongLineRendersUnderSixTilesPerPeriodAndShowsLookbackAbout() {
        val saveShots = System.getenv("NEXUS_SHOTS") == "1"
        val out = File("build/shots/phone-s5").apply { if (saveShots) mkdirs() }
        val (ui, route) = signedIn()
        val longToday = runsOf(
            "First song today: ",
            "An Unusually Long Symphonic Movement Title in D Minor (Live at the Harbour Hall) Extended Opus 99",
            " by The Maritime Chamber Orchestra",
            ", 7:42 am",
        )
        val monthRuns = runsOf(
            "First song this month: ",
            "Harbour Fog",
            " by Juniper Static",
            ", Tue 1 Dec, 8:05 am",
        )
        val allTimeRuns = runsOf(
            "First song recorded: ",
            "Glass Lantern",
            " by Juniper Static",
            ", Sat 19 Dec 2026, 9:16 am",
        )
        val views = mapOf(
            0 to sampleLookbackView(period = 0, firstSong = longToday),
            1 to sampleLookbackView(period = 1, firstSong = null),
            2 to sampleLookbackView(period = 2, firstSong = monthRuns),
            StatsWords.all to sampleLookbackView(period = StatsWords.all, firstSong = allTimeRuns),
        )
        fun saveTapShot(activity: ComponentActivity, name: String) {
            if (!saveShots) return
            val view = activity.window.decorView
            val cropH = minOf(view.height, (800f * activity.resources.displayMetrics.density).toInt())
            val full = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(full))
            val cropped = Bitmap.createBitmap(full, 0, 0, view.width, cropH)
            File(out, "$name.png").outputStream().use { cropped.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        fun waitLaidOut(activity: ComponentActivity, runs: FirstSongRuns): List<SemanticsNode> = found(
            "laid-out first-song '${runs.leadIn}'",
            diag = { seenWords(activity) },
        ) {
            settle(activity, 100)
            val owner = composeRoot(activity.window.decorView)?.semanticsOwner ?: return@found null
            val merged = nodes(owner.rootSemanticsNode)
            if (merged.none { descriptions(it) == runs.sentence }) return@found null
            val unmerged = nodes(owner.unmergedRootSemanticsNode)
            val laidOut = unmerged.any { node ->
                val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: return@any false
                if (runs.leadIn !in words(node)) return@any false
                val results = mutableListOf<TextLayoutResult>()
                action.invoke(results)
                results.isNotEmpty()
            }
            merged.takeIf { laidOut }
        }

        for (fontScale in listOf(1.0f, 1.3f)) {
            val scaleTag = if (fontScale == 1.0f) "1.0x" else "1.3x"
            RuntimeEnvironment.setFontScale(fontScale)
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controllers += controller
            controller.get().setContent {
                NexusTheme(THEMES[0]) {
                    CompositionLocalProvider(LocalUi provides ui) {
                        Box(Modifier.width(360.dp).height(2400.dp).background(Theme.colors.base)) {
                            StatsPage(route, viewOverride = { views[it] })
                        }
                    }
                }
            }
            val density = controller.get().resources.displayMetrics.density

            // 1. Opened on Today.
            val todayNodes = waitLaidOut(controller.get(), longToday)
            val renderedToday = assertTimePaintedInsideBounds("tap-today@$scaleTag", controller.get(), longToday, 360f * density, 2400f * density)
            assertTrue("Today block below 6 tiles", renderedToday.boundsInRoot.top >= todayNodes.first { "3" in words(it) && "playlists" in words(it) }.boundsInRoot.bottom)
            assertTrue("Today block above Top artists", renderedToday.boundsInRoot.bottom <= todayNodes.first { words(it) == StatsWords.groups[1] }.boundsInRoot.top + 0.5f)
            assertTrue("Today About carries 30-second sentence", todayNodes.any { LOOKBACK_ABOUT in words(it) })
            saveTapShot(controller.get(), "tap-01-today-$scaleTag")

            // 2. Tap All time.
            todayNodes.first { words(it) == StatsWords.periods[StatsWords.all] }.config[SemanticsActions.OnClick].action!!.invoke()
            val allTimeNodes = waitLaidOut(controller.get(), allTimeRuns)
            assertTrue("All time filter chip 'Everything' appeared after tap", allTimeNodes.any { words(it) == "Everything" })
            assertFalse("no stale Today line after tapping All time", allTimeNodes.any { "First song today:" in descriptions(it) })
            val renderedAllTime = assertTimePaintedInsideBounds("tap-alltime@$scaleTag", controller.get(), allTimeRuns, 360f * density, 2400f * density)
            assertTrue("All time block below 6 tiles", renderedAllTime.boundsInRoot.top >= allTimeNodes.first { "3" in words(it) && "playlists" in words(it) }.boundsInRoot.bottom)
            assertTrue("All time block above Top artists", renderedAllTime.boundsInRoot.bottom <= allTimeNodes.first { words(it) == StatsWords.groups[1] }.boundsInRoot.top + 0.5f)
            assertTrue("All time About carries 30-second sentence", allTimeNodes.any { LOOKBACK_ABOUT in words(it) })
            saveTapShot(controller.get(), "tap-02-alltime-$scaleTag")

            // 3. Tap This week (firstSong = null).
            allTimeNodes.first { words(it) == StatsWords.periods[1] }.config[SemanticsActions.OnClick].action!!.invoke()
            val weekNodes = found("This week with no first-song block", diag = { seenWords(controller.get()) }) {
                settle(controller.get(), 100)
                val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
                val list = nodes(root)
                list.takeIf { it.none { n -> "First song" in descriptions(n) || "First song" in words(n) } && it.none { n -> words(n) == "Everything" } }
            }
            assertTrue("This week About still carries 30-second sentence when no song qualifies", weekNodes.any { LOOKBACK_ABOUT in words(it) })
            saveTapShot(controller.get(), "tap-03-week-$scaleTag")

            // 4. Tap This month.
            weekNodes.first { words(it) == StatsWords.periods[2] }.config[SemanticsActions.OnClick].action!!.invoke()
            val monthNodes = waitLaidOut(controller.get(), monthRuns)
            val renderedMonth = assertTimePaintedInsideBounds("tap-month@$scaleTag", controller.get(), monthRuns, 360f * density, 2400f * density)
            assertTrue("This month block below 6 tiles", renderedMonth.boundsInRoot.top >= monthNodes.first { "3" in words(it) && "playlists" in words(it) }.boundsInRoot.bottom)
            assertTrue("This month block above Top artists", renderedMonth.boundsInRoot.bottom <= monthNodes.first { words(it) == StatsWords.groups[1] }.boundsInRoot.top + 0.5f)
            assertTrue("This month About carries 30-second sentence", monthNodes.any { LOOKBACK_ABOUT in words(it) })
            saveTapShot(controller.get(), "tap-04-month-$scaleTag")

            // 5. Tap back to Today.
            monthNodes.first { words(it) == StatsWords.periods[0] }.config[SemanticsActions.OnClick].action!!.invoke()
            val backNodes = waitLaidOut(controller.get(), longToday)
            assertFalse("no stale This month line after tapping back to Today", backNodes.any { "First song this month:" in descriptions(it) })
            assertTimePaintedInsideBounds("tap-back-today@$scaleTag", controller.get(), longToday, 360f * density, 2400f * density)
            saveTapShot(controller.get(), "tap-05-back-today-$scaleTag")

            controller.pause().stop().destroy()
            frames(100)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun lookbackPageMatchesByIdShowsFinalNamesCoreAboutAndFollowsViewSectionOrder() {
        val (ui, route) = signedIn()
        val livePlaylists = mapOf(
            "pl-live" to Playlist(id = "pl-live", name = "Renamed Live Playlist", songCount = 5, duration = 600),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(360.dp).height(2400.dp)) {
                        StatsPage(
                            route,
                            viewOverride = { sampleLookbackView(period = it) },
                            playlistsOverride = livePlaylists,
                        )
                    }
                }
            }
        }
        val all = found(
            "look-back page with ID-matched Pine, Copper Rooms, Renamed Live Playlist, and look-back About",
            diag = { seenWords(controller.get()) },
        ) {
            frames(100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            val pine = list.firstOrNull { "Pine" in words(it) && "1 start" in words(it) }
            val pineClickable = pine?.config?.getOrNull(SemanticsActions.OnClick) != null
            val copper = list.firstOrNull { "Copper Rooms" in words(it) && "2 starts • Marrow Lane Ensemble" in words(it) }
            val copperClickable = copper?.config?.getOrNull(SemanticsActions.OnClick) != null
            list.takeIf { pineClickable && copperClickable && it.any { n -> "Renamed Live Playlist" in words(n) } }
        }

        // Six figure tiles present.
        for ((value, label) in sampleLookbackView().figures) {
            assertTrue("figure tile '$value $label' visible", all.any { value in words(it) && label in words(it) })
        }
        // First-song runs painted cleanly and accessible via TalkBack sentence.
        val expectedRuns = checkNotNull(sampleLookbackView().firstSong)
        val density = controller.get().resources.displayMetrics.density
        assertTimePaintedInsideBounds("full-page-today", controller.get(), expectedRuns, 360f * density, 2400f * density)

        // Look-back About carries core's extra 30-second explanation sentence.
        assertTrue("look-back About shows core 30-second sentence", all.any { LOOKBACK_ABOUT in words(it) })

        // Artist "Pine" matched by credit ID opens art-pine (not art-pine-2).
        val pine = all.first { "Pine" in words(it) && "1 start" in words(it) }
        pine.config[SemanticsActions.OnClick].action!!.invoke()
        val openedArtist = ui.navigator.visible.last().route as? Route.Artist
        assertEquals("art-pine", openedArtist?.id)
        ui.navigator.backPressed()

        // Album "Copper Rooms" matched by album ID opens alb-copper.
        val copper = all.first { "Copper Rooms" in words(it) && "2 starts • Marrow Lane Ensemble" in words(it) }
        copper.config[SemanticsActions.OnClick].action!!.invoke()
        val openedAlbum = ui.navigator.visible.last().route as? Route.Album
        assertEquals("alb-copper", openedAlbum?.id)
        ui.navigator.backPressed()

        // Playlists: final titles from view shown verbatim; live playlist opens, deleted/unnamed stay inert.
        val liveCard = all.first { "Renamed Live Playlist" in words(it) }
        val copiedCard = all.first { "Night Drive" in words(it) }
        val unnamedCard = all.first { StatsWords["unnamed_playlist"] in words(it) }
        assertNotNull("live playlist is clickable", liveCard.config.getOrNull(SemanticsActions.OnClick))
        assertNull("deleted playlist with copied name is inert", copiedCard.config.getOrNull(SemanticsActions.OnClick))
        assertNull("deleted playlist with blank name is inert", unnamedCard.config.getOrNull(SemanticsActions.OnClick))
        liveCard.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals("pl-live", (ui.navigator.visible.last().route as? Route.Playlist)?.id)

        // Exact section order from view: Top artists -> Top songs -> Top albums -> Top playlists -> Top genres -> About.
        val topArtists = all.first { words(it) == StatsWords.groups[1] }
        val topSongs = all.first { words(it) == StatsWords.groups[0] }
        val topAlbums = all.first { words(it) == StatsWords.groups[2] }
        val topPlaylists = all.first { words(it) == StatsWords.groups[3] }
        val topGenres = all.first { words(it) == StatsWords["top_genres"] }
        val about = all.first { words(it) == "About" }
        assertTrue(topArtists.boundsInRoot.top < topSongs.boundsInRoot.top)
        assertTrue(topSongs.boundsInRoot.top < topAlbums.boundsInRoot.top)
        assertTrue(topAlbums.boundsInRoot.top < topPlaylists.boundsInRoot.top)
        assertTrue(topPlaylists.boundsInRoot.top < topGenres.boundsInRoot.top)
        assertTrue(topGenres.boundsInRoot.top < about.boundsInRoot.top)
    }

    @Test
    @Config(qualifiers = "w360dp-h2000dp-mdpi")
    fun noCapabilityOverviewPageIsCompletelyUnchanged() {
        val (ui, route) = signedIn(overview = sampleLegacyOverview())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(360.dp).height(2000.dp)) {
                        StatsPage(route)
                    }
                }
            }
        }
        // Prove the layout diagnosis directly: wait for the ready view to publish to state BEFORE
        // the first measureAndLayoutForTest(), assert status/period/starts/figure count, then
        // run settle() (measureAndLayoutForTest) on the same root and verify semantics.
        val published = found("ready legacy overview state published before measure") {
            frames(100)
            ui.graph.nexus!!.listening.state.value.takeIf { it.status == "ready" && it.view != null }
        }
        assertEquals("ready", published.status)
        assertEquals(0, published.period)
        assertEquals(12L, published.view!!.starts)
        assertEquals(4, published.view!!.figures.size)

        val all = found(
            "legacy overview page with 'minutes listened' and 'About'",
            diag = { seenWords(controller.get()) },
        ) {
            settle(controller.get(), 100)
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> "minutes listened" in words(n) } && it.any { n -> words(n) == "About" } }
        }
        val topArtists = all.first { words(it) == StatsWords.groups[1] }
        val aboveShelves = all.filter { it.boundsInRoot.bottom <= topArtists.boundsInRoot.top + 1f }

        // Exactly 4 legacy figures: no albums/playlists figure tiles above Top artists, no first-song block, partial notice stays above figures.
        assertTrue(aboveShelves.any { "45" in words(it) && "minutes listened" in words(it) })
        assertTrue(aboveShelves.any { "12" in words(it) && "song starts" in words(it) })
        assertTrue(aboveShelves.any { "2" in words(it) && "different songs" in words(it) })
        assertTrue(aboveShelves.any { "2" in words(it) && "artists" in words(it) })
        assertFalse("legacy page has no albums figure tile", aboveShelves.any { "albums" in words(it) })
        assertFalse("legacy page has no playlists figure tile", aboveShelves.any { "playlists" in words(it) })
        assertFalse("legacy page has no first-song block", all.any { "First song" in words(it) || "First song" in descriptions(it) })
        assertTrue("partial notice shown on legacy overview", aboveShelves.any { "Showing the latest 32,000 song starts" in words(it) })

        // Old-server About keeps today's constant untouched (no 30-second sentence).
        assertTrue("legacy About uses StatsWords['about']", all.any { StatsWords["about"] in words(it) })
        assertFalse("legacy About must not add 30-second sentence", all.any { "30 seconds" in words(it) })

        // Duplicate artist "Pine" with blank key stays inert on legacy overview.
        val pine = all.first { "Pine" in words(it) && "5 starts" in words(it) }
        assertNull("ambiguous legacy artist stays inert", pine.config.getOrNull(SemanticsActions.OnClick))
    }

    @Test
    fun stage1ScreenshotsAtThreeSizesAndLegacy() {
        val saveShots = System.getenv("NEXUS_SHOTS") == "1"
        val out = File("build/shots/phone-s5").apply { if (saveShots) mkdirs() }
        val (ui, _) = signedIn(overview = sampleLegacyOverview())
        val livePlaylists = mapOf(
            "pl-live" to Playlist(id = "pl-live", name = "Renamed Live Playlist", songCount = 5, duration = 600),
        )
        val longRuns = runsOf(
            "First song today: ",
            "An Unusually Long Symphonic Movement Title in D Minor (Live at the Harbour Hall) Extended Opus 99",
            " by The Maritime Chamber Orchestra",
            ", 7:42 am",
        )
        val bigFigures = listOf(
            "12,345" to "hours listened",
            "109,500" to "song starts",
            "48,920" to "different songs",
            "9,876" to "artists",
            "5,432" to "albums",
            "321" to "playlists",
        )

        data class Shot(
            val name: String,
            val qualifiers: String,
            val fontScale: Float,
            val period: Int,
            val view: StatsView?,
            val expectText: String,
        )
        val shots = listOf(
            Shot("01-lookback-today-360dp", "w360dp-h800dp-xhdpi", 1.0f, 0, sampleLookbackView(period = 0), "First song today:"),
            Shot("02-lookback-today-360dp-1.3x", "w360dp-h800dp-xhdpi", 1.3f, 0, sampleLookbackView(period = 0, firstSong = longRuns, figures = bigFigures), "First song today:"),
            Shot("03-lookback-today-landscape-640x360dp", "w640dp-h360dp-xhdpi", 1.0f, 0, sampleLookbackView(period = 0), "First song today:"),
            Shot("04-lookback-alltime-360dp", "w360dp-h800dp-xhdpi", 1.0f, StatsWords.all, sampleLookbackView(period = StatsWords.all), "First song recorded:"),
            Shot("05-lookback-shelves-360dp", "w360dp-h1900dp-xhdpi", 1.0f, 0, sampleLookbackView(period = 0), LOOKBACK_ABOUT),
            Shot("06-legacy-no-capability-360dp", "w360dp-h800dp-xhdpi", 1.0f, 0, null, "Showing the latest 32,000 song starts"),
        )
        for (shot in shots) {
            RuntimeEnvironment.setQualifiers(shot.qualifiers)
            RuntimeEnvironment.setFontScale(shot.fontScale)
            ui.navigator.open(Route.Stats(period = shot.period))
            val r = ui.navigator.visible.last().route as Route.Stats
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controllers += controller
            controller.get().setContent {
                CompositionLocalProvider(LocalInspectionMode provides true, LocalUi provides ui) {
                    NexusTheme(THEMES[0]) {
                        Box(Modifier.fillMaxSize().background(Theme.colors.base)) {
                            StatsPage(
                                r,
                                viewOverride = shot.view?.let { v -> { v } },
                                playlistsOverride = livePlaylists,
                            )
                        }
                    }
                }
            }
            found(
                "shot ${shot.name} containing '${shot.expectText}'",
                diag = { seenWords(controller.get()) },
            ) {
                settle(controller.get(), 150)
                val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
                nodes(root).takeIf { list -> list.any { shot.expectText in words(it) || shot.expectText in descriptions(it) } }
            }
            val runs = shot.view?.firstSong
            if (runs != null) {
                val view = controller.get().window.decorView
                assertTimePaintedInsideBounds(shot.name, controller.get(), runs, view.width.toFloat(), view.height.toFloat())
            }
            if (saveShots) {
                val view = controller.get().window.decorView
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                File(out, "${shot.name}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            controller.pause().stop().destroy()
            frames(100)
            ui.navigator.backPressed()
        }
    }

    /**
     * R-PS5 §7 weakest-test upgrade:
     * - Reversed section order proves Kotlin renders sections in core's order (never hardcoded).
     * - Remapped `openId != key` opens the resolved library ID while keeping stable rank key.
     * - Deleted playlist (`openId = null` with copied name) stays inert; live playlist shows live
     *   name and opens live ID; second duplicate artist/album (`openId = null`) stays inert.
     */
    @Test
    @Config(qualifiers = "w360dp-h2200dp-mdpi")
    fun rendersCoreSectionOrderEvenWhenReversedAndResolvesOpenIdSeparatelyFromKey() {
        val (ui, route) = signedIn(overview = sampleLegacyOverview())
        val livePlaylists = mapOf(
            "pl-live" to Playlist(id = "pl-live", name = "Live Renamed Playlist", songCount = 5, duration = 600),
        )
        val reversedView = StatsView(
            starts = 14,
            firstMs = 1_796_074_920_000L,
            figures = listOf(
                "1.4" to "hours listened",
                "14" to "song starts",
                "9" to "different songs",
                "4" to "artists",
                "3" to "albums",
                "2" to "playlists",
            ),
            firstSong = runsOf("First song today: ", "Harbour Fog", " by Juniper Static", ", 7:42 am"),
            about = LOOKBACK_ABOUT,
            sections = listOf(
                // Deliberately reversed order: Genres -> Playlists -> Albums -> Songs -> Artists.
                StatsSection.Shelf(
                    id = "genres",
                    title = StatsWords["top_genres"],
                    kind = CardKind.GENRE,
                    rows = listOf(StatsView.Rank(key = "", openId = "Chamber Pop", name = "Chamber Pop", subtitle = "8 starts", starts = "8 starts")),
                ),
                StatsSection.Shelf(
                    id = "playlists",
                    title = StatsWords.groups[3],
                    kind = CardKind.PLAYLIST,
                    rows = listOf(
                        StatsView.Rank(key = "pl-live", openId = "pl-live", name = "Live Renamed Playlist", subtitle = "6 starts", starts = "6 starts"),
                        StatsView.Rank(key = "pl-deleted", openId = null, name = "Copied Gone Playlist", subtitle = "2 starts", starts = "2 starts"),
                    ),
                ),
                StatsSection.Shelf(
                    id = "albums",
                    title = StatsWords.groups[2],
                    kind = CardKind.ALBUM,
                    rows = listOf(
                        // Stale recorded key remapped by core to resolved openId "alb-copper"!
                        StatsView.Rank(key = "alb-stale-key", openId = "alb-copper", name = "Copper Rooms", subtitle = "4 starts • Marrow Lane Ensemble", starts = "4 starts", detail = "Marrow Lane Ensemble"),
                    ),
                ),
                StatsSection.Songs(
                    id = "songs",
                    title = StatsWords.groups[0],
                    rows = listOf(
                        StatsView.Rank(key = "song-1", openId = "song-1", name = "Harbour Fog", subtitle = "Juniper Static • Glasswork", starts = "5 starts"),
                    ),
                ),
                StatsSection.Shelf(
                    id = "artists",
                    title = StatsWords.groups[1],
                    kind = CardKind.ARTIST,
                    rows = listOf(
                        // Stale recorded key remapped by core to resolved openId "art-juniper"!
                        StatsView.Rank(key = "art-stale-key", openId = "art-juniper", name = "Juniper Static", subtitle = "7 starts", starts = "7 starts"),
                        // Ambiguous duplicate artist (second Pine -> openId = null -> must stay inert!).
                        StatsView.Rank(key = "art-pine-2", openId = null, name = "Pine", subtitle = "3 starts", starts = "3 starts"),
                    ),
                ),
            ),
            legacyOverview = false,
        )

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(360.dp).height(2200.dp)) {
                        StatsPage(route, viewOverride = { reversedView }, playlistsOverride = livePlaylists)
                    }
                }
            }
        }
        val all = found("reversed sections and remapped openIds rendered") {
            settle(controller.get())
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> words(n) == StatsWords.groups[1] } && it.any { n -> "Live Renamed Playlist" in words(n) } }
        }

        // Verify exact reversed section order from view.
        val genres = all.first { words(it) == StatsWords["top_genres"] }
        val playlists = all.first { words(it) == StatsWords.groups[3] }
        val albums = all.first { words(it) == StatsWords.groups[2] }
        val songs = all.first { words(it) == StatsWords.groups[0] }
        val artists = all.first { words(it) == StatsWords.groups[1] }
        assertTrue("Genres before Playlists", genres.boundsInRoot.top < playlists.boundsInRoot.top)
        assertTrue("Playlists before Albums", playlists.boundsInRoot.top < albums.boundsInRoot.top)
        assertTrue("Albums before Songs", albums.boundsInRoot.top < songs.boundsInRoot.top)
        assertTrue("Songs before Artists", songs.boundsInRoot.top < artists.boundsInRoot.top)

        // Remapped artist (key="art-stale-key", openId="art-juniper") MUST open "art-juniper"!
        val juniper = all.first { "Juniper Static" in words(it) && "7 starts" in words(it) }
        assertNotNull("remapped artist is clickable via openId", juniper.config.getOrNull(SemanticsActions.OnClick))
        juniper.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals("art-juniper", (ui.navigator.visible.last().route as? Route.Artist)?.id)
        ui.navigator.backPressed()

        // Remapped album (key="alb-stale-key", openId="alb-copper") MUST open "alb-copper"!
        val copper = all.first { "Copper Rooms" in words(it) && "4 starts • Marrow Lane Ensemble" in words(it) }
        assertNotNull("remapped album is clickable via openId", copper.config.getOrNull(SemanticsActions.OnClick))
        copper.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals("alb-copper", (ui.navigator.visible.last().route as? Route.Album)?.id)
        ui.navigator.backPressed()

        // Duplicate artist with openId=null stays inert even though its key matches an existing artist in library!
        val pine = all.first { "Pine" in words(it) && "3 starts" in words(it) }
        assertNull("artist with null openId stays inert", pine.config.getOrNull(SemanticsActions.OnClick))

        // Deleted playlist shows copied title and stays inert; live playlist shows live title and opens pl-live.
        val deletedPl = all.first { "Copied Gone Playlist" in words(it) }
        assertNull("deleted playlist with null openId stays inert", deletedPl.config.getOrNull(SemanticsActions.OnClick))
        val livePl = all.first { "Live Renamed Playlist" in words(it) }
        livePl.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals("pl-live", (ui.navigator.visible.last().route as? Route.Playlist)?.id)
    }

    /**
     * R-PS5 §7 weakest-test upgrade: distinct per-chip figures across
     * `Today -> All time -> This week -> This month -> Today` so tapping proves real value swaps.
     */
    @Test
    @Config(qualifiers = "w360dp-h1200dp-mdpi")
    fun tappingEachPeriodChipReplacesFiguresWithDistinctPerChipValues() {
        val (ui, route) = signedIn(overview = sampleLegacyOverview())
        fun viewFor(period: Int, minutes: String, starts: String, lead: String) = sampleLookbackView(
            period = period,
            firstSong = runsOf(lead, "Song $period", " by Artist $period", ", 8:0$period am"),
            figures = listOf(
                minutes to "minutes listened",
                starts to "song starts",
                "${period + 2}" to "different songs",
                "${period + 1}" to "artists",
                "${period + 1}" to "albums",
                "1" to "playlist",
            ),
        )
        val views = mapOf(
            0 to viewFor(0, "11", "101", "First song today: "),
            1 to viewFor(1, "22", "202", "First song this week: "),
            2 to viewFor(2, "33", "303", "First song this month: "),
            StatsWords.all to viewFor(StatsWords.all, "44", "404", "First song recorded: "),
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalUi provides ui) {
                    Box(Modifier.width(360.dp).height(1200.dp)) {
                        StatsPage(route, viewOverride = { p -> views[p] ?: views.getValue(0) })
                    }
                }
            }
        }
        fun settleWith(expectedStarts: String): List<SemanticsNode> = found("starts '$expectedStarts'") {
            settle(controller.get())
            val root = composeRoot(controller.get().window.decorView)?.semanticsOwner?.rootSemanticsNode ?: return@found null
            val list = nodes(root)
            list.takeIf { it.any { n -> expectedStarts in words(n) && "song starts" in words(n) } }
        }
        val n0 = settleWith("101")
        assertFalse(n0.any { "404" in words(it) })
        n0.first { words(it) == StatsWords.periods[StatsWords.all] }.config[SemanticsActions.OnClick].action!!.invoke()
        val nAll = settleWith("404")
        assertFalse(nAll.any { "101" in words(it) })
        nAll.first { words(it) == StatsWords.periods[1] }.config[SemanticsActions.OnClick].action!!.invoke()
        val nWeek = settleWith("202")
        assertFalse(nWeek.any { "404" in words(it) })
        nWeek.first { words(it) == StatsWords.periods[2] }.config[SemanticsActions.OnClick].action!!.invoke()
        val nMonth = settleWith("303")
        assertFalse(nMonth.any { "202" in words(it) })
        nMonth.first { words(it) == StatsWords.periods[0] }.config[SemanticsActions.OnClick].action!!.invoke()
        val nBack = settleWith("101")
        assertFalse(nBack.any { "303" in words(it) })
    }

    private inner class HabitPage(initial: StatsView?, requests: MutableList<String>? = null) {
        val model = mutableStateOf(initial)
        val width = mutableStateOf(360)
        val height = mutableStateOf(2200)
        private val signed = signedIn(statsRequests = requests)
        private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        private val activity = controller.get()
        val listening = signed.first.graph.nexus!!.listening

        init {
            controllers += controller
            activity.setContent {
                NexusTheme(THEMES[0]) {
                    CompositionLocalProvider(LocalUi provides signed.first) {
                        Box(Modifier.width(width.value.dp).height(height.value.dp)) {
                            val shown = model.value
                            StatsPage(signed.second, viewOverride = shown?.let { fixed -> { _: Int -> fixed } },
                                playlistsOverride = emptyMap())
                        }
                    }
                }
            }
        }

        fun all(): List<SemanticsNode> {
            settle(activity, 200)
            return nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
        }

        fun named(label: String) = all().first { words(it) == label }

        fun select(chart: HabitChart, index: Int) {
            val row = all().single { n ->
                n.config.contains(SemanticsActions.ScrollToIndex) &&
                    n.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    nodes(n).any { words(it) == chart.bars.first().text }
            }
            assertTrue(row.config[SemanticsActions.ScrollToIndex].action!!.invoke(index))
        }

        fun selected(chart: HabitChart, index: Int) = all().any {
            words(it) == chart.bars[index].text && it.config.getOrNull(SemanticsProperties.Selected) == true
        }

        fun scrollTo(index: Int) {
            val list = all().single { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
            assertTrue(list.config[SemanticsActions.ScrollToIndex].action!!.invoke(index))
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun chartOrderFollowsCoreWithOrWithoutFirstSongAndFallback() {
        val hour = HabitFixtures.hourChart()
        val partial = sampleLookbackView(firstSong = null).copy(habits = listOf(hour))
        val page = HabitPage(partial)
        val initial = page.all()
        val bottom = initial.first { "3" in words(it) && "playlists" in words(it) }.boundsInRoot.bottom
        // RED checkpoint line 1345 hour after figures
        assertTrue("hour after figures", initial.any { words(it) == hour.title && it.boundsInRoot.top >= bottom })
        val charts = listOf(HabitFixtures.thisMonthDayChart, hour, HabitFixtures.weekdayChart())
        val complete = sampleLookbackView().copy(habits = charts, habitsNote = HabitFixtures.BOTH_NOTES)
        page.model.value = complete
        val first = page.all().first { descriptions(it) == complete.firstSong!!.sentence }
        val order = listOf(first) + (charts.map { it.title } + HabitFixtures.BOTH_NOTES + StatsWords.groups[1]).map(page::named)
        assertTrue(order.zipWithNext().all { (a, b) -> a.boundsInRoot.bottom <= b.boundsInRoot.top + 1f })
        assertEquals(1, page.all().count { words(it) == HabitFixtures.BOTH_NOTES })
        page.model.value = partial.copy(habits = listOf(HabitFixtures.weekCrossingNewYearChart, hour))
        assertEquals(listOf(charts.first().title, hour.title), page.all().map(::words).filter { it.startsWith("Song starts by") })
        page.model.value = StatsView.empty.copy(starts = 4, figures = partial.figures.take(4))
        assertFalse(page.all().any { words(it).startsWith("Song starts by") || words(it) == HabitFixtures.BOTH_NOTES })
    }

    @Test
    fun emptyWarningSurvivesWithoutFiguresOrCharts() {
        val view = StatsView.empty.copy(legacyOverview = false, empty = "Quiet week", habitsNote = HabitFixtures.UNREADABLE_NOTE)
        val page = HabitPage(view)
        val all = page.all()
        // RED checkpoint line 1365 warning once
        assertEquals("warning once", 1, all.count { words(it) == view.habitsNote })
        assertTrue(page.named(view.empty).boundsInRoot.bottom <= page.named(view.habitsNote).boundsInRoot.top)
        assertFalse(all.any { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" })
    }

    @Test
    @Config(qualifiers = "w640dp-h2400dp-mdpi")
    fun retainedReadingsSurviveLazyDisposalResizeAndLateSongButResetOnNewRead() {
        val april = HabitFixtures.aprilWithBothLinksChart
        val hour = HabitFixtures.hourChart()
        val weekday = HabitFixtures.weekdayChart()
        val partial = sampleLookbackView(firstSong = null).copy(habits = listOf(april, hour, weekday))
        val page = HabitPage(partial)
        // RED checkpoint line 1379 selected reading visible
        assertTrue("selected reading visible", page.selected(hour, 0))
        page.select(april, 3)
        page.select(hour, 7)
        page.select(weekday, 5)
        assertTrue(page.selected(hour, 7))
        page.height.value = 360
        page.width.value = 640
        page.scrollTo(8)
        assertFalse(page.all().any { words(it) == hour.title })
        page.model.value = partial.copy(firstSong = sampleLookbackView().firstSong)
        page.scrollTo(0)
        page.height.value = 2200
        page.width.value = 360
        assertTrue(page.selected(april, 3))
        assertTrue(page.selected(hour, 7))
        assertTrue(page.selected(weekday, 5))
        val march = HabitFixtures.quietMonthChart
        page.model.value = page.model.value!!.copy(habits = listOf(march, hour.copy(), weekday.copy()))
        assertTrue(page.selected(march, 0))
        assertTrue(page.selected(hour, 7))
        assertTrue(page.selected(weekday, 5))
        page.named(StatsWords.periods[2]).config[SemanticsActions.OnClick].action!!.invoke()
        assertTrue(page.selected(hour, 0))
        assertTrue(page.selected(weekday, 0))
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun monthNeverPostsWithRealQueueAndStandIn() {
        val requests = CopyOnWriteArrayList<String>()
        val page = HabitPage(null, requests)
        val shown = found("ready three-month read", diag = { requests.toString() }) {
            page.all()
            page.listening.state.value.takeIf { it.period == 4 && it.status == "ready" && it.view != null }
        }
        val charts = shown.view!!.habits
        val previous = charts.first().previous!!
        val button = page.all().firstOrNull { words(it) == previous.label }
        // RED checkpoint line 1418 previous month offered
        assertNotNull("previous month offered", button)
        val before = requests.toList()
        assertTrue(before.any { it.endsWith("/stats") } && before.any { it.endsWith("/lookback") })
        assertFalse(before.any { it.endsWith("/overview") })
        val tap = button!!.config[SemanticsActions.OnClick].action!!
        tap()
        tap()
        val turned = found("one local month turn") {
            page.all()
            page.listening.state.value.takeIf { it.browse == 1L }
        }
        assertEquals(shown.sequence, turned.sequence)
        assertEquals(shown.generation, turned.generation)
        val after = turned.view!!.habits
        assertEquals(charts.drop(1), after.drop(1))
        val quiet = after.first()
        assertNotEquals(charts.first().range, quiet.range)
        assertTrue(quiet.bars.all { it.height == 0 })
        page.named(quiet.next!!.label).config[SemanticsActions.OnClick].action!!.invoke()
        found("original month") {
            page.all()
            page.listening.state.value.takeIf { it.browse == 2L && it.view?.habits == charts }
        }
        assertEquals(before, requests.toList())
        // Replay the last visible action just after hide. Settling layout first would
        // detach the clickable and fail inside Compose before it can call our handler.
        val lastTap = page.named(previous.label).config[SemanticsActions.OnClick].action!!
        page.listening.hide()
        val hidden = page.listening.state.value
        assertNull(hidden.view)
        assertTrue(lastTap())
        assertFalse(page.all().any { words(it) == charts.first().title })
        assertEquals(hidden, page.listening.state.value)
        assertNull(page.listening.state.value.view)
        assertEquals(before, requests.toList())
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun disabledMonthLabelsMatchBothDirectionsFromCore() {
        val page = HabitPage(null, CopyOnWriteArrayList())
        val latest = found("last month from core") {
            page.all()
            page.listening.state.value.takeIf { it.period == 4 && it.status == "ready" }?.view?.habits?.firstOrNull()
        }
        val back = latest.previous!!
        page.named(back.label).config[SemanticsActions.OnClick].action!!.invoke()
        val earlier = found("previous month from core") {
            page.all()
            page.listening.state.value.takeIf { it.browse == 1L }?.view?.habits?.firstOrNull()
        }
        val forward = earlier.next!!
        // Start fresh at each boundary so neither missing label has been seen.
        val ends = HabitsView(habits = listOf(earlier.copy(previous = null), latest.copy(next = null)))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        val activity = controller.get()
        activity.setContent { NexusTheme(THEMES[0]) { HabitChartsSection(ends, onMonth = {}) } }
        settle(activity, 300)
        val root = checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode
        val labels = nodes(root).filter { it.config.contains(SemanticsProperties.Disabled) }.map(::words)
        assertEquals("both disabled labels match core", listOf(back.label, forward.label), labels)
    }

    @Test
    @Config(qualifiers = "w360dp-h2400dp-mdpi")
    fun newGenerationResetsHourOnTheSamePeriodWithRealQueue() {
        val page = HabitPage(null, CopyOnWriteArrayList())
        val listening = page.listening
        val shown = found("first three-month read") {
            page.all()
            listening.state.value.takeIf { it.period == 4 && it.status == "ready" && it.view != null }
        }
        val hour = shown.view!!.habits[1]
        page.select(hour, 7)
        assertTrue(page.selected(hour, 7))

        // Keep the chart composed. A frame with no data would forget the
        // selection even if the readings key omitted the new generation.
        listening.hide()
        assertNull(listening.state.value.view)
        listening.open(4)
        val reopened = found("new generation with the same hours") {
            listening.state.value.takeIf {
                it.generation != shown.generation && it.status == "ready" && it.view?.habits?.getOrNull(1) == hour
            }
        }
        assertEquals(shown.period, reopened.period)
        assertEquals(shown.scope, reopened.scope)
        assertTrue("new generation starts at hour zero", page.selected(hour, 0))
    }
}
