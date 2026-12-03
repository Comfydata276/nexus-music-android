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
    fun distinctKeysKeepEveryPhoneVolumeStepBeforeFeedback() = runTest {
        val sent = mutableListOf<Double>()
        val keys = RemoteVolumeKeys(backgroundScope, { testScheduler.currentTime },
            { RemoteVolumeKeys.Target(1, 80.0) }) { _, level -> sent.add(level) }
        val step = -100.0 / 15
        assertEquals(80 + step, keys.adjust(step, distinctPress = true)!!, 0.000001)
        assertEquals(80 + step * 2, keys.adjust(step, distinctPress = true)!!, 0.000001)
        assertEquals(60.0, keys.adjust(step, distinctPress = true)!!, 0.000001)
        advanceTimeBy(RemoteVolumeKeys.SEND_EVERY_MILLIS)
        runCurrent()
        assertEquals(2, sent.size)
        assertEquals(80 + step, sent.first(), 0.000001)
        assertEquals(60.0, sent.last(), 0.000001)
    }

    @Test
    fun separatedKeysUseTheLastRequestWhileTheHostStillShowsAnOlderFull() = runTest {
        val sent = mutableListOf<Double>()
        var reported = 80.0
        val keys = RemoteVolumeKeys(backgroundScope, { testScheduler.currentTime },
            { RemoteVolumeKeys.Target(1, reported) }) { _, level -> sent.add(level) }
        val step = -100.0 / 15
        keys.adjust(step, distinctPress = true)
        advanceTimeBy(2_400)
        reported = 80.0 + step
        keys.adjust(step, distinctPress = true)
        advanceTimeBy(2_400)
        // Full still shows the first step. The third press should build on the second.
        assertEquals(60.0, keys.adjust(step, distinctPress = true)!!, 0.000001)
        assertEquals(60.0, sent.last(), 0.000001)

        advanceTimeBy(RemoteVolumeKeys.HELD_MILLIS + 1)
        reported = 42.0
        assertEquals(42.0 + step, keys.adjust(step, distinctPress = true)!!, 0.000001)
    }

    @Test
    fun repeatsSendOneAbsoluteStepPerIntervalEvenWithStaleFeedback() = runTest {
        val sent = mutableListOf<Pair<Long, Double>>()
        val keys = RemoteVolumeKeys(backgroundScope, { testScheduler.currentTime },
            { RemoteVolumeKeys.Target(1, 50.0) }) { _, level ->
            sent.add(testScheduler.currentTime to level)
        }
        repeat(40) { keys.adjust(5.0) }
        runCurrent()
        assertEquals(listOf(0L to 55.0), sent)
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf(0L to 55.0, 250L to 60.0), sent)
        repeat(40) { keys.adjust(-5.0) }
        runCurrent()
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf(0L to 55.0, 250L to 60.0, 500L to 55.0), sent)
    }

    @Test
    fun changingTheSteeredDeviceDropsThePendingLevel() = runTest {
        var here = RemoteVolumeKeys.Target(1, 50.0)
        val sent = mutableListOf<Pair<Long, Double>>()
        val keys = RemoteVolumeKeys(backgroundScope, { testScheduler.currentTime }, { here }) { row, level ->
            sent.add(row to level)
        }
        keys.adjust(5.0)
        keys.adjust(5.0)
        runCurrent()
        here = RemoteVolumeKeys.Target(2, 40.0)
        advanceTimeBy(250)
        runCurrent()
        keys.adjust(5.0)
        assertEquals(listOf(1L to 55.0, 2L to 45.0), sent)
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
        assertEquals(RemoteVolumeKeys.Target(1, 80.0), steady.read(1, 80.0))
        // Unknown with no press out: not held.
        now = 500
        assertNull(steady.read(1, null))
        // A press out: held, with a read asked for when the hold runs out.
        sent = 1_000
        now = 1_200
        assertEquals(RemoteVolumeKeys.Target(1, 80.0), steady.read(1, null))
        assertEquals(listOf(RemoteVolumeKeys.HELD_MILLIS - 200 + 1), expiries)
        // Known again, then another device, or no device: nothing held.
        now = 2_000
        assertEquals(RemoteVolumeKeys.Target(1, 75.0), steady.read(1, 75.0))
        assertNull(steady.read(2, null))
        assertNull(steady.read(null, 75.0))
        // Past the hold: not held.
        now = 1_000 + RemoteVolumeKeys.HELD_MILLIS + 1
        assertNull(steady.read(1, null))
    }
}

