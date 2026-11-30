package org.medianexus.music.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
}
