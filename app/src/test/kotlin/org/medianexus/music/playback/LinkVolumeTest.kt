package org.medianexus.music.playback

import android.media.AudioManager
import android.media.AudioManager.STREAM_MUSIC
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioManager

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [LinkVolumeTest.Audio::class])
class LinkVolumeTest {
    @Implements(AudioManager::class)
    class Audio : ShadowAudioManager() {
        var fixed = false

        @Implementation
        fun isVolumeFixed() = fixed
    }

    @Test
    fun remoteAndLocalVolumeUseTheSameMediaStream() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        val audio = Shadow.extract<Audio>(manager)
        audio.setStreamMinVolume(0)
        audio.setStreamMaxVolume(10)
        val volume = LinkVolume(manager) { true }
        manager.setStreamVolume(STREAM_MUSIC, 3, 0)
        assertEquals(0.3, volume.read(), 0.0)
        assertTrue(volume.set(0.56))
        assertEquals(6, manager.getStreamVolume(STREAM_MUSIC))
        manager.adjustStreamVolume(STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
        assertEquals(0.7, volume.read(), 0.0)
    }

    @Test
    fun fixedVolumeAndWithdrawnPermissionRejectAtTheWrite() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        val audio = Shadow.extract<Audio>(manager)
        manager.setStreamVolume(STREAM_MUSIC, 3, 0)
        var allowed = true
        val volume = LinkVolume(manager) { allowed }
        assertTrue(volume.available())
        audio.fixed = true
        assertFalse(volume.available())
        assertFalse(volume.set(0.9))
        audio.fixed = false
        allowed = false
        assertFalse(volume.set(0.9))
        assertEquals(3, manager.getStreamVolume(STREAM_MUSIC))
    }
}
