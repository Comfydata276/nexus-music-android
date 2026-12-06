package org.medianexus.music.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * C48, ruling 2 of the P64 round-2 witness: a seek is told on the player's looper in Media3's
 * discontinuity callback, with its cursor already at the place sought, which can be before
 * the playback thread has flushed the old output. The service samples inside that callback
 * ([LinkSide.soundSeeked], then the capture), as [PlaybackService] does. What leaves the
 * output then is from before the seek, and has moved on since it was last read: the sample
 * is not Playing at the place sought until the output has been flushed and has advanced.
 *
 * The output is the service's own [ClockedSink] around a stand-in for Media3's sink, called
 * as Media3's playback thread calls it; the player is a real ExoPlayer (its cursor and its
 * callbacks), the tracker core's.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class LinkSeekTest {
    private val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
    private val songs = List(3) { Song(id = "seek$it", title = "Seek $it") }
    private var sinkUs = AudioSink.CURRENT_POSITION_NOT_SET
    private val inner = java.lang.reflect.Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, method, _ ->
        when {
            method.name == "getCurrentPositionUs" -> sinkUs
            method.returnType == java.lang.Boolean.TYPE -> false
            method.returnType == java.lang.Long.TYPE -> 0L
            method.returnType == Integer.TYPE -> 0
            method.returnType == java.lang.Float.TYPE -> 0f
            else -> null
        }
    } as AudioSink
    private val clock = SinkClock()
    private val sink = ClockedSink(inner, clock)
    private var realtime = 10_000L

    @After
    fun release() = exo.release()

    private fun side(): Pair<LinkSide, QueuePlayer> {
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
        val side = LinkSide(
            player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
            volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
            choice = { _, run -> run() }, oneHost = false, sinkClock = clock,
        )
        return side to player
    }

    /** The playback thread: the renderer asks the sink where its output is (renderer time). */
    private fun sinkAt(placeUs: Long) {
        sinkUs = START + placeUs
        sink.getCurrentPositionUs(false)
    }

    /** Media3's audio-advance callback, naming the entry in [window]. */
    private fun heard(window: Int): AnalyticsListener.EventTime {
        realtime += 100
        val timeline = exo.currentTimeline
        val period = timeline.getPeriod(timeline.getWindow(window, Timeline.Window()).firstPeriodIndex, Timeline.Period(), true)
        val id = MediaSource.MediaPeriodId(period.uid!!)
        return AnalyticsListener.EventTime(realtime, timeline, window, id, 0, timeline, window, id, 0, 0)
    }

    private fun uid(item: MediaItem?) = (item?.localConfiguration?.tag as? QueuePlayer.SongTag)?.uid

    private fun JsonObject.status() = this["status"]?.jsonPrimitive?.content
    private fun JsonObject.position() = this["position_ms"]?.jsonPrimitive?.longOrNull

    private fun LinkSide.sound() = capture().wire()["sound"]?.jsonObject

    @Test
    fun aSeekSampledBeforeTheOldOutputIsFlushedIsNotPlayingAtThePlaceSought() {
        val (side, player) = side()
        player.play(songs, 1, "Fixture list", playNow = false)
        shadowOf(Looper.getMainLooper()).idle()
        exo.playWhenReady = true
        shadowOf(Looper.getMainLooper()).idle()
        // The renderer enabled with the entry's stream; its audio advancing, named by Media3.
        sink.setOutputStreamOffsetUs(START)
        sink.flush()
        sinkAt(29_900_000)
        side.audioAdvanced(heard(1))
        sinkAt(29_950_000)
        side.soundTurn()
        sinkAt(30_000_000)
        side.soundTurn()
        assertEquals("playing", side.sound()?.status())
        // The output moves on; it has not been read since.
        sinkAt(30_200_000)
        var told: JsonObject? = null
        exo.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                assertEquals(540_000L, exo.currentPosition)
                side.soundSeeked(uid(oldPosition.mediaItem), uid(newPosition.mediaItem), oldPosition.positionMs)
                told = side.sound()
            }
        })
        exo.seekTo(540_000)
        assertNotNull("the seek was told", told)
        assertNotEquals("playing", told?.status())
        assertNotEquals(540_000L, told?.position())
        // The old output again before the flush: still not the seek's.
        sinkAt(30_300_000)
        side.soundTurn()
        assertNotEquals("playing", side.sound()?.status())
        assertNotEquals(540_000L, side.sound()?.position())
        // Flushed; running again from the place sought, not yet moving.
        sink.flush()
        sinkAt(540_000_000)
        side.soundTurn()
        assertNotEquals("playing", side.sound()?.status())
        // Advancing, named by Media3, and moved: Playing, where the output is.
        side.audioAdvanced(heard(1))
        sinkAt(540_050_000)
        side.soundTurn()
        val heard = side.sound()
        assertEquals("playing", heard?.status())
        assertEquals(540_050L, heard?.position())
        side.release()
    }

    private companion object {
        /** Where Media3 starts its renderer's time. */
        const val START = 1_000_000_000_000L
    }
}
