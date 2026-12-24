package org.medianexus.music.sound

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.medianexus.music.net.ReplayGain
import org.medianexus.music.net.Song
import org.medianexus.music.playback.QueuePlayer
import org.medianexus.music.store.Settings
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The sound processor in Media3's own sink (`DefaultAudioSink`), and in the real ExoPlayer,
 * with a tap after it (Media3's `TeeAudioProcessor`, as the debug builds' capture) recording
 * every sample that leaves the chain. The sink is driven the way Media3's audio renderer
 * drives it: configured for each song with the timeline and the song's period, then fed.
 */
@RunWith(RobolectricTestRunner::class)
class SoundProcessorTest {
    @get:Rule val folder = TemporaryFolder()

    private val rate = 44_100

    /** Every 16-bit sample the tap saw, in order. */
    private class Tap : TeeAudioProcessor.AudioBufferSink {
        val samples = ArrayList<Short>()
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {}
        override fun handleBuffer(buffer: ByteBuffer) {
            val b = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            while (b.remaining() >= 2) samples += b.short
        }
    }

    private fun song(id: String, album: String = "", track: Int = 0, gain: ReplayGain? = null) =
        Song(id = id, title = id, albumId = album, track = track, discNumber = 1, replayGain = gain)

    private fun item(song: Song, uid: Long) = MediaItem.Builder().setMediaId(song.id).setUri("nexus://song/${song.id}").setTag(QueuePlayer.SongTag(song, uid)).build()

    private fun timelineOf(vararg songs: Song): Timeline = FakeTimeline(
        *songs.mapIndexed { i, s -> FakeTimeline.TimelineWindowDefinition.Builder().setUid("w$i").setMediaItem(item(s, i + 1L)).build() }.toTypedArray(),
    )

