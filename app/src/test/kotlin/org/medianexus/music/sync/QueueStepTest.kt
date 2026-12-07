package org.medianexus.music.sync

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.medianexus.music.core.QueueSaved
import org.medianexus.music.net.PlayQueue
import org.medianexus.music.net.Song
import org.medianexus.music.net.Timed
import org.medianexus.music.playback.Choices

/**
 * The play queue shared through the server's saved queue: when the phone saves its own, and
 * when it takes up, or offers, another device's. The server here is two functions and a
 * list of what was saved.
 */
class QueueStepTest {
    /** No test here may wait for ever (see InStepContractTest). */
    @get:Rule val limit: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun stop() = scope.cancel()

    private val me = "NexusMusic-feedf00d"
    private val pc = "NexusMusic-0badc0de"

    /** The server's saved queue, and every save made to it, in the order it took them. */
    private inner class Server {
        var queue = PlayQueue()
        val saves = ArrayList<QueueSaved>()
        var asked = 0

        /** The server's own clock, as its answers give it. */
        var time: Long? = DAY + 700

        /** Held as a save, or a read, goes through. */
        var onSave: suspend (QueueSaved) -> Unit = {}
        var onRead: suspend () -> Unit = {}

        fun savedBy(device: String, at: String, vararg ids: String, current: String = ids[0], position: Long = 0) {
            queue = PlayQueue(ids.map { Song(id = it, title = "T$it", artist = "Someone", duration = 200) }, current, position, at, device)
        }

        suspend fun save(device: String, upload: QueueSaved) {
            onSave(upload)
            saves += upload
            // (The server puts its own clock on it: "now", whenever that is.)
            queue = PlayQueue(upload.ids.map { Song(id = it) }, upload.current, upload.position, "1970-01-02T00:10:00Z", device)
        }

        suspend fun saved(): Timed<PlayQueue> {
            asked++
            onRead()
            return Timed(queue, time)
        }
    }

    /** The setting; and whether the server can be reached. */
    private var on = true
    private var reached = true

    /** The main thread: things sent to it are run at once, or wait while it is `busy`. */
    private class Main : CoroutineDispatcher() {
        var busy = false
        private val waiting = ArrayDeque<Runnable>()
        override fun isDispatchNeeded(context: CoroutineContext) = busy
        override fun dispatch(context: CoroutineContext, block: Runnable) { waiting += block }
        fun free() {
            busy = false
            while (waiting.isNotEmpty()) waiting.removeFirst().run()
        }
    }

    private val main = Main()

    /** A phone with nothing in its queue: nothing of the person's to lose. */
    private fun emptyPlayer(stamp: Long = DAY + 100) = PretendPlayer(current = null, stamp = stamp).apply { songs = null }

    private fun step(server: Server, player: PretendPlayer?, now: Long = DAY + 700) =
        QueueStep(save = server::save, saved = server::saved, deviceId = { "feedf00d" }, account = "account-${System.nanoTime()}", may = { on && reached }, on = { on }, scope = scope, clock = { now }, pause = {}, onMain = main).also { it.here = player }

    // ---- saving: only if it is still the newest thing that happened --------------------------------

    @Test
    fun aQueueAnotherDeviceSavedSinceIsNotSavedOver() = runBlocking {
        val server = Server()
        // The person changed the queue here at 00:05:00 (paused: nothing else moves it)...
        val player = PretendPlayer(stamp = DAY + 300)
        val step = step(server, player)
        // ...and in the three seconds before its save goes, a PC saved its own, at 00:05:02.
        server.savedBy(pc, "1970-01-02T00:05:02Z", "a", "b")
        step.changedHere()
        assertTrue("the PC's queue stands", server.saves.isEmpty())
        assertEquals(pc, server.queue.changedBy)
        // One the PC saved before the change here is older than it: the phone's is saved.
        server.savedBy(pc, "1970-01-02T00:04:59Z", "a", "b")
        step.changedHere()
        assertEquals(listOf(QueueSaved(listOf("mine", "next"), "mine", 5_000)), server.saves)
        // And its own, read back, is no reason not to save again.
        player.stamp = DAY + 310
        step.changedHere()
        assertEquals(2, server.saves.size)
        // Nothing saved on the server at all: saved.
        server.queue = PlayQueue()
        step.changedHere()
        assertEquals(3, server.saves.size)
    }

