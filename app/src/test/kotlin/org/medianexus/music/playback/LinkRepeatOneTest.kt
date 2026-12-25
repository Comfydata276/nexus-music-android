package org.medianexus.music.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * One song on repeat, heard by a linked device. Media3 begins the song again without a flush and
 * without naming it again (`onAudioPositionAdvancing` comes once, at the start), so what sounds after
 * the join is known only from what [LinkSide] says comes next. That is the song itself: Media3's
 * `nextMediaItemIndex` leaves "repeat one" out, by its own documentation.
 *
 * As in [LinkSeekTest]: a real ExoPlayer for the queue and its cursor, the service's own [ClockedSink]
 * around a stand-in for Media3's sink, and core's tracker.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class LinkRepeatOneTest {
    private val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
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
    private val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
    private val side = LinkSide(
        player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
        volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
        choice = { _, run -> run() }, oneHost = true, sinkClock = clock,
    )
    private var round = 0

    @After
    fun release() {
        side.release()
        exo.release()
    }

    private fun idle(millis: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    /** The song in [window] of [count], begun by Play and named once by Media3. */
    private fun begin(count: Int, window: Int) {
        player.play(List(count) { Song(id = "again$it", title = "Again $it") }, window, "Fixture list", playNow = false)
        idle()
        player.setRepeat(Repeat.ONE)
        idle()
        exo.playWhenReady = true
        idle()
        sink.setOutputStreamOffsetUs(START)
        sink.flush()
        clock.positionReset(START)
        clock.read(false, START)
        sinkUs = START
        sink.getCurrentPositionUs(false)
        val timeline = exo.currentTimeline
        val period = timeline.getPeriod(timeline.getWindow(window, Timeline.Window()).firstPeriodIndex, Timeline.Period(), true)
        val id = MediaSource.MediaPeriodId(period.uid!!)
        val now = android.os.SystemClock.elapsedRealtime()
        side.audioAdvanced(AnalyticsListener.EventTime(now, timeline, window, id, 0, timeline, window, id, 0, 0))
        plays("round 1")
    }

    /** The renderer has read the stream to its end and goes on into another, while the output still
     *  plays the last of this one, and is read there: what sounds after the join is known from that. */
    private fun joins() {
        val start = START + (round + 1) * LENGTH_US
        clock.read(false, start)
        sink.setOutputStreamOffsetUs(start)
        plays("the last of round ${round + 1}", LENGTH_US / 1000 - LAST_MS)
        round++
    }

    /** The whole of the stream that begins now, read four times a second as the service reads it. */
    private fun plays(what: String) {
        for (ms in STEP_MS..LENGTH_US / 1000 - STEP_MS step STEP_MS) plays(what, ms)
    }

    /** The output at one place in the stream it plays: the song is playing, there. */
    private fun plays(what: String, ms: Long) {
        sinkUs = START + round * LENGTH_US + ms * 1000
        sink.getCurrentPositionUs(false)
        idle(STEP_MS)
        val sound = side.capture().wire()["sound"]?.jsonObject
        assertEquals("$what, at $ms ms", "playing" to ms, sound?.status() to sound?.place())
    }

    private fun JsonObject.status() = this["status"]?.jsonPrimitive?.content
    private fun JsonObject.place() = this["position_ms"]?.jsonPrimitive?.longOrNull

    @Test
    fun aSongOnRepeatIsPlayingInEveryRoundAtItsOwnPlace() {
        begin(count = 3, window = 1)
        for (next in 2..4) {
            joins()
            plays("round $next")
        }
    }

    /** With nothing after it in the queue, Media3 names no next song at all. */
    @Test
    fun theOnlySongOfAQueueOnRepeatIsPlayingInEveryRound() {
        begin(count = 1, window = 0)
        joins()
        plays("round 2")
    }

    @Test
    fun withRepeatTurnedOffInTheSecondRoundTheNextSongIsHeardToo() {
        begin(count = 3, window = 1)
        joins()
        plays("round 2")
        player.setRepeat(Repeat.OFF)
        idle(STEP_MS)
        // Media3 goes on to the next song by itself: no flush, and its cursor moves there.
        joins()
        exo.seekTo(2, 0)
        plays("the next song")
    }

    private companion object {
        /** Where Media3 starts its renderer's time. */
        const val START = 1_000_000_000_000L
        const val LENGTH_US = 6_000_000L
        const val STEP_MS = 250L
        /** How long before a stream's end its last moment is read. */
        const val LAST_MS = 125L
    }
}
