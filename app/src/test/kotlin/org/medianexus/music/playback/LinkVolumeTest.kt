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
    fun aLinkedStepUsesTheCurrentStreamLevelAndReadsBackTheNativeNotch() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        val audio = Shadow.extract<Audio>(manager)
        audio.setStreamMinVolume(0)
        audio.setStreamMaxVolume(10)
        var allowed = true
        val volume = LinkVolume(manager) { allowed }
        manager.setStreamVolume(STREAM_MUSIC, 8, 0)
        assertEquals(0.8, volume.measured()!!, 0.0)
        manager.setStreamVolume(STREAM_MUSIC, 4, 0)
        assertEquals(LinkSide.CHANGED, volume.step(-1))
        assertEquals(0.3, volume.measured()!!, 0.0)

        repeat(4) { manager.adjustStreamVolume(STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0) }
        val nativeClamp = volume.measured()!!
        manager.setStreamVolume(STREAM_MUSIC, 3, 0)
        assertEquals(LinkSide.CHANGED, volume.step(-3))
        assertEquals(nativeClamp, volume.measured()!!, 0.0)
        assertEquals(LinkSide.ALREADY, volume.step(-1))
        allowed = false
        assertEquals(LinkSide.REFUSED, volume.step(1))
        assertEquals(nativeClamp, volume.measured()!!, 0.0)
    }

    @Test
    fun stepDisplayUsesReportedVolumeWithoutWaitingForFullDetails() {
        val wire = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"selected_row":7,"controls_remote":true,"volume_steps":true,
                "steering_volume":{"level":0.35,"can_set":true},"volume_reading":{"level":0.8}}""",
        ) as kotlinx.serialization.json.JsonObject
        val snapshot = org.medianexus.music.nexus.PhoneLink.Snapshot(wire, null)
        assertNull(snapshot.remote)
        assertEquals(35, snapshot.volumeForStepDisplay(7))
        assertNull(snapshot.volumeForStepDisplay(8))
        assertNull(snapshot.copy(live = false).volumeForStepDisplay(7))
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
