package org.medianexus.music.ui.jam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.jam.By
import org.medianexus.music.jam.Can
import org.medianexus.music.jam.JamStandIns
import org.medianexus.music.jam.Row
import org.medianexus.music.jam.SongId

/** The menu of a row of a Jam's queue: it looks as what is in it can be used. */
class JamRowMenuTest {
    private fun row(takeBack: Can) = Row(SongId("a"), "Song", "", By.You, takeBack = takeBack)

    @Test
    fun itsButtonIsGreyWhereAllThatIsInItIs() {
        val live = Can.YES.look
        val grey = Can.GREY.look
        assertTrue(grey < live)
        // Steering off, one's own song already being taken back: its one entry is grey.
        assertEquals(grey, row(Can.GREY).menuLook(rows = Can.HIDDEN), 0f)
        assertEquals(live, row(Can.YES).menuLook(rows = Can.HIDDEN), 0f)
        // With steering on, there is "Play now" besides.
        assertEquals(live, row(Can.GREY).menuLook(rows = Can.YES), 0f)
        assertEquals(live, row(Can.YES).menuLook(rows = Can.GREY), 0f)
        assertEquals(grey, row(Can.HIDDEN).menuLook(rows = Can.GREY), 0f)
    }

    @Test
    fun whileItStandsOpenItFollowsTheRow() {
        val opened = JamStandIns.on.queue.first()
        assertEquals(Can.YES, opened.takeBack)
        // The line is lost meanwhile; a guest's row further down is found as well.
        assertEquals(Can.GREY, JamStandIns.reconnecting.asItStands(opened).takeBack)
        val later = JamStandIns.on.later.single()
        assertEquals("another", JamStandIns.on.copy(later = listOf(later.copy(title = "another"))).asItStands(later).title)
        // It was played, or taken away: as it was.
        assertEquals(opened, JamStandIns.empty.asItStands(opened))
    }
}
