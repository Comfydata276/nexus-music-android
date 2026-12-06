package org.medianexus.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/**
 * What the audio output last said (C48, the link's sound): written on Media3's playback
 * thread by the sink and the renderer themselves ([ClockedSink], [GaplessAudioRenderer]),
 * read on the player's looper by [LinkOutput] as one snapshot.
 *
 * - The output position: the sink's own clock (`getCurrentPositionUs`, in the renderer's
 *   time), or nothing when the sink has no output to read (`CURRENT_POSITION_NOT_SET`: before
 *   its track is made, and from a flush until it is running again).
 * - Where each stream begins in the renderer's time: the one leaving the output first, then
 *   any the renderer has moved its output on to that the output has not reached yet (a
 *   gapless successor, told before its audio is played). A position minus its stream's start
 *   is the place in that entry the output has played; passing the next start is the output
 *   crossing into the next entry (a step of the segment count).
 * - A generation, moved on by every flush or reset: a position from before one is never
 *   compared with a position after it (a seek, a skip, an output reset).
 * - Whether the stream leaving the output has been read to its end: the renderer is reading
 *   a later stream, or is reading this one and has read all of it (the audio engine has all
 *   of the entry and is only playing out what it holds).
 *
 * The playback service's own listening history reads the same raw position ([outputUs]).
 */
@OptIn(UnstableApi::class)
internal class SinkClock {
    private class State(
        val generation: Long = 0,
        val positionUs: Long = AudioSink.CURRENT_POSITION_NOT_SET,
        val starts: List<Long> = emptyList(),
        val segment: Long = 0,
        val readToEnd: Boolean = false,
        val readingStartUs: Long = UNKNOWN,
    ) {
        fun copy(
            generation: Long = this.generation,
            positionUs: Long = this.positionUs,
            starts: List<Long> = this.starts,
            segment: Long = this.segment,
            readToEnd: Boolean = this.readToEnd,
            readingStartUs: Long = this.readingStartUs,
        ) = State(generation, positionUs, starts, segment, readToEnd, readingStartUs)
    }

    /** Written whole by the playback thread, so a reader never sees half of a change. */
    @Volatile private var state = State()

    /** The sink said where its output is (Media3's playback thread). Passing the next
     *  stream's start is the output crossing into it. */
    @Synchronized fun positioned(us: Long) {
        val s = state
        var starts = s.starts
        var segment = s.segment
        if (us != AudioSink.CURRENT_POSITION_NOT_SET) {
            while (starts.size > 1 && us >= starts[1]) {
                starts = starts.drop(1)
                segment++
            }
        }
        state = s.copy(positionUs = us, starts = starts, segment = segment)
    }

    /** The sink was flushed or reset: what it said before belongs to another output. */
    @Synchronized fun flushed() {
        val s = state
        state = s.copy(generation = s.generation + 1, positionUs = AudioSink.CURRENT_POSITION_NOT_SET, readToEnd = false)
    }

    /** The renderer moved its output on to a stream beginning at [startUs] in its time
     *  (`setOutputStreamOffsetUs`, told to the sink): a successor, played once the output reaches it. An
     *  earlier start than the last is a renderer begun again, and a step of its own. */
    @Synchronized fun streamStarts(startUs: Long) {
        val s = state
        state = when {
            s.starts.isEmpty() -> s.copy(starts = listOf(startUs))
            startUs > s.starts.last() -> s.copy(starts = s.starts + startUs)
            startUs == s.starts.last() -> s
            else -> s.copy(starts = listOf(startUs), segment = s.segment + 1)
        }
    }

    /** The renderer's position was reset (a seek, or a start), after its sink was flushed:
     *  the output from here is of the stream beginning at [startUs]. */
    @Synchronized fun positionReset(startUs: Long) {
        state = state.copy(starts = listOf(startUs))
    }

    /** After a render: whether the stream the renderer is reading (beginning at [startUs]) has
     *  been read to its end. */
    @Synchronized fun read(toEnd: Boolean, startUs: Long) {
        val s = state
        if (s.readToEnd != toEnd || s.readingStartUs != startUs) state = s.copy(readToEnd = toEnd, readingStartUs = startUs)
    }

