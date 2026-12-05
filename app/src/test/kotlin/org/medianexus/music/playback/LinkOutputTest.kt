package org.medianexus.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * C48 (P64 audit, MUST 2): the sample names the entry whose audio is leaving the output, at
 * that output's position, or says the output could not be read.
 *
 * The sink here is the service's own [ClockedSink] around a stand-in for Media3's sink: the
 * test is the playback thread, calling the sink's getter, `flush` and the renderer's
 * end-of-stream report in the order Media3 calls them, and then the player's looper, calling
 * the audio-advance callback and reading. (A JVM test cannot run Media3's audio output itself;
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
        val seen = output.read(cursor, next, intent, positionMs)
        LinkSound.Read(now, cursor, next, intent, positionMs, seen.output, seen.decoderFinished, serverWait = false)
    })

    /** The playback thread: the renderer asks the sink where its output is. */
    private fun sinkAt(us: Long) {
        sinkUs = us
        sink.getCurrentPositionUs(false)
    }

    private fun at(ms: Long): LinkSound.Sample? {
        now = ms
        return sound.sample()
    }

    /** A playing a while: the sink's output advanced and the callback named A. */
    private fun playingA(atUs: Long = 30_000_000) {
        sinkAt(atUs - 100_000)
        output.advancing(A)
        sinkAt(atUs - 50_000)
        positionMs = atUs / 1000 - 50
        at(0)
        sinkAt(atUs)
        positionMs = atUs / 1000
        assertEquals("playing", at(100)?.status)
    }

    @Test
    fun theFirstAdvanceNamingTheSuccessorGivesTheCursorsEntryNoSoundOrPosition() {
        // A Play in A's last moment (the order Media3 has: the advance callback names B while
        // its cursor is still A). The position Media3 gives is A's own, near its end.
        positionMs = 229_900
        intent = false
        sinkAt(229_900_000)
        assertEquals("paused", at(0)?.status)
        intent = true
        sound.pressed(true)
        output.advancing(B)
        sinkAt(229_950_000)
        positionMs = 229_950
        val a = at(100)
        assertNotEquals("playing", a?.status)
        assertEquals(229_900L, a?.positionMs)
        sinkAt(230_000_000)
        positionMs = 230_000
        assertNotEquals("playing", at(200)?.status)
        // Media3 moves its cursor to B: B's audio is the one heard.
        cursor = B
        next = null
        positionMs = 60
        sinkAt(230_060_000)
        at(250)
        sinkAt(230_120_000)
        positionMs = 120
        val b = at(350)
        assertEquals(B, b?.entry)
        assertEquals("playing", b?.status)
    }

    @Test
    fun atAGaplessBoundaryTheOutputCarriesTheArmedEntryAsTheCursorMoves() {
        playingA()
        // Media3 moves its cursor when the output clock passes B's start; no flush.
        cursor = B
        next = null
        positionMs = 20
        sinkAt(30_020_000)
        val b = at(200)
        assertEquals(B, b?.entry)
        assertEquals("playing", b?.status)
        assertEquals(20L, b?.positionMs)
    }

    @Test
    fun theSinkBetweenEntriesAfterEndOfStreamWithTheSuccessorArmedStaysPlaying() {
        playingA()
        // A is read to its end and played out; B is armed and not started. The sink stands.
        clock.read(true)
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
    fun aSeekIsNotPlayingUntilTheOutputConfirmsIt() {
        playingA()
        // Media3's order: the discontinuity (the seek told), then the sink flushed.
        sound.seeked(A, 30_000)
        sink.flush()
        positionMs = 540_000
        assertNotEquals("playing", at(200)?.status)
        // The sink is running again from the new place, not yet moving.
        sinkAt(540_000_000)
        positionMs = 540_300
        assertNotEquals("playing", at(500)?.status)
        assertNotEquals("playing", at(700)?.status)
        // The callback says A's audio is advancing, and the sink has moved.
        output.advancing(A)
        sinkAt(540_040_000)
        positionMs = 540_040
        val heard = at(900)
        assertEquals("playing", heard?.status)
        assertEquals(540_040L, heard?.positionMs)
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
        // The new route's output begins again from its own start: nothing until it moves.
        sinkAt(10_000)
        assertEquals("stalled", at(1_900)?.status)
        output.advancing(A)
        sinkAt(60_000)
        positionMs = 31_900
        assertEquals("playing", at(2_000)?.status)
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
        // The suppression is told: Paused.
        intent = false
        sound.intentChanged()
        assertEquals("paused", at(700)?.status)
    }

    @Test
    fun aFlushBetweenReadingsIsNeverMistakenForTheNewOutputsPosition() {
        sinkAt(5_000_000)
        val before = clock.reading()!!
        sink.flush()
        val after = clock.reading()!!
        assertNotEquals(before.generation, after.generation)
        assertNull(after.positionUs)
    }

    private companion object {
        const val A = 11L
        const val B = 12L
    }
}
