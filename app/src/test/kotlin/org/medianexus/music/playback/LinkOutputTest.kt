package org.medianexus.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C48 (P64 audit, MUST 2): the sample names the entry whose audio is leaving the output, at
 * that output's position, or says the output could not be read.
 *
 * The sink here is the service's own [ClockedSink] around a stand-in for Media3's sink: the
 * test is the playback thread, calling the sink's getter, `setOutputStreamOffsetUs`, `flush`
 * and the renderer's reports (its position reset, what it has read) in the order Media3
 * calls them, and then the player's looper, calling the audio-advance callback and reading.
 * Positions given to the sink are in the renderer's time: a stream's place plus where the
 * stream begins (Media3 starts the first at 10^12 µs). (A JVM test cannot run Media3's audio output itself;
 * what the real sink reports reaches [SinkClock] through these same calls.) The tracker is
 * core's, through the native library.
 */
@OptIn(UnstableApi::class)
class LinkOutputTest {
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
    private val output = LinkOutput(clock)

    private var now = 0L
    private var cursor: Long? = A
    private var next: Long? = B
    private var intent = true
    private var positionMs = 0L

    private val sound = LinkSound({
        val seen = output.read(cursor, next, intent)
        LinkSound.Read(now, cursor, next, intent, positionMs, seen.output, seen.decoderFinished, serverWait = false)
    })

    init {
        // The renderer enabled with A's stream: its start told to the sink, its position reset.
        sink.setOutputStreamOffsetUs(A_START)
        sink.flush()
        clock.positionReset(A_START)
        clock.read(false, A_START)
    }

    /** The playback thread: the renderer asks the sink where its output is. */
    private fun sinkAt(us: Long) {
        sinkUs = us
        sink.getCurrentPositionUs(false)
    }

    private fun aAt(us: Long) = sinkAt(A_START + us)

    private fun at(ms: Long): LinkSound.Sample? {
        now = ms
        return sound.sample()
    }

    /** A playing a while: the sink's output advanced and the callback named A. */
    private fun playingA(atUs: Long = 30_000_000) {
        aAt(atUs - 100_000)
        output.advancing(A)
        aAt(atUs - 50_000)
        positionMs = atUs / 1000 - 50
        at(0)
        aAt(atUs)
        positionMs = atUs / 1000
        assertEquals("playing", at(100)?.status)
    }

    /** The renderer has read A to its end and moved on to B's stream, and told the sink
     *  where B begins (before any of B's audio is played). */
    private fun readAheadIntoB() {
        clock.read(false, B_START)
        sink.setOutputStreamOffsetUs(B_START)
    }

    @Test
    fun theFirstAdvanceNamingTheSuccessorGivesNoSoundOrPositionUntilTheOutputCrossesIntoIt() {
        // A Play in A's last moment, the renderer already reading B (the order Media3 has: the
        // advance callback names B while its cursor is still A).
        playingA(229_800_000)
        intent = false
        positionMs = 229_800
        sound.intentChanged()
        assertEquals("paused", at(200)?.status)
        readAheadIntoB()
        intent = true
        sound.pressed(true)
        output.advancing(B)
        aAt(229_850_000)
        positionMs = 229_850
        val a = at(300)
        assertNotEquals("playing", a?.status)
        assertEquals(229_800L, a?.positionMs)
        aAt(229_900_000)
        positionMs = 229_900
        assertNotEquals("playing", at(400)?.status)
        // The output crosses into B; Media3 moves its cursor there.
        sinkAt(B_START + 60_000)
        assertNotEquals("playing", at(450)?.status)
        cursor = B
        next = null
        positionMs = 60
        sinkAt(B_START + 120_000)
        val b = at(550)
        assertEquals(B, b?.entry)
        assertEquals("playing", b?.status)
        assertEquals(120L, b?.positionMs)
    }

