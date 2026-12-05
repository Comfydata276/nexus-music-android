package org.medianexus.music.playback

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.FakeRenderer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    private fun side(oneHost: Boolean = true, exo: ExoPlayer = this.exo): Pair<LinkSide, QueuePlayer> {
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
        val side = LinkSide(
            player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
            volume = { 1.0 }, setVolume = { false }, changed = { changes++ }, markQueue = { _, _ -> null },
            acceptedMark = {}, choice = { _, run -> run() }, oneHost = oneHost,
        )
        return side to player
    }

    private fun heard(window: Int, at: Long = 10_000, exo: ExoPlayer = this.exo): AnalyticsListener.EventTime {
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

    @Test
    fun aSecondNextSurvivesTheFirstSoundCallbackInSteerMode() = nextAsAudioStarts(oneHost = false)

    @Test
    fun aSecondNextSurvivesTheFirstSoundCallbackInOneHostMode() = nextAsAudioStarts(oneHost = true)

    private fun nextAsAudioStarts(oneHost: Boolean) {
        val running = madeUpClockPlayer(RuntimeEnvironment.getApplication(),
            FakeMediaSourceFactory(), FakeRenderer(C.TRACK_TYPE_VIDEO))
        try {
            val (side, player) = side(oneHost, running)
            val next = LinkSide.PlayerCommand(
                command = JsonObject(mapOf("do" to JsonPrimitive("next"))),
                ready = JsonObject(emptyMap()), who = "elsewhere", revision = 0, claim = false,
            )
            player.play(songs, 0, "Fixture list")
            advance(running).untilState(Player.STATE_READY)
            assertEquals(LinkSide.CHANGED, side.apply(next, side.capture().revision, emptyMap()))
            advance(running).untilState(Player.STATE_READY)
            assertTrue(running.isPlaying)
            val admitted = side.capture()
            assertEquals("tail1", player.queue.current()?.id)
            assertFalse(admitted.gate.sounds)

            val wakes = changes
            side.audioAdvanced(heard(running.currentMediaItemIndex, exo = running))
            assertEquals(wakes + 1, changes)
            if (!oneHost) assertTrue(side.latestSteered()!!.gate.sounds)
            assertEquals(LinkSide.CHANGED, side.apply(next, admitted.revision, emptyMap(), admitted))
            assertEquals("tail2", player.queue.current()?.id)

            val beforeEdit = side.capture()
            player.enqueue(listOf(Song(id = "added")), playNext = false)
            assertEquals(LinkSide.REFUSED, side.apply(next, beforeEdit.revision, emptyMap(), beforeEdit))
            assertEquals("tail2", player.queue.current()?.id)
        } finally {
            running.release()
        }
    }
}