    @Test
    fun aSaveIsForTheQueueAsItIsWhenItIsSent() = runBlocking {
        val server = Server()
        // Paused, the queue last changed at 00:05:00. Its save reads the server first...
        val player = PretendPlayer(stamp = DAY + 300)
        val step = step(server, player)
        // ...and while that read is on its way the person moves a song in the queue: the
        // same song is current, in the same second, and nothing was taken up. It is not
        // the queue the save was prepared from.
        server.onRead = {
            player.songs = listOf("mine", "another", "next")
            player.revision++
        }
        step.changedHere()
        assertTrue("the queue as it was is not sent", server.saves.isEmpty())
        // The change that came after has a save of its own: that one is for the queue as it is.
        server.onRead = {}
        step.changedHere()
        assertEquals(listOf(QueueSaved(listOf("mine", "another", "next"), "mine", 5_000)), server.saves)
        // And a save prepared while playing (no look first), with the player paused before
        // it is sent: not sent either. Playing is why it was not to look first.
        player.playing = true
        player.asked = { main.busy = true }
        step.changedHere()
        player.asked = {}
        player.playing = false
        player.revision++
        main.free()
        assertEquals("only the one", 1, server.saves.size)
    }

    /** The deliberate state for the account's turn: an earlier sign-in's send is on its way
     *  (never abandoned half-way) when the next sign-in sends: the next waits until it has
     *  landed, so the server keeps the newer queue. (P74 second closing round: only the send
     *  waits; the next sign-in's own steps, its look at the server among them, do not.) */
    @Test
    fun sendsTakeTurnsForAnAccountNotForASignIn() = runBlocking {
        val server = Server()
        val first = PretendPlayer(stamp = DAY + 300)
        val one = QueueStep(save = server::save, saved = server::saved, deviceId = { "feedf00d" }, account = "the-same", may = { true }, scope = scope, clock = { DAY + 700 }, pause = {}, onMain = main).also { it.here = first }
        // The account's first sign-in has a save on its way (held)...
        val held = CompletableDeferred<Unit>()
        val going = CompletableDeferred<Unit>()
        server.onSave = { going.complete(Unit); held.await() }
        one.changedHere()
        going.await()
        // ...when it is signed out and straight back in: a second set of objects for the
        // same account, with a save of its own to make. It waits its turn.
        val second = PretendPlayer(stamp = DAY + 310).apply { songs = listOf("later", "next"); current = "later" }
        val two = QueueStep(save = server::save, saved = server::saved, deviceId = { "feedf00d" }, account = "the-same", may = { true }, scope = scope, clock = { DAY + 700 }, pause = {}, onMain = main).also { it.here = second }
        server.onSave = {}
        two.changedHere()
        assertTrue("its send waits while the first's is on its way", server.saves.isEmpty())
        held.complete(Unit)
        assertEquals(listOf("mine", "later"), server.saves.map { it.current })
    }

    /**
     * Signed out and straight back in as the same person: a save of the earlier sign-in is stuck
     * at a main-thread step that never runs (in the tests: its looper dropped with its test). The
     * next sign-in's saves, and its cut-over [QueueStep.drain], do not wait behind it. (Before,
     * the save's turn was one lock per account for the whole of a save, main-thread steps and
     * all: this waited for ever, as the look did in the gate's failure.)
     */
    @Test
    fun aSaveOfAnEarlierSignInStuckOnItsMainThreadDoesNotHoldUpTheNextSignInsSaves() = runBlocking {
        val account = "account-${System.nanoTime()}"
        val server = Server()
        val gone = Main().apply { busy = true } // never freed
        val earlier = QueueStep(save = server::save, saved = server::saved, deviceId = { "feedf00d" }, account = account, may = { true },
            scope = scope, clock = { DAY + 700 }, pause = {}, onMain = gone).also { it.here = PretendPlayer(stamp = DAY + 300) }
        earlier.changedHere()
        assertTrue(server.saves.isEmpty())
        val next = QueueStep(save = server::save, saved = server::saved, deviceId = { "feedf00d" }, account = account, may = { true },
            scope = scope, clock = { DAY + 700 }, pause = {}, onMain = main).also {
            it.here = PretendPlayer(stamp = DAY + 310).apply { songs = listOf("later", "next"); current = "later" }
        }
        next.changedHere()
        assertEquals("the next sign-in's save is made", listOf("later"), server.saves.map { it.current })
        val drained = scope.launch { next.drain() }
        assertTrue("its cut-over does not wait for the earlier sign-in's save", drained.isCompleted)
    }