    private val pcm = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT).setChannelCount(2).setSampleRate(rate).build()

    /** The sink as the service builds it, with the tap after the processor. */
    private class Rig(val processor: SoundProcessor) {
        val tap = Tap()
        val sink: AudioSink = DefaultAudioSink.Builder(RuntimeEnvironment.getApplication()).setAudioProcessors(arrayOf(processor, TeeAudioProcessor(tap))).build()
        var pts = 0L
        init {
            sink.play()
        }
    }

    private fun Rig.begin(timeline: Timeline, index: Int, format: Format = pcm) {
        sink.configure(
            AudioSink.AudioSinkConfig.Builder(format)
                .setTimeline(timeline)
                .setMediaPeriodId(MediaSource.MediaPeriodId(timeline.getUidOfPeriod(index)))
                .build(),
        )
    }

    /** Feeds stereo frames (left and right the same unless given) in buffers of 1,000. */
    private fun Rig.feed(left: ShortArray, right: ShortArray = left) {
        var at = 0
        while (at < left.size) {
            val n = minOf(1000, left.size - at)
            val buffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in at until at + n) buffer.putShort(left[i]).putShort(right[i])
            buffer.flip()
            var tries = 0
            while (!sink.handleBuffer(buffer, pts, 1)) check(++tries < 10_000) { "the sink never took the buffer" }
            pts += n * 1_000_000L / rate
            at += n
        }
    }

    private fun Rig.end() {
        var tries = 0
        sink.playToEndOfStream()
        while (!sink.isEnded && ++tries < 100) sink.playToEndOfStream()
    }

    private fun Rig.left(): ShortArray = ShortArray(tap.samples.size / 2) { tap.samples[it * 2] }

    private fun steady(frames: Int, value: Short) = ShortArray(frames) { value }

    private fun sine(frames: Int, from: Int = 0, hz: Double = 440.0, level: Double = 0.5) =
        ShortArray(frames) { (sin(2 * PI * hz * (from + it) / rate) * level * 32767).roundToInt().toShort() }

    private fun levelled(settings: Settings = Settings(normalize = true, levelMode = 1)) = SoundProcessor().also { it.sound = Sound.of(settings, false) }

    /** Rule 1 of the fixes: the processor is in the chain from the start and for good, and
     *  with everything off it hands on exactly what it was given, full-scale samples too (the
     *  limiter is not applied to sound it hasn't changed). */
    @Test
    fun with_everything_off_it_is_in_the_chain_and_hands_on_every_sample_exactly() {
        val processor = SoundProcessor() // Sound.OFF
        val rig = Rig(processor)
        val a = song("a", gain = ReplayGain(trackGain = -9f, trackPeak = 1f))
        val b = song("b", gain = ReplayGain(trackGain = -3f, trackPeak = 1f))
        val timeline = timelineOf(a, b)
        val loud = ShortArray(3000) { if (it % 2 == 0) 32767 else -32768 }
        val first = sine(5000, level = 0.99) + loud
        val second = sine(7000, from = 5000)
        rig.begin(timeline, 0)
        rig.feed(first)
        rig.begin(timeline, 1)
        rig.feed(second)
        rig.end()
        assertTrue("in the chain", processor.isActive())
        assertEquals("every frame went through it", (first.size + second.size).toLong(), processor.framesProcessed)
        assertTrue("every sample as it went in", (first + second).contentEquals(rig.left()))
    }

    /**
     * Rule 1: switching a setting on just before a padded song's last, short buffer is a
     * setting changing and nothing else. Nothing is signalled to the sink, so its trimmer holds
     * back the song's padding to the end and drops it there: none of it is heard, and the next
     * song begins straight after the last real frame. (A discontinuity there drained the
     * trimmer mid-song, and the padding it was holding back came out.)
     */
    @Test
    fun a_setting_switched_on_before_a_padded_songs_last_buffer_lets_none_of_its_padding_out() {
        val processor = SoundProcessor()
        val rig = Rig(processor)
        val delay = 300
        val padding = 700
        val padded = pcm.buildUpon().setEncoderDelay(delay).setEncoderPadding(padding).build()
        val timeline = timelineOf(song("a", gain = ReplayGain(trackGain = -6f, trackPeak = 1f)), song("b", gain = ReplayGain(trackGain = -6f, trackPeak = 1f)))
        // Real sound is positive; the encoder's delay and padding are negative, so anything
        // of them that comes out shows.
        fun track(frames: Int) = ShortArray(frames) { if (it < delay || it >= frames - padding) -8000 else 8000 }
        val a = track(5200)
        val b = track(4000)
        rig.begin(timeline, 0, padded)
        rig.feed(a.copyOfRange(0, 5000))
        // Levelling on, then the last 200 frames (fewer than the padding).
        processor.sound = Sound.of(Settings(normalize = true), false)
        rig.feed(a.copyOfRange(5000, 5200))
        rig.begin(timeline, 1, padded)
        rig.feed(b)
        rig.end()
        val out = rig.left()
        // (At the very end of all playback Media3's trimmer hands out what it was holding back,
        // the last song's padding, which in a real file is silence: that is Media3's, at the
        // end, and is counted here. Nothing of the first song's.)
        val realA = 5200 - delay - padding
        val realB = 4000 - delay - padding
        assertEquals("the two songs' real frames, then the last one's padding", realA + realB + padding, out.size)
        assertTrue("none of the first song's padding, nor the second's delay", out.copyOfRange(0, realA + realB).all { it > 0 })
    }

    /** The largest sample of a run, as a fraction of full scale. */
    private fun ShortArray.peak(from: Int = 0, to: Int = size) = (from until to).maxOf { abs(this[it].toInt()) } / 32768f

    /**
     * Rule 2: whatever ramp is in progress, every sample that could be pushed past where it was
     * goes through the limiter, all of it, and none is over full scale. A near-full-scale
     * passage with levelling switched on at Loud (a gain of 1.41) part-way through.
     */
    @Test
    fun switched_on_at_loud_mid_song_no_sample_goes_over_full_scale_during_the_ramp() {
        val processor = SoundProcessor()
        val rig = Rig(processor)
        // +3 dB of tag at Loud's +7 wants +10 dB; the peak allows 1.41 and no more.
        val timeline = timelineOf(song("a", gain = ReplayGain(trackGain = 3f, trackPeak = 1f)))
        val input = sine(44_100, hz = 220.0, level = 0.99)
        rig.begin(timeline, 0)
        rig.feed(input.copyOfRange(0, 10_000))
        processor.sound = Sound.of(Settings(normalize = true, volumeLevel = 2), false)
        rig.feed(input.copyOfRange(10_000, 44_100))
        rig.end()
        val out = rig.left()
        assertTrue("under full scale through the ramp: ${out.peak(10_000, 13_000)}", out.peak(10_000, 13_000) < 32767 / 32768f)
        assertTrue("and after it: ${out.peak(13_000)}", out.peak(13_000) < 32767 / 32768f)
        assertTrue("turned up, not left alone", out.peak(20_000) > 0.99f)
    }

    /** Runs float stereo frames (left and right the same) through the processor itself, in
     *  buffers of 1,000, switching to `then` at frame `at`; gives back the left channel. In
     *  float, "over full scale" is exact (in 16 bits a sample at full scale is clamped by one
     *  step, which can't be told from a clip). */
    private fun floatRun(processor: SoundProcessor, timeline: Timeline, input: FloatArray, at: Int, then: Sound): FloatArray {
        processor.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(AudioProcessor.StreamMetadata.Builder().setTimeline(timeline).setPeriodUid(timeline.getUidOfPeriod(0)).build())
        val out = ArrayList<Float>()
        var i = 0
        while (i < input.size) {
            if (i == at) processor.sound = then
            val n = minOf(1000, input.size - i, if (i < at) at - i else Int.MAX_VALUE)
            val buffer = ByteBuffer.allocateDirect(n * 8).order(ByteOrder.nativeOrder())
            for (k in i until i + n) buffer.putFloat(input[k]).putFloat(input[k])
            buffer.flip()
            processor.queueInput(buffer)
            val got = processor.output
            while (got.hasRemaining()) {
                out += got.float
                got.float
            }
            i += n
        }
        return out.toFloatArray()
    }

    /** Rule 2: the same with the equaliser switched on mid-song, a band raised 12 dB under a
     *  near-full-scale tone at its frequency, and with Loud as well; checked in float. */
    @Test
    fun a_raised_band_or_loud_switched_on_mid_song_never_takes_a_sample_over_full_scale() {
        val timeline = timelineOf(song("a", gain = ReplayGain(trackGain = 3f, trackPeak = 1f)))
        val input = FloatArray(44_100) { (sin(2 * PI * 1000.0 * it / rate) * 0.99).toFloat() }
        val raised = floatRun(SoundProcessor(), timeline, input, 10_000, Sound.of(Settings(equalizer = true, eqGains = listOf(0f, 0f, 0f, 12f, 0f, 0f)), false))
        assertTrue("a raised band: ${raised.maxOf { abs(it) }}", raised.all { abs(it) <= 1f })
        val loud = floatRun(SoundProcessor(), timeline, input, 10_000, Sound.of(Settings(normalize = true, volumeLevel = 2), false))
        assertTrue("Loud: ${loud.maxOf { abs(it) }}", loud.all { abs(it) <= 1f })
        assertEquals(44_100, loud.size)
    }

    /**
     * Rule 3: the equaliser's memory of past samples follows the sound. A seek (the sink
     * flushed, nothing drained) from sustained bass into silence, the bass shelf raised 12 dB:
     * what follows is silence from its first sample, with nothing of the bass ringing into it.
     * A gapless join keeps it (the album test above).
     */
    @Test
    fun after_a_seek_nothing_of_the_bass_before_it_rings_on() {
        val processor = SoundProcessor().also { it.sound = Sound.of(Settings(equalizer = true, eqGains = listOf(12f, 0f, 0f, 0f, 0f, 0f)), false) }
        val rig = Rig(processor)
        val timeline = timelineOf(song("a"))
        rig.begin(timeline, 0)
        rig.feed(steady(6000, (0.15 * 32767).toInt().toShort()))
        rig.sink.flush() // a seek
        rig.tap.samples.clear()
        rig.pts = 5_000_000
        rig.sink.play()
        rig.feed(steady(2000, 0))
        rig.end()
        val out = rig.left()
        assertEquals(2000, out.size)
        assertTrue("silence from the first sample: ${out.take(8)}", out.all { it.toInt() == 0 })
    }

    /** Rule 3, the other way: a seek into the same song's same place goes on from nothing, and
     *  a gapless join carries on from what came before (fed as one song or as two, the same). */
    @Test
    fun a_gapless_join_keeps_the_filters_memory_and_a_seek_does_not() {
        val settings = Sound.of(Settings(equalizer = true, eqGains = listOf(12f, 6f, 0f, 0f, 0f, 3f)), false)
        val input = sine(8000, hz = 70.0, level = 0.2)
        val timeline = timelineOf(song("a", album = "x", track = 1), song("b", album = "x", track = 2))
        val joined = Rig(SoundProcessor().also { it.sound = settings })
        joined.begin(timeline, 0)
        joined.feed(input.copyOfRange(0, 4000))
        joined.begin(timeline, 1)
        joined.feed(input.copyOfRange(4000, 8000))
        joined.end()
        val whole = Rig(SoundProcessor().also { it.sound = settings })
        whole.begin(timeline, 0)
        whole.feed(input)
        whole.end()
        assertTrue("a join is one continuous sound", whole.left().contentEquals(joined.left()))
        val seeked = Rig(SoundProcessor().also { it.sound = settings })
        seeked.begin(timeline, 0)
        seeked.feed(input.copyOfRange(0, 4000))
        seeked.sink.flush()
        seeked.tap.samples.clear()
        seeked.sink.play()
        seeked.feed(input.copyOfRange(4000, 8000))
        seeked.end()
        val fresh = Rig(SoundProcessor().also { it.sound = settings })
        fresh.begin(timeline, 0)
        fresh.feed(input.copyOfRange(4000, 8000))
        fresh.end()
        assertTrue("after a seek, as if the song began there", fresh.left().contentEquals(seeked.left()))
    }

    /**
     * Rule 4: a change the person makes and a change of song are two ramps. Settings changed
     * just before a join inside an album played in order (levelling switched to Loud, the
     * equaliser switched on, mono on): the ramps carry on across the join exactly as they
     * would inside one song, and the album's own gain doesn't move at the join.
     */
    @Test
    fun a_settings_change_just_before_a_join_ramps_on_across_it() {
        val before = Sound.of(Settings(normalize = true), false)
        val after = Sound.of(Settings(normalize = true, volumeLevel = 2, equalizer = true, eqGains = listOf(6f, 0f, 0f, 0f, 0f, 3f), mono = true), false)
        val tags = ReplayGain(trackGain = -4f, albumGain = -6f, trackPeak = 0.5f, albumPeak = 0.5f)
        val timeline = timelineOf(song("one", album = "x", track = 1, gain = tags), song("two", album = "x", track = 2, gain = tags.copy(trackGain = -9f)))
        val left = sine(8000, hz = 220.0, level = 0.3)
        val right = sine(8000, hz = 330.0, level = 0.2)
        val split = Rig(SoundProcessor().also { it.sound = before })
        split.begin(timeline, 0)
        split.feed(left.copyOfRange(0, 3500), right.copyOfRange(0, 3500))
        split.processor.sound = after
        split.feed(left.copyOfRange(3500, 4000), right.copyOfRange(3500, 4000))
        split.begin(timeline, 1)
        split.feed(left.copyOfRange(4000, 8000), right.copyOfRange(4000, 8000))
        split.end()
        val whole = Rig(SoundProcessor().also { it.sound = before })
        whole.begin(timeline, 0)
        whole.feed(left.copyOfRange(0, 3500), right.copyOfRange(0, 3500))
        whole.processor.sound = after
        whole.feed(left.copyOfRange(3500, 8000), right.copyOfRange(3500, 8000))
        whole.end()
        assertTrue("the same sound, sample for sample", whole.tap.samples == split.tap.samples)
    }

    /** Rule 5: the song is looked up at every start of a stream, not once per period: played
     *  again (repeat-one, the same period), it takes the values known by then. */
    @Test
    fun played_again_the_same_song_is_looked_up_again() {
        var known: ReplayGain? = null
        val processor = SoundProcessor { known }.also { it.sound = Sound.of(Settings(normalize = true, untaggedDb = 0f), false) }
        val rig = Rig(processor)
        val timeline = timelineOf(song("a"))
        rig.begin(timeline, 0)
        rig.feed(steady(2000, 10_000))
        // Its values arrive (from the library copy) while it plays; then it plays again.
        known = ReplayGain(trackGain = -10f, trackPeak = 1f)
        rig.begin(timeline, 0)
        rig.feed(steady(2000, 10_000))
        rig.end()
        val out = rig.left()
        assertEquals("untagged and left alone the first time", 10_000f, out[1999].toFloat(), 1f)
        assertEquals("its own value the second", 10_000 * 10f.pow(-6f / 20f), out[2000].toFloat(), 1f)
    }

    @Test
    fun a_new_songs_gain_begins_on_its_first_sample() {
        val processor = levelled()
        val rig = Rig(processor)
        // Normal: -6 dB of tag + 4 = -2 dB; -12 + 4 = -8 dB.
        val a = song("a", gain = ReplayGain(trackGain = -6f, trackPeak = 1f))
        val b = song("b", gain = ReplayGain(trackGain = -12f, trackPeak = 1f))
        val timeline = timelineOf(a, b)
        rig.begin(timeline, 0)
        rig.feed(steady(4410, 10_000))
        rig.begin(timeline, 1)
        rig.feed(steady(4410, 10_000))
        rig.end()
        val out = rig.left()
        assertEquals(8820, out.size)
        val ga = (10_000 * 10.0.pow(-2.0 / 20)).roundToInt().toShort()
        val gb = (10_000 * 10.0.pow(-8.0 / 20)).roundToInt().toShort()
        for (i in 0 until 4410) assertEquals("sample $i of the first song", ga.toFloat(), out[i].toFloat(), 1f)
        for (i in 4410 until 8820) assertEquals("sample $i, the second song", gb.toFloat(), out[i].toFloat(), 1f)
    }

    @Test
    fun an_album_played_in_order_is_sample_continuous_across_the_join() {
        // Album mode by Auto: both songs have the album's value, and the equaliser is on too,
        // so its filters must carry straight across.
        val settings = Settings(normalize = true, levelMode = 0, equalizer = true, eqGains = listOf(6f, 4f, 0f, 0f, 0f, 0f))
        val tags = { track: Float -> ReplayGain(trackGain = track, albumGain = -7f, trackPeak = 0.9f, albumPeak = 0.95f) }
        val one = song("one", album = "x", track = 1, gain = tags(-4f))
        val two = song("two", album = "x", track = 2, gain = tags(-10f))
        val joined = sine(30_000, hz = 220.0)
        val split = Rig(SoundProcessor().also { it.sound = Sound.of(settings, false) })
        val timeline = timelineOf(one, two)
        split.begin(timeline, 0)
        split.feed(joined.copyOfRange(0, 13_337))
        split.begin(timeline, 1)
        split.feed(joined.copyOfRange(13_337, 30_000))
        split.end()
        // The same samples as one song, from the first: what the album sounds like mastered.
        val whole = Rig(SoundProcessor().also { it.sound = Sound.of(settings, false) })
        val alone = timelineOf(one.copy(id = "whole"), song("next", album = "x", track = 2, gain = tags(-10f)))
        whole.begin(alone, 0)
        whole.feed(joined)
        whole.end()
        assertTrue("no step at the join", whole.left().contentEquals(split.left()))
        // And it was levelled by the album's value, not left alone.
        val expected = 10f.pow((-7f + 4f) / 20f)
        val peakOut = split.left().maxOf { abs(it.toInt()) }
        assertTrue("turned down about 3 dB (and the bass raised): $peakOut", peakOut < 0.5 * 32767 * expected * 2.2)
    }

    @Test
    fun shuffled_the_same_two_songs_each_take_their_own_value_at_the_join() {
        val one = song("one", album = "x", track = 1, gain = ReplayGain(-4f, -7f, 1f, 1f))
        val two = song("two", album = "x", track = 2, gain = ReplayGain(-10f, -7f, 1f, 1f))
        val rig = Rig(SoundProcessor().also { it.sound = Sound.of(Settings(normalize = true), true) })
        val timeline = timelineOf(one, two)
        rig.begin(timeline, 0)
        rig.feed(steady(1000, 10_000))
        rig.begin(timeline, 1)
        rig.feed(steady(1000, 10_000))
        rig.end()
        val out = rig.left()
        assertEquals((10_000 * 10.0.pow(0.0 / 20)).toFloat(), out[999].toFloat(), 1f)
        assertEquals((10_000 * 10.0.pow(-6.0 / 20)).toFloat(), out[1000].toFloat(), 1f)
    }

    @Test
    fun switched_on_and_off_mid_song_nothing_is_lost_or_repeated_and_nothing_jumps() {
        val processor = SoundProcessor()
        val rig = Rig(processor)
        val a = song("a", gain = ReplayGain(trackGain = -10f, trackPeak = 1f))
        val timeline = timelineOf(a)
        val input = sine(44_100, hz = 300.0)
        rig.begin(timeline, 0)
        rig.feed(input.copyOfRange(0, 10_000))
        // Levelling on: it ramps down at once.
        processor.sound = Sound.of(Settings(normalize = true), false)
        rig.feed(input.copyOfRange(10_000, 30_000))
        // And off again: it ramps back up, then hands every sample on as it came.
        processor.sound = Sound.OFF
        rig.feed(input.copyOfRange(30_000, 44_100))
        rig.end()
        val out = rig.left()
        assertEquals("every frame once", input.size, out.size)
        for (i in 0 until 10_000) assertEquals("untouched before: $i", input[i], out[i])
        // Settled at -6 dB well inside the second part.
        val g = 10f.pow(-6f / 20f)
        for (i in 20_000 until 30_000) assertEquals(input[i] * g, out[i].toFloat(), 1f)
        // Untouched again once the ramp back has run (50 ms).
        for (i in 33_000 until 44_100) assertEquals("untouched after: $i", input[i], out[i])
        // No click: from one sample to the next it never moves more than the sine itself can.
        val most = (2 * PI * 300 / rate * 0.5 * 32767).toInt() + 10
        for (i in 1 until out.size) assertTrue("step at $i", abs(out[i] - out[i - 1]) <= most)
    }

    /** Switched off while paused, between songs: the next song is handed on exactly, from its
     *  first sample (it begins with nothing to ramp away). */
    @Test
    fun switched_off_between_songs_the_next_song_is_untouched_from_its_first_sample() {
        val processor = levelled()
        val rig = Rig(processor)
        val timeline = timelineOf(song("a", gain = ReplayGain(trackGain = -10f, trackPeak = 1f)), song("b", gain = ReplayGain(trackGain = -3f, trackPeak = 1f)))
        rig.begin(timeline, 0)
        rig.feed(steady(3000, 10_000))
        processor.sound = Sound.OFF
        val second = sine(3000)
        rig.begin(timeline, 1)
        rig.feed(second)
        rig.end()
        assertTrue(second.contentEquals(rig.left().copyOfRange(3000, 6000)))
    }

    @Test
    fun after_a_seek_the_first_sample_is_the_first_one_fed_at_the_songs_own_level() {
        val processor = levelled()
        val rig = Rig(processor)
        val timeline = timelineOf(song("a", gain = ReplayGain(trackGain = -10f, trackPeak = 1f)))
        rig.begin(timeline, 0)
        rig.feed(steady(3000, 10_000))
        rig.sink.flush() // a seek: the renderer flushes the sink and feeds from the new place
        rig.tap.samples.clear()
        rig.pts = 5_000_000
        rig.sink.play()
        rig.feed(steady(3000, 20_000))
        rig.end()
        val out = rig.left()
        assertEquals("nothing from before the seek, nothing twice", 3000, out.size)
        assertEquals(20_000 * 10f.pow(-6f / 20f), out[0].toFloat(), 1f)
        assertEquals(20_000 * 10f.pow(-6f / 20f), out[2999].toFloat(), 1f)
    }

    @Test
    fun mono_mixes_the_channels_from_a_songs_first_sample() {
        val processor = SoundProcessor().also { it.sound = Sound.of(Settings(mono = true), false) }
        val rig = Rig(processor)
        val timeline = timelineOf(song("a"))
        rig.begin(timeline, 0)
        rig.feed(steady(3000, 8000), steady(3000, 0))
        rig.end()
        // A song that begins with mono on has it from its first sample: left and right are
        // each the mix of the two.
        val both = rig.tap.samples
        assertEquals(6000, both.size)
        for (i in both.indices) assertEquals("sample $i", 4000f, both[i].toFloat(), 1f)
    }

    // ---- In the real player ------------------------------------------------------------------

    private fun wav(left: ShortArray): ByteArray {
        val data = left.size * 4
        val out = ByteArrayOutputStream()
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        head.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
        head.put("data".toByteArray()).putInt(data)
        out.write(head.array())
        val body = ByteBuffer.allocate(data).order(ByteOrder.LITTLE_ENDIAN)
        for (s in left) body.putShort(s).putShort(s)
        out.write(body.array())
        return out.toByteArray()
    }

    /**
     * ExoPlayer itself, playing two files one after the other with Media3's own audio renderer:
     * the join is where the player puts it, and the second song's gain begins exactly there.
     */
    @Test
    fun in_the_player_the_gain_changes_exactly_at_the_join() {
        val processor = levelled()
        val tap = Tap()
        val sink = DefaultAudioSink.Builder(RuntimeEnvironment.getApplication()).setAudioProcessors(arrayOf(processor, TeeAudioProcessor(tap))).build()
        val renderers = RenderersFactory { handler, _, audio, _, _ ->
            arrayOf<Renderer>(MediaCodecAudioRenderer(RuntimeEnvironment.getApplication(), MediaCodecSelector.DEFAULT, handler, audio, sink))
        }
        val frames = 22_050
        val files = listOf("a", "b").map { name -> folder.newFile("$name.wav").apply { writeBytes(wav(steady(frames, 10_000))) } }
        val songs = listOf(song("a", gain = ReplayGain(trackGain = -6f, trackPeak = 1f)), song("b", gain = ReplayGain(trackGain = -12f, trackPeak = 1f)))
        // (The fake clock runs on while the real loader reads the file: held up half a second on a busy machine, the
        // player counts ten minutes without sound and gives up as stuck. No person's clock does that.)
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication(), renderers).setClock(FakeClock(true)).setStuckBufferingDetectionTimeoutMs(Int.MAX_VALUE).build()
        try {
            player.setMediaItems(songs.mapIndexed { i, s -> MediaItem.Builder().setMediaId(s.id).setUri(Uri.fromFile(files[i])).setTag(QueuePlayer.SongTag(s, i + 1L)).build() })
            player.prepare()
            TestPlayerRunHelper.run(player).untilFullyBuffered() // both files read: a second one later than the first's end is no join
            player.play()
            TestPlayerRunHelper.run(player).untilState(Player.STATE_ENDED)
        } finally {
            player.release()
        }
        val out = ShortArray(tap.samples.size / 2) { tap.samples[it * 2] }
        assertEquals(2 * frames, out.size)
        val ga = 10_000 * 10f.pow(-2f / 20f)
        val gb = 10_000 * 10f.pow(-8f / 20f)
        assertEquals("the last sample of the first song", ga, out[frames - 1].toFloat(), 1f)
        assertEquals("the first sample of the second", gb, out[frames].toFloat(), 1f)
        for (i in 0 until frames) assertEquals(ga, out[i].toFloat(), 1f)
        for (i in frames until 2 * frames) assertEquals(gb, out[i].toFloat(), 1f)
    }

    // ---- The second round of fixes, item 1: a setting's ramp eases the setting ------------

    /** A is turned well down at Loud, B up: Loud's gains for them are 0.25 and 1.41. */
    private val loudA = ReplayGain(trackGain = -19f, trackPeak = 0.5f)
    private val loudB = ReplayGain(trackGain = -4f, trackPeak = 0.5f)
    private val loud = Sound.of(Settings(normalize = true, volumeLevel = 2, levelMode = 1), false)
    private val bGain = 10f.pow(3f / 20f)

    /**
     * A change made [before] frames before the end of song A, then 3,000 frames of song B
     * (a steady 0.2, in `format`): the gain each of B's frames was given.
     */
    private fun gainsAcrossAJoin(from: Sound, to: Sound, before: Int, format: Format = pcm): FloatArray {
        val rig = Rig(SoundProcessor().also { it.sound = from })
        val timeline = timelineOf(song("a", gain = loudA), song("b", gain = loudB))
        rig.begin(timeline, 0)
        rig.feed(steady(4000 - before, 6554))
        rig.processor.sound = to
        rig.feed(steady(before, 6554))
        rig.begin(timeline, 1, format)
        rig.feed(steady(3000, 6554))
        rig.end()
        val out = rig.left()
        return FloatArray(3000) { out[4000 + it] / 6554f }
    }

    /** How far the ramp has got after `frames` of it. */
    private fun share(frames: Int, rate: Int = this.rate) = frames / (rate * 0.05f)

    /**
     * Loud switched on 10 ms before the end of a song Loud turns down (0.25), the next one
     * Loud turns up (1.41): B never gets more than its own gain at Loud, and it eases on from
     * where the ramp had got to. (It got about 4.8 times: what A's ramp still had to undo,
     * put on top of B's gain.)
     */
    @Test
    fun a_levelling_change_just_before_a_join_never_takes_the_next_song_past_its_own_gain() {
        val gains = gainsAcrossAJoin(Sound.OFF, loud, before = 441)
        val most = gains.max()
        assertTrue("B never above its own gain at Loud ($most against $bGain)", most <= bGain + 0.001f)
        val expected = 1f + share(441) * (bGain - 1f)
        assertEquals("B begins where the ramp had got to", expected, gains[0], 0.003f)
        assertEquals("and is at its gain once the ramp is done", bGain, gains[2000], 0.001f)
        assertTrue("rising all the way", (1 until 3000).all { gains[it] >= gains[it - 1] - 0.0002f })
    }

    /** The processor driven as the sink drives it at a join into a new format (it drains
     *  the first song, then configures and flushes for the second; Robolectric's sink can't
     *  open a second track). */
    private fun SoundProcessor.run(frames: Int, value: Short): ShortArray {
        val out = ArrayList<Short>()
        var left = frames
        while (left > 0) {
            val n = minOf(1000, left)
            val buffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
            repeat(n) { buffer.putShort(value).putShort(value) }
            buffer.flip()
            queueInput(buffer)
            val got = output.order(ByteOrder.nativeOrder())
            while (got.hasRemaining()) {
                out += got.short
                got.short
            }
            left -= n
        }
        return out.toShortArray()
    }

    private fun SoundProcessor.start(timeline: Timeline, index: Int, sampleRate: Int) {
        configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_16BIT))
        flush(AudioProcessor.StreamMetadata.Builder().setTimeline(timeline).setPeriodUid(timeline.getUidOfPeriod(index)).build())
    }

    /** The same with B in another format (48 kHz): the ramp carries on across the change of
     *  format rather than everything being put in place at once. */
    @Test
    fun a_levelling_change_just_before_a_join_eases_on_across_a_change_of_format() {
        val processor = SoundProcessor()
        val timeline = timelineOf(song("a", gain = loudA), song("b", gain = loudB))
        processor.start(timeline, 0, rate)
        processor.run(4000 - 441, 6554)
        processor.sound = loud
        processor.run(441, 6554)
        processor.queueEndOfStream()
        processor.start(timeline, 1, 48_000)
        val out = processor.run(3000, 6554)
        val gains = FloatArray(3000) { out[it] / 6554f }
        assertTrue("B never above its own gain at Loud (${gains.max()})", gains.max() <= bGain + 0.001f)
        assertEquals("B begins where the ramp had got to", 1f + share(441) * (bGain - 1f), gains[0], 0.003f)
        assertEquals("and gets there over the rest of the ramp, at B's rate", bGain, gains[2400], 0.001f)
        assertTrue("not before", gains[1500] < bGain - 0.05f)
    }

    /** Downwards: Loud switched off 10 ms before the join. B begins between its gain at Loud
     *  and none, where the ramp had got to, and eases down to none: never below either. (It
     *  began at 0.4: A's ramp up from 0.25, carried over.) */
    @Test
    fun levelling_switched_off_just_before_a_join_eases_the_next_song_down_from_where_it_was() {
        val gains = gainsAcrossAJoin(loud, Sound.OFF, before = 441)
        assertTrue("B never below untouched (${gains.min()})", gains.min() >= 1f - 0.001f)
        assertTrue("nor above its gain at Loud", gains.max() <= bGain + 0.001f)
        assertEquals("B begins where the ramp had got to", bGain + share(441) * (1f - bGain), gains[0], 0.003f)
        assertEquals("and is untouched once it is done", 1f, gains[2000], 0.0002f)
    }
}
