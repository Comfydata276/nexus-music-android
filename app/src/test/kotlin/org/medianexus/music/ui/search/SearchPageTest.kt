package org.medianexus.music.ui.search

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextRange
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.annotation.DelicateCoilApi
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.decode.DataSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.AccountGraph
import org.medianexus.music.AccountWiring
import org.medianexus.music.App
import org.medianexus.music.R
import org.medianexus.music.Reach
import org.medianexus.music.core.ArtistOffer
import org.medianexus.music.core.Offer
import org.medianexus.music.core.Outside
import org.medianexus.music.core.SongOffer
import org.medianexus.music.downloads.Active
import org.medianexus.music.downloads.DownloadsState
import org.medianexus.music.downloads.SongState
import org.medianexus.music.library.Search
import org.medianexus.music.library.SearchLimits
import org.medianexus.music.library.ServerSearch
import org.medianexus.music.net.Album
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Found
import org.medianexus.music.net.OfflineSwitch
import org.medianexus.music.net.Song
import org.medianexus.music.net.Subsonic
import org.medianexus.music.store.Account
import org.medianexus.music.store.AccountDirs
import org.medianexus.music.store.Settings
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.downloads.DownloadMarks
import org.medianexus.music.ui.parts.CoverArt
import org.medianexus.music.ui.requests.OutsideSearch
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h680dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(DelicateCoilApi::class)
class SearchPageTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val oldSong = Song(id = "a", title = "WWWWWWWWWWWW")
    private val newSong = Song(id = "b", title = "B")

    @Test
    fun likingASongRefreshesTheSameScrolledListInPlace() = withAccount { account ->
        screen(firstAnswer = tracks("a"), account = account) { window ->
            window.scrollBeyondFirstResults()
            val title = "a track 13"
            val position = window.scrollPosition()
            val before = checkNotNull(window.model.state.value.results)
            val more = app.getString(R.string.more_options_for, title)
            window.tap(checkNotNull(window.description(more)).boundsInRoot.center)
            val menu = checkNotNull(window.ui.menu)
            assertEquals(title, menu.song.title)
            // The song sheet's Like action acts on the song chosen from the row.
            account.likes.toggle(menu.song)
            window.ui.menu = null
            window.awaitReplacement(before)
            assertEquals("liking the row kept the list's place", position, window.scrollPosition(), 0.001f)
            window.until("the like icon is painted on the same row") {
                val liked = app.getString(R.string.liked)
                window.nodes().any { it.has(title) && liked in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            }
        }
    }

    @Test
    fun likingASelectionRefreshesTheSameScrolledListInPlace() = withAccount { account ->
        screen(firstAnswer = tracks("a"), account = account) { window ->
            window.scrollBeyondFirstResults()
            val position = window.scrollPosition()
            val before = checkNotNull(window.model.state.value.results)
            window.select("a track 12")
            window.tap(window.node("a track 13").boundsInRoot.center)
            window.find(app.getString(R.string.selected_count, 2))
            val like = checkNotNull(window.description(app.getString(R.string.add_to_liked)))
            window.tap(like.boundsInRoot.center)
            window.until("both selected songs are liked") {
                account.likes.isLiked("a-track-12") && account.likes.isLiked("a-track-13")
            }
            window.awaitReplacement(before)
            assertEquals("liking the selection kept the list's place", position, window.scrollPosition(), 0.001f)
            assertFalse(window.visible(app.getString(R.string.selected_count, 2)))
        }
    }

    @Test
    fun finishingTheLibraryCopyKeepsTheScrolledSearchInPlace() {
        mockwebserver3.MockWebServer().use { server ->
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse {
                    val body = when (request.url.encodedPath.substringAfterLast('/')) {
                        "getScanStatus.view" -> ""","scanStatus":{"scanning":false,"count":1}"""
                        "search3.view" -> ""","searchResult3":{"song":[{"id":"library-copy","title":"Copy song"}]}"""
                        else -> ""
                    }
                    return mockwebserver3.MockResponse.Builder().body(
                        """{"subsonic-response":{"status":"ok","version":"1.16.1"$body}}""",
                    ).build()
                }
            }
            server.start()
            withAccount(Subsonic(server.url("/").toString(), "tester", "pass", okhttp3.OkHttpClient())) { account ->
                val first = tracks("a")
                val changed = first.copy(songs = first.songs.dropLast(2) + first.songs.takeLast(2).reversed())
                screen(account = account, networkSearch = Search { _, _ -> if (account.copy.ready == null) first else changed }) { window ->
                    window.scrollBeyondFirstResults()
                    window.select("a track 12")
                    val position = window.scrollPosition()
                    val before = checkNotNull(window.model.state.value.results)
                    assertNull(account.copy.ready)
                    assertTrue(runBlocking { account.copy.check() })
                    window.until("the replacement from the finished copy is drawn") {
                        window.model.state.value.found == changed
                    }
                    window.awaitReplacement(before)
                    assertEquals("the copy kept the list's place", position, window.scrollPosition(), 0.001f)
                    assertFalse("changed rows cleared the selection", window.visible(app.getString(R.string.selected_count_one)))
                }
            }
        }
    }

    @Test
    fun switchingOfflineKeepsTheScrolledAnswerLiveAndRetainsItsSelection() {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Found>()
        val first = tracks("a")
        var calls = 0
        screen(withDownloadMarks = true, networkSearch = Search { _, _ ->
            if (++calls == 1) first else { entered.complete(Unit); reply.await() }
        }) { window ->
            window.scrollBeyondFirstResults()
            window.select("a track 12")
            val position = window.scrollPosition()
            val before = checkNotNull(window.model.state.value.results)
            window.setOffline(true)
            window.until("the offline refresh is waiting") { entered.isCompleted }
            window.frame(380)
            assertTrue("the previous rows are still live", window.accessible("a track 12"))
            assertNull(window.description(app.getString(R.string.searching)))
            reply.complete(first.copy(songs = first.songs.map { it.copy(artist = "Local artist") }))
            window.awaitReplacement(before)
            assertEquals("going offline kept the list's place", position, window.scrollPosition(), 0.001f)
            assertTrue("same rows kept the selection", window.visible(app.getString(R.string.selected_count_one)))
        }
    }

    @Test
    fun switchingOfflineInSettingsRestoresTheScrolledSearchEntry() =
        returningToScrolledSearch(turnOffline = true)

    @Test
    fun switchingTabsRestoresTheScrolledSearchEntry() =
        returningToScrolledSearch(turnOffline = false)

    private fun returningToScrolledSearch(turnOffline: Boolean) {
        val found = tracks("a")
        screen(firstAnswer = found, withDownloadMarks = true) { window ->
            window.scrollBeyondFirstResults()
            val position = window.scrollPosition()
            val firstModel = window.model
            window.showSearch(false)
            if (turnOffline) window.setOffline(true)
            window.showSearch(true)
            window.until("a recreated Search asks for the saved words") {
                window.model !== firstModel && window.model.state.value.found == found
            }
            window.frame()
            assertEquals("the restored Search entry kept its place", position, window.scrollPosition(), 0.001f)
        }
    }

    // PHONE-SEARCH-OFF: words begun while Off, the page left before any answer (the search
    // stops unfinished), recording switched On, the page made again: it asks again for the
    // saved words in the ordinary form. The control: begun while On, asked again as before.
    @Test
    fun wordsBegunWhileOffAreAskedForAgainInTheOrdinaryFormAfterAnOn() = askedAgainAfterLeaving(offFirst = true)

    @Test
    fun wordsBegunWhileOnAreAskedForAgainAsBefore() = askedAgainAfterLeaving(offFirst = false)

    private fun askedAgainAfterLeaving(offFirst: Boolean) = screen(firstAnswer = tracks("a")) { window ->
        window.find("a track 2")
        window.off = offFirst
        window.edit("b")
        window.until("B is waiting") { window.waitingForB.isCompleted }
        val firstModel = window.model
        window.showSearch(false)
        window.off = false
        window.showSearch(true)
        window.until("a recreated Search asks again for b") { window.model !== firstModel && window.asked.count { it.first == "b" } == 2 }
        assertEquals(listOf("b" to false, "b" to offFirst), window.asked.filter { it.first == "b" })
    }

    @Test
    fun anOfflineEmptyAnswerStaysAnEmptyMessageDuringTheOnlineRefresh() {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Found>()
        var calls = 0
        screen(withDownloadMarks = true, startsOffline = true, networkSearch = Search { _, _ ->
            if (++calls == 1) Found() else { entered.complete(Unit); reply.await() }
        }) { window ->
            val offline = app.getString(R.string.search_nothing_phone, "a")
            val online = app.getString(R.string.search_nothing, "a")
            window.find(offline)
            window.setOffline(false)
            window.until("the server refresh is waiting") { entered.isCompleted }
            window.frame(380)
            assertTrue("the empty answer stayed visible during refresh", window.visible(offline) || window.visible(online))
            assertNull(window.description(app.getString(R.string.searching)))
            reply.complete(tracks("a"))
            window.find("a track 2")
        }
    }

    private fun withAccount(
        api: Subsonic = Subsonic("http://127.0.0.1:9", "tester", "pass", okhttp3.OkHttpClient(), OfflineSwitch(true)),
        check: (AccountGraph) -> Unit,
    ) {
        val dir = Files.createTempDirectory("search-account").toFile()
        val dirs = AccountDirs(dir.resolve("data"), dir.resolve("cache"))
        val account = AccountGraph(
            Account(api.server, api.username, "fixture", dirs), api,
            wiring = AccountWiring(MutableStateFlow(Settings()), MutableStateFlow(Reach(manual = true)), {}),
        )
        try {
            check(account)
        } finally {
            runBlocking {
                account.close().join()
                account.scope.coroutineContext[kotlinx.coroutines.Job]?.join()
            }
            dir.deleteRecursively()
        }
    }

    @Test
    fun aSelectedAnswerKeepsItsBarAndRowsInPlaceWhileHeld() = screen(firstAnswer = tracks("a")) { window ->
        window.find("a track 2")
        val first = window.node("a track 1").boundsInRoot
        val press = window.down(first.center)
        window.frame(600)
        window.up(press, first.center)
        val selected = app.getString(R.string.selected_count_one)
        window.find(selected)
        val bar = window.node(selected).boundsInRoot
        val track = window.node("a track 2").boundsInRoot
        val area = Rect(0f, bar.top, track.right, track.bottom)
        val painted = window.pixelsIn(area)
        window.edit("b")
        window.until("B is held and the selection is inert") {
            window.waitingForB.isCompleted && !window.accessible(selected)
        }
        assertArrayEquals("the bar and its rows stay in place", painted, window.pixelsIn(area))
        window.tap(Offset(track.right - 24f, bar.center.y))
        assertNull(window.ui.sheet)
        assertTrue(window.played.isEmpty())
        window.release.complete(tracks("b"))
        window.find("b track 2")
        assertFalse(window.visible(selected))
    }

    @Test
    fun aRefreshFailureStripStaysPaintedWhenItsAnswerIsHeld() {
        val failure = ApiError.Server(0, "refresh fixture")
        val refresh = CompletableDeferred<Found>()
        val refreshStarted = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Found>()
        val nextStarted = CompletableDeferred<Unit>()
        var aRequests = 0
        screen(networkSearch = Search { query, _ ->
            when {
                query == "b" -> { nextStarted.complete(Unit); next.await() }
                ++aRequests == 1 -> tracks("a")
                else -> { refreshStarted.complete(Unit); refresh.await() }
            }
        }) { window ->
            window.find("a track 2")
            window.model.libraryChanged()
            window.until("the refresh request is in flight") { refreshStarted.isCompleted }
            refresh.completeExceptionally(failure)
            window.until("the refresh response is a failure") { window.model.state.value.error === failure }
            window.scrollVertically(-600f)
            window.find(checkNotNull(failure.message))
            val strip = window.node(checkNotNull(failure.message)).boundsInRoot
            val row = window.node("a track 2").boundsInRoot
            val area = Rect(0f, strip.top, row.right, row.bottom)
            val painted = window.pixelsIn(area)
            window.edit("b")
            window.until("B is in flight and the old strip is inaccessible") {
                nextStarted.isCompleted && !window.accessible(checkNotNull(failure.message))
            }
            assertArrayEquals("the old strip and rows stay in place", painted, window.pixelsIn(area))
            next.complete(tracks("b"))
            window.find("b track 2")
        }
    }

    @Test
    fun retryAfterATerminalErrorDoesNotBringBackThePreviousAnswer() {
        val next = CompletableDeferred<Found>()
        val retryStarted = CompletableDeferred<Unit>()
        var bRequests = 0
        screen(
            networkSearch = Search { query, _ ->
                when {
                    query == "a" -> tracks("a", cover = "cover-a")
                    ++bRequests == 1 -> throw ApiError.Server(0, "terminal fixture")
                    else -> { retryStarted.complete(Unit); next.await() }
                }
            },
            loadedCover = "cover-a",
        ) { window ->
            window.find("a track 2")
            val row = window.node("a track 1").boundsInRoot
            val title = Rect(row.left + 69, row.top + 5, row.left + 146, row.top + 30)
            assertTrue(window.litPixels(title) > 0)
            window.edit("b")
            val retry = app.getString(R.string.try_again)
            window.find(retry)
            window.tap(window.node(retry).boundsInRoot.center)
            window.until("B's second request is held") { retryStarted.isCompleted }
            repeat(5) { window.frame(16) }
            assertEquals("the retired A title must not return during retry", 0, window.litPixels(title))
            next.complete(tracks("b"))
            window.find("b track 2")
        }
    }

    @Test
    fun aFreshAnswerForTheSameWordsStartsAtTheTop() {
        val bStarted = CompletableDeferred<Unit>()
        val replacement = tracks("a").let { it.copy(songs = listOf(it.songs.first().copy(title = "A fresh first track")) + it.songs.drop(1)) }
        var aRequests = 0
        screen(networkSearch = Search { query, _ ->
            if (query == "a") if (++aRequests == 1) tracks("a") else replacement
            else { bStarted.complete(Unit); awaitCancellation() }
        }) { window ->
            window.find("a track 2")
            window.chooseChip(app.getString(R.string.songs))
            window.scrollVertically(1200f)
            assertFalse("A scrolled past its first result", window.visible("a track 1"))
            window.edit("b")
            window.until("B is held") { bStarted.isCompleted }
            window.edit("a")
            window.until("new A arrived") { window.model.state.value.found == replacement }
            repeat(5) { window.frame(16) }
            assertTrue("new A must start at its first result", window.visible("A fresh first track"))
        }
    }

    @Test
    fun aNewFirstShelfDoesNotKeepTheOldFirstRowAsAnAnchor() {
        val first = tracks("a")
        val second = first.copy(artists = listOf(Artist(id = "artist-b", name = "B first artist")), artistFirst = true)
        screen(firstAnswer = first) { window ->
            window.find("a track 2")
            window.edit("b")
            window.until("B is waiting") { window.waitingForB.isCompleted }
            window.release.complete(second)
            window.until("the artist-first answer is current") { window.model.state.value.found == second }
            repeat(5) { window.frame(16) }
            assertTrue("the new top shelf should be above the old first row", window.visible("B first artist"))
        }
    }

    @Test
    fun typingDoesNotRecomposeAnAlreadyHeldAnswer() {
        var composed = 0
        val replacement = CompletableDeferred<Found>()
        screen(
            networkSearch = Search { query, _ ->
                when (query) {
                    "a" -> tracks("a")
                    "finished" -> replacement.await()
                    else -> awaitCancellation()
                }
            },
            onResultsComposed = { composed++ },
        ) { window ->
            window.find("a track 2")
            assertTrue("the result recomposition probe is attached", composed > 0)
            window.edit("b")
            window.until("A is held") { window.model.state.value.query == "b" && !window.accessible("a track 2") }
            repeat(3) { window.frame(16) }
            val before = composed
            for (i in 1..10) {
                val query = "b" + "c".repeat(i)
                window.edit(query)
                window.until("the field and model processed edit $i") { window.model.state.value.query == query }
                window.frame(16)
            }
            assertEquals("typing recomposed the held result area", 0, composed - before)
            window.edit("finished")
            replacement.complete(tracks("b"))
            window.find("b track 2")
            assertTrue("the probe counts a real replacement", composed > before)
        }
    }

    @Test
    fun searchingLineOverlaysAfterAQuietHoldAndGoesAtTheAnswer() = screen(firstAnswer = tracks("a")) { window ->
        val label = app.getString(R.string.searching)
        window.find("a track 2")
        val row = window.node("a track 2").boundsInRoot
        window.edit("b")
        window.until("B is held") { window.waitingForB.isCompleted && !window.accessible("a track 2") }
        window.frame(200)
        assertNull("a brief hold should not draw the cue", window.description(label))
        val painted = window.pixelsIn(row)
        val chips = window.node(app.getString(R.string.search_all)).boundsInRoot
        val strip = Rect(row.left, chips.bottom, row.right, row.top)
        val withoutLine = window.pixelsIn(strip)
        window.frame(140)
        val cue = checkNotNull(window.description(label))
        assertFalse(cue.config.contains(SemanticsActions.RequestFocus))
        assertFalse(cue.config.contains(SemanticsActions.OnClick))
        assertFalse("the cue must paint pixels below the chips", withoutLine.contentEquals(window.pixelsIn(strip)))
        assertArrayEquals("the cue must not move the results", painted, window.pixelsIn(row))
        window.release.complete(tracks("b"))
        window.find("b track 2")
        assertNull("the answer should remove its cue in the same frame", window.description(label))
    }

    @Test
    fun anEmptyPageOrGenresRetireThePreviouslyPaintedResults() = screen(networkSearch = Search { query, _ ->
        when (query) {
            "a" -> tracks("a")
            "b" -> Found()
            else -> awaitCancellation()
        }
    }) { window ->
        window.find("a track 2")
        val row = window.node("a track 1").boundsInRoot
        val title = Rect(row.left + 69, row.top + 5, row.left + 146, row.top + 30)
        assertTrue(window.litPixels(title) > 0)
        window.edit("b")
        window.find(app.getString(R.string.search_nothing, "b"))
        window.edit("c")
        window.until("waiting after the empty answer") { window.model.state.value.query == "c" }
        window.frame(350)
        assertEquals("no older answer can return from an empty page", 0, window.litPixels(title))
        assertNull(window.description(app.getString(R.string.searching)))
        window.edit("a")
        window.find("a track 2")
        window.edit("")
        window.until("Genres replaced A") { window.model.state.value.query.isEmpty() && !window.visible("a track 2") }
        window.edit("d")
        window.until("waiting from Genres") { window.model.state.value.query == "d" }
        window.frame(350)
        assertEquals("Genres retired the previous answer", 0, window.litPixels(title))
        assertNull(window.description(app.getString(R.string.searching)))
    }

    private fun tracks(query: String, cover: String = "") =
        Found(songs = (1..24).map { Song(id = "$query-track-$it", title = "$query track $it", coverArt = cover) })

    @Test
    fun aHeldServerReplyKeepsThePreviousAnswerPainted() {
        val askedForB = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        mockwebserver3.MockWebServer().use { server ->
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse {
                    val song = when (request.url.queryParameter("query")) {
                        "a" -> oldSong
                        "b" -> {
                            askedForB.countDown()
                            check(releaseB.await(10, TimeUnit.SECONDS))
                            newSong
                        }
                        else -> error("Unexpected search path: ${request.url.encodedPath}")
                    }
                    return mockwebserver3.MockResponse.Builder().body(
                        """{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{"song":[{"id":"${song.id}","title":"${song.title}"}]}}}""",
                    ).build()
                }
            }
            server.start()
            val search = ServerSearch(Subsonic(server.url("/").toString(), "tester", "pass", okhttp3.OkHttpClient()))
            try {
                screen(networkSearch = search) { window ->
                    window.find(oldSong.title)
                    val bounds = window.node(oldSong.title).boundsInRoot
                    val title = Rect(bounds.left + 122, bounds.top + 6, bounds.left + 186, bounds.top + 32)
                    assertTrue("the device canvas can see the first title", window.litPixels(title) > 0)
                    val painted = window.pixelsIn(title)
                    window.edit("b")
                    window.until("the server is holding B") { askedForB.count == 0L }
                    repeat(4) {
                        window.frame(16)
                        assertArrayEquals("A's title pixels while the server holds B", painted, window.pixelsIn(title))
                        assertFalse(window.accessible(oldSong.title))
                    }
                    window.tap(bounds.center)
                    assertTrue(window.played.isEmpty())
                    assertNull(window.ui.menu)
                    releaseB.countDown()
                    window.find(newSong.title)
                    window.tap(window.node(newSong.title).boundsInRoot.center)
                    assertEquals(listOf(newSong.id), window.played)
                }
            } finally {
                releaseB.countDown()
            }
        }
    }

    @Test
    fun theHeldAnswerStaysPaintedAndCannotTakeATapPressOrSwipe() = screen { window ->
        window.find(oldSong.title)
        val row = window.node(oldSong.title).boundsInRoot
        val target = row.center
        // Both titles begin at the same place. Only A reaches this part of its row.
        val oldTitle = Rect(row.left + 122, row.top + 6, row.left + 186, row.top + 32)
        assertTrue("the bitmap probe can see A's title", window.litPixels(oldTitle) > 0)
        val painted = window.pixelsIn(oldTitle)
        assertTrue("Android exposes the visible answer", window.accessible(oldSong.title))
        val before = window.ui.player.queue.value
        val playing = window.ui.player.song.value
        val stale = linkedSetOf<String>()
        fun observeFrame(phase: String) {
            if (window.accessible(oldSong.title)) stale += "A was accessible during $phase"
            if (window.accessible(newSong.title)) {
                if (window.litPixels(oldTitle) != 0) stale += "A was still drawn after B arrived"
            } else if (!painted.contentEquals(window.pixelsIn(oldTitle))) {
                stale += "A's title changed while the answer was held during $phase"
            }
        }
        val pressed = window.down(target)
        window.edit("b")
        window.until("B is waiting for its answer") { window.waitingForB.isCompleted }

        repeat(3) { window.frame(16); observeFrame("loading") }
        window.frame(600)
        window.up(pressed, target)
        window.tap(target)
        assertNull(window.ui.menu)
        assertFalse(window.nodes().any { it.config.getOrNull(SemanticsProperties.Selected) == true && it.has(oldSong.title) })
        assertEquals(before, window.ui.player.queue.value)
        assertEquals(playing, window.ui.player.song.value)
        assertTrue(window.played.isEmpty())

        window.edit("a")
        window.until("fresh A can take a gesture") { window.accessible(oldSong.title) }
        val swipeRow = window.node(oldSong.title).boundsInRoot
        val strip = Rect(swipeRow.left, swipeRow.top, swipeRow.left + 20, swipeRow.bottom)
        val rowAtRest = window.pixelsIn(swipeRow)
        val noStrip = window.pixelsIn(strip)
        val origin = Offset(row.left + 85, target.y)
        val swipe = window.down(origin)
        window.move(swipe, origin + Offset(64f, 0f))
        assertFalse("the live swipe painted a displaced row", rowAtRest.contentEquals(window.pixelsIn(swipeRow)))
        assertFalse("the live swipe painted its queue strip", noStrip.contentEquals(window.pixelsIn(strip)))
        window.edit("b")
        window.frame(16)
        // Cancellation takes precedence over holding the swipe's painted displacement.
        assertFalse("A is inert on the first held frame", window.accessible(oldSong.title))
        assertArrayEquals("the cancelled row rests on the first held frame", rowAtRest, window.pixelsIn(swipeRow))
        assertArrayEquals("the cancelled strip is gone on the first held frame", noStrip, window.pixelsIn(strip))
        val hapticsBefore = window.haptics.size
        window.move(swipe, origin + Offset(200f, 0f))
        window.up(swipe, origin + Offset(200f, 0f))
        observeFrame("loading after the swipe")
        assertNull(window.ui.menu)
        assertEquals(before, window.ui.player.queue.value)
        assertEquals(playing, window.ui.player.song.value)
        assertTrue(window.played.isEmpty())

        window.release.complete(Found(songs = listOf(newSong)))
        repeat(6) {
            window.frame(16)
            observeFrame("reveal")
        }
        window.find(newSong.title)
        window.tap(window.node(newSong.title).boundsInRoot.center)
        assertEquals(listOf(newSong.id), window.played)
        assertTrue(stale.joinToString(), stale.isEmpty())
        assertEquals("the old swipe reached its haptic threshold while hidden", hapticsBefore, window.haptics.size)
    }

    @Test
    fun tabVisitsOnlyVisibleControlsWhileTheNewAnswerIsHeld() = screen { window ->
        window.find(oldSong.title)
        window.focusField()
        window.edit("b")
        window.until("B is held") { window.waitingForB.isCompleted }
        val visited = mutableSetOf<String>()
        repeat(10) {
            val handled = window.tab()
            val focused = window.nodes().filter { it.config.getOrNull(SemanticsProperties.Focused) == true }
            assertFalse("Tab focused the hidden result subtree", focused.any { it.has(oldSong.title) || it.boundsInRoot.isEmpty })
            assertTrue("Tab lost visible focus (handled $handled)", focused.isNotEmpty())
            for (node in focused) {
                visited += node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }
        }
        assertTrue("Tab should reach the chips, visited $visited", app.getString(R.string.songs) in visited)
    }

    @Test
    fun changingChipsWhileHeldDoesNotStartArtworkForTheOldAnswer() = screen(oldSong.copy(coverArt = "cover-a"), keepFirstWaiting = true) { window ->
        window.chooseChip(app.getString(R.string.playlists))
        window.firstMayAnswer.complete(Unit)
        window.until("A arrived under Playlists") { window.model.state.value.results?.query == "a" }
        window.frame(100)
        assertTrue(window.covers.isEmpty())
        window.edit("b")
        window.until("B is held") { window.waitingForB.isCompleted }
        window.chooseChip(app.getString(R.string.songs))
        repeat(12) { window.frame(16); Thread.sleep(5) }
        assertTrue("the hidden answer requested artwork: ${window.covers}", window.covers.isEmpty())
    }

    @Test
    fun hidingTheAnswerCancelsItsArtworkRequest() = screen(oldSong.copy(coverArt = "cover-a")) { window ->
        window.until("A's cover request is in flight") { "cover-a" in window.covers }
        window.edit("b")
        window.until("hiding A cancelled its Coil fetch") { "cover-a" in window.cancelledCovers }
    }

    @Test
    fun aLoadedCoverStaysPaintedWithoutNewArtworkWork() = screen(
        oldSong.copy(coverArt = "cover-a"), loadedCover = "cover-a",
    ) { window ->
        window.find(oldSong.title)
        val row = window.node(oldSong.title).boundsInRoot
        val cover = Rect(row.left + 24, row.center.y - 6, row.left + 36, row.center.y + 6)
        window.until("A's cover has been painted") {
            window.pixelsIn(cover).any { it == android.graphics.Color.MAGENTA }
        }
        val painted = window.pixelsIn(cover)
        val requests = window.covers.toList()
        window.edit("b")
        window.until("B is held") { window.waitingForB.isCompleted }
        repeat(6) {
            window.frame(16)
            assertArrayEquals("A's already loaded cover stays painted", painted, window.pixelsIn(cover))
        }
        assertEquals(requests, window.covers.toList())
    }

    @Test
    fun theHeldAnswerKeepsItsVerticalPositionUntilTheReplacement() = screen(
        outside = true, firstAnswer = filled("a"),
    ) { window ->
        window.find("a library song 1")
        window.scrollVertically(2400f)
        window.find("Album a 1")
        val card = window.node("Album a 1").boundsInRoot
        val title = Rect(card.left, card.bottom - 47, card.right, card.bottom - 12)
        val painted = window.pixelsIn(title)
        window.edit("b")
        window.until("B is held at A's scroll position") { window.waitingForB.isCompleted }
        repeat(6) {
            window.frame(16)
            assertArrayEquals("A's shelf should remain at its scroll position", painted, window.pixelsIn(title))
            assertFalse(window.accessible("Album a 1"))
        }
        window.outside.value = look("b")
        window.release.complete(filled("b"))
        window.find("b library song 1")
    }

    @Test
    fun p104AlbumStaysPutWhenAnArtistAndSongsArrive() = screen(outside = true) { window ->
        window.find("Album a 1")
        val before = window.node("Album a 1").boundsInRoot.top
        window.outside.value = look("a", padded = true)
        window.find("Outside artist a 1")
        repeat(5) { window.frame(16) }
        val artist = window.node("Outside artist a 1").boundsInRoot
        val album = window.node("Album a 1").boundsInRoot
        assertEquals(before, album.top, 0.5f)
        assertTrue("Artists first", artist.top < album.top)
        window.find("Outside song a 1")
        assertTrue("Songs append below both shelves", album.top < window.node("Outside song a 1").boundsInRoot.top)
    }

    @Test
    fun anOutsideAlbumShelfStartsAtItsFirstCardForTheNextAnswer() = screen(outside = true) { window ->
        window.find("Album a 1")
        val row = window.node("Album a 2").boundsInRoot
        val start = Offset(270f, row.top + 32)
        val drag = window.down(start)
        for (x in 245 downTo 30 step 25) window.move(drag, Offset(x.toFloat(), start.y))
        window.up(drag, Offset(30f, start.y))
        window.until("A's shelf moved its first card out of the viewport") { !window.visible("Album a 1") }
        window.edit("b")
        window.until("B is held") { window.waitingForB.isCompleted }
        window.outside.value = look("b")
        window.release.complete(Found())
        window.until("a shelf for B is visible") { (1..12).any { window.visible("Album b $it") } }
        assertTrue("B inherited A's horizontal position", window.visible("Album b 1"))
    }

    @Test
    fun anOffscreenShelfCannotRestoreItsPositionIntoTheNextAnswer() = screen(
        outside = true, firstAnswer = filled("a"),
    ) { window ->
        window.outside.value = look("a", padded = true)
        window.find("a library song 1")
        window.scrollVertically(2400f)
        window.find("Album a 1")
        window.scrollShelf("Album a 2")
        window.until("A's shelf has scrolled past its first card") { !window.visible("Album a 1") }

        window.scrollVertically(-2400f)
        window.until("A's outside shelf has left composition") {
            window.visible("a library song 1") &&
                window.nodes().none { node -> (1..12).any { node.has("Album a $it") } }
        }
        window.edit("b")
        window.until("B is held while its shelf is offscreen") { window.waitingForB.isCompleted }
        window.outside.value = look("b", padded = true)
        window.release.complete(filled("b"))
        window.find("b library song 1")
        window.scrollVertically(2400f)
        window.until("B's outside shelf is visible") { (1..12).any { window.visible("Album b $it") } }
        assertTrue("B's shelf restored the scrolled-off shelf from A", window.visible("Album b 1"))
    }

    @Test
    fun progressDoesNotReachAHiddenRowAndTheRevealedRowReadsItsOwnMark() = screen(
        withDownloadMarks = true,
    ) { window ->
        window.publishProgress(0.2f, 0.3f)
        window.until("the visible A row has its download progress") { window.progress(oldSong.title) == 0.2f }
        assertTrue("the mark probe observes the visible result", window.markReads > 0)
        window.edit("b")
        window.until("B is held and A is hidden") { window.waitingForB.isCompleted && !window.accessible(oldSong.title) }
        repeat(3) { window.frame(16) }
        window.publishProgress(0.5f, 0.8f)
        repeat(8) { window.frame(16) }
        val hiddenReads = window.markReads

        window.release.complete(Found(songs = listOf(newSong)))
        window.until("B's first visible frame has its latest download mark") {
            if (!window.visible(newSong.title)) false else {
                assertEquals(0.8f, window.progress(newSong.title) ?: -1f, 0f)
                true
            }
        }
        assertEquals("A read download progress while hidden", 0, hiddenReads)
    }

    private fun filled(query: String) = Found(
        songs = (1..4).map { Song(id = "$query-library-song-$it", title = "$query library song $it") },
        albums = (1..6).map { Album(id = "$query-library-album-$it", name = "$query library album $it") },
        artists = (1..6).map { Artist(id = "$query-library-artist-$it", name = "$query library artist $it") },
        artistFirst = false,
    )

    private fun look(query: String, padded: Boolean = false) = OutsideSearch.State(
        query,
        Outside(
            albums = (1..12).map { Offer("album-$query-$it", "artist", "Album $query $it", "Performer") },
            artists = if (padded) (1..6).map { ArtistOffer("outside-$query-$it", "Outside artist $query $it") } else emptyList(),
            songs = if (padded) (1..4).map { SongOffer(title = "Outside song $query $it") to false } else emptyList(),
        ),
        done = true,
    )

    @Test
    fun lyricsWaitForThePressAndSelectionThenPlayAndSelectTheDisplayedSong() = withAccount { account ->
        val first = Song(id = "title", title = "Saffron bells")
        val match = Song(id = "chime", title = "West wind", artist = "Copper reed")
        val issued = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<org.medianexus.music.nexus.FeatureResult>()
        val calls = CopyOnWriteArrayList<String>()
        // The long press advances Robolectric by more than the entire network budget.
        // Give this timely answer its own clock and wait for the main-thread deadline
        // check before advancing the gesture. LyricSearchTest exercises actual expiry.
        val checkedOnMain = CompletableDeferred<Unit>()
        val source = LyricSearch(lyricCopy(listOf(first, match)), lyricScope, { true }, clock = {
            if (reply.isCompleted && Looper.myLooper() == Looper.getMainLooper()) checkedOnMain.complete(Unit)
            0L
        }) { post, _ ->
            calls += post.path
            issued.complete(Unit)
            reply.await()
        }
        screen(firstAnswer = Found(songs = listOf(first)), account = account, withDownloadMarks = true, lyrics = source) { w ->
            w.find(first.title)
            val answer = checkNotNull(w.model.state.value.results)
            val point = w.node(first.title).boundsInRoot.center
            val press = w.down(point)
            w.until("the phrase was asked once") { issued.isCompleted }
            reply.complete(org.medianexus.music.nexus.FeatureResult.Checked(200,
                """{"hits":[{"id":"chime","line":"Saffron bells drift west"},{"id":"title"}]}"""))
            w.until("the reply arrived during the press") { checkedOnMain.isCompleted }
            assertFalse(w.visible(match.title))
            w.frame(600)
            w.up(press, point)
            w.find(app.getString(R.string.selected_count_one))
            repeat(4) { w.frame() }
            assertFalse(w.visible(match.title))
            assertFalse(w.visible("Lyrics match"))
            w.tap(w.node(first.title).boundsInRoot.center)
            w.find(match.title)
            w.find("Lyrics match")
            w.find("Saffron bells drift west")
            assertTrue(w.model.state.value.results === answer)
            assertEquals(listOf(first), answer.found.songs)
            w.tap(w.node(match.title).boundsInRoot.center)
            assertEquals(listOf(match.id), w.played)
            w.chooseChip(app.getString(R.string.songs))
            w.find(match.title)
            w.select(match.title)
            w.tap(checkNotNull(w.description(app.getString(R.string.add_to_liked))).boundsInRoot.center)
            w.until("the selected lyric song alone was liked") { account.likes.isLiked(match.id) }
            assertFalse(account.likes.isLiked(first.id))
            w.awaitReplacement(answer)
            w.find(match.title)
            w.frame(300)
            assertEquals(listOf("/nexus/api/lyrics-search"), calls.toList())
        }
    }

    @Test
    fun lateLyricsMarkTheVisibleSongWithoutResettingTheScroll() {
        val local = tracks("a")
        val reply = CompletableDeferred<org.medianexus.music.nexus.FeatureResult>()
        val source = LyricSearch(lyricCopy(local.songs), lyricScope, { true }, { 0L }) { _, _ -> reply.await() }
        screen(firstAnswer = local, withDownloadMarks = true, lyrics = source) { w ->
            w.scrollBeyondFirstResults()
            val position = w.scrollPosition()
            val top = w.node("a track 13").boundsInRoot.top
            reply.complete(org.medianexus.music.nexus.FeatureResult.Checked(200,
                """{"hits":[{"id":"a-track-1"},{"id":"a-track-13"}]}"""))
            w.find("Lyrics match")
            assertEquals(position, w.scrollPosition(), 0.001f)
            assertEquals(top, w.node("a track 13").boundsInRoot.top, 1f)
        }
    }

    @Test
    fun lyricsForReplacedWordsNeverReappearAndOfflineDropsTheMark() {
        val first = Song(id = "title", title = "Morning tide")
        val match = Song(id = "chime", title = "West wind")
        val calls = CopyOnWriteArrayList<String>()
        val stopped = CompletableDeferred<Unit>()
        val source = LyricSearch(lyricCopy(listOf(first, match)), lyricScope, { true }) { post, _ ->
            calls += post.path
            if (calls.size == 1) try { awaitCancellation() } finally { stopped.complete(Unit) }
            org.medianexus.music.nexus.FeatureResult.Checked(200, """{"hits":[{"id":"chime"}]}""")
        }
        screen(firstAnswer = Found(songs = listOf(first)), withDownloadMarks = true, lyrics = source) { w ->
            w.until("asked for A") { calls.size == 1 }
            w.edit("b")
            w.until("cancelled A") { stopped.isCompleted }
            w.edit("saffron bells")
            w.find(match.title)
            assertEquals(2, calls.size)
            w.setOffline(true)
            w.until("only the local answer remains") { w.visible(first.title) && !w.visible(match.title) }
            w.frame(400)
            assertEquals(2, calls.size)
        }
    }

    @Test
    fun removingACoastingShelfDoesNotBlockTheNextLyricAnswer() {
        val first = Song(id = "title", title = "Saffron bells")
        val match = Song(id = "chime", title = "West wind")
        val reply = CompletableDeferred<org.medianexus.music.nexus.FeatureResult>()
        val source = LyricSearch(lyricCopy(listOf(first, match)), lyricScope, { true }, { 0L }) { _, _ -> reply.await() }
        val local = Found(songs = listOf(first), albums = (1..24).map { Album(id = "a$it", name = "Shelf $it") })
        screen(firstAnswer = local, withDownloadMarks = true, lyrics = source) { w ->
            w.find("Shelf 1")
            val y = w.node("Shelf 1").boundsInRoot.center.y
            val swipe = w.down(Offset(270f, y))
            for (x in 230 downTo 30 step 40) w.move(swipe, Offset(x.toFloat(), y))
            w.up(swipe, Offset(30f, y))
            fun position() = w.nodes().firstNotNullOf {
                it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange)?.value?.invoke()?.takeIf { p -> p > 0f }
            }
            w.frame(16)
            val atRelease = position()
            w.frame(16)
            assertTrue("the shelf is coasting", position() > atRelease)
            w.edit("")
            w.until("the results left for Genres") { !w.visible(first.title) }
            w.edit("amber lanterns")
            w.find(first.title)
            reply.complete(org.medianexus.music.nexus.FeatureResult.Checked(200, """{"hits":[{"id":"chime"}]}"""))
            w.find(match.title)
        }
    }

    @Test
    fun aLikeThatChangesTitleOrderKeepsLyricsAndRowsUntilRelease() = withAccount { account ->
        val first = Song(id = "one", title = "Saffron bells A")
        val second = Song(id = "two", title = "Saffron bells B")
        val match = Song(id = "chime", title = "West wind")
        val songs = listOf(first, second, match)
        val index = org.medianexus.music.library.ListIndex(songs, emptyList(), emptyList())
        val search = Search { query, limits -> checkNotNull(index.find(query, limits, account.likes::isLiked)) }
        val calls = CopyOnWriteArrayList<String>()
        val source = LyricSearch(lyricCopy(songs), lyricScope, { true }, { 0L }) { request, _ ->
            calls += request.path
            org.medianexus.music.nexus.FeatureResult.Checked(200, """{"hits":[{"id":"one"},{"id":"chime"}]}""")
        }
        screen(networkSearch = search, account = account, withDownloadMarks = true, lyrics = source) { w ->
            w.find(match.title)
            val before = checkNotNull(w.model.state.value.results)
            assertEquals(first.id, before.found.songs.first().id)
            val row = w.node(second.title).boundsInRoot
            val press = w.down(row.center)
            account.likes.toggle(second)
            w.awaitReplacement(before)
            assertEquals(second.id, w.model.state.value.results?.found?.songs?.first()?.id)
            assertTrue("the lyric-only song stays visible", w.visible(match.title))
            assertTrue(w.visible("Lyrics match"))
            assertEquals(row, w.node(second.title).boundsInRoot)
            w.up(press, row.center)
            w.until("the liked song moves up after release") { w.node(second.title).boundsInRoot.top < row.top }
            assertTrue(w.visible(match.title))
            assertTrue(w.visible("Lyrics match"))
            assertEquals(1, calls.size)
        }
    }

    @Test
    fun aLyricAnswerDeliveredAfterEditingCannotEnterTheNewResults() {
        val old = Song(id = "old", title = "West wind")
        val fresh = Song(id = "new", title = "River bank")
        val asked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val source = LyricSearch(lyricCopy(listOf(old, fresh)), lyricScope, { true }, { 0L }) { _, _ ->
            if (asked.complete(Unit)) {
                // Simulate a reply already on its way when cancellation reaches the transport.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    release.await()
                    returned.complete(Unit)
                    org.medianexus.music.nexus.FeatureResult.Checked(200, """{"hits":[{"id":"old"}]}""")
                }
            } else org.medianexus.music.nexus.FeatureResult.Checked(200, """{"hits":[{"id":"new"}]}""")
        }
        screen(firstAnswer = Found(songs = listOf(oldSong)), withDownloadMarks = true, lyrics = source) { w ->
            try {
                w.until("first lyric request started") { asked.isCompleted }
                w.edit("blue water")
                w.find(fresh.title)
                release.complete(Unit)
                w.until("the earlier answer returned") { returned.isCompleted }
                repeat(4) {
                    w.frame(16)
                    assertFalse(w.visible(old.title))
                    assertTrue(w.visible(fresh.title))
                }
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun aLateHelloCannotMoveResultsUnderAnExistingPress() {
        val first = Song(id = "title", title = "Saffron bells")
        val match = Song(id = "chime", title = "West wind")
        val checkedOnMain = CompletableDeferred<Unit>()
        val source = LyricSearch(lyricCopy(listOf(first, match)), lyricScope, { true }, clock = {
            if (Looper.myLooper() == Looper.getMainLooper()) checkedOnMain.complete(Unit)
            0L
        }) { _, _ ->
            org.medianexus.music.nexus.FeatureResult.Checked(200,
                """{"hits":[{"id":"chime","line":"Saffron bells drift west"},{"id":"title"}]}""")
        }
        screen(firstAnswer = Found(songs = listOf(first)), keepFirstWaiting = true,
            withDownloadMarks = true, lyrics = source) { w ->
            // A saved library is ready before hello grants the page a lyric source.
            w.availableLyrics.value = null
            w.firstMayAnswer.complete(Unit)
            w.find(first.title)
            val heading = w.nodes().first {
                it.has(app.getString(R.string.songs)) && !it.config.contains(SemanticsProperties.Selected)
            }.boundsInRoot.center
            val before = w.node(first.title).boundsInRoot
            val press = w.down(heading)
            w.availableLyrics.value = source
            w.until("the late hello allowed the reply through") { checkedOnMain.isCompleted }
            repeat(8) { w.frame(16) }
            assertFalse(w.visible("Lyrics match"))
            assertFalse(w.visible(match.title))
            assertEquals(before, w.node(first.title).boundsInRoot)
            w.up(press, heading)
            w.find("Lyrics match")
            w.find(match.title)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h680dp-mdpi")
    fun unmarkedSongRowsBesideLyricsDoNotClipAt320dpAndTwiceTheType() {
        RuntimeEnvironment.setFontScale(2f)
        try {
            val unmarkedOne = Song(id = "one", title = "Hour One", artist = "Slow Signal", album = "Long Hours")
            val marked = Song(id = "two", title = "Hour Two", artist = "Slow Signal", album = "Long Hours")
            val unmarkedTwo = Song(id = "three", title = "Hour Three", artist = "Slow Signal", album = "Long Hours")
            val longArtist = Song(id = "four", title = "Copper One", artist = "Marrow Lane Ensemble", album = "Copper Rooms")
            val songs = listOf(unmarkedOne, marked, unmarkedTwo, longArtist)
            val source = LyricSearch(lyricCopy(songs), lyricScope, { true }, { 0L }) { _, _ ->
                org.medianexus.music.nexus.FeatureResult.Checked(200,
                    """{"hits":[{"id":"two","line":"Slow signal from our cabin"}]}""")
            }
            screen(firstAnswer = Found(songs = songs), withDownloadMarks = true, lyrics = source) { w ->
                w.find("Lyrics match")
                w.chooseChip(app.getString(R.string.songs))
                w.find(unmarkedOne.title)
                w.find("Lyrics match")
                val rowBounds = listOf(unmarkedOne, marked, unmarkedTwo).map { song ->
                    val row = w.node(song.title)
                    val artistText = "${song.artist} • ${song.album}"
                    val unmerged = w.unmergedNodes().filter {
                        it.boundsInRoot.top >= row.boundsInRoot.top - 1f &&
                            it.boundsInRoot.bottom <= row.boundsInRoot.bottom + 1f
                    }
                    val titleNode = unmerged.first { it.has(song.title) && it.config.contains(SemanticsActions.GetTextLayoutResult) }
                    val artistNode = unmerged.first { it.has(artistText) && it.config.contains(SemanticsActions.GetTextLayoutResult) }
                    fun layoutOf(node: SemanticsNode): androidx.compose.ui.text.TextLayoutResult {
                        val out = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(out)
                        return out.single()
                    }
                    val titleLayout = layoutOf(titleNode)
                    val artistLayout = layoutOf(artistNode)
                    val titleNeeded = titleLayout.getLineBottom(titleLayout.lineCount - 1)
                    val artistNeeded = artistLayout.getLineBottom(artistLayout.lineCount - 1)
                    assertTrue(
                        "${song.title} title clipped vertically (box=${titleNode.boundsInRoot.height}, layout=${titleLayout.size.height}, needed=$titleNeeded)",
                        titleNode.boundsInRoot.height + 1f >= titleNeeded && titleLayout.size.height + 1f >= titleNeeded,
                    )
                    assertTrue(
                        "${song.title} artist clipped vertically (box=${artistNode.boundsInRoot.height}, layout=${artistLayout.size.height}, needed=$artistNeeded)",
                        artistNode.boundsInRoot.height + 1f >= artistNeeded && artistLayout.size.height + 1f >= artistNeeded,
                    )
                    assertTrue(
                        "${song.title} title extends outside row (${titleNode.boundsInRoot} vs ${row.boundsInRoot})",
                        titleNode.boundsInRoot.top >= row.boundsInRoot.top - 1f && titleNode.boundsInRoot.bottom <= row.boundsInRoot.bottom + 1f,
                    )
                    assertTrue(
                        "${song.title} artist extends outside row (${artistNode.boundsInRoot} vs ${row.boundsInRoot})",
                        artistNode.boundsInRoot.top >= row.boundsInRoot.top - 1f && artistNode.boundsInRoot.bottom <= row.boundsInRoot.bottom + 1f,
                    )
                    assertTrue(
                        "${song.title} title and artist overlap (titleBottom=${titleNode.boundsInRoot.bottom}, artistTop=${artistNode.boundsInRoot.top})",
                        artistNode.boundsInRoot.top >= titleNode.boundsInRoot.bottom - 1f,
                    )
                    row.boundsInRoot
                }
                for (i in 0 until rowBounds.lastIndex) {
                    assertTrue(
                        "adjacent rows overlap (${rowBounds[i]} vs ${rowBounds[i + 1]})",
                        rowBounds[i].bottom <= rowBounds[i + 1].top + 1f,
                    )
                }
            }
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test
    @Config(qualifiers = "w384dp-h680dp-mdpi")
    fun ordinarySongRowsKeepTheirUsualHeightAtNormalSize() {
        RuntimeEnvironment.setFontScale(1f)
        val unmarked = Song(id = "one", title = "Hour One", artist = "Slow Signal", album = "Long Hours")
        val marked = Song(id = "two", title = "Hour Two", artist = "Slow Signal", album = "Long Hours")
        val songs = listOf(unmarked, marked)
        val source = LyricSearch(lyricCopy(songs), lyricScope, { true }, { 0L }) { _, _ ->
            org.medianexus.music.nexus.FeatureResult.Checked(200,
                """{"hits":[{"id":"two","line":"Slow signal from our cabin"}]}""")
        }
        screen(firstAnswer = Found(songs = songs), withDownloadMarks = true, lyrics = source) { w ->
            w.find("Lyrics match")
            w.find("Slow signal from our cabin")
            val unmarkedRow = w.node(unmarked.title)
            val markedRow = w.node(marked.title)
            assertEquals("ordinary row keeps its 56dp height at normal size", 56f, unmarkedRow.boundsInRoot.height, 1f)
            assertTrue("marked row grows for its lyric line", markedRow.boundsInRoot.height > unmarkedRow.boundsInRoot.height)
            assertTrue("rows do not overlap", unmarkedRow.boundsInRoot.bottom <= markedRow.boundsInRoot.top + 1f)
        }
    }

    private fun screen(
        song: Song? = oldSong,
        outside: Boolean = false,
        keepFirstWaiting: Boolean = false,
        firstAnswer: Found? = null,
        withDownloadMarks: Boolean = false,
        networkSearch: Search? = null,
        loadedCover: String? = null,
        onResultsComposed: (() -> Unit)? = null,
        account: AccountGraph? = null,
        startsOffline: Boolean = false,
        lyrics: LyricSearch? = null,
        check: (Window) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val window = Window(controller.get(), song, outside, keepFirstWaiting, firstAnswer, withDownloadMarks,
            networkSearch, loadedCover, onResultsComposed, account, startsOffline, lyrics)
        try {
            window.frame(150)
            check(window)
        } finally {
            controller.pause().stop().destroy()
            window.close()
            shadowOf(Looper.getMainLooper()).idle()
            window.loader.shutdown()
            SingletonImageLoader.reset()
        }
    }

    private inner class Window(
        val activity: ComponentActivity, song: Song?, hasOutside: Boolean, keepFirstWaiting: Boolean,
        firstAnswer: Found?, withDownloadMarks: Boolean, networkSearch: Search?, loadedCover: String?,
        onResultsComposed: (() -> Unit)?,
        account: AccountGraph?, startsOffline: Boolean, lyrics: LyricSearch?,
    ) {
        val ui = Ui(app.graph, Navigator.fresh()).apply { this.account = account }
        val played = arrayListOf<String>()
        val haptics = arrayListOf<HapticFeedbackType>()
        val covers = CopyOnWriteArrayList<String>()
        val cancelledCovers = CopyOnWriteArrayList<String>()
        val availableLyrics = mutableStateOf(lyrics)
        val firstMayAnswer = CompletableDeferred<Unit>().apply { if (!keepFirstWaiting) complete(Unit) }
        val waitingForB = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Found>()
        val outside = MutableStateFlow(if (hasOutside) look("a") else OutsideSearch.State())
        lateinit var model: SearchModel
            private set
        private val searchOpen = mutableStateOf(true)
        private val newModel = {
            SearchModel(null, search = {
                if (networkSearch != null) {
                    networkSearch.find(it, SearchLimits())
                } else if (it == "b") {
                    waitingForB.complete(Unit)
                    release.await()
                } else {
                    firstMayAnswer.await()
                    firstAnswer ?: Found(songs = if (hasOutside) emptyList() else listOfNotNull(song))
                }
            }, waitMillis = 0, snapshot = { lyrics?.snapshot }, observe = { query, ordinary ->
                asked += query to ordinary
                SearchModel.Observation(ordinary || off) {}
            })
        }
        /** Whether recording is Off as a search begins, and what each began with. */
        @Volatile var off = false
        val asked = CopyOnWriteArrayList<Pair<String, Boolean>>()
        private val downloads = mutableStateOf(DownloadsState(), neverEqualPolicy())
        private val reach = mutableStateOf(Reach(manual = startsOffline))
        private val downloadMarks = if (withDownloadMarks) DownloadMarks(downloads, reach) { true } else null
        var markReads = 0
            private set

        fun publishProgress(a: Float, b: Float) {
            downloads.value = DownloadsState(active = object : AbstractList<Active>() {
                private val rows = listOf(Active(oldSong, SongState.Fetching(a)), Active(newSong, SongState.Fetching(b)))
                override val size get() = rows.size
                override fun get(index: Int): Active {
                    markReads++
                    return rows[index]
                }
            })
            markReads = 0
        }

        private lateinit var focus: FocusManager
        private val mode = mutableStateOf(InputMode.Touch)
        private val inputMode = object : InputModeManager {
            override val inputMode get() = mode.value

            override fun requestInputMode(inputMode: InputMode): Boolean {
                mode.value = inputMode
                return true
            }
        }
        private val field = TextFieldState(if (lyrics == null) "a" else "saffron bells")
        // The suite reuses Android/Compose static state. Give each window a fresh
        // main-looper dispatcher and advance its own recomposer as we draw the frames.
        private val frameClock = BroadcastFrameClock()
        private val rendering = CoroutineScope(SupervisorJob() + Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate + frameClock)
        private val recomposer = Recomposer(rendering.coroutineContext)
        private var clock = SystemClock.uptimeMillis()
        val loader = ImageLoader.Builder(activity).diskCache(null).components {
            add(Fetcher.Factory<CoverArt> { art, _, _ ->
                object : Fetcher {
                    override suspend fun fetch(): FetchResult? {
                        covers += art.id
                        if (art.id == loadedCover) {
                            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(android.graphics.Color.MAGENTA)
                            return ImageFetchResult(bitmap.asImage(), isSampled = false, dataSource = DataSource.MEMORY)
                        }
                        try {
                            awaitCancellation()
                        } finally {
                            cancelledCovers += art.id
                        }
                    }
                }
            })
        }.build()
        private val root: View
            get() = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        private var pixels: Bitmap? = null

        init {
            SingletonImageLoader.setUnsafe(loader)
            rendering.launch { recomposer.runRecomposeAndApplyChanges() }
            val compose = ComposeView(activity)
            compose.setParentCompositionContext(recomposer)
            activity.setContentView(compose)
            compose.setContent {
                focus = LocalFocusManager.current
                val haptic = object : HapticFeedback {
                    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                        haptics += hapticFeedbackType
                    }
                }
                CompositionLocalProvider(LocalUi provides ui, LocalHapticFeedback provides haptic, LocalInputModeManager provides inputMode) {
                    NexusTheme(THEMES[0]) {
                        Box(Modifier.fillMaxSize().background(Color.Black)) {
                            val entries = rememberSaveableStateHolder()
                            if (searchOpen.value) entries.SaveableStateProvider("search") {
                                val entryModel = remember { newModel() }
                                SideEffect { model = entryModel }
                                SearchPage(entryModel, field, outside.takeIf { hasOutside }, downloadMarks, onResultsComposed, availableLyrics.value) { _, picked -> played += picked.id }
                            }
                        }
                    }
                }
            }
        }

        fun frame(ms: Long = 50) {
            val looper = shadowOf(Looper.getMainLooper())
            looper.idleFor(ms, TimeUnit.MILLISECONDS)
            Snapshot.sendApplyNotifications()
            frameClock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            looper.idle()
            if (root.width <= 0 || root.height <= 0) return
            val image = pixels ?: Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { pixels = it }
            image.eraseColor(android.graphics.Color.BLACK)
            root.draw(Canvas(image))
        }

        fun close() {
            recomposer.cancel()
            rendering.cancel()
            pixels?.recycle()
        }

        fun until(description: String, check: () -> Boolean) {
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                frame(16)
                if (check()) return
                Thread.sleep(5)
            } while (System.nanoTime() < limit)
            assertTrue("$description (model ${model.state.value}; texts ${nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text) }})", check())
        }

        private fun owner(view: View): ViewRootForTest? = when (view) {
            is ViewRootForTest -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { owner(view.getChildAt(it)) }
            else -> null
        }

        fun nodes(): List<SemanticsNode> {
            fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
            return owner(root)?.semanticsOwner?.rootSemanticsNode?.let(::descendants).orEmpty()
        }

        fun unmergedNodes(): List<SemanticsNode> {
            fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
            return owner(root)?.semanticsOwner?.unmergedRootSemanticsNode?.let(::descendants).orEmpty()
        }

        fun description(text: String): SemanticsNode? =
            nodes().firstOrNull { text in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

        fun visible(text: String): Boolean = nodes().any { it.has(text) && !it.boundsInRoot.isEmpty }
        fun accessible(text: String): Boolean {
            val provider = (owner(root) as? View)?.accessibilityNodeProvider ?: return false
            return nodes().filter { it.has(text) }.any { node -> provider.createAccessibilityNodeInfo(node.id)?.isVisibleToUser == true }
        }

        fun find(text: String) = until("visible: $text") { visible(text) }

        fun node(text: String) = nodes().first { it.has(text) && !it.boundsInRoot.isEmpty }

        fun edit(text: String) {
            field.edit { replace(0, length, text); selection = TextRange(text.length) }
        }

        private fun touch(action: Int, down: Long, at: Offset) {
            clock = maxOf(clock + 10, SystemClock.uptimeMillis())
            val event = MotionEvent.obtain(down, clock, action, at.x, at.y, 0)
            root.dispatchTouchEvent(event)
            event.recycle()
            frame(16)
        }

        fun down(at: Offset): Long = maxOf(clock + 1, SystemClock.uptimeMillis()).also { touch(MotionEvent.ACTION_DOWN, it, at) }
        fun move(down: Long, at: Offset) = touch(MotionEvent.ACTION_MOVE, down, at)
        fun up(down: Long, at: Offset) = touch(MotionEvent.ACTION_UP, down, at)
        fun tap(at: Offset) = up(down(at), at)
        fun scrollShelf(card: String) {
            fun contains(node: SemanticsNode): Boolean = node.has(card) || node.children.any(::contains)
            val shelf = nodes().first {
                it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) && contains(it)
            }
            scroll(shelf, 500f, 0f)
        }

        fun scrollVertically(by: Float) {
            val list = nodes().first { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }
            scroll(list, 0f, by)
        }

        fun scrollPosition(): Float = nodes().firstNotNullOf {
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
        }.value()

        fun scrollBeyondFirstResults() {
            find("a track 2")
            chooseChip(app.getString(R.string.songs))
            scrollVertically(570f)
            find("a track 13")
            assertTrue("the fixture scrolled beyond the first result", scrollPosition() > 4f)
        }

        fun select(title: String) {
            val target = node(title).boundsInRoot.center
            val press = down(target)
            frame(600)
            up(press, target)
            find(app.getString(R.string.selected_count_one))
        }

        fun awaitReplacement(before: Results) {
            until("the submitted words got an automatic replacement") { model.state.value.results?.let { it !== before } == true }
            repeat(3) { frame(16) }
        }

        fun showSearch(open: Boolean) {
            searchOpen.value = open
            frame()
        }

        fun setOffline(offline: Boolean) {
            reach.value = Reach(manual = offline)
        }

        private fun scroll(node: SemanticsNode, x: Float, y: Float) {
            assertTrue(checkNotNull(node.config.getOrNull(SemanticsActions.ScrollBy)?.action)(x, y))
            repeat(30) { frame(16) }
        }

        fun progress(title: String): Float? = nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(
                app.getString(R.string.downloading_named, title),
            )
        }?.config?.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current

        fun chooseChip(label: String) {
            find(label)
            val chip = nodes().first { it.has(label) && it.config.contains(SemanticsProperties.Selected) }
            assertTrue(checkNotNull(chip.config.getOrNull(SemanticsActions.OnClick)?.action)())
            frame()
            assertTrue("the $label chip is selected", nodes().any {
                it.has(label) && it.config.getOrNull(SemanticsProperties.Selected) == true
            })
        }

        fun focusField() {
            // A direct View dispatch bypasses Android's switch out of touch mode.
            mode.value = InputMode.Keyboard
            frame()
            val host = owner(root) as View
            assertTrue("the Compose view takes Android window focus", host.requestFocus())
            val field = nodes().first { it.config.contains(SemanticsActions.SetText) }
            assertTrue(checkNotNull(field.config.getOrNull(SemanticsActions.RequestFocus)?.action)())
            frame()
        }

        fun tab(): Boolean {
            val host = owner(root) as View
            val handled = host.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB))
            // Dispatching directly to a View does not run Android's post-IME focus
            // stage. An unhandled hardware Tab goes through the same sequential search.
            if (!handled) focus.moveFocus(FocusDirection.Next)
            host.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB))
            frame(16)
            return handled
        }

        fun pixelsIn(area: Rect): IntArray {
            val image = checkNotNull(pixels)
            val width = area.right.toInt() - area.left.toInt()
            val height = area.bottom.toInt() - area.top.toInt()
            return IntArray(width * height).also {
                image.getPixels(it, 0, width, area.left.toInt(), area.top.toInt(), width, height)
            }
        }

        fun litPixels(area: Rect): Int {
            val image = checkNotNull(pixels)
            var count = 0
            for (x in area.left.toInt() until area.right.toInt()) {
                for (y in area.top.toInt() until area.bottom.toInt()) {
                    if (android.graphics.Color.red(image.getPixel(x, y)) >= 160) count++
                }
            }
            return count
        }
    }

    private fun SemanticsNode.has(text: String): Boolean =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
}
