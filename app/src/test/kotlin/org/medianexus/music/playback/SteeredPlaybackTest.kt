package org.medianexus.music.playback

import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SteeredPlaybackTest {
    private val playback = SteeredPlayback()

    private fun sample(
        state: Int, at: Long = 0, ready: Boolean = true, hasSong: Boolean = true,
        suppression: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE, heard: Boolean = state == Player.STATE_READY,
    ) = playback.observe(state, ready, suppression, hasSong, heard, at)

    @Test
    fun nextSeekAndRebufferKeepReportingPlayUntilSoundReturns() {
        assertTrue(sample(Player.STATE_READY).playing(0))
        val next = sample(Player.STATE_BUFFERING, 100)
        assertTrue(next.playing(150))
        assertTrue(next.playing(3_100))
        val started = sample(Player.STATE_READY, 3_150)
        assertTrue(started.advancing)
        assertTrue(started.playing(3_200))
        assertTrue(sample(Player.STATE_BUFFERING, 5_000).playing(9_000))
    }

    @Test
    fun repeatedBufferingCallbacksDoNotExtendTheFiveSecondDeadline() {
        val start = sample(Player.STATE_BUFFERING, 200)
        assertTrue(start.playing(5_199))
        assertFalse(start.playing(5_200))
        assertFalse(sample(Player.STATE_BUFFERING, 6_000).playing(6_000))
        assertFalse(sample(Player.STATE_READY, 6_500, heard = false).playing(6_500))
        assertTrue(sample(Player.STATE_READY, 7_000).playing(7_050))
    }

    @Test
    fun pauseEndErrorAndEmptyQueueClearIntentImmediately() {
        for ((state, ready, hasSong) in listOf(
            Triple(Player.STATE_BUFFERING, false, true),
            Triple(Player.STATE_ENDED, true, true),
            Triple(Player.STATE_IDLE, true, true),
            Triple(Player.STATE_READY, true, false),
        )) {
            assertTrue(sample(Player.STATE_BUFFERING).playing(20))
            assertFalse(sample(state, 50, ready, hasSong).playing(50))
        }
    }

    @Test
    fun onlyTransientFocusSuppressionKeepsIntent() {
        assertTrue(sample(Player.STATE_READY).playing(20))
        val lost = sample(Player.STATE_READY, 50, suppression = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
        assertFalse(lost.advancing)
        assertTrue(lost.playing(51))
        assertFalse(lost.playing(5_050))
        assertFalse(sample(Player.STATE_READY, 500, ready = false).playing(500))
    }
}
