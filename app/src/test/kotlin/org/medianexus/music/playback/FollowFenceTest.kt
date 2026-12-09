package org.medianexus.music.playback

import org.junit.Assert.*
import org.junit.Test

/** Pure-Kotlin JVM tests (no Android) for [FollowFence] (P71 M3, hostile orderings d and e). */
class FollowFenceTest {
    @Test
    fun heldDecisionInFlightAtCarConnectIsRejected() {
        var cuts = 0
        val fence = FollowFence().apply { onCut = { cuts++ } }
        val inFlightEpoch = fence.sample(carConnected = false, answerReads = 1)
        assertTrue(fence.allowsHold(inFlightEpoch, carConnected = false))

        fence.carConnected(answerReads = 1)
        assertEquals(1, cuts)
        assertFalse("in-flight decision from before car connect must be rejected", fence.allowsHold(inFlightEpoch, carConnected = false))
    }

    @Test
    fun collectorReapplyingOldHeldDecisionAfterReleaseIsRejected() {
        val fence = FollowFence()
        val oldEpoch = fence.sample(carConnected = false, answerReads = 0)
        assertTrue(fence.allowsHold(oldEpoch, carConnected = false))

        fence.carConnected(answerReads = 0)
        assertFalse(fence.allowsHold(oldEpoch, carConnected = false))

        // Even after a fresh disconnect reading unblocks carBlocked, the old stamped epoch stays rejected.
        fence.carReading(connected = false, answerReads = 1)
        assertFalse("re-applying an old StampedCard after car disconnect stays rejected", fence.allowsHold(oldEpoch, carConnected = false))
        val freshEpoch = fence.sample(carConnected = false, answerReads = 1)
        assertTrue("only a fresh turn's epoch may hold", fence.allowsHold(freshEpoch, carConnected = false))
    }

    @Test
    fun cachedDisconnectedAtCarConnectKeepsHoldBlockedUntilFreshProviderReading() {
        val fence = FollowFence()
        // Initial provider read at startup answered NOT_CONNECTED (answerReads = 1).
        fence.carReading(connected = false, answerReads = 1)
        assertTrue(fence.allowsHold(fence.sample(false, 1), carConnected = false))

        // Android Auto browser connects while CarPresence still holds cached NOT_CONNECTED (reads = 1).
        fence.carConnected(answerReads = 1)
        // A brand-new turn runs before the async provider read finishes: still sees cached connected=false, reads=1.
        val staleTurnEpoch = fence.sample(carConnected = false, answerReads = 1)
        assertFalse("cached disconnected reading must not unblock hold", fence.allowsHold(staleTurnEpoch, carConnected = false))

        // Async provider answers PROJECTION (reads = 2).
        fence.carReading(connected = true, answerReads = 2)
        val inCarEpoch = fence.sample(carConnected = true, answerReads = 2)
        assertFalse(fence.allowsHold(inCarEpoch, carConnected = true))

        // Later unplug: fresh provider answers NOT_CONNECTED (reads = 3 > 2).
        fence.carReading(connected = false, answerReads = 3)
        val afterUnplugEpoch = fence.sample(carConnected = false, answerReads = 3)
        assertTrue("fresh disconnected reading after car unplug permits new hold", fence.allowsHold(afterUnplugEpoch, carConnected = false))
    }

    @Test
    fun heldDecisionInFlightAtSignOutOfflineAndTaskRemovalIsRejected() {
        var cuts = 0
        val fence = FollowFence().apply { onCut = { cuts++ } }

        // Sign-out / Offline / linking off: in-flight epoch rejected, and permitted=false blocks new turns.
        val beforeSignOut = fence.sample(false, 0)
        fence.cut()
        assertFalse(fence.allowsHold(beforeSignOut, carConnected = false, permitted = true))
        val whileSignedOut = fence.sample(false, 0)
        assertFalse(fence.allowsHold(whileSignedOut, carConnected = false, permitted = false))

        // Task swiped away from recents: blocks both in-flight AND any new turn during async leaveNow until app reopens.
        val beforeSwipe = fence.sample(false, 0)
        fence.taskRemoved()
        assertFalse(fence.allowsHold(beforeSwipe, carConnected = false, permitted = true))
        val duringLeaveNow = fence.sample(false, 0)
        assertFalse("new turns during async leaveNow stay blocked after task removal", fence.allowsHold(duringLeaveNow, carConnected = false, permitted = true))

        fence.appOpened()
        val afterReopen = fence.sample(false, 0)
        assertTrue(fence.allowsHold(afterReopen, carConnected = false, permitted = true))
        assertEquals(2, cuts)
    }
}
