package org.medianexus.music.ui.parts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P79b: a drag under way when the bar stops taking presses is kept and let go; none starts in that window. */
class BarPressTest {
    @Test
    fun aDragStartedBeforeTheWindowIsKeptAndLetGo() {
        val press = BarPress()
        assertTrue(press.start(takesPress = true))
        // (The window opens here: `takesPress` turns false. The drag is not asked again.)
        assertTrue("the drag goes on in the window", press.dragging)
        assertTrue("its let-go is released", press.end())
        assertFalse(press.dragging)
    }

    @Test
    fun noDragStartsInTheWindowAndItsLetGoReleasesNothing() {
        val press = BarPress()
        assertFalse(press.start(takesPress = false))
        assertFalse(press.dragging)
        assertFalse("nothing is let go", press.end())
    }

    @Test
    fun aDragEndsOnceAndTheNextIsDecidedAfresh() {
        val press = BarPress()
        assertTrue(press.start(takesPress = true))
        assertTrue(press.end())
        assertFalse("a second end (cancel after let go) releases nothing", press.end())
        assertFalse(press.start(takesPress = false))
        assertTrue(press.start(takesPress = true))
    }
}