    /** The last output position, `CURRENT_POSITION_NOT_SET` when there is none. */
    val outputUs: Long get() = state.positionUs

    /**
     * One reading.
     *
     * @property positionUs the output's position in the renderer's time, null when none.
     * @property entryMs the place in the stream leaving the output that the output has
     *   played, null when the output has no position or its stream's start is not known.
     * @property segment counts the output's crossings into a next stream.
     * @property readToEnd the stream leaving the output has been read to its end.
     * @property readingAhead the renderer is reading a later stream than the output's.
     */
    data class Reading(
        val generation: Long,
        val positionUs: Long?,
        val entryMs: Long?,
        val segment: Long,
        val readToEnd: Boolean,
        val readingAhead: Boolean,
    )

    fun reading(): Reading {
        val s = state
        val us = s.positionUs.takeIf { it != AudioSink.CURRENT_POSITION_NOT_SET }
        val start = s.starts.firstOrNull()
        val entryMs = if (us != null && start != null && us >= start) (us - start) / 1000 else null
        val reading = s.readingStartUs
        val ended = start != null && reading != UNKNOWN && (reading > start || reading == start && s.readToEnd)
        val ahead = start != null && reading != UNKNOWN && reading > start
        return Reading(s.generation, us, entryMs, s.segment, ended, ahead)
    }

    private companion object {
        const val UNKNOWN = Long.MIN_VALUE
    }
}

/** Media3's sink, telling [clock] what it says of its output. */
@OptIn(UnstableApi::class)
internal class ClockedSink(sink: AudioSink, private val clock: SinkClock) : ForwardingAudioSink(sink) {
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long =
        super.getCurrentPositionUs(sourceEnded).also(clock::positioned)

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
        clock.streamStarts(outputStreamOffsetUs)
    }

    override fun flush() {
        clock.flushed()
        super.flush()
    }

    override fun reset() {
        clock.flushed()
        super.reset()
    }
}

/**
 * Which queue entry's audio is leaving the output, and where in it (C48: the applied player
 * contract's sample names the entry being heard, or says the output could not be read).
 * Read on the player's looper. Nothing here classifies the sound: core's tracker does, from
 * what this says.
 *
 * - The position is the output's alone: its clock less the start of the stream it is
 *   playing ([SinkClock.Reading.entryMs]). Media3's logical position is never reported, not
 *   after a seek, not after an output reset, not on Media3's standalone clock.
 * - The entry is the one Media3's audio-advance callback last named since the sink last
 *   began (a flush or reset begins it again), carried to the successor armed after it when
 *   the output crosses into the next stream (a gapless boundary, as the output passes it,
 *   whenever Media3 moves its cursor).
 * - Sound is counted only when the output's position has moved on since the last reading,
 *   within the same generation.
 * - The output is unreadable when it has no position, when it went back without a flush,
 *   when the entry heard is not the cursor's (either side of a boundary the cursor and the
 *   output do not pass together), and from a seek until the output is the seek's: flushed
 *   since, or already at the place sought (Media3 had nothing to do). Until then what it
 *   plays is from before the seek.
 */
