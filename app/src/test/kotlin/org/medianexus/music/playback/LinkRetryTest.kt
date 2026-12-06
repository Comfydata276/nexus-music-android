package org.medianexus.music.playback

import android.os.Looper
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

/**
 * C48, ruling 3 of the P64 round-2 witness: a Play or Pause reaches the tracker once, with
 * the intent it sets. At the service's boundary, in Media3's real order for a retry of a
 * failed entry the player stopped: the press is told, `prepare()` calls back Buffering with
 * Media3's intent still false, then the intent changes. The service reads at each callback,
 * as [PlaybackService] does (its listener and the player's press hook); every reading after
 * the press is Starting, and the tracker hears one press.
 */
@RunWith(RobolectricTestRunner::class)
class LinkRetryTest {
    private val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
    private val songs = List(3) { Song(id = "retry$it", title = "Retry $it") }

    @After
    fun release() = exo.release()

    private fun LinkSide.sound() = capture().wire()["sound"]?.jsonObject?.get("status")?.jsonPrimitive?.content

    private class Asked(val presses: Int, val playing: Boolean)

    @Test
    fun aRetryPlayOnAFailedStoppedEntryIsStartingAtEveryCallbackAndOnePress() {
        for (oneHost in listOf(false, true)) {
            val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
            val side = LinkSide(
                player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
                volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
                choice = { _, run -> run() }, oneHost = oneHost,
            )
            // The tracker, counted: what each request told it.
            val asked = ArrayList<Asked>()
            val real = ReflectionHelpers.getField<(JsonObject) -> JsonObject>(side.sound, "call")
            ReflectionHelpers.setField(side.sound, "call", { request: JsonObject ->
                val presses = (request["events"] as JsonArray).count { (it as? JsonObject)?.containsKey("press") == true }
                asked += Asked(presses, request["read"]!!.jsonObject["playing"]!!.jsonPrimitive.boolean)
                real(request)
            })
            // The service's wiring.
            player.pressed = { side.soundPressed(it) }
            val seen = ArrayList<Pair<String, String?>>()
            var watching = false
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    side.soundState(playbackState)
                    if (watching) seen += "state $playbackState (intent ${exo.playWhenReady})" to side.sound()
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    side.soundIntent()
                    if (watching) seen += "intent $playWhenReady" to side.sound()
                }
            }
            exo.addListener(listener)
            player.play(songs, 1, "Fixture list", playNow = false)
            shadowOf(Looper.getMainLooper()).idle()
            // Meant to play, and read by the tracker, as in the app before it gives up.
            exo.playWhenReady = true
            side.soundTurn()
            // Given up on: the out-of-reach path pauses, stops and says the entry failed.
            exo.pause()
            exo.stop()
            side.soundFailed()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("stalled", side.sound())
            asked.clear()
            // The person's Play on the phone's screen, retrying the entry.
            watching = true
            assertTrue(player.playFromScreen(true, allowed = { true }, commit = {}))
            watching = false
            assertEquals(
                "$oneHost: Media3 calls back Buffering before it changes its intent",
                listOf("state ${Player.STATE_BUFFERING} (intent false)", "intent true"),
                seen.map { it.first },
            )
            seen.forEach { (callback, status) -> assertEquals("$oneHost: $callback", "starting", status) }
            assertEquals("$oneHost: starting", "starting", side.sound())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("$oneHost: one press, $asked", 1, asked.sumOf { it.presses })
            assertTrue("$oneHost: no reading after the press has the intent from before it", asked.all { it.playing })
            exo.removeListener(listener)
            side.release()
            exo.stop()
            exo.clearMediaItems()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