    /** The deliberate state within one sign-in: a save's send is out when another save is asked
     *  for; the second waits its turn (saves in the order asked) and is made once the first's
     *  send ends. */
    @Test
    fun aSecondSaveAskedWhileTheFirstsSendIsOutIsMadeWhenItEnds() = runBlocking {
        val server = Server()
        val player = PretendPlayer(stamp = DAY + 300)
        val step = step(server, player)
        val held = CompletableDeferred<Unit>()
        val going = CompletableDeferred<Unit>()
        server.onSave = { going.complete(Unit); held.await() }
        step.changedHere()
        going.await()
        server.onSave = {}
        player.songs = listOf("mine", "another", "next")
        player.stamp = DAY + 310
        player.revision++
        step.changedHere()
        assertTrue("the second waits its turn", server.saves.isEmpty())
        held.complete(Unit)
        assertEquals(listOf(listOf("mine", "next"), listOf("mine", "another", "next")), server.saves.map { it.ids })
    }

    @Test
    fun looksTakeTurnsSoALaterOneIsNeverPutInBeforeAnEarlierOne() = runBlocking {
        val server = Server()
        val player = emptyPlayer()
        val step = step(server, player)
        server.savedBy(pc, "1970-01-02T00:10:00Z", "a", "b", "c", current = "b", position = 30_000)
        // A look has read the server and is waiting for the main thread...
        main.busy = true
        val first = scope.launch { step.check() }
        assertEquals(1, server.asked)
        // ...when the PC saves again, and another look is asked for. It does not so much as
        // read the server until the first is done: what it finds is the later, and goes in
        // after the first's or not at all.
        server.savedBy(pc, "1970-01-02T00:10:05Z", "x", "y", current = "y", position = 1_000)
        val second = scope.launch { step.check() }
        assertEquals("the second look waits its turn", 1, server.asked)
        main.free()
        first.join()
        second.join()
        assertEquals(2, server.asked)
        assertEquals("the PC's later queue is the one in the player", "y", player.current)
    }

    @Test
    fun savesGoOneAtATimeInTheOrderAsked() = runBlocking {
        val server = Server()
        val player = PretendPlayer(stamp = DAY + 300)
        val step = step(server, player)
        // The first save is on its way (held) when the queue changes again.
        val held = CompletableDeferred<Unit>()
        val going = CompletableDeferred<Unit>()
        server.onSave = { going.complete(Unit); held.await() }
        step.changedHere()
        going.await()
        val first = QueueSaved(listOf("mine", "next"), "mine", 5_000)
        val second = QueueSaved(listOf("other"), "other", 0)
        player.songs = listOf("other")
        player.current = "other"
        player.positionSeconds = 0.0
        player.stamp = DAY + 301
        server.onSave = {}
        step.changedHere()
        yield()
        // The second waits its turn: nothing of it has reached the server, not even its question.
        assertTrue(server.saves.isEmpty())
        assertEquals(1, server.asked)
        held.complete(Unit)
        // In order: the newer save is the one the server ends with.
        assertEquals(listOf(first, second), server.saves)
        assertEquals("other", server.queue.current)
    }

