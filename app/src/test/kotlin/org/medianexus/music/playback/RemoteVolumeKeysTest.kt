package org.medianexus.music.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteVolumeKeysTest {
    @Test
    fun repeatsSendOneAbsoluteStepPerIntervalEvenWithStaleFeedback() = runTest {
        val sent = mutableListOf<Pair<Long, Int>>()
        val keys = RemoteVolumeKeys(backgroundScope, { testScheduler.currentTime },
            { RemoteVolumeKeys.Target(1, 50) }) { _, level ->
            sent.add(testScheduler.currentTime to level)
        }
        repeat(40) { keys.adjust(5) }
        runCurrent()
        assertEquals(listOf(0L to 55), sent)
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf(0L to 55, 250L to 60), sent)
        repeat(40) { keys.adjust(-5) }
        runCurrent()
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf(0L to 55, 250L to 60, 500L to 55), sent)
    }

    @Test
    fun changingTheSteeredDeviceDropsThePendingLevel() = runTest {
        var here = RemoteVolumeKeys.Target(1, 50)
        val sent = mutableListOf<Pair<Long, Int>>()
        val keys = RemoteVolumeKeys(backgroundScope, { testScheduler.currentTime }, { here }) { row, level ->
            sent.add(row to level)
        }
        keys.adjust(5)
        keys.adjust(5)
        runCurrent()
        here = RemoteVolumeKeys.Target(2, 40)
        advanceTimeBy(250)
        runCurrent()
        keys.adjust(5)
        assertEquals(listOf(1L to 55, 2L to 45), sent)
    }

    @Test
    fun aLevelBrieflyUnknownWhileAPressIsOutKeepsTheTargetSoNoPressIsLost() {
        // X6: the phone's volume buttons lost presses on a followed PC. While a press is out the
        // remote's level reads as unknown; the keys then lost their session for that moment and
        // a press landing in it moved the phone's own volume. The same device's last level holds,
        // only while a press is out, and is read again when the hold runs out (review of P28, 5).
        var now = 0L
        var sent: Long? = null
        val expiries = mutableListOf<Long>()
        val steady = RemoteVolumeKeys.Steady({ now }, sentAt = { sent }, expires = { expiries += it })
        assertEquals(RemoteVolumeKeys.Target(1, 80), steady.read(1, 80))
        // Unknown with no press out: not held.
        now = 500
        assertNull(steady.read(1, null))
        // A press out: held, with a read asked for when the hold runs out.
        sent = 1_000
        now = 1_200
        assertEquals(RemoteVolumeKeys.Target(1, 80), steady.read(1, null))
        assertEquals(listOf(RemoteVolumeKeys.HELD_MILLIS - 200 + 1), expiries)
        // Known again, then another device, or no device: nothing held.
        now = 2_000
        assertEquals(RemoteVolumeKeys.Target(1, 75), steady.read(1, 75))
        assertNull(steady.read(2, null))
        assertNull(steady.read(null, 75))
        // Past the hold: not held.
        now = 1_000 + RemoteVolumeKeys.HELD_MILLIS + 1
        assertNull(steady.read(1, null))
    }
}