    @Test
    fun atAGaplessBoundaryTheOutputCarriesTheArmedEntryWhenItCrossesIntoIt() {
        playingA()
        readAheadIntoB()
        // Media3 moves its cursor when its clock passes B's start; here it is a moment early.
        cursor = B
        next = null
        positionMs = 10
        aAt(30_040_000)
        assertNotEquals("playing", at(150)?.status)
        // The output crosses B's start: B's audio, at B's own place.
        sinkAt(B_START + 20_000)
        at(200)
        sinkAt(B_START + 60_000)
        val b = at(260)
        assertEquals(B, b?.entry)
        assertEquals("playing", b?.status)
        assertEquals(60L, b?.positionMs)
    }

    @Test
    fun theOutputCrossingBeforeTheCursorIsNeverTheOldEntrysPosition() {
        playingA()
        readAheadIntoB()
        // The output is in B; Media3's cursor still says A. Unreadable for A: no position is
        // given from B's output or from Media3's (core keeps its word until its deadline).
        sinkAt(B_START + 30_000)
        positionMs = 30_070
        val sample = at(200)
        assertEquals(A, sample?.entry)
        assertEquals(30_000L, sample?.positionMs)
        sinkAt(B_START + 90_000)
        positionMs = 30_130
        assertEquals(30_000L, at(260)?.positionMs)
    }

    @Test
    fun theSinkBetweenEntriesAfterEndOfStreamWithTheSuccessorArmedStaysPlaying() {
        playingA()
        // A is read to its end and played out; B is armed and not started. The sink stands.
        clock.read(true, A_START)
        positionMs = 30_040
        assertEquals("playing", at(400)?.status)
        assertEquals("playing", at(1_000)?.status)
        // If B never begins, the usual stall deadline.
        assertEquals("stalled", at(1_700)?.status)
    }

    @Test
    fun theSameStandingSinkWithoutEndOfStreamIsBuffering() {
        playingA()
        positionMs = 30_040
        assertEquals("buffering", at(400)?.status)
    }

    @Test
    fun theEndOfStreamOfAStreamReadAheadIsOfThatStreamNotTheOutputs() {
        playingA()
        // The renderer reads B, a short entry, to its end while A's tail is still playing:
        // A has been read through (the renderer moved past it), B's flag is B's.
        clock.read(true, B_START)
        sink.setOutputStreamOffsetUs(B_START)
        aAt(30_050_000)
        assertTrue(clock.reading().readToEnd)
        // In B, still being read: not to its end.
        clock.read(false, B_START)
        sinkAt(B_START + 10_000)
        assertFalse(clock.reading().readToEnd)
        // A later stream read while B plays: B has been read through.
        clock.read(false, B_START + 5_000_000)
        assertTrue(clock.reading().readToEnd)
    }

    @Test
    fun aSeekIsNotPlayingUntilTheOutputConfirmsIt() {
        playingA()
        // Media3's order: the discontinuity (the seek told), then the sink flushed.
        positionMs = 540_000
        output.seeked(540_000)
        sound.seeked(A, 30_000)
        sink.flush()
        clock.positionReset(A_START)
        assertNotEquals("playing", at(200)?.status)
        // The sink is running again from the new place, not yet moving.
        aAt(540_000_000)
        positionMs = 540_300
        assertNotEquals("playing", at(500)?.status)
        assertNotEquals("playing", at(700)?.status)
        // The callback says A's audio is advancing, and the sink has moved.
        output.advancing(A)
        aAt(540_040_000)
        positionMs = 540_090
        val heard = at(900)
        assertEquals("playing", heard?.status)
        assertEquals(540_040L, heard?.positionMs)
    }

    /** Ruling 2 (round 2, MUST 2): Media3 tells the seek on the player's looper, with its
     *  cursor already at the place sought, before its playback thread has flushed the old
     *  output, which has moved on since it was last read. */
    @Test
    fun aSeekReadBeforeTheOldOutputIsFlushedIsNeverTheTarget() {
        playingA()
        aAt(30_200_000)
        positionMs = 540_000
        output.seeked(540_000)
        sound.seeked(A, 30_000)
        val told = at(150)
        assertNotEquals("playing", told?.status)
        assertNotEquals(540_000L, told?.positionMs)
        // The old output goes on until the flush: still not the seek's.
        aAt(30_300_000)
        assertNotEquals(540_000L, at(250)?.positionMs)
        assertNotEquals("playing", at(250)?.status)
        sink.flush()
        clock.positionReset(A_START)
        aAt(540_000_000)
        assertNotEquals("playing", at(300)?.status)
        output.advancing(A)
        aAt(540_050_000)
        val heard = at(400)
        assertEquals("playing", heard?.status)
        assertEquals(540_050L, heard?.positionMs)
    }

