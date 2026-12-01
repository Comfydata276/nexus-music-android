package org.medianexus.music.ui.requests

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

    private val couldNotLook = Outside(note = "Couldn't look beyond your library just now.", failed = true, retry = true)
    private fun found(vararg artists: String) = Outside(note = "Ask Lidarr for any of these.", artists = artists.map { ArtistOffer(id = it, name = it) })

    @Test
    fun aFailedLookIsNeitherKeptNorShownAgainAndTryAgainLooksOnceMore() = runTest {
        val answers = ArrayDeque(listOf(couldNotLook, found("Iron Kite")))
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
        val kept = OutsideSearch({ _, _ -> Found.Got(found()) }, kept = failed)
        assertEquals(OutsideSearch.State(), kept.state.value)
    }

    @Test
    fun tryAgainDropsTheFailedWordsWhileItLooksAndAsksOnce() = runTest {
        var round = 0
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val model = OutsideSearch({ _, _ ->
            round++
            if (round == 2) gate.await()
            Found.Got(if (round == 1) couldNotLook else found("Saltwater Hours"))
        })
        backgroundScope.launch { model.run() }
        model.type("saltwater hours")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(model.state.value.found!!.failed)
        model.again()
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
        assertTrue("it says why", model.state.value.why != null || model.state.value.found?.retry == true)
    }

    /**
     * Four quick searches while the server keeps saying "busy": each waits its turn as core
     * does (a pause of a second, then asks again), through the phone's own operations. Only
     * the newest waits; each older one stops at the next words, and with the app sent to the
     * back none waits or asks at all.
     */
    @Test
    fun fourQuickSearchesDoNotPileUpAndNothingWaitsWithTheAppInTheBack() = runBlocking {
        val waiting = AtomicInteger()
        val most = AtomicInteger()
        val asks = AtomicInteger()
        val stopped = AtomicInteger()
        // (Core's read refused busy: asks, pauses a second, asks again, up to 90 times.)
        fun busyRead(operation: Long): Found<Outside> {
            most.accumulateAndGet(waiting.incrementAndGet(), ::maxOf)
            try {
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
        val model = OutsideSearch({ _, _ -> CoreHttp.looking { operation -> busyRead(operation) } }, waitMillis = 50)
        val front = launch(Dispatchers.Default) { model.run() }
        for (words in listOf("ember coast", "tin lantern", "marrow lake", "paper tides")) {
            model.type(words)
            delay(400)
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
