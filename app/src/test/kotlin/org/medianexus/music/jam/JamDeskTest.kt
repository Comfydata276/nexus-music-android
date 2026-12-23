package org.medianexus.music.jam

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.JamLine
import org.medianexus.music.nexus.jamHttp

/** Core's machine as the phone keeps it, on real lines to a door on this machine (T-1, T-4). */
class JamDeskTest {
    private val door = JamDoor()
    private val http = door.trusting(jamHttp())
    private val ahead = AtomicLong()
    private val clock = { 1_000_000 + System.nanoTime() / 1_000_000 + ahead.get() }
    private var desk = JamDesk({ what, heard -> JamLine(http, what, heard) }, clock)

    @After
    fun stop() {
        desk.account(null)
        until("nobody's") { desk.link.value == null }
        door.close()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun until(what: String, holds: () -> Boolean) {
        val deadline = System.nanoTime() + SECONDS.toNanos(8)
        while (!holds()) {
            if (System.nanoTime() > deadline) throw AssertionError("never: $what (${desk.link.value?.shown?.value})")
            Thread.sleep(5)
        }
    }

    private fun signIn(name: String): JamLink {
        val before = desk.link.value
        desk.account(name)
        until("$name's machine") { desk.link.value.let { it != null && it !== before } }
        return desk.link.value!!
    }

    private val JamLink.now: Shown get() = shown.value
    private fun JamLink.reaches(stage: Stage) = until("$stage") { shown.value.stage == stage }

    private fun JamLink.join(name: String = "Ash"): JamDoor.Guest {
        press(Press.Join(door.link, name))
        val guest = door.guest()
        assertEquals("""{"join":{"name":"$name","terms":1}}""", guest.pressed().toString())
        guest.welcome(name)
        reaches(Stage.IN)
        return guest
    }

    @Test
    fun aWholeVisit() {
        val link = signIn("Ash")
        assertEquals(Shown(door = Door(name = "Ash")), link.now)
        link.press(Press.Join(door.link, "Ash"))
        link.reaches(Stage.JOINING)
        val guest = door.guest()
        assertEquals("""{"join":{"name":"Ash","terms":1}}""", guest.pressed().toString())
        guest.welcome()
        link.reaches(Stage.IN)
        val jam = link.now.jam!!
        assertEquals("In a Jam · 2 people here", jam.strip)
        assertEquals(listOf(Person.Host, Person.You(Name("Ash"))), jam.people)
        assertEquals("Now", jam.song!!.title)
        assertEquals(listOf("Queued 1", "Queued 2"), jam.queue.map { it.title })
        assertNull(jam.song.picture)
        // It goes on by the clock the screens are given.
        assertTrue(jam.song.position.runs)
        assertTrue(jam.song.position.now(link.now(), jam.song.durationMs) in 61_000L..70_000L)

        // The picture, once: the next view has the very same one.
        guest.says(JamDoor.cover())
        until("the picture") { link.now.jam?.song?.picture != null }
        val picture = link.now.jam!!.song!!.picture!!
        assertEquals(Picture(ByteArray(64 * 64 * 3) { 7 }), picture)
        guest.says(JamDoor.view(n = 2, title = "Still now"))
        until("the next view") { link.now.jam?.song?.title == "Still now" }
        assertSame(picture, link.now.jam!!.song!!.picture)

        // A press goes out as the song shown, and is answered.
        link.press(Press.Skip)
        val steer = guest.pressed().toString()
        assertTrue(steer, """"do":{"skip":{"song":"${JamDoor.SONG}"}}""" in steer)
        until("said to be on its way") { link.now.jam?.working == "Skipping…" }
        guest.says(JamDoor.result(1, "skipped"))
        guest.says(JamDoor.view(n = 3, title = "Next", song = "22".repeat(16), queue = listOf(JamDoor.entry(2))))
        until("the next song") { link.now.jam?.let { it.song?.title == "Next" && it.working.isEmpty() } == true }
        assertNull("another song's picture", link.now.jam!!.song!!.picture)

        // Out: said to the door, and then the line is closed.
        link.press(Press.Leave)
        link.reaches(Stage.DOOR)
        assertEquals("You left the Jam.", link.now.message?.words)
        assertNull(link.now.jam)
        assertEquals("""{"leave":{}}""", guest.pressed().toString())
        assertEquals(JamDoor.CLOSE, generateSequence { guest.hears() }.first { "beat" !in it })
        assertTrue("nobody comes back", door.nobody(500))
    }

    @Test
    fun aLostLineComesBackAndWhatTheOldOneStillSaysChangesNothing() {
        val link = signIn("Ash")
        val old = link.join()
        // The network goes and comes: the machine lets the old line go without waiting for it.
        desk.network(false)
        until("it says so") { link.now.jam?.line == Line.RECONNECTING }
        desk.network(true)
        val new = door.guest()
        assertEquals("""{"resume":{"proof":"${JamDoor.PROOF}"}}""", new.pressed().toString())
        runCatching { old.says(JamDoor.view(n = 9, title = "From the past")) }
        runCatching { old.says(JamDoor.over("ended")) }
        new.welcome(view = JamDoor.view(n = 1, title = "Back"))
        until("back") { link.now.jam?.let { it.line == Line.STEADY && it.song?.title == "Back" } == true }
        old.cut()
        Thread.sleep(200)
        assertEquals(Stage.IN, link.now.stage)
        assertEquals("Back", link.now.jam!!.song!!.title)
    }

    @Test
    fun anotherAccountBeginsWithNothingOfTheLast() {
        val first = signIn("Ash")
        val guest = first.join(name = "Somebody")
        val second = signIn("Wren")
        assertNotSame(first, second)
        assertEquals(Shown(door = Door(name = "Wren")), second.now)
        val last = first.now
        // Neither its presses nor its line's late words are anybody's now.
        runCatching { guest.says(JamDoor.view(n = 5, title = "Late")) }
        first.press(Press.Join(door.link, "Ash"))
        assertTrue("it joins nothing", door.nobody(500))
        assertEquals(last, first.now)
        assertEquals(Shown(door = Door(name = "Wren")), second.now)
        // Its line is let go.
        assertTrue(generateSequence { guest.hears() }.first { it == JamDoor.CLOSE || it == JamDoor.GONE }.isNotEmpty())
        // And the new one's own line, numbered from the start again, is its own.
        val again = second.join("Wren")
        guest.cut()
        again.says(JamDoor.view(n = 2, title = "Wren's"))
        until("shown") { second.now.jam?.song?.title == "Wren's" }
    }

    @Test
    fun nobodySignedInHasNoMachine() {
        assertNull(desk.link.value)
        signIn("Ash").join()
        desk.account(null)
        until("gone") { desk.link.value == null }
        assertNotNull(signIn("Ash"))
    }

    /** Android stopped the app: the time went by, and nobody took a turn in it. */
    private fun asleepForTwoMinutes() {
        desk.sight(false)
        ahead.addAndGet(120_000)
        desk.sight(true)
    }

    @Test
    fun awayForTwoMinutesWithNoTurnTakenTheOldLineIsAskedAndIsStillGood() {
        val link = signIn("Ash")
        val guest = link.join()
        asleepForTwoMinutes()
        assertEquals("""{"beat":{}}""", guest.hears())
        guest.says("""{"beat":{}}""")
        guest.says(JamDoor.view(n = 2, title = "Meanwhile"))
        until("shown as live") { link.now.jam?.let { it.line == Line.STEADY && it.song?.title == "Meanwhile" } == true }
        assertTrue("no second line", door.nobody(500))
    }

    @Test
    fun awayForTwoMinutesWithNoTurnTakenAndTheOldLineDeadItComesBackByItself() {
        val link = signIn("Ash")
        val old = link.join()
        asleepForTwoMinutes()
        assertEquals("""{"beat":{}}""", old.hears())
        until("not called live") { link.now.jam?.line == Line.RECONNECTING }
        ahead.addAndGet(10_000)
        // (The desk waits by the real clock. Anything said to it lets it see that this one has moved.)
        desk.sight(true)
        val new = door.guest()
        assertEquals("""{"resume":{"proof":"${JamDoor.PROOF}"}}""", new.pressed().toString())
        new.welcome(view = JamDoor.view(title = "Back"))
        until("back") { link.now.jam?.let { it.line == Line.STEADY && it.song?.title == "Back" } == true }
        old.cut()
        Thread.sleep(100)
        assertEquals(Line.STEADY, link.now.jam!!.line)
    }

    @Test
    fun aPressReturnsAtOnceWhateverTheDeskIsDoing() {
        val busy = CountDownLatch(1)
        val opening = CountDownLatch(1)
        desk = JamDesk({ what, heard ->
            opening.countDown()
            busy.await(8, SECONDS)
            JamLine(http, what, heard)
        }, clock)
        val link = signIn("Ash")
        link.press(Press.Join(door.link, "Ash"))
        assertTrue(opening.await(5, SECONDS))
        val before = System.nanoTime()
        repeat(100) { link.press(Press.Play) }
        desk.sight(true)
        desk.network(true)
        assertTrue("it waited", System.nanoTime() - before < SECONDS.toNanos(1))
        busy.countDown()
        door.guest().welcome()
        link.reaches(Stage.IN)
    }

    @Test
    fun aLineThatCannotEvenBeginIsALineLost() {
        desk = JamDesk({ _, _ -> throw IllegalArgumentException("no") }, clock)
        val link = signIn("Ash")
        link.press(Press.Join(door.link, "Ash"))
        until("said") { link.now.stage == Stage.DOOR && link.now.door.wrong != null }
        assertEquals("The connection was lost. Join again.", link.now.door.wrong)
    }
}
