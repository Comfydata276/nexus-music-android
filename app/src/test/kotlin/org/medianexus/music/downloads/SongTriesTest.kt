package org.medianexus.music.downloads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PD-P2: the pace of tries at one song, and its end, on a stand-in clock (see [SongTries]). */
class SongTriesTest {
    private var clock = 0L
    private val tries = SongTries { clock }

    /** Fails `id` once and moves the clock on to when its next try may go; the wait. */
    private fun failAndWait(id: String, answered: Boolean = true, reached: Long = 0): Long {
        assertFalse(tries.failed(id, answered, reached))
        val wait = tries.waitFor(id)
        clock += wait
        return wait
    }

    @Test
    fun thePaceTable() {
        assertEquals(0, tries.waitFor("s1"))
        val waits = (1..5).map { failAndWait("s1") }
        assertEquals(listOf(0L, 2_000L, 6_000L, 20_000L, 40_000L), waits)
        // The sixth in a row while the server answered is the end, and the song is forgotten.
        assertTrue(tries.failed("s1", answered = true, reached = 0))
        assertEquals(0, tries.waitFor("s1"))
        assertEquals(0, tries.inARow("s1"))
    }

    @Test
    fun neverMoreThanFiveTriesInAMinute() {
        // Tries that fail at once, each at the first moment it may go, while the server
        // doesn't answer (so it never ends).
        val at = mutableListOf<Long>()
        repeat(40) {
            at += clock
            failAndWait("s1", answered = false)
        }
        for (t in at) assertTrue("tries at $at", at.count { it >= t && it < t + 60_000 } <= 5)
        // After the first few, one a minute.
        assertEquals(60_000L, at[20] - at[19])
    }

    @Test
    fun failuresWhileTheServerDoesNotAnswerCountForNothing() {
        repeat(20) { failAndWait("s1", answered = false) }
        assertEquals(0, tries.inARow("s1"))
        repeat(5) { failAndWait("s1") }
        assertEquals(5, tries.inARow("s1"))
        assertTrue(tries.failed("s1", answered = true, reached = 0))
    }

    @Test
    fun anOutageBetweenFailuresNeitherCountsNorStartsTheRowAgain() {
        repeat(3) { failAndWait("s1") }
        repeat(4) { failAndWait("s1", answered = false) }
        assertEquals(3, tries.inARow("s1"))
        repeat(2) { failAndWait("s1") }
        assertTrue(tries.failed("s1", answered = true, reached = 0))
    }

    @Test
    fun moreOfTheSongArrivingBeginsItAllAgain() {
        repeat(5) { failAndWait("s1", reached = 0) }
        // This try brought more of it than any before: it was getting somewhere.
        assertEquals(0L, failAndWait("s1", reached = 131_072))
        assertEquals(1, tries.inARow("s1"))
        // The same again (nothing more): counted.
        assertEquals(2_000L, failAndWait("s1", reached = 131_072))
        assertEquals(2, tries.inARow("s1"))
    }

    @Test
    fun eachSongHasItsOwnAndForgettingOneStartsItAfresh() {
        repeat(3) { failAndWait("s1") }
        assertEquals(0L, failAndWait("s2"))
        tries.forget("s1")
        assertEquals(0, tries.waitFor("s1"))
        assertEquals(0, tries.inARow("s1"))
        assertEquals(0L, failAndWait("s1"))
    }

    /** Fails `id` until it is given up on. */
    private fun giveUpOn(id: String, took: Long = 0) {
        while (!tries.failed(id, answered = true, reached = 0, took = took)) clock += tries.waitFor(id)
    }

    @Test
    fun afterThreeSongsInARowEachOtherIsTriedOnceUntilOneArrives() {
        giveUpOn("s1")
        giveUpOn("s1") // (The same song again is not another song.)
        giveUpOn("s2")
        assertFalse(tries.hurried)
        giveUpOn("s3")
        assertTrue(tries.hurried)
        assertTrue("one try", tries.failed("s4", answered = true, reached = 0))
        assertFalse("the server not answering is waited for, as ever", tries.failed("s5", answered = false, reached = 0))
        tries.came("s6")
        assertFalse(tries.hurried)
        assertFalse(tries.failed("s7", answered = true, reached = 0))
    }

    @Test
    fun aTryThatBroughtMoreOfTheSongIsNeverTheOneTry() {
        for (id in listOf("s1", "s2", "s3")) giveUpOn(id)
        assertFalse("on its way", tries.failed("s4", answered = true, reached = 50_000, took = 30_000))
        assertFalse("further on", tries.failed("s4", answered = true, reached = 120_000, took = 30_000))
        assertFalse("a weak signal is no reason to leave the rest", tries.notNow)
        assertTrue("no further", tries.failed("s4", answered = true, reached = 120_000))
    }

    @Test
    fun aSlowOneTryLeavesTheRestUntilSomethingIsAskedFor() {
        for (id in listOf("s1", "s2", "s3")) giveUpOn(id, took = 30_000)
        assertFalse(tries.notNow)
        assertTrue(tries.failed("s4", answered = true, reached = 0, took = Downloads.SLOW_TRY_MILLIS))
        assertTrue(tries.notNow)
        tries.afresh()
        assertFalse(tries.notNow || tries.hurried)
    }
}
