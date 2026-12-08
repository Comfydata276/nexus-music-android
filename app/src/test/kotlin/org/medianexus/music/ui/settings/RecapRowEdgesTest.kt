package org.medianexus.music.ui.settings

import androidx.lifecycle.Lifecycle.Event
import org.junit.Assert.assertEquals
import org.junit.Test
import org.medianexus.music.nexus.JournalScope

/**
 * P80 N6 (C64): the recap row says only "in view" and "out of view", once per change. The app
 * going to the background or the screen turning off with the row showing (the activity stopped)
 * is "out of view", and coming back is "in view" again: a phone left on that screen in a pocket
 * asks nothing.
 */
class RecapRowEdgesTest {
    private class Told : RecapNoticeTold {
        val said = mutableListOf<String>()
        override fun wanted() { said += "in view" }
        override fun unwanted() { said += "out of view" }
        override fun refresh(scope: JournalScope) { said += "refresh" }
        override fun accept(scope: JournalScope) { said += "accept" }
        override fun later() { said += "later" }
        override fun hidden() { said += "hidden" }
        override fun shown() { said += "shown" }
    }

    @Test
    fun theRowSaysInViewAndOutOfViewOncePerChangeAcrossTheBackgroundAndTheScreenOff() {
        val told = Told()
        val edges = RecapRowEdges(told)
        // Opened with the app in front (the observer is told up to ON_RESUME at once).
        for (event in listOf(Event.ON_CREATE, Event.ON_START, Event.ON_RESUME)) edges.lifecycle(event)
        // The screen turns off, or the app goes to the background: paused, then stopped.
        for (event in listOf(Event.ON_PAUSE, Event.ON_STOP)) edges.lifecycle(event)
        // Back in front.
        for (event in listOf(Event.ON_START, Event.ON_RESUME)) edges.lifecycle(event)
        // A dialog over it (paused only) is still in view.
        edges.lifecycle(Event.ON_PAUSE)
        edges.lifecycle(Event.ON_RESUME)
        // The row leaves the screen, then the activity stops: one "out of view".
        edges.left()
        edges.lifecycle(Event.ON_PAUSE)
        edges.lifecycle(Event.ON_STOP)
        edges.left()
        assertEquals(listOf("in view", "out of view", "in view", "out of view"), told.said)
    }

    @Test
    fun aRowLeftWhileTheAppIsInTheBackgroundSaysNothingMore() {
        val told = Told()
        val edges = RecapRowEdges(told)
        edges.lifecycle(Event.ON_START)
        edges.lifecycle(Event.ON_STOP)
        edges.left()
        assertEquals(listOf("in view", "out of view"), told.said)
    }
}
