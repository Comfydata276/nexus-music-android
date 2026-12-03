package org.medianexus.music.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.medianexus.music.nexus.PhoneLink

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteVolumeKeysTest {
    private fun TestScope.keys(target: () -> RemoteVolumeKeys.Target?, record: (Long, Double) -> Unit): RemoteVolumeKeys {
        var key = 0
        return RemoteVolumeKeys(backgroundScope, { testScheduler.currentTime }, target) { row, level, _ ->
            record(row, level)
            (++key).toString()
        }
    }

    private val down = -100.0 / 15

    @Test
    fun distinctKeysKeepEveryPhoneVolumeStepBeforeFeedback() = runTest {
        val sent = mutableListOf<Double>()
        val keys = keys({ RemoteVolumeKeys.Target(1, 80.0) }) { _, level -> sent.add(level) }
        assertEquals(80 + down, keys.adjust(down, distinctPress = true)!!, 0.000001)
        advanceTimeBy(50)
        assertEquals(80 + down * 2, keys.adjust(down, distinctPress = true)!!, 0.000001)
        advanceTimeBy(50)
        assertEquals(60.0, keys.adjust(down, distinctPress = true)!!, 0.000001)
        advanceTimeBy(RemoteVolumeKeys.SEND_EVERY_MILLIS - 100)
        runCurrent()
        assertEquals(2, sent.size)
        assertEquals(80 + down, sent.first(), 0.000001)
        assertEquals(60.0, sent.last(), 0.000001)
    }

    @Test
    fun aPauseProjectionKeepsTheNewAuthoritativeVolume() = runTest {
        val sent = mutableListOf<Double>()
        var reported: RemoteVolumeKeys.Target? = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, level -> sent.add(level) }
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(5_000)
        val paused = PhoneLink.Snapshot(buildJsonObject {
            put("remote", buildJsonObject {
                put("handle", 1)
                put("view", buildJsonObject {
                    put("pending", true)
                    put("can_set_volume", true)
                    put("against", buildJsonObject { put("queue_number", 1) })
                    put("player", buildJsonObject {
                        put("playing", false)
                        put("full", buildJsonObject { put("volume", 0.4) })
                    })
                })
            })
            put("volume_key_answered", "1")
            put("volume_reading", buildJsonObject { put("level", 0.4); put("after", "1") })
        }, note = null)
        assertEquals(true, paused.remote?.pending)
        reported = paused.volumeForKeys(1)
        advanceTimeBy(500)
        keys.adjust(down, distinctPress = true)
        assertEquals(40 + down, sent.last(), 0.000001)
    }

    @Test
    fun an_old_full_delivered_at_240ms_does_not_discard_the_fast_keys() = runTest {
        val sent = mutableListOf<Double>()
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, level -> sent.add(level) }
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(50)
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(50)
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(140)
        // A newer receipt, but no answer to key 1 and therefore no post-answer Full.
        reported = RemoteVolumeKeys.Target(1, 80.0)
        advanceTimeBy(10)
        runCurrent()
        assertEquals(60.0, sent.last(), 0.000001)
    }

    @Test
    fun aFreshLevelSetOnTheFollowedDeviceWinsOverTheLastPhonePress() = runTest {
        val sent = mutableListOf<Double>()
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, level -> sent.add(level) }
        keys.adjust(down, distinctPress = true)
        assertEquals(80 + down, sent.single(), 0.000001)
        advanceTimeBy(5_000)
        reported = RemoteVolumeKeys.Target(1, 40.0, after = "1", answered = "1")
        advanceTimeBy(500)
        keys.adjust(down, distinctPress = true)
        assertEquals(40 + down, sent.last(), 0.000001)
    }

    @Test
    fun the_full_before_a_refusal_is_the_base_for_the_next_press() = runTest {
        val sent = mutableListOf<Double>()
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, level -> sent.add(level) }
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(100)
        reported = RemoteVolumeKeys.Target(1, 40.0)
        advanceTimeBy(100)
        reported = PhoneLink.Snapshot(buildJsonObject {
            put("volume_reading", buildJsonObject { put("level", 0.4) })
            put("volume_key_failed", "1")
        }, note = null).volumeForKeys(1)!!
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(50)
        runCurrent()
        assertEquals(2, sent.size)
        assertEquals(80 + down, sent.first(), 0.000001)
        assertEquals(40 + down, sent.last(), 0.000001)
    }

    @Test
    fun a_refusal_discards_coalesced_steps_that_used_the_failed_volume_as_base() = runTest {
        val sent = mutableListOf<Double>()
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, level -> sent.add(level) }
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(100)
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(100)
        reported = RemoteVolumeKeys.Target(1, 40.0, failed = "1")
        advanceTimeBy(50)
        runCurrent()
        assertEquals(1, sent.size)
        keys.adjust(down, distinctPress = true)
        assertEquals(40 + down, sent.last(), 0.000001)
    }

    @Test
    fun a_press_rejected_by_the_mailbox_also_releases_the_remembered_level() = runTest {
        val sent = mutableListOf<Pair<Double, String?>>()
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = RemoteVolumeKeys(backgroundScope, { testScheduler.currentTime }, { reported }) { _, level, basedOn ->
            sent += level to basedOn
            if (sent.size == 2) null else sent.size.toString()
        }
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(250)
        keys.adjust(down, distinctPress = true)
        assertEquals("1", sent.last().second)
        reported = RemoteVolumeKeys.Target(1, 40.0)
        advanceTimeBy(250)
        keys.adjust(down, distinctPress = true)
        assertEquals(40 + down, sent.last().first, 0.000001)
        assertNull(sent.last().second)
    }

    @Test
    fun separatedKeysUseTheLastRequestWhileTheHostStillShowsAnOlderFull() = runTest {
        val sent = mutableListOf<Double>()
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, level -> sent.add(level) }
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(2_400)
        reported = RemoteVolumeKeys.Target(1, 80 + down, after = "1", answered = "1")
        keys.adjust(down, distinctPress = true)
        advanceTimeBy(2_400)
        // The same Full, even after acknowledging key 2, has not yet read that write.
        reported = reported.copy(answered = "2")
        assertEquals(60.0, keys.adjust(down, distinctPress = true)!!, 0.000001)
        assertEquals(60.0, sent.last(), 0.000001)
    }

    @Test
    fun aNewFullCanReturnToTheLevelBeforeThePress() = runTest {
        val sent = mutableListOf<Double>()
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, level -> sent.add(level) }
        keys.adjust(-5.0, distinctPress = true)
        advanceTimeBy(1_000)
        reported = reported.copy(after = "1", answered = "1")
        keys.adjust(-5.0, distinctPress = true)
        assertEquals(listOf(75.0, 75.0), sent)
    }

    @Test
    fun aNewLevelAlsoSupersedesAQueuedPressBeforeItsFlush() = runTest {
        val sent = mutableListOf<Double>()
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, level -> sent.add(level) }
        keys.adjust(-5.0, distinctPress = true)
        keys.adjust(-5.0, distinctPress = true)
        runCurrent()
        reported = RemoteVolumeKeys.Target(1, 40.0, after = "1", answered = "1")
        advanceTimeBy(250)
        runCurrent()
        keys.adjust(-5.0, distinctPress = true)
        assertEquals(listOf(75.0, 35.0), sent)
    }

    @Test
    fun repeatsSendOneAbsoluteStepPerIntervalEvenWithStaleFeedback() = runTest {
        val sent = mutableListOf<Pair<Long, Double>>()
        val keys = keys({ RemoteVolumeKeys.Target(1, 50.0) }) { _, level -> sent.add(testScheduler.currentTime to level) }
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
        val keys = keys({ here }) { row, level -> sent.add(row to level) }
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
    fun aFullRemainsAvailableWhileThePlayerViewIsWaiting() {
        val snapshot = PhoneLink.Snapshot(buildJsonObject {
            put("volume_reading", buildJsonObject { put("level", 0.8) })
        }, note = null)
        assertNull(snapshot.remote)
        assertEquals(RemoteVolumeKeys.Target(1, 80.0), snapshot.volumeForKeys(1))
        assertNull(snapshot.copy(live = false).volumeForKeys(1))
    }

    @Test
    fun sixSecondsIsOnlyABackstopForAMissingAnswer() = runTest {
        var reported = RemoteVolumeKeys.Target(1, 80.0)
        val keys = keys({ reported }) { _, _ -> }
        assertEquals(75.0, keys.adjust(-5.0)!!, 0.000001)
        advanceTimeBy(RemoteVolumeKeys.HELD_MILLIS + 1)
        assertEquals(75.0, keys.adjust(-5.0)!!, 0.000001)
        reported = reported.copy(answered = "2")
        advanceTimeBy(RemoteVolumeKeys.HELD_MILLIS + 1)
        assertEquals(70.0, keys.adjust(-5.0)!!, 0.000001)
    }
}
