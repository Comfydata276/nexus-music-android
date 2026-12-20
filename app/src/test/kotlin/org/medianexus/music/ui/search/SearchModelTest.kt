package org.medianexus.music.ui.search

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Found
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song

@OptIn(ExperimentalCoroutinesApi::class)
class SearchModelTest {
    @Test
    fun onlyAnAnswerMadeOnOneWholeCopyCanTakeLyrics() = runTest {
        var copy = lyricCopy(listOf(Song(id = "one", title = "Saffron bell")))
        val paused = CompletableDeferred<Unit>()
        val counts = mutableListOf<Int>()
        val model = SearchModel(backgroundScope, search = {
            paused.await()
            found(it)
        }, instant = { true }, snapshot = { copy }, observe = { _, _ -> SearchModel.Observation(false) { count -> counts += count } })
        model.type("saffron bells")
        runCurrent()
        copy = lyricCopy(listOf(Song(id = "two", title = "Saffron bell")))
        paused.complete(Unit)
        runCurrent()
        val old = checkNotNull(model.state.value.results)
        assertNull(old.snapshot)
        model.libraryChanged()
        runCurrent()
        val replacement = checkNotNull(model.state.value.results)
        assertTrue(replacement.snapshot === copy)
        assertEquals(old.submissionKey, replacement.submissionKey)
        assertEquals(listOf(1), counts)
    }

    private fun found(word: String) = Found(songs = listOf(Song(id = word, title = word)))

    @Test
    fun waitsForTheTypingToPauseThenSearchesOnce() = runTest {
        val asked = mutableListOf<String>()
        val scope = backgroundScope
        val model = SearchModel(scope, search = { asked += it; found(it) })
        runCurrent()
        for (word in listOf("l", "la", "lan", "lant")) {
            model.type(word)
            advanceTimeBy(100)
        }
        assertTrue(asked.isEmpty())
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(listOf("lant"), asked)
        assertEquals("lant", model.state.value.query)
        assertEquals(found("lant"), model.state.value.found)
        assertFalse(model.state.value.searching)
        assertNull(model.state.value.error)
    }

    // PHONE-SEARCH-OFF: a submission begun where nothing goes in the recap form says so, for the
    // page to save with the words; words restored so are asked for in the ordinary form.
    @Test
    fun aSubmissionBegunOrdinarySaysSoForThePageToSave() = runTest {
        val asked = mutableListOf<Pair<String, Boolean>>()
        val model = SearchModel(backgroundScope, search = { Found() }, observe = { query, ordinary ->
            asked += query to ordinary
            SearchModel.Observation(ordinary = true) {}
        })
        runCurrent()
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(listOf("lantern" to false), asked)
        assertTrue("begun while Off: ordinary for good", model.submissionOrdinary)
        assertEquals(SearchModel.Begun(checkNotNull(model.submissionKey), true), model.begun.value)
    }

    @Test
    fun wordsRestoredAsOrdinaryAreAskedForInTheOrdinaryForm() = runTest {
        val asked = mutableListOf<Pair<String, Boolean>>()
        val model = SearchModel(backgroundScope, search = { Found() }, observe = { query, ordinary ->
            asked += query to ordinary
            SearchModel.Observation(ordinary) {}
        })
        runCurrent()
        model.type("lantern", restoredKey = "saved", restoredOrdinary = true)
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(listOf("lantern" to true), asked)
        assertTrue(model.submissionOrdinary)
        model.type("ember", restoredKey = null)
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals("new words are decided when they begin", listOf("lantern" to true, "ember" to false), asked)
    }

