package org.medianexus.music.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The lead's ruling on retiring (design D2 4.4) and the phone's one deadline (4.8). */
class HostFenceTest {
    @Test
    fun aSaveChosenBeforeARetirementIsFencedAndANewerChoiceSavesNormally() {
        val before = HostFence.mark()
        assertTrue(HostFence.allows(before))
        HostFence.retire(4_242)
        assertFalse("a save attempted after retiring is not sent", HostFence.allows(before))
        assertTrue(HostFence.retired(4_242))
        val newer = HostFence.mark()
        assertTrue("a newer local press saves normally", HostFence.allows(newer))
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