    @Test
    fun aQueueTakenUpFromAnotherDeviceIsNotSavedAsThePhonesOwn() = runBlocking {
        val server = Server()
        val player = emptyPlayer()
        // A save has been asked for, and is waiting out its three seconds...
        val waits = ArrayList<CompletableDeferred<Unit>>()
        val step = QueueStep(save = server::save, saved = server::saved, deviceId = { "feedf00d" }, account = "account-waits", may = { on }, scope = scope, clock = { DAY + 700 },
            pause = { CompletableDeferred<Unit>().also { waits += it }.await() }, onMain = main).also { it.here = player }
        step.changedHere()
        // ...when the PC's queue, saved later than anything done here, is taken up.
        server.savedBy(pc, "1970-01-02T00:10:00Z", "a", "b", "c", current = "b", position = 30_000)
        step.check()
        assertEquals(listOf("[a, b, c] at 1, 30000 ms, paused"), player.replaced)
        // The three seconds are up. What is in the player is the PC's queue, untouched: not saved.
        waits.forEach { it.complete(Unit) }
        yield()
        assertTrue(server.saves.isEmpty())
        assertEquals(pc, server.queue.changedBy)
        // And it is still the PC's after a restart: what says so is kept with the queue.
        assertEquals("1970-01-02T00:10:00Z", player.taken)
        // Played on here, it is this phone's to save.
        player.stamp = DAY + 660
        player.taken = null
        player.playing = true
        step.progressed()
        waits.forEach { it.complete(Unit) }
        yield()
        assertEquals(1, server.saves.size)
    }

    // ---- taking up, and offering -----------------------------------------------------------------

    @Test
    fun theSavedQueueIsTakenUpOfferedOrLeft() = runBlocking {
        val server = Server()
        server.savedBy(pc, "1970-01-02T00:10:00Z", "a", "b", "c", current = "b", position = 30_000)
        // Nothing in the queue here: taken up, paused, and nothing offered.
        val empty = emptyPlayer()
        val emptyStep = step(server, empty)
        emptyStep.check()
        assertEquals(listOf("[a, b, c] at 1, 30000 ms, paused"), empty.replaced)
        assertNull(emptyStep.elsewhere.value)
        // Taken up and left alone, it follows: the PC's next save is taken up as the last was.
        server.savedBy(pc, "1970-01-02T00:10:20Z", "a", "b", "c", current = "c", position = 0)
        emptyStep.check()
        assertEquals("[a, b, c] at 2, 0 ms, paused", empty.replaced.last())
        // A queue of the person's own, not playing: left exactly as it is, and the PC's is
        // offered. Not for half an hour: for as long as it is the newer. The next morning too.
        val idle = PretendPlayer(stamp = DAY + 100)
        val idleStep = step(server, idle)
        idleStep.check()
        assertTrue(idle.replaced.isEmpty())
        assertEquals("Tc", idleStep.elsewhere.value?.title)
        val morning = PretendPlayer(stamp = DAY + 100)
        val morningStep = step(server.apply { time = DAY + 20 * 3_600 }, morning, now = DAY + 20 * 3_600)
        morningStep.check()
        assertTrue(morning.replaced.isEmpty())
        assertEquals("Tc", morningStep.elsewhere.value?.title)
        server.time = DAY + 700
        // Playing something of its own: left alone, and offered what another device was
        // playing in the last half hour.
        val busy = PretendPlayer(playing = true, stamp = DAY + 100)
        val busyStep = step(server, busy)
        busyStep.check()
        assertTrue(busy.replaced.isEmpty())
        assertEquals("Tc", busyStep.elsewhere.value?.title)
        // No player at all (the playback service isn't up): there is nothing to take the
        // queue up or to offer it to. It is looked at again when there is one.
        val none = step(server, null)
        none.check()
        assertNull(none.elsewhere.value)
    }

    @Test
    fun whatALookIsToldIsInTheQueueIsWhatASaveWouldCarryAndForAStationThatOneThing() {
        val songs = listOf("a", "b", "c").map { org.medianexus.music.core.QueueSong(it, 200) }
        assertEquals(listOf("a", "b", "c"), idsHere("b", QueueNow(songs, 1, 30.0)))
        // A radio station is not saved, so a save of it would carry nothing; the look is
        // told the one thing that is there, and never "nothing" of a queue with something
        // in it (which the library takes for an empty queue).
        val station = listOf(org.medianexus.music.core.QueueSong("station-1", 0, radio = true))
        assertEquals(listOf("station-1"), idsHere("station-1", QueueNow(station, 0, 0.0)))
        assertEquals(emptyList<String>(), idsHere(null, null))
    }

