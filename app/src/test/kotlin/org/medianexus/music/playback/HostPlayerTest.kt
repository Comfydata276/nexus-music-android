package org.medianexus.music.playback

import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.DeviceInfo
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@OptIn(UnstableApi::class)
class HostPlayerTest {
    private val sent = mutableListOf<Pair<JsonElement, PlayerAim.Host>>()
    private val player = HostPlayer(Looper.getMainLooper()) { press, aim -> sent += press to aim }
    private val aim = PlayerAim.Host(JsonPrimitive(2L), view = 42L)

    private fun face(
        playing: Boolean = true,
        controls: Boolean = true,
        positionMs: Long = 10_000L,
        subtitle: String = "Fable · On Porch",
    ) = HostFace(
        mediaId = "s1", entry = 1L, title = "North Arcade", artist = "Fable", album = "Long Hours",
        subtitle = subtitle, artworkUri = Uri.parse("content://org.medianexus.music.covers/0123456789abcdef0123456789abcdef/s1"),
        playing = playing, buffering = false, controls = controls, durationMs = 180_000L,
        positionMs = positionMs, aim = aim,
    )

    @Test
    fun remoteFixedVolumeNoSeekAndCommandsFollowControlsFlag() {
        player.update(face(playing = true, controls = true))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(DeviceInfo.PLAYBACK_TYPE_REMOTE, player.deviceInfo.playbackType)
        assertNull(player.deviceInfo.routingControllerId)
        assertFalse(player.isCommandAvailable(Player.COMMAND_ADJUST_DEVICE_VOLUME))
        assertFalse(player.isCommandAvailable(Player.COMMAND_SET_DEVICE_VOLUME))
        assertFalse(player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
        assertTrue(player.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM))
        assertTrue(player.isCommandAvailable(Player.COMMAND_GET_METADATA))
        assertTrue(player.isCommandAvailable(Player.COMMAND_GET_TIMELINE))
        assertTrue(player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
        assertTrue(player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
        assertTrue(player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))

        player.update(face(playing = true, controls = false))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
        assertFalse(player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
        assertFalse(player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
    }

    @Test
    fun explicitPlayPauseNextPreviousQuoteAimAndIgnoreWhenDisabled() {
        player.update(face(playing = false, controls = true))
        shadowOf(Looper.getMainLooper()).idle()
        player.play()
        player.pause()
        player.seekToNextMediaItem()
        player.seekToPreviousMediaItem()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            listOf(
                buildJsonObject { put("play", true) } to aim,
                buildJsonObject { put("play", false) } to aim,
                JsonPrimitive("next") to aim,
                JsonPrimitive("previous") to aim,
            ),
            sent,
        )

        sent.clear()
        player.update(face(playing = true, controls = false))
        shadowOf(Looper.getMainLooper()).idle()
        player.pause()
        player.seekToNextMediaItem()
        player.seekToPreviousMediaItem()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("disabled controls send nothing", sent.isEmpty())
    }

    @Test
    fun smallPositionDriftDoesNotTriggerSpuriousInvalidation() {
        var events = 0
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, e: Player.Events) { events++ }
        })
        player.update(face(playing = true, positionMs = 10_000L))
        shadowOf(Looper.getMainLooper()).idle()
        val baseline = events
        // Within 2,000 ms drift: no invalidation / redraw.
        player.update(face(playing = true, positionMs = 11_500L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(baseline, events)
        // Beyond 2,000 ms drift: invalidates once.
        player.update(face(playing = true, positionMs = 25_000L))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("drift > 2s invalidates", events > baseline)
    }
}
