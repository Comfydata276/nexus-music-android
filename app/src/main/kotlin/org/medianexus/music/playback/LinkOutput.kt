package org.medianexus.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/**
 * What the audio sink last said (C48, the link's sound): written on Media3's playback thread
 * by the sink and the renderer themselves ([ClockedSink], [GaplessAudioRenderer]), read on
 * the player's looper by [LinkOutput].
 *
 * - The output position: the sink's own clock (`getCurrentPositionUs`), or nothing when the
 *   sink has no output to read (`CURRENT_POSITION_NOT_SET`: before its track is made, and
 *   from a flush until it is running again).
 * - A generation, moved on by every flush or reset: a position from before one is never
 *   compared with a position after it (a seek, a skip, an output reset).
 * - Whether the renderer has read its current stream to its end (the audio engine has all of
 *   the entry and is only playing out what it holds).
 *
 * The playback service's own listening history reads the same position ([outputUs]).
 */
@OptIn(UnstableApi::class)
internal class SinkClock {
    @Volatile private var positionUs = AudioSink.CURRENT_POSITION_NOT_SET
    @Volatile private var generation = 0L
    @Volatile private var readToEnd = false

    /** The sink said where its output is (Media3's playback thread). */
    fun positioned(us: Long) {
        positionUs = us
    }

    /** The sink was flushed or reset: what it said before belongs to another output. The
     *  position goes first, so a reader that sees the new generation never sees an old one. */
    fun flushed() {
        positionUs = AudioSink.CURRENT_POSITION_NOT_SET
        readToEnd = false
        generation++
    }

    /** The renderer has (or has not) read its current stream to the end. */
    fun read(toEnd: Boolean) {
        readToEnd = toEnd
    }

    /** The last output position, `CURRENT_POSITION_NOT_SET` when there is none. */
    val outputUs: Long get() = positionUs

    data class Reading(val generation: Long, val positionUs: Long?, val readToEnd: Boolean)

    /** One consistent reading, or null when a flush came while it was being read. */
    fun reading(): Reading? {
        val before = generation
        val us = positionUs
        val ended = readToEnd
        if (generation != before) return null
        return Reading(before, us.takeIf { it != AudioSink.CURRENT_POSITION_NOT_SET }, ended)
    }
}

/** Media3's sink, telling [clock] what it says of its output. */
@OptIn(UnstableApi::class)
internal class ClockedSink(sink: AudioSink, private val clock: SinkClock) : ForwardingAudioSink(sink) {
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long =
        super.getCurrentPositionUs(sourceEnded).also(clock::positioned)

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
 * Which queue entry's audio is leaving the output, and where (C48: the applied player
 * contract's sample names the entry being heard, or says the output could not be read).
 * Read on the player's looper. Nothing here classifies the sound: core's tracker does, from
 * what this says.
 *
 * - The entry is the one Media3's audio-advance callback last named since the sink last began
 *   (a flush or reset begins it again), carried to the armed successor when Media3 moves its
 *   cursor there with the output running on (a gapless boundary: Media3 moves the cursor when
 *   the output clock passes it).
 * - Sound is counted only when the sink's own position has moved on since the last reading,
 *   within the same generation. Media3's logical position is reported with it (the cursor's
 *   entry is the one sounding then), but its moving alone is never sound: not after a seek,
 *   not after an output reset, not on Media3's standalone clock.
 * - The output is unreadable when the sink has no position, when it went back without a
 *   flush, or when the entry heard is not the cursor's (the successor heard before the
 *   cursor moved to it: the cursor's entry is unknown at that boundary).
 */
internal class LinkOutput(private val clock: SinkClock) {
    sealed interface Output {
        /** The output could not be read (the tracker keeps its word until its stall deadline). */
        data object Unreadable : Output
        /** Read, and no audio from the cursor's entry is known to be leaving it. */
        data object Silent : Output
        /** The cursor's entry, at this position: moved on since the last reading if sounding. */
        data class At(val positionMs: Long) : Output
    }

    data class Seen(val output: Output, val decoderFinished: Boolean)

    private var generation = Long.MIN_VALUE
    private var heard: Long? = null
    private var lastUs: Long? = null
    private var lastMs: Long? = null
    private var cursor: Long? = null
    private var armed: Long? = null

    /** Media3's audio began advancing (after a start, a pause or a flush), its event naming
     *  this entry (`onAudioPositionAdvancing`). */
    fun advancing(entry: Long?) {
        val reading = clock.reading() ?: return
        begin(reading.generation)
        if (entry != heard) lastMs = null
        heard = entry
    }

    private fun begin(generation: Long) {
        if (generation == this.generation) return
        this.generation = generation
        heard = null
        lastUs = null
        lastMs = null
    }

    /**
     * One reading: `cursor` is Media3's current entry and `next` the one armed after it;
     * `intent` the player means to sound; `positionMs` Media3's position in the cursor's entry.
     */
    fun read(cursor: Long?, next: Long?, intent: Boolean, positionMs: Long): Seen {
        val before = this.cursor
        val wasArmed = armed
        this.cursor = cursor
        armed = next
        val reading = clock.reading() ?: return Seen(Output.Unreadable, false)
        begin(reading.generation)
        // A gapless boundary: the cursor moved to the entry that was armed, with the output
        // running on (no flush between). The output now carries that entry.
        if (cursor != null && cursor != before && cursor == wasArmed && before != null && heard == before) {
            heard = cursor
            lastMs = null
        }
        val finished = reading.readToEnd
        if (cursor == null) return Seen(Output.Silent, false)
        val position = positionMs.coerceAtLeast(0)
        if (!intent) {
            // Paused: where the entry is parked (the tracker keeps it for the resume).
            reading.positionUs?.let { lastUs = it }
            lastMs = position
            return Seen(Output.At(position), finished)
        }
        val us = reading.positionUs ?: run {
            lastUs = null
            return Seen(Output.Unreadable, finished)
        }
        val previous = lastUs
        lastUs = us
        val output = when {
            heard == null -> Output.Silent
            heard != cursor -> Output.Unreadable
            previous == null -> lastMs?.let(Output::At) ?: Output.Silent
            us > previous -> Output.At(position).also { lastMs = position }
            us < previous -> Output.Unreadable
            else -> lastMs?.let(Output::At) ?: Output.Silent
        }
        return Seen(output, finished)
    }
}
