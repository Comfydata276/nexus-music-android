package org.medianexus.music.ui.parts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueSwipeGestureTest {
    private fun gesture(x: Float = 50f) = QueueSwipeGesture(x, edge = 24f, slop = 8f, threshold = 112f)

    @Test
    fun releaseRequiresTheThresholdAndEachSwipeCanAddTheSameSongOnce() {
        val queued = mutableListOf<String>()
        val add = { queued.add("same"); Unit }
        gesture().apply {
            move(111f, 0f)
            assertFalse(ready)
            finish(add)
        }
        gesture().apply {
            move(130f, 2f)
            assertTrue(ready)
            move(96f, 2f)
            finish(add)
        }
        assertTrue(queued.isEmpty())
        repeat(2) {
            gesture().apply {
                move(112f, 0f)
                assertTrue(ready)
                finish(add)
                finish(add)
            }
        }
        assertEquals(listOf("same", "same"), queued)
    }

    @Test
    fun theBackEdgeAndVerticalAndLeftDragsNeverBelongToTheRow() {
        for ((start, x, y) in listOf(Triple(23f, 180f, 0f), Triple(50f, 12f, 60f), Triple(50f, -180f, 0f))) {
            val pending = gesture(start)
            assertEquals(QueueSwipeGesture.State.IGNORED, pending.move(x, y))
            pending.move(190f, 0f)
            pending.finish { error("This gesture belongs to something else") }
        }
        assertEquals(QueueSwipeGesture.State.MOVING, gesture(25f).move(30f, 1f))
    }
}
