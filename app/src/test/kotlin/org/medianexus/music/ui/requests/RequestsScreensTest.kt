package org.medianexus.music.ui.requests

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.medianexus.music.core.ArtistOffer
import org.medianexus.music.core.Asking
import org.medianexus.music.core.Outside
import org.medianexus.music.core.OutsideArtist
import org.medianexus.music.core.Pending
import org.medianexus.music.core.Waiting
import org.medianexus.music.requests.QueueRow
import org.medianexus.music.requests.QueueView
import org.medianexus.music.core.Popular
import org.medianexus.music.core.SongOffer
import org.medianexus.music.requests.Found
import org.medianexus.music.requests.Said

/**
 * The screens of requests as they hold what they show (`Models.kt`) and as they ask
 * (`Asker`): what each asks and when; that **leaving a screen cancels what it looked for**;
 * and that **asking is not a look**: what the person confirmed outlives the page that asked,
 * is done once, and is said wherever the person is.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RequestsScreensTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private fun outside(note: String, vararg artists: String) = Outside(note = note, artists = artists.map { ArtistOffer(id = it, name = it) })

    // ---- "Not in your library" ---------------------------------------------------------------------

    @Test
    fun aLookWaitsForTheTypingToPauseThenFillsInAsMoreIsKnown() = runTest {
        val asked = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val model = OutsideSearch({ query, soFar ->
            asked += query
            soFar(Found.Got(outside("Looking for songs beyond your library…", "Quillon Vane")))
            gate.await()
            Found.Got(outside("Ask Lidarr for any of these.", "Quillon Vane", "Marrow Lake"))
        })
        backgroundScope.launch { model.run() }
        for (word in listOf("q", "qu", "qui")) {
            model.type(word)
            advanceTimeBy(100)
        }
        assertTrue("nothing asked while the typing goes on", asked.isEmpty())
        assertEquals("qui", model.state.value.query)
        assertTrue(model.state.value.looking)
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals(listOf("qui"), asked)
        // What is known so far is shown, and the look is still going.
        assertEquals("Looking for songs beyond your library…", model.state.value.found?.note)
        assertTrue(model.state.value.looking)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("Quillon Vane", "Marrow Lake"), model.state.value.found?.artists?.map { it.name })
        assertTrue(model.state.value.done)
    }

    @Test
    fun typingAgainStopsTheLookUnderWayAndWhatItSaysAfterwardsIsDropped() = runTest {
        var stopped = false
        var late: ((Outside) -> Unit)? = null
        val model = OutsideSearch({ query, soFar ->
            if (query == "old") {
                late = { found -> soFar(Found.Got(found)) }
                try {
                    awaitCancellation()
                } finally {
                    stopped = true
                }
            }
            Found.Got(outside("found for $query"))
        })
        backgroundScope.launch { model.run() }
        model.type("old")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        model.type("new")
        runCurrent()
        assertTrue("typing again stops the look for the old words", stopped)
        // The library can call `soFar` once more just after a stop, on one of its threads.
        late?.invoke(outside("found for old"))
        assertEquals("new", model.state.value.query)
        assertNull(model.state.value.found)
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals("found for new", model.state.value.found?.note)
        late?.invoke(outside("found for old"))
        assertEquals("found for new", model.state.value.found?.note)
    }

    @Test
    fun leavingTheSearchStopsTheLookAndNothingArrivesAfterwards() = runTest {
        var stopped = false
        var late: ((Outside) -> Unit)? = null
        val model = OutsideSearch({ _, soFar ->
            late = { found -> soFar(Found.Got(found)) }
            try {
                awaitCancellation()
            } finally {
                stopped = true
            }
        })
        val shown = launch { model.run() }
        model.type("quillon vane")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        shown.cancel()
        runCurrent()
        assertTrue("leaving the search stops what it was looking for", stopped)
        late?.invoke(outside("too late"))
        assertNull(model.state.value.found)
    }

    @Test
    fun aLookThatFinishedIsShownAgainNotAskedAgainAndClearingAsksNothing() = runTest {
        val asked = mutableListOf<String>()
        val first = OutsideSearch({ query, _ -> asked += query; Found.Got(outside("done")) })
        val running = launch { first.run() }
        first.type("lantern")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        running.cancel()
        val kept = first.state.value
        assertTrue(kept.done)
        // Back on the search, with the same words: what was found, at once, nobody asked.
        val again = OutsideSearch({ query, _ -> asked += query; Found.Got(outside("asked again")) }, kept = kept)
        backgroundScope.launch { again.run() }
        again.type("lantern")
        advanceUntilIdle()
        assertEquals(listOf("lantern"), asked)
        assertEquals("done", again.state.value.found?.note)
        again.type("")
        advanceUntilIdle()
        assertEquals(OutsideSearch.State(), again.state.value)
        assertEquals(listOf("lantern"), asked)
    }

    @Test
    fun lookingAgainKeepsWhatIsShownUntilMoreIsKnown() = runTest {
        var round = 0
        val gate = CompletableDeferred<Unit>()
        val model = OutsideSearch({ _, _ ->
            round++
            if (round == 2) gate.await()
            Found.Got(outside("round $round"))
        })
        backgroundScope.launch { model.run() }
        model.type("paper tides")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals("round 1", model.state.value.found?.note)
        model.again()
        runCurrent()
        // Asked again (something was asked for, and it is to say "Requested"): no jump.
        assertEquals("round 1", model.state.value.found?.note)
        assertTrue(model.state.value.looking)
        gate.complete(Unit)
        runCurrent()
        assertEquals("round 2", model.state.value.found?.note)
    }

    @Test
    fun aLookThatCouldNotBeHadSaysWhyInTheLibrarysWords() = runTest {
        val model = OutsideSearch({ _, _ -> Found.Not("Couldn't reach Lidarr. Offline mode is on.") })
        backgroundScope.launch { model.run() }
        model.type("anything")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertEquals("Couldn't reach Lidarr. Offline mode is on.", model.state.value.why)
        assertTrue(model.state.value.done)
    }

    // ---- a page of one call -------------------------------------------------------------------------

    @Test
    fun aPageIsAskedWhenShownKeepsWhatItShowsWhenAskingAgainFailsAndLeavingStopsIt() = runTest {
        var answer: Found<String> = Found.Got("On their way (2)")
        var asks = 0
        var stopped = false
        val gate = CompletableDeferred<Unit>()
        val model = PageLoad {
            asks++
            if (asks == 3) {
                try {
                    gate.await()
                } finally {
                    stopped = true
                }
            }
            answer
        }
        val shown = launch { model.run() }
        runCurrent()
        assertEquals("On their way (2)", model.state.value.value)
        answer = Found.Not("Couldn't reach Lidarr. The connection was refused.")
        model.again()
        runCurrent()
        // What was shown stays; why the new ask failed is said beside it.
        assertEquals("On their way (2)", model.state.value.value)
        assertEquals("Couldn't reach Lidarr. The connection was refused.", model.state.value.why)
        model.again()
        runCurrent()
        assertTrue(model.state.value.asking)
        shown.cancel()
        runCurrent()
        assertTrue("leaving the page stops what it asked for", stopped)
        assertEquals(3, asks)
    }

    // ---- an artist beyond the library ---------------------------------------------------------------

    @Test
    fun theirMostPlayedAreAskedOnlyOnceThePageIsShownAndLeavingStopsBoth() = runTest {
        val seen = mutableListOf<String>()
        var popularStopped = false
        lateinit var model: OutsideArtistModel
        model = OutsideArtistModel(
            page = { seen += "page"; Found.Got(OutsideArtist(name = "Quillon Vane", about = "2 albums", open = 1)) },
            popular = { name ->
                // The page is on show before this is asked.
                seen += "popular for $name, page shown: ${model.state.value.artist != null}"
                try {
                    awaitCancellation()
                } finally {
                    popularStopped = true
                }
            },
        )
        val shown = launch { model.run() }
        runCurrent()
        assertEquals(listOf("page", "popular for Quillon Vane, page shown: true"), seen)
        assertEquals("2 albums", model.state.value.artist?.about)
        // Room is kept for what is most played while it is asked for.
        assertNull(model.state.value.popular)
        shown.cancel()
        runCurrent()
        assertTrue("leaving the page stops what it asked for", popularStopped)
    }

    @Test
    fun anArtistPageThatFailedAsksNothingMoreAndLeavesNoRoom() = runTest {
        var popularAsked = false
        val model = OutsideArtistModel(
            page = { Found.Got(OutsideArtist(name = "Marrow Lake", empty = "MusicBrainz answered with an error (404).", failed = true)) },
            popular = { popularAsked = true; Found.Got(Popular()) },
        )
        backgroundScope.launch { model.run() }
        runCurrent()
        assertFalse(popularAsked)
        assertEquals(Popular(), model.state.value.popular)
        assertEquals("MusicBrainz answered with an error (404).", model.state.value.artist?.empty)
    }

    @Test
    fun theirMostPlayedComeAfterAndNoneMeansNothingShown() = runTest {
        val song = SongOffer(title = "Low Water", album = "rg-1", albumTitle = "Tidewater")
        val model = OutsideArtistModel(
            page = { Found.Got(OutsideArtist(name = "Quillon Vane")) },
            popular = { Found.Got(Popular("Popular, and not in your library", listOf(song to false))) },
        )
        backgroundScope.launch { model.run() }
        runCurrent()
        assertEquals("Popular, and not in your library", model.state.value.popular?.heading)
        val none = OutsideArtistModel(page = { Found.Got(OutsideArtist(name = "Nobody")) }, popular = { Found.Not("Couldn't reach ListenBrainz.") })
        backgroundScope.launch { none.run() }
        runCurrent()
        assertEquals(Popular(), none.state.value.popular)
    }

    // ---- asking ----------------------------------------------------------------------------------------

    private class Seen : AskShow {
        val notes = org.medianexus.music.Toasts()
        val said = mutableListOf<Pair<String, Boolean>>()
        var question: Triple<String, String, AskShow.Button>? = null
        var yes: (() -> Unit)? = null
        var changes = 0

        override fun asking(words: String): () -> Unit {
            said += words to false
            return notes.whileAsking(words)
        }

        override fun say(words: String, wayIn: Boolean) {
            said += words to wayIn
            notes.show(words)
        }

        override fun confirm(heading: String, text: String, button: AskShow.Button, onYes: () -> Unit) {
            question = Triple(heading, text, button)
            yes = onYes
        }

        override fun changed() {
            changes++
        }
    }

    private open class Ops(val asked: Asking = Asking.Ask("Ask for this album?", "“Paper Tides” by Quillon Vane will go on Lidarr's list.")) : AskOps {
        val calls = mutableListOf<String>()
        /** Held until opened, while set. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun asking(album: String, title: String, by: String, song: String, kind: String, connection: Long): Asking {
            calls += "asking $album $title $by $song $kind"
            return asked
        }

        override fun askingFor(title: String) = "Asking for “$title”…"

        override suspend fun request(album: String, title: String, song: String, connection: Long): Said {
            calls += "request $album $title $song"
            gate?.await()
            return Said(true, "Asked for “$title”. It'll be in your library once it arrives.")
        }

        override suspend fun adding(name: String, open: Int) = "Add $name?" to "Lidarr will look for the $open album by $name that you don't have."

        override fun addingNow(name: String) = "Adding $name…"

        override suspend fun addArtist(id: String, name: String, connection: Long): Said {
            calls += "add $id $name"
            gate?.await()
            return Said(true, "Added $name. Their albums are on Lidarr's list")
        }

        override suspend fun cancel(entry: org.medianexus.music.core.Pending, connection: Long): Said {
            calls += "cancel ${entry.id} ${entry.title}"
            gate?.await()
            return Said(true, "“${entry.title}” is off the list")
        }
    }

    @Test
    fun p105ReturningAfterTheAnswerNeverReplaysTheFinishedAskingNotice() = runTest {
        val ops = Ops().apply { gate = CompletableDeferred() }
        val show = Seen()
        val asker = Asker(backgroundScope, backgroundScope, ops, show, UnderWay())
        asker.album("rg", "Paper Tides", "Quillon", under = 8)
        runCurrent()
        show.yes!!()
        runCurrent()
        // No window to display either notice until the phone is unlocked.
        show.notes.show("Another notice")
        ops.gate!!.complete(Unit)
        runCurrent()
        show.notes.open(Any(), modal = false)
        val other = checkNotNull(show.notes.presentation.value)
        assertEquals("Another notice", other.toast.text)
        assertTrue(show.notes.finish(other))
        assertTrue(checkNotNull(show.notes.presentation.value).toast.text.startsWith("Asked for"))
    }

    @Test
    fun p103ConfirmationShowsOneSendingAlbumUntilTheReplyEvenAfterLeaving() = runTest {
        val ops = Ops().apply { gate = CompletableDeferred() }
        val show = Seen()
        val pending = UnderWay()
        val page = launch { awaitCancellation() }
        val asker = Asker(kotlinx.coroutines.CoroutineScope(coroutineContext + page), backgroundScope, ops, show, pending)
        asker.album("rg", "Paper Tides", "Quillon", under = 8)
        runCurrent()
        assertTrue(pending.sending.value.isEmpty())
        show.yes!!()
        show.yes!!()
        page.cancel()
        runCurrent()
        val row = pending.sending.value.values.single()
        assertEquals(SendingAlbum("rg", "Paper Tides", "Quillon", 8), row)
        assertEquals(1, ops.calls.count { it.startsWith("request ") })
        assertEquals(0, show.changes)
        ops.gate!!.complete(Unit)
        runCurrent()
        assertTrue(pending.sending.value.isEmpty())
        assertEquals(1, show.changes)
    }

    @Test
    fun p103HistoryIsVisibleBeforeDownloadsAndALatePreviewCannotReplaceTheList() = runTest {
        val release = CompletableDeferred<Unit>()
        var preview: ((Found.Got<String>) -> Unit)? = null
        val model = PageLoad<String> { early ->
            preview = early
            early(Found.Got("Asked", 8))
            release.await()
            Found.Got("Downloading", 8)
        }
        backgroundScope.launch { model.run() }
        runCurrent()
        assertEquals(PageLoad.State("Asked", asking = true, connection = 8), model.state.value)
        release.complete(Unit)
        runCurrent()
        preview!!(Found.Got("Stale", 8))
        assertEquals(PageLoad.State("Downloading", asking = false, connection = 8), model.state.value)
    }

    @Test
    fun p103PreviewAddsNewHistoryButKeepsLiveProgressAndRemovalRights() {
        val live = Pending(7, "Current", "Q", 49, "rg")
        val old = Waiting(heading = "Asked for", pending = listOf(live to "49%"), removable = setOf("7/rg"))
        val added = Pending(0, "New", "Q", album = "other")
        val early = Waiting(heading = "Asked for",
            pending = listOf(added to "Asked", live.copy(id = 0, progress = null) to "Asked"), removable = emptySet())
        val combined = old.withNewHistory(early)
        assertEquals(listOf(added to "Asked", live to "49%"), combined.pending)
        assertFalse(combined.canRemove(added))
        assertTrue(combined.canRemove(live))
    }

    @Test
    fun p103OnlyALiveAlbumForThisReleaseReplacesTheLocalRow() {
        val hand = SendingAlbum("rg", "Tides", "Q", 8)
        val visible = QueueView(inProgress = listOf(QueueRow(7, "Tides", "Q · Queued")),
            items = kotlinx.serialization.json.Json.parseToJsonElement("""[{"job":7,"kind":"album","release":"rg"}]"""))
        assertTrue(visible.unlisted(listOf(hand), 8).isEmpty())
        val other = hand.copy(album = "another")
        assertEquals(listOf(other), visible.unlisted(listOf(hand, other), 8))
        assertTrue(visible.unlisted(listOf(other), 9).isEmpty())
        assertEquals(listOf(hand), visible.copy(inProgress = emptyList()).unlisted(listOf(hand), 8))
    }

    @Test
    fun askingPutsTheQuestionFirstThenAsksAndSaysHowItWent() = runTest {
        val ops = Ops()
        val show = Seen()
        val asker = Asker(backgroundScope, backgroundScope, ops, show, UnderWay())
        asker.album("rg-pt", "Paper Tides", "Quillon Vane", song = "Low Water", kind = "EP", under = 1)
        runCurrent()
        assertEquals(listOf("asking rg-pt Paper Tides Quillon Vane Low Water EP"), ops.calls)
        assertEquals(AskShow.Button.REQUEST, show.question?.third)
        assertTrue("nothing asked of Lidarr before the question is answered", show.said.isEmpty())
        show.yes!!()
        runCurrent()
        assertEquals("request rg-pt Paper Tides Low Water", ops.calls.last())
        // (As on Windows, "Asked for …" doesn't point to Requests; "already" and "Added" do.)
        assertEquals(listOf("Asking for “Paper Tides”…" to false, "Asked for “Paper Tides”. It'll be in your library once it arrives." to false), show.said)
        assertEquals(1, show.changes)
    }

    @Test
    fun somethingAskedForAlreadyIsSaidNotAskedAgain() = runTest {
        val ops = Ops(Asking.Already("“Paper Tides” has been asked for already."))
        val show = Seen()
        Asker(backgroundScope, backgroundScope, ops, show, UnderWay()).album("rg-pt", "Paper Tides", "Quillon Vane", under = 1)
        runCurrent()
        assertNull(show.question)
        assertEquals(listOf("“Paper Tides” has been asked for already." to true), show.said)
        assertTrue(ops.calls.none { it.startsWith("request") })
    }

    @Test
    fun leavingThePageMidAskTheAskCompletesOnceAndItsSentenceIsSaid() = runTest {
        val ops = Ops().apply { gate = CompletableDeferred() }
        val show = Seen()
        val page = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        val asker = Asker(page, backgroundScope, ops, show, UnderWay())
        asker.album("rg-pt", "Paper Tides", "Quillon Vane", under = 1)
        runCurrent()
        show.yes!!()
        runCurrent()
        assertEquals(listOf("Asking for “Paper Tides”…" to false), show.said)
        // The page is left while Lidarr is being asked.
        page.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        runCurrent()
        ops.gate!!.complete(Unit)
        runCurrent()
        assertEquals(1, ops.calls.count { it.startsWith("request") })
        assertEquals("Asked for “Paper Tides”. It'll be in your library once it arrives." to false, show.said.last())
        assertEquals(1, show.changes)
    }

    @Test fun p104LiveAlbumStopsBothASecondQuestionAndAnAlreadyOpenConfirmation() = runTest {
        val ops = Ops()
        val show = Seen()
        val queue = kotlinx.coroutines.flow.MutableStateFlow(QueueView())
        val asker = Asker(backgroundScope, backgroundScope, ops, show, UnderWay(), queue)
        fun press(under: Long) = asker.album("rg", "Tides", "Q", under = under)
        press(8)
        runCurrent()
        val yes = show.yes!!
        queue.value = QueueView(connection = 8, inProgress = listOf(QueueRow(7, "Tides", "Adding now")),
            items = kotlinx.serialization.json.Json.parseToJsonElement("""[{"job":7,"kind":"album","release":"rg"}]"""))
        yes()
        press(8)
        runCurrent()
        assertEquals(1, ops.calls.size)
        assertEquals(setOf("rg"), queue.value.liveAlbums(8))
        assertTrue(queue.value.liveAlbums(9).isEmpty())
        press(9)
        runCurrent()
        assertEquals(2, ops.calls.size)
        queue.value = queue.value.copy(inProgress = emptyList())
        assertTrue(queue.value.liveAlbums(8).isEmpty())
    }

    @Test fun p104ReturnFollowsOnlyTheOriginalJobAndSaysTheOutcomeOnce() = runTest {
        val ready = CompletableDeferred<Unit>()
        val reads = mutableListOf<Long>()
        val ops = object : Ops() {
            override suspend fun request(album: String, title: String, song: String, connection: Long): Said =
                org.medianexus.music.requests.followAlbum(73, { ready.await() }) { job ->
                    reads += job
                    if (reads.size == 1) null else Said(true, "Asked for Tides")
                }
        }
        val show = Seen()
        val asker = Asker(backgroundScope, backgroundScope, ops, show, UnderWay())
        asker.album("rg", "Tides", "Q", under = 8)
        runCurrent()
        show.yes!!()
        advanceTimeBy(301_000)
        assertTrue(reads.isEmpty())
        asker.album("rg", "Tides", "Q", under = 8)
        runCurrent()
        assertEquals(1, ops.calls.size)
        ready.complete(Unit)
        advanceTimeBy(60_000)
        assertEquals(listOf(73L, 73L), reads)
        assertEquals(1, show.said.count { it.first == "Asked for Tides" })
        assertEquals(1, show.changes)
    }

    @Test
    fun aSecondPressWhileTheFirstIsUnderWayDoesNothing() = runTest {
        val ops = Ops().apply { gate = CompletableDeferred() }
        val show = Seen()
        val underWay = UnderWay()
        val asker = Asker(backgroundScope, backgroundScope, ops, show, underWay)
        asker.album("rg-pt", "Paper Tides", "Quillon Vane", under = 1)
        runCurrent()
        val yes = show.yes!!
        yes()
        runCurrent()
        // Pressed again, from this page or another (the same account's), while it goes on.
        show.question = null
        asker.album("rg-pt", "Paper Tides", "Quillon Vane", under = 1)
        Asker(backgroundScope, backgroundScope, ops, show, underWay).album("rg-pt", "Paper Tides", "Quillon Vane", under = 1)
        yes()
        runCurrent()
        assertNull("not asked again", show.question)
        assertEquals(1, ops.calls.count { it.startsWith("asking") })
        assertEquals(1, ops.calls.count { it.startsWith("request") })
        ops.gate!!.complete(Unit)
        runCurrent()
        assertTrue(underWay.going.value.isEmpty())
        // Once it has finished, it can be pressed again (and the library says "already").
        asker.album("rg-pt", "Paper Tides", "Quillon Vane", under = 1)
        runCurrent()
        assertEquals(2, ops.calls.count { it.startsWith("asking") })
    }

    @Test fun p104RemovalFinishingAfterBackHidesTheReceiptOnTheReopenedPage() = runTest {
        val ops = Ops().apply { gate = CompletableDeferred() }
        val account = UnderWay()
        val original = mutableListOf<String>()
        val reopened = mutableListOf<String>()
        val album = Pending(7, "Tides", "Q", album = "rg")
        val leave = account.onRemoved { original += it }
        Asker(backgroundScope, backgroundScope, ops, Seen(), account).takeOff(album, under = 1)
        runCurrent()
        leave()
        val close = account.onRemoved { reopened += it }
        ops.gate!!.complete(Unit)
        runCurrent()
        assertTrue(account.going.value.isEmpty())
        assertTrue(original.isEmpty())
        assertEquals(listOf(UnderWay.offList(album.copy(id = 0), 1)), reopened)
        close()
    }

    @Test fun p104TakingOffHidesTheSameReleaseInTheNumberlessPreview() = runTest {
        val ops = Ops().apply { gate = CompletableDeferred() }
        val underWay = UnderWay()
        val album = Pending(7, "Tides", "Q", album = "rg")
        val preview = album.copy(id = 0)
        Asker(backgroundScope, backgroundScope, ops, Seen(), underWay).takeOff(album, under = 1)
        runCurrent()
        val going = underWay.going.value
        assertTrue(UnderWay.offList(preview, 1) in going)
        assertFalse(UnderWay.offList(preview.copy(album = "other"), 1) in going)
        assertFalse(UnderWay.offList(preview, 2) in going)
        ops.gate!!.complete(Unit)
        runCurrent()
        assertTrue(underWay.going.value.isEmpty())
    }

    @Test
    fun theSameThingUnderAnotherConnectionIsAnotherThing() = runTest {
        val ops = Ops().apply { gate = CompletableDeferred() }
        val show = Seen()
        val underWay = UnderWay()
        val asker = Asker(backgroundScope, backgroundScope, ops, show, underWay)
        // Taking number 7 off the first Lidarr's list is under way...
        asker.takeOff(org.medianexus.music.core.Pending(7, "Night Ferry", "Them"), under = 1)
        runCurrent()
        // ...when the app is pointed at another Lidarr, which has a 7 of its own. Pressing
        // that one is not "the same thing again", and is not swallowed.
        asker.takeOff(org.medianexus.music.core.Pending(7, "Somebody Else's", "Them"), under = 2)
        runCurrent()
        assertEquals(listOf("cancel 7 Night Ferry", "cancel 7 Somebody Else's"), ops.calls)
        ops.gate!!.complete(Unit)
        runCurrent()
        assertTrue(underWay.going.value.isEmpty())
    }

    @Test
    fun whatNeverStartedIsNotLeftUnderWay() = runTest {
        val ops = Ops()
        val show = Seen()
        val underWay = UnderWay()
        // (The account went, signed out of, in the moment between the press and its start.)
        val gone = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Job().apply { cancel() })
        Asker(backgroundScope, gone, ops, show, underWay).takeOff(org.medianexus.music.core.Pending(7, "Night Ferry", "Them"), under = 1)
        runCurrent()
        assertTrue(ops.calls.isEmpty())
        assertTrue("left under way for ever: ${underWay.going.value}", underWay.going.value.isEmpty())
    }

    @Test
    fun takingOneOffTheListOutlivesThePageAndIsDoneOnce() = runTest {
        val ops = Ops().apply { gate = CompletableDeferred() }
        val show = Seen()
        val underWay = UnderWay()
        val page = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        val asker = Asker(page, backgroundScope, ops, show, underWay)
        var heard: Boolean? = null
        asker.takeOff(org.medianexus.music.core.Pending(7, "Night Ferry", "Them"), under = 1) { heard = it }
        asker.takeOff(org.medianexus.music.core.Pending(7, "Night Ferry", "Them"), under = 1)
        runCurrent()
        assertEquals(setOf(UnderWay.offList(7, 1)), underWay.going.value)
        page.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        ops.gate!!.complete(Unit)
        runCurrent()
        assertEquals(listOf("cancel 7 Night Ferry"), ops.calls)
        assertEquals(listOf("“Night Ferry” is off the list" to false), show.said)
        assertEquals(true, heard)
        assertTrue(underWay.going.value.isEmpty())
    }

    @Test
    fun addingAnArtistEndsTheLibrarysSentenceAndOnlyWhenThereIsSomethingToAdd() = runTest {
        val ops = Ops()
        val show = Seen()
        val asker = Asker(backgroundScope, backgroundScope, ops, show, UnderWay())
        asker.artist("qv", "Quillon Vane", open = 0, under = 1)
        runCurrent()
        assertNull("nothing to ask for: no question", show.question)
        asker.artist("qv", "Quillon Vane", open = 1, under = 1)
        runCurrent()
        assertEquals(AskShow.Button.ADD_ARTIST, show.question?.third)
        show.yes!!()
        runCurrent()
        assertEquals(listOf("Adding Quillon Vane…" to false, "Added Quillon Vane. Their albums are on Lidarr's list." to true), show.said)
        assertEquals(1, show.changes)
    }

    @Test
    fun aRefusalIsSaidAsTheLibrarySaysIt() = runTest {
        val ops = object : Ops() {
            override suspend fun request(album: String, title: String, song: String, connection: Long) = Said(false, "Couldn't reach Lidarr. The connection was refused.")
        }
        val show = Seen()
        val pending = UnderWay()
        Asker(backgroundScope, backgroundScope, ops, show, pending).album("rg-pt", "Paper Tides", "Quillon Vane", under = 1)
        runCurrent()
        show.yes!!()
        assertTrue(pending.sending.value.isNotEmpty())
        runCurrent()
        assertTrue(pending.sending.value.isEmpty())
        assertEquals("Couldn't reach Lidarr. The connection was refused." to false, show.said.last())
        assertEquals(0, show.changes)
        assertEquals("Ends a sentence once", "Done.", Asker.ended("Done."))
    }

    @Test
    fun whatWasAskedReachesWhicheverScreenIsAliveForThatAccountOnly() {
        val account = Any()
        val other = Any()
        val before = AskedChanges.of(account).asked.value
        AskedChanges.of(account).outsideKept = "connection" to OutsideSearch.State("lantern", done = true)
        // Said by an ask that outlived its page (and its activity): what a new screen reads.
        AskedChanges.of(account).changed()
        assertEquals(before + 1, AskedChanges.of(account).asked.value)
        assertNull(AskedChanges.of(account).outsideKept)
        assertEquals(0, AskedChanges.of(other).asked.value)
    }

    @Test
    fun completionBetweenKeptReadAndAddSearchNeverRevertsPlus() {
        val release = "rg-return-race"
        val key = 7L
        val changes = AskedChanges()
        val initialFound = Outside(
            albums = listOf(org.medianexus.music.core.Offer(album = release, artistId = "ar-1", title = "Orchard", artist = "Finch", year = "2024", requested = false)),
            marksReady = true,
        )
        val initialKept = OutsideSearch.State(query = "orchard", found = initialFound, done = true, connection = key)
        changes.outsideKept = key to initialKept

        // Returning Search reads the old kept state before DisposableEffect calls addSearch.
        val readBeforeAdd = changes.outsideKept?.takeIf { it.first == key }?.second
        val returningModel = OutsideSearch({ _, _ -> Found.Got(initialFound, key) }, kept = readBeforeAdd)

        // Completion lands in the window before addSearch.
        changes.requested(release, key)

        // Now composition attaches the model and its collector writes back what it first read.
        changes.addSearch(returningModel)
        changes.outsideKept = key to readBeforeAdd!!

        assertTrue("returning model must pick up the completion that landed before addSearch",
            returningModel.state.value.found!!.albums.single().requested)
        assertTrue("kept cache must never revert to the old plus",
            changes.outsideKept!!.second.found!!.albums.single().requested)
    }

    @Test
    fun completionBeforeFirstSearchResultSurvivesEarlierHistoryReply() = runTest {
        val release = "rg-early-done"
        val key = 9L
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val staleAnswer = Outside(
            albums = listOf(org.medianexus.music.core.Offer(album = release, artistId = "ar-1", title = "Orchard", artist = "Finch", year = "2024", requested = false)),
            songs = listOf(
                org.medianexus.music.core.SongOffer(
                    title = "Orchard Song", artist = "Finch", album = release, albumTitle = "Orchard", year = "2024",
                ) to false,
            ),
            marksReady = true,
        )
        val model = OutsideSearch({ _, soFar ->
            entered.complete(Unit)
            gate.await()
            soFar(Found.Got(staleAnswer, key))
            Found.Got(staleAnswer, key)
        }, elapsed = { testScheduler.currentTime })
        backgroundScope.launch { model.run() }
        model.type("orchard")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue("search must have started before external completion arrives", entered.isCompleted)
        assertNull("search must not have delivered a first result yet", model.state.value.found)

        // External completion arrives before the first partial/final result.
        model.requested(release, key)
        gate.complete(Unit)
        runCurrent()

        val found = checkNotNull(model.state.value.found)
        assertTrue("album card must keep mark from pre-first-result completion", found.albums.single().requested)
        assertTrue("song row must keep mark from pre-first-result completion", found.songs.single().second)
    }

    @Test
    fun unrelatedExternalCompletionsDoNotAccumulateInFinishedSearchConfirmed() {
        val shownRelease = "rg-shown"
        val conn = 11L
        val found = Outside(
            albums = listOf(org.medianexus.music.core.Offer(album = shownRelease, artistId = "ar-1", title = "Orchard", artist = "Finch", year = "2024", requested = false)),
            marksReady = true,
        )
        val finished = OutsideSearch.State(query = "orchard", found = found, done = true, connection = conn)

        var state = finished
        repeat(500) { i ->
            state = state.requested("rg-unrelated-$i", conn)
        }
        // Data class equality includes private `confirmed`: unrelated releases must not accumulate.
        assertEquals("unrelated external completions must not accumulate in finished search state", finished, state)

        val marked = state.requested(shownRelease, conn)
        assertTrue(marked.found!!.albums.single().requested)
        // Marking the shown release again after unrelated completions must leave confirmed clean.
        assertEquals(marked, marked.requested("rg-unrelated-after", conn))
    }

    @Test
    fun pendingConfirmedWhileSearchingIsBoundedAndTrimmedOnDone() = runTest {
        val key = 12L
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val lastRelease = "rg-pending-299"
        val answer = Outside(
            albums = listOf(org.medianexus.music.core.Offer(album = lastRelease, artistId = "ar-1", title = "Orchard", artist = "Finch", year = "2024", requested = false)),
            marksReady = true,
        )
        val model = OutsideSearch({ _, _ ->
            entered.complete(Unit)
            gate.await()
            Found.Got(answer, key)
        }, elapsed = { testScheduler.currentTime })
        backgroundScope.launch { model.run() }
        model.type("orchard")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(entered.isCompleted)

        repeat(300) { i -> model.requested("rg-pending-$i", key) }
        assertEquals("pending confirmed must be capped while searching", OutsideSearch.MAX_CONFIRMED, model.state.value.confirmedCount)

        gate.complete(Unit)
        runCurrent()
        assertTrue(model.state.value.done)
        assertTrue("recent pre-result completion must still be applied", model.state.value.found!!.albums.single().requested)
        assertEquals("confirmed must be trimmed once search finishes with marksReady", 0, model.state.value.confirmedCount)
    }

    @Test
    fun snapshotKeptAndKeepOutsideDoNotReplayOlderCompletionOntoFreshSearch() {
        val release = "rg-reasked"
        val key = 13L
        val changes = AskedChanges()
        changes.requested(release, key)

        // A brand-new Search opens after the earlier completion (so its baselineRevision is current).
        val snap = changes.snapshotKept(key)
        val freshFound = Outside(
            albums = listOf(org.medianexus.music.core.Offer(album = release, artistId = "ar-1", title = "Orchard", artist = "Finch", year = "2024", requested = false)),
            marksReady = true,
        )
        val freshState = OutsideSearch.State(query = "orchard", found = freshFound, done = true, connection = key)
        val model = OutsideSearch({ _, _ -> Found.Got(freshFound, key) }, kept = freshState)
        changes.addSearch(model, key, snap.revision)
        changes.keepOutside(key, freshState, snap.revision)

        assertFalse("fresh search started after earlier completion must not have older acceptance replayed onto it",
            model.state.value.found!!.albums.single().requested)
        assertFalse("kept cache for fresh search must keep server truth",
            changes.outsideKept!!.second.found!!.albums.single().requested)
    }

    @Test
    fun stayInSearchCompletionRemovedOnPcNewWordsLeaveAndReturnKeepsPlus() = runTest {
        val release = "rg-in-place-words"
        val key = 14L
        val changes = AskedChanges()
        val offerUnrequested = org.medianexus.music.core.Offer(
            album = release, artistId = "ar-1", title = "Orchard", artist = "Finch", year = "2024", requested = false,
        )
        val initialFound = Outside(albums = listOf(offerUnrequested), marksReady = true)

        // Mount Search once (capturing mount-time snapshot like rememberOutsideSearch).
        val snap1 = changes.snapshotKept(key)
        val model1 = OutsideSearch(
            find = { _, _ -> Found.Got(initialFound, key) },
            kept = snap1.state,
            elapsed = { testScheduler.currentTime },
        )
        changes.addSearch(model1, key, snap1.revision)
        val job1 = backgroundScope.launch { model1.run() }
        model1.type("orchard")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(model1.state.value.whole)

        // Request completes while Search stays mounted.
        changes.requested(release, key)
        assertTrue(model1.state.value.found!!.albums.single().requested)

        // Album is removed on PC; person stays in Search and types different words that find the same release as +.
        model1.type("finch orchard")
        advanceTimeBy(OutsideSearch.WAIT_MILLIS + 1)
        runCurrent()
        assertTrue(model1.state.value.whole)
        assertFalse("fresh search for new words shows +", model1.state.value.found!!.albums.single().requested)

        // Save kept state (as rememberOutsideSearch's collector does), leave Search, and come back.
        changes.keepOutside(key, model1.state.value, snap1.revision)
        changes.removeSearch(model1)
        job1.cancel()

        val snap2 = changes.snapshotKept(key)
        val model2 = OutsideSearch(
            find = { _, _ -> Found.Got(initialFound, key) },
            kept = snap2.state,
            elapsed = { testScheduler.currentTime },
        )
        changes.addSearch(model2, key, snap2.revision)
        assertFalse("returning to Search must NOT replay the older acceptance over the newer query's +",
            model2.state.value.found!!.albums.single().requested)
    }

    @Test
    fun unrequestedClearsKeptAndActiveSearchRows() = runTest {
        val release = "rg-unrequest-clears"
        val other = "rg-stays-requested"
        val key = 15L
        val changes = AskedChanges()
        val found = Outside(
            albums = listOf(
                org.medianexus.music.core.Offer(album = release, artistId = "ar-1", title = "Orchard", artist = "Finch", year = "2024", requested = true),
                org.medianexus.music.core.Offer(album = other, artistId = "ar-1", title = "Tides", artist = "Finch", year = "2023", requested = true),
            ),
            songs = listOf(
                org.medianexus.music.core.SongOffer(title = "Finch Song", artist = "Finch", album = release, albumTitle = "Orchard") to true,
            ),
            marksReady = true,
        )
        val keptState = OutsideSearch.State(query = "orchard", found = found, done = true, connection = key)
        changes.keepOutside(key, keptState)
        val active = OutsideSearch(find = { _, _ -> Found.Got(found, key) }, kept = keptState, elapsed = { testScheduler.currentTime })
        changes.addSearch(active, key)

        changes.unrequested(release, key)

        val keptAfter = changes.outsideKept!!.second.found!!
        assertFalse("kept album row must return to +", keptAfter.albums.first { it.album == release }.requested)
        assertTrue("unrelated kept album row must stay Requested", keptAfter.albums.first { it.album == other }.requested)
        assertFalse("kept song row must clear tick", keptAfter.songs.single().second)

        val activeAfter = active.state.value.found!!
        assertFalse("active album row must return to +", activeAfter.albums.first { it.album == release }.requested)
        assertTrue("unrelated active album row must stay Requested", activeAfter.albums.first { it.album == other }.requested)
        assertFalse("active song row must clear tick", activeAfter.songs.single().second)
        changes.removeSearch(active)
    }
}
