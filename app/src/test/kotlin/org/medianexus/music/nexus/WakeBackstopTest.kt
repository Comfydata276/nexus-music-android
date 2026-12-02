package org.medianexus.music.nexus

import org.junit.Assert.assertEquals
import org.junit.Test

/** P44: the drivers' backstop, by itself. */
class WakeBackstopTest {
    @Test
    fun dueAtItsOwnStepIsDrivenOnceAtOnceThenHeldBackAndCounted() {
        var held = 0
        val backstop = WakeBackstop { held++ }
        // Ahead of its step: when due.
        assertEquals(500, backstop.wait(next = 1_500, drivenAt = 1_000, now = 1_000))
        // Passed during the step (ahead of the step's own time): at once, and not held.
        assertEquals(0, backstop.wait(next = 1_001, drivenAt = 1_000, now = 1_003))
        // Due at its own step: once at once.
        assertEquals(0, backstop.wait(next = 900, drivenAt = 1_000, now = 1_000))
        assertEquals(0, held)
        // Due again at the next step: held back, counted, each time.
        assertEquals(WakeBackstop.HELD_MS, backstop.wait(next = 1_000, drivenAt = 1_000, now = 1_000))
        assertEquals(WakeBackstop.HELD_MS, backstop.wait(next = 1_250, drivenAt = 1_250, now = 1_251))
        assertEquals(2, held)
        // Ahead again: lets go; the next due one is at once again.
        assertEquals(100, backstop.wait(next = 1_600, drivenAt = 1_500, now = 1_500))
        assertEquals(0, backstop.wait(next = 1_600, drivenAt = 1_600, now = 1_600))
        // No wake asked for: afresh.
        backstop.clear()
        assertEquals(0, backstop.wait(next = 1_700, drivenAt = 1_700, now = 1_700))
        assertEquals(2, held)
    }
}
