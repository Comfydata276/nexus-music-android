package org.medianexus.music.playback

import android.os.Looper
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** The player's evidence of sound (design D2 4.8) comes once per start, from Media3's audio
 *  sink. X6 fault 1: a Play pressed in a song's last moment is first heard as the next song,
 *  before the queue's place has moved; that evidence must count, or the start is never
 *  reported as sounding. */
@RunWith(RobolectricTestRunner::class)
class SoundEvidenceTest {
    private val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
    private val songs = List(4) { Song(id = "tail$it", title = "Tail $it") }
    private var changes = 0

    @After
    fun release() = exo.release()

    private fun side(oneHost: Boolean = true): Pair<LinkSide, QueuePlayer> {
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
        val side = LinkSide(
            player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
            volume = { 1.0 }, setVolume = { false }, changed = { changes++ }, markQueue = { _, _ -> null },
            acceptedMark = {}, choice = { _, run -> run() }, oneHost = oneHost,
        )
        return side to player
    }

    private fun heard(window: Int, at: Long = 10_000): AnalyticsListener.EventTime {
        val timeline = exo.currentTimeline
        val period = timeline.getPeriod(timeline.getWindow(window, Timeline.Window()).firstPeriodIndex, Timeline.Period(), true)
        val id = MediaSource.MediaPeriodId(period.uid!!)
        return AnalyticsListener.EventTime(at, timeline, window, id, 0, timeline, window, id, 0, 0)
    }

    @Test
    fun theNextSongHeardBeforeThePlaceMovesCounts() {
        val (side, player) = side()
        player.play(songs, 1, "Fixture list", playNow = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, player.queue.cursor)
        changes = 0
        side.audioAdvanced(heard(2))
        assertEquals(1, changes)
    }

    @Test
    fun aSongFurtherAwayIsNotThisStartsSound() {
        val (side, player) = side()
        player.play(songs, 1, "Fixture list", playNow = false)
        shadowOf(Looper.getMainLooper()).idle()
        changes = 0
        side.audioAdvanced(heard(3))
        side.audioAdvanced(heard(0))
        assertEquals(0, changes)
        side.audioAdvanced(heard(1))
        assertEquals(1, changes)
    }

    @Test
    fun withTheSwitchOffOnlyTheSongInPlaceCountsAsToday() {
        // Review of P28, MUST 2(a): today's linking reads this; nothing changes with the switch off.
        val (side, player) = side(oneHost = false)
        player.play(songs, 1, "Fixture list", playNow = false)
        shadowOf(Looper.getMainLooper()).idle()
        changes = 0
        side.audioAdvanced(heard(2))
        assertEquals(0, changes)
        side.audioAdvanced(heard(1))
        assertEquals(1, changes)
    }
}