    @Test
    fun aLibraryRefreshUpdatesTheResultWithoutRecordingAnotherSubmission() = runTest {
        val observations = mutableListOf<Pair<String, Int>>()
        var count = 1
        val model = SearchModel(
            backgroundScope,
            search = { query -> Found(songs = List(count) { Song(id = "$query-$it") }) },
            observe = { query, _ -> SearchModel.Observation(false) { resultCount -> observations += query to resultCount } },
        )
        runCurrent()
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(listOf("lantern" to 1), observations)
        val submission = checkNotNull(model.state.value.results).submissionKey
        count = 2
        model.libraryChanged()
        runCurrent()
        assertEquals(2, model.state.value.found?.songs?.size)
        assertEquals(submission, model.state.value.results?.submissionKey)
        assertEquals(listOf("lantern" to 1), observations)
        model.retry()
        runCurrent()
        assertEquals(listOf("lantern" to 1, "lantern" to 2), observations)
        assertTrue(submission != checkNotNull(model.state.value.results).submissionKey)
    }

    @Test
    fun automaticReplacementsFinishTheOriginalObservationWithTheFinalCount() = runTest {
        val searches = List(2) { CompletableDeferred<Found>() }
        val observed = mutableListOf<String>()
        val finished = mutableListOf<Pair<Int, Int>>()
        var asks = 0
        val model = SearchModel(
            backgroundScope,
            search = {
                val ask = asks++
                if (ask < searches.size) searches[ask].await()
                else Found(songs = listOf(Song(id = "a"), Song(id = "b")), albums = listOf(Album(id = "c")))
            },
            observe = { query, _ ->
                observed += query
                val id = observed.size
                SearchModel.Observation(false) { count -> finished += id to count }
            },
        )
        runCurrent()
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        assertEquals(1, asks)
        model.libraryChanged()
        runCurrent()
        assertEquals(2, asks)
        assertEquals(listOf("lantern"), observed)
        assertTrue(finished.isEmpty())
        model.libraryChanged()
        runCurrent()
        assertEquals(listOf("lantern"), observed)
        assertEquals(listOf(1 to 3), finished)
        model.retry()
        runCurrent()
        assertEquals(listOf(1 to 3, 2 to 3), finished)
    }

    @Test
    fun theLatestWordsWinOverASlowerEarlierSearch() = runTest {
        val slow = CompletableDeferred<Found>()
        val model = SearchModel(backgroundScope, search = { if (it == "old") slow.await() else found(it) })
        runCurrent()
        model.type("old")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(model.state.value.searching)
        model.type("new")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        // The old answer arriving late changes nothing.
        slow.complete(found("old"))
        advanceUntilIdle()
        assertEquals("new", model.state.value.query)
        assertEquals(found("new"), model.state.value.found)
        assertFalse(model.state.value.searching)
        assertNull(model.state.value.error)
    }

    @Test
    fun clearingTheBoxIsShownAtOnceAndResultsNeverShowUnderOtherWords() = runTest {
        var fail = false
        val model = SearchModel(backgroundScope, search = { if (fail) throw ApiError.Network("Gone.") else found(it) })
        runCurrent()
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        fail = true
        model.type("lanterns")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        // What "lantern" found isn't shown, or played, under "lanterns".
        assertNull(model.state.value.found)
        assertFalse(model.state.value.searching)
        assertTrue(model.state.value.error is ApiError.Network)
        model.type("")
        runCurrent()
        assertEquals(SearchState(), model.state.value)
        assertNull(model.state.value.found)
        backgroundScope.cancel()
    }

    @Test
    fun anArtistWhoMatchesBetterThanAnySongGoesFirst() {
        val found = Found(
            artists = listOf(Artist(id = "a", name = "Paper Lanterns")),
            albums = listOf(Album(id = "b", name = "First Light")),
            songs = (1..6).map { Song(id = "s$it", title = "Lantern Season $it") },
        )
        val all = SearchView.of("paper lanterns", found, listOf(Playlist(id = "p", name = "Paper trail")), SearchKind.ALL)
        assertTrue(all.artistsFirst)
        assertEquals(SearchView.TOP_SONGS, all.songs.size)
        assertTrue(all.moreSongs)
        val songsFirst = SearchView.of("lantern season", found, emptyList(), SearchKind.ALL)
        assertFalse(songsFirst.artistsFirst)
        // A chip shows that kind in full and nothing else.
        val songs = SearchView.of("lantern", found, emptyList(), SearchKind.SONGS)
        assertEquals(6, songs.songs.size)
        assertTrue(songs.artists.isEmpty() && songs.albums.isEmpty())
        assertEquals(listOf("p"), SearchView.of("paper trail", found, listOf(Playlist(id = "p", name = "Paper trail")), SearchKind.PLAYLISTS).playlists.map { it.id })
    }