internal class LinkOutput(
    private val clock: SinkClock,
    /** Debug builds: each reading, for the walks' trace (logcat `NexusLinkTrace`). */
    private val trace: ((String) -> Unit)? = null,
) {
    sealed interface Output {
        /** The output could not be read (the tracker keeps its word until its stall deadline). */
        data object Unreadable : Output
        /** Read, and no audio from the cursor's entry is known to be leaving it. */
        data object Silent : Output
        /** The cursor's entry, at this place in it: moved on since the last reading if sounding. */
        data class At(val positionMs: Long) : Output
    }

    data class Seen(val output: Output, val decoderFinished: Boolean)

    private class Seek(val generation: Long, val targetMs: Long)

    private var generation = Long.MIN_VALUE
    private var segment = 0L
    private var heard: Long? = null
    private var heardNext: Long? = null
    /** [heard] begins at the output's next crossing (named while the renderer read ahead). */
    private var ahead = false
    private var lastUs: Long? = null
    private var lastMs: Long? = null
    private var seek: Seek? = null

    /** Media3's audio began advancing (after a start, a pause or a flush), its event naming
     *  this entry (`onAudioPositionAdvancing`). The event names the entry the renderer is
     *  reading: when that is already a later stream than the output's (a start in an entry's
     *  last moment), the entry named begins at the output's next crossing, and nothing is
     *  known of what leaves the output before it. */
    fun advancing(entry: Long?) {
        val reading = clock.reading()
        begin(reading)
        follow(reading)
        if (entry != heard || reading.readingAhead != ahead) {
            lastMs = null
            heardNext = null
        }
        heard = entry
        ahead = reading.readingAhead
        trace?.invoke("advancing entry=$entry ${describe(reading)}")
    }

    private fun describe(r: SinkClock.Reading) =
        "gen=${r.generation} outUs=${r.positionUs} entryMs=${r.entryMs} seg=${r.segment} readToEnd=${r.readToEnd} readingAhead=${r.readingAhead}"

    /** Media3 was asked to seek to [targetMs] (`DISCONTINUITY_REASON_SEEK`, told on the
     *  player's looper, which can be before the playback thread has flushed the old output),
     *  from [fromMs], its own position before the seek. Media3 does nothing for a seek to its
     *  own position to the millisecond: only that seek is in place. Any other, however short,
     *  is not the output's until the output has been flushed (P64 read round). */
    fun seeked(targetMs: Long, fromMs: Long? = null) {
        val reading = clock.reading()
        // Flushed since the last reading and not running yet: nothing from before the seek
        // can be read from here on.
        seek = if (reading.generation != generation && reading.positionUs == null || fromMs == targetMs) null
            else Seek(reading.generation, targetMs)
        trace?.invoke("seeked target=$targetMs pending=${seek != null} ${describe(reading)}")
    }

    private fun begin(reading: SinkClock.Reading) {
        if (reading.generation == generation) return
        generation = reading.generation
        segment = reading.segment
        heard = null
        heardNext = null
        ahead = false
        lastUs = null
        lastMs = null
    }

    /** A gapless boundary: the output crossed into the next stream, with no flush between. */
    private fun follow(reading: SinkClock.Reading) {
        if (reading.segment == segment) return
        val step = reading.segment - segment
        segment = reading.segment
        heard = when {
            step != 1L -> null
            ahead -> heard
            else -> heardNext
        }
        ahead = false
        heardNext = null
        lastMs = null
    }

    /**
     * One reading: `cursor` is Media3's current entry and `next` the one armed after it;
     * `intent` the player means to sound.
     */
    fun read(cursor: Long?, next: Long?, intent: Boolean): Seen {
        val reading = clock.reading()
        val seen = readNow(reading, cursor, next, intent)
        trace?.invoke("read cursor=$cursor next=$next intent=$intent heard=$heard ahead=$ahead seek=${seek?.targetMs} ${describe(reading)} -> ${seen.output} finished=${seen.decoderFinished}")
        return seen
    }

    private fun readNow(reading: SinkClock.Reading, cursor: Long?, next: Long?, intent: Boolean): Seen {
        begin(reading)
        follow(reading)
        if (heard != null && heard == cursor && !ahead) heardNext = next
        val finished = reading.readToEnd
        if (cursor == null) return Seen(Output.Silent, false)
        val known = heard == cursor && !ahead
        val place = reading.entryMs.takeIf { known }
        seek?.let {
            if (reading.generation == it.generation) return Seen(Output.Unreadable, finished)
            seek = null
        }
        if (!intent) {
            // Paused: where the output stopped in the entry (the tracker keeps it for the
            // resume), when the output is the cursor's.
            reading.positionUs?.let { lastUs = it }
            return Seen(place?.let(Output::At)?.also { lastMs = place } ?: Output.Unreadable, finished)
        }
        val us = reading.positionUs
        val at = reading.entryMs
        if (us == null || at == null) {
            lastUs = null
            return Seen(Output.Unreadable, finished)
        }
        val previous = lastUs
        lastUs = us
        val output = when {
            heard == null -> Output.Silent
            !known -> Output.Unreadable
            previous == null -> lastMs?.let(Output::At) ?: Output.Silent
            us > previous -> Output.At(at).also { lastMs = at }
            us < previous -> Output.Unreadable
            else -> lastMs?.let(Output::At) ?: Output.Silent
        }
        return Seen(output, finished)
    }
}