    @Test
    fun aSeekToWhereTheOutputAlreadyIsNeedsNoFlush() {
        // Media3 does nothing for a seek to its own position (to the millisecond).
        playingA()
        positionMs = 30_000
        output.seeked(30_000, fromMs = 30_000)
        sound.seeked(A, 30_000)
        aAt(30_050_000)
        at(200)
        aAt(30_100_000)
        val sample = at(300)
        assertEquals("playing", sample?.status)
        assertEquals(30_100L, sample?.positionMs)
    }

    /** P64 read round: a genuine short seek (80 ms ahead) is not in place. The old output,
     *  still advancing before its flush, reaches the place sought; that is never Playing
     *  there. Only the flushed output's advance is. */
    @Test
    fun aShortSeekIsNotTakenFromTheOldOutputReachingItsPlace() {
        playingA()
        positionMs = 30_080
        output.seeked(30_080, fromMs = 30_000)
        sound.seeked(A, 30_000)
        aAt(30_060_000)
        at(100)
        // The old output arrives at the place sought, advancing, with no flush yet.
        aAt(30_080_000)
        val early = at(150)
        assertNotEquals("playing", early?.status)
        aAt(30_100_000)
        assertNotEquals("playing", at(200)?.status)
        sink.flush()
        clock.positionReset(A_START)
        aAt(30_080_000)
        at(250)
        output.advancing(A)
        aAt(30_120_000)
        val heard = at(350)
        assertEquals("playing", heard?.status)
        assertEquals(30_120L, heard?.positionMs)
    }

    @Test
    fun anOutputRouteChangeIsNoSoundWhileMedia3sOwnClockRunsOn() {
        playingA()
        // The output is reset (a new route): the sink has no position; Media3's standalone
        // clock keeps moving.
        sink.reset()
        for ((ms, position) in listOf(300L to 30_300L, 900L to 30_900L, 1_400L to 31_400L)) {
            positionMs = position
            assertEquals("ms $ms", 30_000L, at(ms)?.positionMs)
        }
        positionMs = 31_800
        assertEquals("stalled", at(1_800)?.status)
        // The new route's output begins again from where it was: nothing until it moves.
        aAt(30_000_000)
        assertEquals("stalled", at(1_900)?.status)
        output.advancing(A)
        aAt(30_060_000)
        positionMs = 31_900
        val back = at(2_000)
        assertEquals("playing", back?.status)
        assertEquals(30_060L, back?.positionMs)
    }

    @Test
    fun aCallOrLostFocusBeforeTheSuppressionIsToldHasNoRunningPosition() {
        playingA()
        // The output stops at once; the player has not yet said it is suppressed, and Media3's
        // clock still moves.
        for (ms in listOf(150L, 400L, 600L)) {
            positionMs = 30_000 + ms
            val sample = at(ms)
            assertEquals("ms $ms", 30_000L, sample?.positionMs)
            if (ms >= 400) assertNotEquals("ms $ms", "playing", sample?.status)
        }
        // The suppression is told: Paused, where the output stopped.
        intent = false
        sound.intentChanged()
        val paused = at(700)
        assertEquals("paused", paused?.status)
        assertEquals(30_000L, paused?.positionMs)
    }

    @Test
    fun aFlushBetweenReadingsIsNeverMistakenForTheNewOutputsPosition() {
        aAt(5_000_000)
        val before = clock.reading()
        assertEquals(5_000L, before.entryMs)
        sink.flush()
        val after = clock.reading()
        assertNotEquals(before.generation, after.generation)
        assertNull(after.positionUs)
        assertNull(after.entryMs)
    }

    private companion object {
        const val A = 11L
        const val B = 12L
        const val A_START = 1_000_000_000_000L
        const val B_START = A_START + 230_000_000L
    }
}