    @Test
    fun whatWasFoundGoesAsSoonAsTheWordsChange() = runTest {
        val model = SearchModel(backgroundScope, search = { found(it) })
        runCurrent()
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(found("lantern"), model.state.value.found)
        // Typed on, and the next search hasn't even started: nothing is shown for the new
        // words, rather than the old words' results.
        model.type("lanterns")
        assertNull(model.state.value.found)
        assertTrue(model.state.value.searching)
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(found("lanterns"), model.state.value.found)
    }

    @Test
    fun aRetainedAnswerStopsAcceptingActionsBeforeTheModelHearsTheKey() {
        val drawn = Results("wide", found("wide"))
        val old = SearchState("wide", drawn)
        assertTrue(old.accepts(drawn, " wide "))
        assertFalse(old.accepts(drawn, "wider"))
        assertFalse(old.accepts(null, "wide"))
        assertFalse(SearchState("wider", drawn, searching = true).accepts(drawn, "wider"))
        assertNull(old.resultsFor("wider"))

        val replacement = Results("wide", found("another song"))
        val now = SearchState("wide", replacement)
        assertFalse(now.accepts(drawn, "wide"))
        assertTrue(now.accepts(replacement, "wide"))
        assertFalse(now.accepts(Results("wide", replacement.found), "wide"))
    }

    @Test
    fun thePreviewAndFullSectionsKeepTheRankedOrder() {
        val found = Found(
            songs = listOf("z", "c", "b", "e", "a").map { Song(id = it) },
            artists = listOf(Artist(id = "artist-z"), Artist(id = "artist-a")),
            albums = listOf(Album(id = "album-z"), Album(id = "album-a")),
            artistFirst = true,
        )
        val playlists = listOf(
            Playlist(id = "z", name = "Wide Z"),
            Playlist(id = "a", name = "Wide A"),
            Playlist(id = "b", name = "Wide B"),
            Playlist(id = "unmatched", name = "Narrow"),
        )
        val all = SearchView.of("wide", found, playlists, SearchKind.ALL, pinned = listOf("z"))
        assertTrue(all.artistsFirst)
        assertTrue(all.moreSongs)
        assertEquals(listOf("z", "c", "b", "e"), all.songs.map { it.id })
        assertEquals(listOf("artist-z", "artist-a"), all.artists.map { it.id })
        assertEquals(listOf("album-z", "album-a"), all.albums.map { it.id })
        assertEquals(listOf("z", "a", "b"), all.playlists.map { it.id })
        assertEquals(found.songs, SearchView.of("wide", found, playlists, SearchKind.SONGS).songs)
        assertEquals(found.artists, SearchView.of("wide", found, playlists, SearchKind.ARTISTS).artists)
        assertEquals(found.albums, SearchView.of("wide", found, playlists, SearchKind.ALBUMS).albums)
        assertEquals(all.playlists, SearchView.of("wide", found, playlists, SearchKind.PLAYLISTS, pinned = listOf("z")).playlists)
    }

