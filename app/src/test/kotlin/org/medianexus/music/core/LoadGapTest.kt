package org.medianexus.music.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the main thread is refused the shared library (`Core.load`). (That it is the main thread is
 *  never so in a JVM test: what is asked there is tested by itself.) */
class LoadGapTest {
    @Test
    fun aLoadThatEndsWhileItIsAskedAboutHasBegun() {
        var ready = false
        // As `load` ends: `ready` first, then `loading` is taken back. Here just as that is looked at.
        assertFalse(Core.notBegun(loading = { ready = true; false }, ready = { ready }))
    }

    @Test
    fun onlyALoadThatNobodyHasBegunIsRefused() {
        assertTrue(Core.notBegun(loading = { false }, ready = { false }))
        assertFalse("under way", Core.notBegun(loading = { true }, ready = { false }))
        assertFalse("there", Core.notBegun(loading = { false }, ready = { true }))
    }
}
