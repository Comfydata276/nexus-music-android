package org.medianexus.music.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** The queue screen's rows (the owner's ask): left to right plays a copy of the song next and
 *  leaves the row where it is; right to left still takes it out. */
class QueueRowSwipeTest {
    private fun swipe(start: Float = 200f) = QueueRowSwipe(start, edge = 48f, slop = 8f, threshold = 112f, removeAt = 400f)

    @Test
    fun leftToRightPastTheThresholdPlaysNextAndShortOfItNothing() {
        val far = swipe()
        assertEquals(QueueRowSwipe.Way.NEXT, far.move(20f, 2f))
        far.move(130f, 4f)
        assertEquals(QueueRowSwipe.Outcome.PLAY_NEXT, far.finish())
        val short = swipe()
        short.move(20f, 0f)
        short.move(90f, 0f)
        assertEquals(QueueRowSwipe.Outcome.NONE, short.finish())
    }

    @Test
    fun rightToLeftStillRemoves() {
        val away = swipe()
        assertEquals(QueueRowSwipe.Way.REMOVE, away.move(-20f, 0f))
        away.move(-420f, 0f)
        assertEquals(QueueRowSwipe.Outcome.REMOVE, away.finish())
        val back = swipe()
        back.move(-20f, 0f)
        back.move(-100f, 0f)
        assertEquals(QueueRowSwipe.Outcome.NONE, back.finish())
    }

    @Test
    fun theBackEdgeAndAScrollNeverBelongToTheRow() {
        val edge = swipe(start = 20f)
        assertEquals(QueueRowSwipe.Way.IGNORED, edge.move(30f, 0f))
        edge.move(200f, 0f)
        assertEquals(QueueRowSwipe.Outcome.NONE, edge.finish())
        val scroll = swipe()
        assertEquals(QueueRowSwipe.Way.IGNORED, scroll.move(4f, 30f))
        assertEquals(QueueRowSwipe.Outcome.NONE, scroll.finish())
    }

    @Test
    fun aSwipeTakenAwayPastTheThresholdDoesNothing() {
        // Review of P28, 7: the sheet dismissed, or a system gesture taking over.
        val next = swipe()
        next.move(20f, 0f)
        next.move(300f, 0f)
        next.cancel()
        assertEquals(QueueRowSwipe.Outcome.NONE, next.finish())
        val away = swipe()
        away.move(-20f, 0f)
        away.move(-500f, 0f)
        away.cancel()
        assertEquals(QueueRowSwipe.Outcome.NONE, away.finish())
    }
}