    @Test
    fun theSameSongsWithTheSameOneCurrentSavedByAnotherDeviceAreNothingToOffer() = runBlocking {
        // This phone's own queue, paused; a PC holds the same songs at the same one and
        // saves, later. There is nothing there the person does not already have here.
        val server = Server()
        val player = PretendPlayer(current = "b", stamp = DAY + 600).apply { songs = listOf("a", "b", "c") }
        val step = step(server, player)
        server.savedBy(pc, "1970-01-02T00:11:00Z", "a", "b", "c", current = "b", position = 40_000)
        step.check()
        assertNull(step.elsewhere.value)
        // The same song current in another list is another queue, and is offered. (So the
        // look must be told the list, not only the song.)
        server.savedBy(pc, "1970-01-02T00:11:10Z", "a", "b", "d", current = "b", position = 45_000)
        step.check()
        assertEquals("Tb", step.elsewhere.value?.title)
        assertEquals(emptyList<String>(), player.replaced)
    }

    @Test
    fun aQueueThePersonHasMadeTheirOwnIsNeverReplacedByItself() = runBlocking {
        // What happened on a phone beside a PC. The PC is playing, and saves as it goes.
        val server = Server()
        var now = DAY + 610
        val waits = ArrayList<CompletableDeferred<Unit>>()
        val player = emptyPlayer()
        val step = QueueStep(save = server::save, saved = server::saved, deviceId = { "feedf00d" }, account = "account-own", may = { on }, scope = scope, clock = { now },
            pause = { CompletableDeferred<Unit>().also { waits += it }.await() }, onMain = main).also { it.here = player }
        suspend fun settled() {
            waits.toList().forEach { it.complete(Unit) }
            yield()
        }
        // The phone, with nothing in its queue, takes the PC's up, and goes on following it.
        server.time = now
        server.savedBy(pc, "1970-01-02T00:10:00Z", "a", "b", "c", current = "b", position = 30_000)
        step.check()
        server.savedBy(pc, "1970-01-02T00:10:20Z", "a", "b", "c", current = "b", position = 50_000)
        step.check()
        assertEquals(listOf("[a, b, c] at 1, 30000 ms, paused", "[a, b, c] at 1, 50000 ms, paused"), player.replaced)

        // The person adds a song to it, at 00:11:00. It is this phone's own queue from then.
        now = DAY + 660
        server.time = now
        player.songs = listOf("a", "b", "c", "x")
        player.stamp = now
        player.taken = null
        player.revision++
        step.forget()
        step.changedHere()
        settled()
        // Its save goes (the PC's last save is the older)...
        assertEquals(listOf(listOf("a", "b", "c", "x")), server.saves.map { it.ids })
        // ...and twenty seconds later the PC, playing, saves over it without a look.
        server.savedBy(pc, "1970-01-02T00:11:20Z", "a", "b", "c", current = "b", position = 110_000)
        // The phone looks, and looks again a minute on. The PC's queue is the newer each
        // time, and it is not put in the phone's queue's place: the song is still there.
        for (at in listOf(DAY + 700L, DAY + 760L)) {
            now = at
            server.time = at
            step.check()
            settled()
        }
        assertEquals(listOf("a", "b", "c", "x"), player.songs)
        assertEquals(2, player.replaced.size)
        // The phone does not save over the PC again either: the two don't take turns.
        assertEquals(1, server.saves.size)
        assertEquals(pc, server.queue.changedBy)
        // The PC's queue is offered instead (the same song, but not the same songs after
        // it), and goes on being offered as the PC moves on.
        assertEquals("Tb", step.elsewhere.value?.title)
        server.savedBy(pc, "1970-01-02T00:13:00Z", "a", "b", "c", current = "c", position = 0)
        now = DAY + 790
        server.time = now
        step.check()
        assertEquals("Tc", step.elsewhere.value?.title)
        assertEquals(listOf("a", "b", "c", "x"), player.songs)
        // The person does something else to the queue here: the offer is withdrawn at once
        // (as the playback service does, at the action), and that offer is done with. It is
        // not made again at the next look, though the phone's clock had not yet moved on...
        step.actedPast()
        assertNull(step.elsewhere.value)
        step.check()
        assertNull(step.elsewhere.value)
        // ...but what the PC saves next is another offer.
        server.savedBy(pc, "1970-01-02T00:13:05Z", "a", "b", "c", current = "c", position = 5_000)
        step.check()
        assertEquals("Tc", step.elsewhere.value?.title)
        // A look that cannot ask the server leaves no offer standing to be tapped.
        server.onRead = { throw org.medianexus.music.net.ApiError.Network("The connection dropped.") }
        step.check()
        assertNull(step.elsewhere.value)
        // And one that is taken is not offered again while it is still what the server holds.
        server.onRead = {}
        step.check()
        assertEquals("Tc", step.elsewhere.value?.title)
        step.continueHere()
        yield()
        assertEquals("[a, b, c] at 2, 5000 ms, playing", player.replaced.last())
        player.playing = false
        player.stamp = DAY + 660
        step.check()
        assertNull(step.elsewhere.value)
    }

