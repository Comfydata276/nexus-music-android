package org.medianexus.music.nexus

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The lead's ruling on retiring (design D2 4.4) and the phone's one deadline (4.8). */
class HostFenceTest {
    /** The fence is the process's: reopened for the suites that run after. */
    @org.junit.After
    fun reopenTheFence() = HostFence.chosen()

    @Test
    fun aSaveChosenBeforeARetirementIsFencedAndANewerChoiceSavesNormally() {
        val before = HostFence.mark()
        assertTrue(HostFence.allows(before))
        HostFence.retire(4_242)
        assertFalse("a save attempted after retiring is not sent", HostFence.allows(before))
        assertTrue(HostFence.retired(4_242))
        val newer = HostFence.mark()
        assertTrue("a newer local press saves normally", HostFence.allows(newer))
        // The music server's saved queue: closed after the retirement until a newer choice.
        assertFalse(HostFence.open())
        HostFence.chosen()
        assertTrue(HostFence.open())
    }

    @Test
    fun aStopThatNeverHappenedReopensBothWriters() {
        val before = HostFence.mark()
        HostFence.retire(5_151)
        assertFalse(HostFence.allows(before))
        assertFalse(HostFence.open())
        // The stop stopped being due without being carried out.
        HostFence.unretire(5_151)
        assertTrue("the shared queue saves the choice made before", HostFence.allows(before))
        assertTrue("the music server's saved queue too", HostFence.open())
        assertFalse(HostFence.retired(5_151))
    }

    @Test
    fun liveUseEligibilityCoversForegroundPlayingAndHolding() {
        val idle = LiveUse(foreground = false, playing = false, steering = true, oneHost = true)
        assertFalse(idle.eligible)
        assertTrue(idle.copy(foreground = true).eligible)
        assertTrue(idle.copy(playing = true).eligible)
        assertTrue(idle.copy(holding = true).eligible)
        assertFalse(idle.copy(oneHost = false).eligible)
    }
}