    @Test
    fun aSlowRetryCantOverwriteANewerSearch() = runTest {
        var fail = true
        val slowRetry = CompletableDeferred<Found>()
        var tries = 0
        val model = SearchModel(backgroundScope, search = { word ->
            when {
                word == "old" && fail -> throw ApiError.Network("Gone.")
                word == "old" -> { tries++; slowRetry.await() }
                else -> found(word)
            }
        })
        runCurrent()
        model.type("old")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(model.state.value.error != null)
        fail = false
        model.retry()
        runCurrent()
        assertEquals(1, tries)
        // Newer words while the retry is still out.
        model.type("new")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        slowRetry.complete(found("old"))
        advanceUntilIdle()
        assertEquals(found("new"), model.state.value.found)
        assertEquals("new", model.state.value.query)
    }
    @Test
    fun goingBackToWordsThatFailedAsksAgain() = runTest {
        var fail = true
        val asked = mutableListOf<String>()
        val model = SearchModel(backgroundScope, search = { asked += it; if (fail) throw ApiError.Network("Gone.") else found(it) })
        runCurrent()
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(model.state.value.error != null)
        fail = false
        // Other words, and back, before the pause is over.
        model.type("lanterns")
        advanceTimeBy(100)
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(listOf("lantern", "lantern"), asked)
        assertEquals(found("lantern"), model.state.value.found)
        assertFalse(model.state.value.searching)
    }

    @Test
    fun anOldFailureIsNotShownUnderNewWords() = runTest {
        val old = CompletableDeferred<Found>()
        val model = SearchModel(backgroundScope, search = { if (it == "old") old.await() else found(it) })
        runCurrent()
        model.type("old")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        // New words, still within the pause, when the old search fails.
        model.type("new")
        advanceTimeBy(100)
        old.completeExceptionally(ApiError.Network("Gone."))
        runCurrent()
        assertNull(model.state.value.error)
        assertTrue(model.state.value.searching)
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals("new", model.state.value.query)
        assertEquals(found("new"), model.state.value.found)
        assertFalse(model.state.value.searching)
        assertNull(model.state.value.error)
    }

    @Test
    fun rowsBelongOnlyToTheWordsInTheBox() = runTest {
        val model = SearchModel(backgroundScope, search = { found(it) })
        runCurrent()
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(found("lantern"), model.state.value.resultsFor("lantern")?.found)
        // A key pressed, drawn before the model has heard of it: the rows of "lantern" are
        // not the box's, and are neither shown nor tapped.
        assertNull(model.state.value.resultsFor("lanterns"))
        // (Spaces round the words don't make them other words.)
        assertEquals("lantern", model.state.value.resultsFor(" lantern ")?.query)
    }

    @Test
    fun searchingStopsWithTheAppAndAsksAgainWhenItComesBack() = runTest {
        val asked = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val model = SearchModel(null, search = { asked += it; gate.await(); found(it) })
        val running = backgroundScope.launch { model.run() }
        runCurrent()
        model.type("lantern")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        // The app goes to the background mid-search: it stops.
        running.cancel()
        runCurrent()
        assertTrue(model.state.value.searching)
        // Back in front: the words in the box are asked for again, and answered.
        gate.complete(Unit)
        val again = backgroundScope.launch { model.run() }
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(listOf("lantern", "lantern"), asked)
        assertEquals(found("lantern"), model.state.value.found)
        // Answered once, it isn't asked again on coming back.
        again.cancel()
        backgroundScope.launch { model.run() }
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(2, asked.size)
    }

    @Test
    fun aSearchThatFoundNothingIsAskedAgainOfWhatCanNowAnswerIt() = runTest {
        // The server's search found nothing for a slip; then the phone's copy of the library
        // arrives, which forgives it. Asked again (as the Search tab does when the copy
        // arrives, or the likes change), the words in the box find it.
        var copy = false
        val model = SearchModel(backgroundScope, search = { if (copy) found("lantern season") else Found() }, instant = { copy })
        runCurrent()
        model.type("lantren")
        advanceTimeBy(SearchModel.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(model.state.value.found!!.songs.isEmpty())
        copy = true
        model.retry()
        runCurrent()
        assertEquals(listOf("lantern season"), model.state.value.found!!.songs.map { it.id })
    }
}
