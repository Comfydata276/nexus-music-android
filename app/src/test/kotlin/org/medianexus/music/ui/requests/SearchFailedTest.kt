package org.medianexus.music.ui.requests

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.medianexus.music.core.ArtistOffer
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.core.Outside
import org.medianexus.music.requests.Found

/** A search whose lookups failed says so and offers to try again; one nobody wants any more
 *  stops waiting for the server's turn (P32, the phone's side of the search fault). */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchFailedTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private val couldNotLookFound = Outside(note = "Couldn't look beyond your library just now.", failed = true, retry = true)
    private fun found(vararg artists: String) = Outside(note = "Ask Lidarr for any of these.", artists = artists.map { ArtistOffer(id = it, name = it) })

    @Test fun p104ASliverOfTheArtistPictureWaitsForTheFirstSwipe() {
        // 320dp, font scale 2.0. The artist card starts at 1062, but the
        // navigation bar at 1104 leaves only six pixels of its picture.
        assertFalse(shelfCoverInView(bottom = 1222, rowHeight = 160, start = 292, end = 1104))
        assertTrue(shelfCoverInView(bottom = 800, rowHeight = 160, start = 292, end = 1104))
        assertFalse(shelfCoverInView(bottom = 330, rowHeight = 160, start = 292, end = 1104))
    }

    @Test fun p104DeadlineIncludesTheQueueAndKeepsRowsWithoutActions() = runTest {
        val first = found("First").copy(marksReady = true)
        var late: ((Found.Got<Outside>) -> Unit)? = null
        var tries = 0
        val search = OutsideSearch({ _, show ->
            if (++tries == 1) {
                late = show
                show(Found.Got(first, 7))
                kotlinx.coroutines.awaitCancellation()
            }
            Found.Got(found("Second"), 7)
        }, waitMillis = 10, couldNotLook = "No answer", elapsed = { testScheduler.currentTime })
        search.type("blue")
        advanceTimeBy(70_000)
        backgroundScope.launch { search.run() }
        advanceTimeBy(19_999)
        assertTrue(search.state.value.looking)
        advanceTimeBy(2)
        val timed = search.state.value
        assertEquals(first.artists, timed.found?.artists)
        assertFalse(timed.canAsk)
        assertTrue(timed.retry)
        assertFalse(timed.whole)
        search.again(tryAgain = true)
        runCurrent()
        late!!(Found.Got(first, 7))
        assertEquals("Second", search.state.value.found!!.artists.single().name)
    }

    @Test fun p104AnAnswerAfterSleepCannotWinAgainstElapsedTime() = runTest {
        var elapsed = 10L
        val search = OutsideSearch({ _, show ->
            show(Found.Got(found("Before")))
            elapsed += 95_000
            show(Found.Got(found("After")))
            Found.Got(found("Final"))
        }, waitMillis = 0, couldNotLook = "No answer", elapsed = { elapsed })
        backgroundScope.launch { search.run() }
        search.type("blue")
        runCurrent()
        assertTrue(search.state.value.retry)
        assertEquals("Before", search.state.value.found!!.artists.single().name)
    }

    @Test fun p104LeavingDropsUnfinishedRowsAndBackStartsAFreshLook() = runTest {
        var calls = 0
        val search = OutsideSearch({ _, show ->
            if (++calls == 1) {
                show(Found.Got(found("Before")))
                kotlinx.coroutines.awaitCancellation()
            }
            Found.Got(found("Back"))
        }, waitMillis = 0, elapsed = { testScheduler.currentTime })
        val visit = backgroundScope.launch { search.run() }
        search.type("blue")
        runCurrent()
        visit.cancel()
        runCurrent()
        assertNull(search.state.value.found)
        advanceTimeBy(120_000)
        backgroundScope.launch { search.run() }
        runCurrent()
        assertEquals("Back", search.state.value.found!!.artists.single().name)
        assertTrue(search.state.value.whole)
    }

    @Test fun p104BothOrdersKeepTheNewMarkIncludingASongWithNoAlbumCard() = runTest {
        for (before in listOf(true, false)) {
            val song = org.medianexus.music.core.SongOffer(title = "Night", album = "one")
            val album = org.medianexus.music.core.Offer("two", "band", "Day", "Band")
            val result = Outside(songs = listOf(song to false), albums = listOf(album), marksReady = true)
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            val search = OutsideSearch({ _, show ->
                show(Found.Got(result.copy(marksReady = false), 9))
                delay(5)
                show(Found.Got(result, 9))
                release.await()
                Found.Got(result, 9)
            }, waitMillis = 0)
            val job = backgroundScope.launch { search.run() }
            search.type("blue")
            runCurrent()
            assertFalse(search.state.value.canAsk)
            advanceTimeBy(6)
            assertTrue(search.state.value.canAsk)
            if (!before) { release.complete(Unit); runCurrent() }
            search.requested("one", 10)
            assertFalse(search.state.value.found!!.songs.single().second)
            search.requested("one", 9)
            search.requested("two", 9)
            release.complete(Unit)
            runCurrent()
            assertTrue(search.state.value.found!!.songs.single().second)
            assertTrue(search.state.value.found!!.albums.single().requested)
            job.cancel()
        }
    }

    @Test
    fun aFailedLookIsNeitherKeptNorShownAgainAndTryAgainLooksOnceMore() = runTest {
        val answers = ArrayDeque(listOf(couldNotLookFound, found("Iron Kite")))
        val asked = mutableListOf<String>()
        val model = OutsideSearch({ query, _ -> asked += query; Found.Got(answers.removeFirst()) })
        val shown = launch { model.run() }
        model.type("iron kite")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        val failed = model.state.value
        assertTrue(failed.done)
        assertFalse("a failed look is not whole", failed.whole)
        assertTrue(failed.found!!.retry)
        // Back on the page with the same words: looked for again, not shown from before.
        shown.cancel()
        val back = launch { model.run() }
        advanceUntilIdle()
        assertEquals(listOf("iron kite", "iron kite"), asked)
        assertTrue(model.state.value.whole)
        assertEquals(listOf("Iron Kite"), model.state.value.found?.artists?.map { it.name })
        back.cancel()
        // And a failed look handed back as kept is not taken as found.
        var fresh = 0
        val kept = OutsideSearch({ _, _ -> fresh++; Found.Got(found()) }, kept = failed)
        assertEquals(OutsideSearch.State(), kept.state.value)
        val reopened = launch { kept.run() }
        kept.type("iron kite")
        advanceUntilIdle()
        assertTrue("the same words after discarding a failed look must finish", kept.state.value.whole)
        assertEquals("only one fresh look", 1, fresh)
        reopened.cancel()
    }

    @Test
    fun tryAgainDropsTheFailedWordsWhileItLooksAndAsksOnce() = runTest {
        var round = 0
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val model = OutsideSearch({ _, _ ->
            round++
            if (round == 2) gate.await()
            Found.Got(if (round == 1) couldNotLookFound else found("Saltwater Hours"))
        })
        backgroundScope.launch { model.run() }
        model.type("saltwater hours")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(model.state.value.found!!.failed)
        model.again(tryAgain = true)
        runCurrent()
        // Looking again: the page says it is looking, not that it couldn't look.
        assertTrue(model.state.value.looking)
        assertNull(model.state.value.found)
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, round)
        assertTrue(model.state.value.whole)
    }

    /** The search ended "stopped" though nobody stopped it (one lookup's line failed while the
     *  other waited its turn): it ends as a failed look with Try again, never on "Looking…". */
    @Test
    fun aStopNobodyAskedForEndsAsAFailedLookNotLooking() = runTest {
        val model = OutsideSearch({ _, _ -> throw kotlinx.coroutines.CancellationException("Requests stopped") })
        backgroundScope.launch { model.run() }
        model.type("iron kite")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertFalse("not left looking", model.state.value.looking)
        assertTrue(model.state.value.done)
        assertTrue("Try again is offered", model.state.value.retry)
    }

    /** Every chip says a failed look, with Try again, never "No albums found" (review of P32,
     *  MUST 1); a whole look with nothing of that kind is not shown under that chip. */
    @Test
    fun everyChipShowsAFailedLookAndOnlyAFailedOneWhenNothingOfThatKindWasFound() {
        val kinds = org.medianexus.music.ui.search.SearchKind.entries
        val chips = kinds.filter { it != org.medianexus.music.ui.search.SearchKind.PLAYLISTS }
        val failed = OutsideSearch.State("iron kite", couldNotLookFound, done = true)
        val partly = OutsideSearch.State("iron kite", Outside(note = "Some of what's beyond your library couldn't be looked up just now.", songs = listOf(org.medianexus.music.core.SongOffer(title = "Iron Kite") to false), failed = true, retry = true), done = true)
        val notAnswered = OutsideSearch.State("iron kite", done = true, why = "Requests are busy. Try again in a moment.")
        val whole = OutsideSearch.State("iron kite", Outside(note = "Nothing else was found beyond your library."), done = true)
        for (chip in chips) {
            for (look in listOf(failed, partly, notAnswered)) {
                assertTrue("$chip shows $look", look.shownUnder(chip))
                assertTrue("$chip offers Try again", look.retry)
            }
            assertEquals("$chip: ${whole.found?.note}", chip == org.medianexus.music.ui.search.SearchKind.ALL, whole.shownUnder(chip))
        }
        assertFalse(failed.shownUnder(org.medianexus.music.ui.search.SearchKind.PLAYLISTS))
        assertFalse(whole.retry)
    }

    /** A failure the library says in its own words (the look threads full, say) offers Try
     *  again, and its words come before what an earlier look found. */
    @Test
    fun aLookNotAnsweredSaysWhyBeforeAStaleNoteAndOffersTryAgain() = runTest {
        var round = 0
        val model = OutsideSearch({ _, _ ->
            round++
            if (round == 1) Found.Got(found("Iron Kite")) else Found.Not("Requests are busy. Try again in a moment.")
        })
        backgroundScope.launch { model.run() }
        model.type("iron kite")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        model.again()
        runCurrent()
        assertEquals("Requests are busy. Try again in a moment.", model.state.value.note)
        assertTrue(model.state.value.retry)
    }

    /** Asking for an album from a partly-looked result looks again for "Requested" with what
     *  was found still on show; only Try again clears it (review of P32, LATER 4). */
    @Test
    fun aRequestFromAPartlyLookedResultKeepsItOnShowWhileItLooksAgain() = runTest {
        val partly = Outside(note = "Some of what's beyond your library couldn't be looked up just now.", artists = listOf(ArtistOffer(id = "a", name = "Iron Kite")), failed = true, retry = true)
        var round = 0
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val model = OutsideSearch({ _, _ ->
            round++
            if (round > 1) gate.await()
            Found.Got(partly)
        })
        backgroundScope.launch { model.run() }
        model.type("iron kite")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        model.again()
        runCurrent()
        assertTrue(model.state.value.looking)
        assertEquals("what was found stays while it looks again", partly, model.state.value.found)
        gate.complete(Unit)
        runCurrent()
        model.again(tryAgain = true)
        assertNull("Try again clears what failed", model.state.value.found)
    }

    /**
     * Four quick searches while the server keeps saying "busy": each waits its turn as core
     * does (a pause of a second, then asks again), through the phone's own operations. Only
     * the newest waits; each older one stops at the next words, and with the app sent to the
     * back none waits or asks at all.
     */
    @Test
    fun fourQuickSearchesDoNotPileUpAndNothingWaitsWithTheAppInTheBack() = runBlocking {
        val started = Channel<String>(Channel.UNLIMITED)
        val waiting = AtomicInteger()
        val most = AtomicInteger()
        val asks = AtomicInteger()
        val stopped = AtomicInteger()
        // (Core's read refused busy: asks, pauses a second, asks again, up to 90 times.)
        fun busyRead(operation: Long, words: String): Found<Outside> {
            most.accumulateAndGet(waiting.incrementAndGet(), ::maxOf)
            try {
                started.trySend(words)
                repeat(90) {
                    asks.incrementAndGet()
                    if (!CoreHttp.pause(operation, 1_000)) {
                        stopped.incrementAndGet()
                        return Found.Not("stopped")
                    }
                }
                return Found.Got(found())
            } finally {
                waiting.decrementAndGet()
            }
        }
        val model = OutsideSearch({ words, _ -> CoreHttp.looking { operation -> busyRead(operation, words) } }, waitMillis = 50)
        val front = launch(Dispatchers.Default) { model.run() }
        for (words in listOf("ember coast", "tin lantern", "marrow lake", "paper tides")) {
            model.type(words)
            // A count of one alone could still be the previous read. Wait for this worker
            // to enter the count, even when the look pool takes a while to start it.
            assertEquals(words, withTimeout(2_000) { started.receive() })
            assertEquals("only the newest words wait for their turn ($words)", 1, waiting.get())
        }
        assertEquals(1, most.get())
        assertEquals("each older search stopped when the words changed", 3, stopped.get())
        // The app goes to the back: the search page stops running.
        front.cancel()
        withTimeout(2_000) { while (waiting.get() > 0) delay(10) }
        assertEquals(4, stopped.get())
        val after = asks.get()
        delay(2_500)
        assertEquals("nothing asks the server with the app in the back", after, asks.get())
    }
}
