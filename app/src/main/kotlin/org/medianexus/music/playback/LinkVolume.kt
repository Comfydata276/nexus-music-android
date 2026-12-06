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

    fun measured(): Double? {
        val manager = audio ?: return null
        val min = manager.getStreamMinVolume(STREAM_MUSIC)
        val max = manager.getStreamMaxVolume(STREAM_MUSIC)
        if (max <= min) return null
        if (manager.isStreamMute(STREAM_MUSIC)) return 0.0
        return (manager.getStreamVolume(STREAM_MUSIC) - min).toDouble().div(max - min).coerceIn(0.0, 1.0)
    }

    /** C48: the music stream's own mute (what the volume keys and the phone's mute do), not
     *  the player's volume at zero. */
    fun muted(): Boolean? = audio?.isStreamMute(STREAM_MUSIC)

    fun step(count: Int): Int {
        val manager = audio ?: return LinkSide.REFUSED
        if (!available() || count == 0 || count !in -16..16) return LinkSide.REFUSED
        val direction = if (count > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        val level = manager.getStreamVolume(STREAM_MUSIC)
        val muted = manager.isStreamMute(STREAM_MUSIC)
        val completed = try {
            repeat(kotlin.math.abs(count)) { manager.adjustStreamVolume(STREAM_MUSIC, direction, 0) }
            true
        } catch (_: SecurityException) {
            false
        }
        return when {
            manager.getStreamVolume(STREAM_MUSIC) != level || manager.isStreamMute(STREAM_MUSIC) != muted -> LinkSide.CHANGED
            completed -> LinkSide.ALREADY
            else -> LinkSide.REFUSED
        }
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