    // ---- "Continue here" is a choice like any other ---------------------------------------------------

    @Test
    fun continueHereTakesItsPlaceInTheOrderOfChoicesAtTheTap() = runBlocking {
        val server = Server()
        server.savedBy(pc, "1970-01-02T00:10:00Z", "a", "b", "c", current = "b", position = 30_000)
        val player = PretendPlayer(playing = true, stamp = DAY + 100)
        val step = step(server, player)
        step.check()
        assertEquals("Tb", step.elsewhere.value?.title)
        // Tapped, with the main thread busy: the queue is not yet with the player...
        main.busy = true
        val before = Choices.latest
        step.continueHere()
        assertTrue(player.replaced.isEmpty())
        // ...but its place is taken: whatever the person does next (a pause, here) is later.
        assertEquals(before + 1, Choices.latest)
        val pause = Choices.take()
        main.free()
        // The player is handed the tap's place, which the pause has overtaken (what it does
        // with that is the playback service's: see ContinueHereTest).
        assertEquals(listOf<Long?>(pause - 1), player.choices)
        assertFalse(Choices.stands(player.choices.single()!!))
        // And the offer is gone once taken.
        assertNull(step.elsewhere.value)
        // The server out of reach is no reason to refuse it: the songs may be on the phone.
        // (The person has gone back to something of their own. The offer that was taken is
        // not made again; what the PC saves next is another.)
        player.current = "mine"
        player.songs = listOf("mine", "next")
        step.check()
        assertNull(step.elsewhere.value)
        server.savedBy(pc, "1970-01-02T00:10:20Z", "a", "b", "c", current = "b", position = 50_000)
        step.check()
        reached = false
        step.continueHere()
        assertEquals(2, player.replaced.size)
    }

    @Test
    fun onceTheSettingIsOffNothingIsOfferedAndAnAnswerOnItsWayIsNotUsed() = runBlocking {
        val server = Server()
        server.savedBy(pc, "1970-01-02T00:10:00Z", "a", "b", "c", current = "b", position = 30_000)
        // Two phones' worth: one playing (it would be offered the PC's queue), one idle (it
        // would take it up). Each has asked the server, and the answer is on its way...
        val held = CompletableDeferred<Unit>()
        server.onRead = { held.await() }
        val busy = PretendPlayer(playing = true, stamp = DAY + 100)
        val idle = PretendPlayer(stamp = DAY + 100)
        val offered = step(server, busy)
        val taken = step(server, idle)
        val looks = listOf(scope.launch { offered.check() }, scope.launch { taken.check() })
        // ...when the setting is switched off.
        on = false
        offered.forget()
        taken.forget()
        held.complete(Unit)
        looks.joinAll()
        assertNull("offered after the setting was switched off", offered.elsewhere.value)
        assertTrue("taken up after the setting was switched off", idle.replaced.isEmpty())

        // An offer made while it was on is not acted on once it is off, even before anything
        // has cleared it away...
        on = true
        server.onRead = {}
        offered.check()
        assertEquals("Tb", offered.elsewhere.value?.title)
        on = false
        val place = Choices.latest
        offered.continueHere()
        assertTrue(busy.replaced.isEmpty())
        assertEquals("a choice that was not made took a place", place, Choices.latest)
        assertNull(offered.elsewhere.value)
        // ...and a queue being made ready for the player when it goes off is not put in.
        on = true
        idle.meanwhile = { on = false }
        taken.check()
        assertTrue(idle.replaced.isEmpty())
    }

