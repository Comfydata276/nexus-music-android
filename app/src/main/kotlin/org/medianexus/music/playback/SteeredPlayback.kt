package org.medianexus.music.playback

import androidx.media3.common.Player

/** How long the PC may show Play as active during one continuous wait for the player. */
internal class SteeredPlayback {
    private var waitUntil: Long? = null

    data class State(val playingUntil: Long?, val advancing: Boolean) {
        fun playing(now: Long): Boolean = playingUntil?.let { now < it } == true
        val deadline: Long? get() = playingUntil?.takeUnless { it == Long.MAX_VALUE }
    }

    fun observe(
        state: Int, playWhenReady: Boolean, suppression: Int, hasSong: Boolean, heard: Boolean, now: Long,
    ): State {
        val wantsPlayback = hasSong && playWhenReady &&
            (state == Player.STATE_READY || state == Player.STATE_BUFFERING) &&
            (suppression == Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
                suppression == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
        val advancing = wantsPlayback && state == Player.STATE_READY && suppression == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        val sounding = advancing && heard
        waitUntil = if (wantsPlayback && !sounding) waitUntil ?: now + START_TIMEOUT_MS else null
        return State(if (sounding) Long.MAX_VALUE else waitUntil, advancing)
    }

    companion object {
        const val START_TIMEOUT_MS = 5_000L
    }
}
