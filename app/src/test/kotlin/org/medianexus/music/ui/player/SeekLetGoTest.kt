package org.medianexus.music.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P74 second closing round (S-A), from the walk rig's film (7 Dec, 30 fps, the final build before
 * this): after a seek let go at 5:50 on the followed PC, the bar showed the old place (0:25) for
 * two frames, the bridge's snapshots from before it had taken the press, then 5:50.
 */
class SeekLetGoTest {
    @Test
    fun theBarStandsWhereItWasLetGoUntilTheBridgeHasTakenThePressThenIsTheBridges() {
        val letGo = SeekLetGo()
        assertEquals("nothing let go: the bridge's", 25_000L, letGo.shown(25_000))
        letGo.letGo(350_000, press = 41)
        assertEquals(41L, letGo.waiting)
        letGo.taken(40)
        assertEquals("a snapshot from before the press (the old place): where it was let go", 350_000L, letGo.shown(25_000))
        letGo.taken(41)
        assertNull("the press taken: nothing more to wait for", letGo.waiting)
        assertEquals("the press's own snapshot: the bridge's hold", 350_000L, letGo.shown(350_000))
        assertEquals("from then the bridge's", 351_000L, letGo.shown(351_000))
        assertEquals("and stays the bridge's", 25_000L, letGo.shown(25_000))
    }

    /** A seek core refuses at once: the press's snapshot shows where the player is, at once. */
    @Test
    fun aSeekRefusedIsTheBridgesFromThePresssOwnSnapshot() {
        val letGo = SeekLetGo()
        letGo.letGo(350_000, press = 7)
        letGo.taken(7)
        assertEquals(26_000L, letGo.shown(26_000))
    }

    /** A second seek let go before the first is taken waits for its own press. */
    @Test
    fun aSecondSeekWaitsForItsOwnPress() {
        val letGo = SeekLetGo()
        letGo.letGo(350_000, press = 7)
        letGo.letGo(120_000, press = 9)
        letGo.taken(8)
        assertEquals(120_000L, letGo.shown(350_000))
        letGo.taken(9)
        assertEquals(121_000L, letGo.shown(121_000))
    }
}
