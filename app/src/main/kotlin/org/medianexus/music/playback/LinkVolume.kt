package org.medianexus.music.playback

import android.media.AudioManager
import android.media.AudioManager.STREAM_MUSIC
import kotlin.math.roundToInt

/** The media stream shared with the phone's volume keys. Called on the player application looper. */
internal class LinkVolume(private val audio: AudioManager?, private val allowed: () -> Boolean) {
    fun available(): Boolean = allowed() && audio?.isVolumeFixed == false

    fun read(): Double {
        val manager = audio ?: return 1.0
        val min = manager.getStreamMinVolume(STREAM_MUSIC)
        val max = manager.getStreamMaxVolume(STREAM_MUSIC)
        if (max <= min) return 1.0
        return (manager.getStreamVolume(STREAM_MUSIC) - min).toDouble().div(max - min).coerceIn(0.0, 1.0)
    }

    fun set(level: Double): Boolean {
        val manager = audio ?: return false
        if (!available()) return false
        val min = manager.getStreamMinVolume(STREAM_MUSIC)
        val max = manager.getStreamMaxVolume(STREAM_MUSIC)
        val step = min + (level.coerceIn(0.0, 1.0) * (max - min)).roundToInt()
        return try {
            manager.setStreamVolume(STREAM_MUSIC, step, 0)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}