    // ---- P74 R1/R17: a look that is slow, stuck or left behind ---------------------------------

    /**
     * Signed out and straight back in as the same person: the earlier sign-in's look is still
     * out and never finishes (in the tests: a look of an earlier test whose main-thread step was
     * dropped with its looper; in the app: an ask still out, up to its 45 s limit). The next
     * sign-in's look does not wait behind it: it reads the server and offers at once. (Before
     * P74 the look's turn was one lock per account for the whole process, so this waited for
     * ever: the gate's ContinueHereTest failure, whose tests all sign in as the same person.)
     */
    @Test
    fun aLookOfAnEarlierSignInThatNeverFinishesDoesNotHoldUpTheNextSignInsLook() = runBlocking {
        val account = "account-${System.nanoTime()}"
        val left = Server().apply { savedBy(pc, "1970-01-02T00:05:02Z", "a", "b") }
        val never = CompletableDeferred<Unit>()
        left.onRead = { never.await() }
        val earlierLife = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val earlier = QueueStep(save = left::save, saved = left::saved, deviceId = { "feedf00d" }, account = account, may = { on && reached }, on = { on },
            scope = earlierLife, clock = { DAY + 700 }, pause = {}, onMain = main).also { it.here = PretendPlayer(stamp = DAY + 300) }
        val stuck = earlierLife.launch { earlier.check() }
        assertEquals(1, left.asked)
        assertFalse(stuck.isCompleted)
        val server = Server().apply { savedBy(pc, "1970-01-02T00:05:02Z", "a", "b") }
        val next = QueueStep(save = server::save, saved = server::saved, deviceId = { "feedf00d" }, account = account, may = { on && reached }, on = { on },
            scope = scope, clock = { DAY + 700 }, pause = {}, onMain = main).also { it.here = PretendPlayer(stamp = DAY + 300) }
        val look = scope.launch { next.check() }
        assertTrue("the next sign-in's look waited behind the earlier sign-in's", look.isCompleted)
        assertEquals(1, server.asked)
        assertEquals("Ta", next.elsewhere.value?.title)
        never.complete(Unit)
        earlierLife.cancel()
    }

    /**
     * The deliberate state: within one sign-in the first look is stuck (its ask out) and a second
     * look is asked for. The second waits its turn, so that what it finds is never put in before
     * the first's; it does not read the server beside it. When the first's ask ends (in the app:
     * answered, or given up at the API's 45 s limit, which is an ApiError and clears the offer),
     * the turn is let go and the second look runs and offers.
     */
    @Test
    fun aSecondLookAskedWhileTheFirstIsStuckRunsWhenTheFirstsAskEnds() = runBlocking {
        val server = Server().apply { savedBy(pc, "1970-01-02T00:05:02Z", "a", "b") }
        val held = CompletableDeferred<Unit>()
        server.onRead = {
            if (server.asked == 1) {
                held.await()
                throw org.medianexus.music.net.ApiError.Network("given up")
            }
        }
        val step = step(server, PretendPlayer(stamp = DAY + 300))
        val first = scope.launch { step.check() }
        val second = scope.launch { step.check() }
        assertEquals("the second look read the server beside the first", 1, server.asked)
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        assertNull(step.elsewhere.value)
        held.complete(Unit)
        assertTrue(first.isCompleted)
        assertTrue("the second look ran once the first's ask ended", second.isCompleted)
        assertEquals(2, server.asked)
        assertEquals("Ta", step.elsewhere.value?.title)
    }

    private companion object {
        /** 1970-01-02T00:00:00Z. */
        const val DAY = 86_400L
    }
}
