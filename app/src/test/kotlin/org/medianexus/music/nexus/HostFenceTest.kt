package org.medianexus.music.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun thePausedPhonesDeadlineIsOneHostsOnly() {
        val quiet = LiveUse(foreground = false, playing = false, steering = true, quietSince = 1_000, oneHost = true)
        assertEquals(1_000 + LiveUse.PAUSED_LINE_MILLIS, quiet.pausedDeadline)
        assertEquals(30_000L, LiveUse.PAUSED_LINE_MILLIS)
        assertNull(quiet.copy(oneHost = false).pausedDeadline)
        assertNull(quiet.copy(foreground = true).pausedDeadline)
        assertNull(quiet.copy(playing = true).pausedDeadline)
        assertNull(quiet.copy(quietSince = null).pausedDeadline)
        // Steer mode's eligibility is today's.
        assertFalse(quiet.copy(oneHost = false).eligible)
    }
}
