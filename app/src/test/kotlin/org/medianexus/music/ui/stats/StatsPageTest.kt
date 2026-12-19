package org.medianexus.music.ui.stats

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
import java.io.File
import java.time.Duration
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
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AccountListening
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.nexus.Listening
import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.PlayBegan
import org.medianexus.music.nexus.PlayOrigin
import org.medianexus.music.nexus.PlaySound
import org.medianexus.music.nexus.StatsCalendar
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.playback.PlayingFrom
import org.medianexus.music.store.SecretBox
import org.medianexus.music.store.SongTable
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.lists.GenrePage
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

    private fun <T : Any> found(what: String, seconds: Long = 15, look: () -> T?): T = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var got = look()
            while (got == null) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                delay(20)
                got = look()
            }
            got
        } ?: throw AssertionError("not found: $what")
    }

    private fun signedInWithStats(overview: ListeningOverview, words: String? = null): Pair<Ui, Route.Stats> {
        retire(app.graph)
        val graph = Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }

        standIn.answer = { request ->
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    val plain = standIn.feature("hello_recap")
                    val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
                    val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + JsonPrimitive("stats_overview"))))
                    MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
                }
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                "/nexus/api/events/stats" -> standIn.feature("stats")
                else -> standIn.there(request)
            }
        }
        graph.resumed.value = true
        standIn.account = 11
        standIn.signIn(app, "harbour", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus: Nexus = graph.nexus!!
        found("recording notice") { nexus.shown.value?.notice }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        val session = found("verified session") { nexus.appSession.value?.takeIf { it.verified && it.statsOverview } }

        // Seed the cached overview with a future change mark so the revision check keeps our fixture.
        @Suppress("UNCHECKED_CAST")
        val kept = AccountListening::class.java.getDeclaredField("kept").apply { isAccessible = true }
            .get(nexus.listening) as MutableStateFlow<Map<Int, AccountListening.Page>>
        kept.value = mapOf(
            0 to AccountListening.Page(
                scope = session.scope,
                period = 0,
                stats = overview,
                words = words,
                change = 999UL,
                span = StatsCalendar().span(0),
            ),
        )

        val account = found("account graph") { graph.accounts.state.value }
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
        return ui to route
    }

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

        val albumWithArtist = ListeningOverview.Rank("", "Harbour Lights", "Lantern Crew", "", "7 starts")
        val albumNoArtist = ListeningOverview.Rank("", "Harbour Lights", "", "", "7 starts")
        assertEquals("7 starts • Lantern Crew", statsAlbumSubtitle(albumWithArtist))
        assertEquals("7 starts", statsAlbumSubtitle(albumNoArtist))

        val scope = AppScope(buildJsonObject { put("backend", "aa"); put("account", 1); put("restore", 1); put("life", 1) })
        val pages = mapOf(0 to AccountListening.Page(scope, 0, sampleOverview()))
        assertEquals(1_700_000_000_000L, statsFirstMs(pages, scope, StatsWords.all, overview = null, online = true, capable = true, held = false))
        assertNull(statsFirstMs(pages, scope, StatsWords.all, overview = null, online = false, capable = true, held = false))

        assertEquals("Err", statsNotice("Err", sampleOverview()))
        assertEquals("Showing the latest 32,000 song starts in this period.", statsNotice(null, sampleOverview()))
        assertEquals("Err", statsNotice("Err", ListeningOverview.empty))
        assertEquals(StatsWords.empty(0), statsEmpty("Err", ListeningOverview.empty, 0))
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
        val all = found("stats page with matched library") {
            frames(100)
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
        val (ui, route) = signedInWithStats(sampleOverview(), words = StatsWords["unavailable"])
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
        frames(500)
        val root = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.rootSemanticsNode
        val all = nodes(root)
        val error = all.first { StatsWords["unavailable"] in words(it) }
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
            frames(100)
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
        frames(600)
        val root = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.rootSemanticsNode
        val all = nodes(root)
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
            frames(100)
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
            frames(100)
            val genreRoot = composeRoot(genreController.get().window.decorView)?.semanticsOwner?.rootSemanticsNode
                ?: return@found null
            val texts = nodes(genreRoot).map(::words)
            Unit.takeIf { texts.any { "Removed Genre" in it } && texts.any { "No albums are tagged with this genre." in it } }
        }
    }
}
