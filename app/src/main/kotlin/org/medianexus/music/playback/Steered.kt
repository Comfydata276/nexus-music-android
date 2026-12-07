package org.medianexus.music.playback

import androidx.compose.runtime.Immutable
import kotlinx.serialization.json.*
import org.medianexus.music.net.Song

/** The core's one view for the phone's three player surfaces. The handle stays
 * with a row or seek that the person started on this view. */
@Immutable
internal data class Steered(
    val handle: Long,
    val queueNumber: Long,
    val generation: Long,
    val song: Song?,
    val queue: UpNext,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val playButtonShowsPause: Boolean,
    val stale: Boolean,
    /**
     * P74 R9: the window between a press the player carried out and its next Full. The lines
     * stay (they are still that entry's: `lines_current`), but core still holds this view as
     * out of date, and would refuse a seek, a mode or a queue row pressed on it ("That control
     * was for an older player view…"). Those keep their place and look and take no press; Play,
     * Pause, Next and Previous stay pressable (core runs presses in a row on them).
     */
    val window: Boolean,
    val pending: Boolean,
    val shuffle: Boolean,
    val repeat: Int,
    val volume: Float?,
    private val peer: JsonObject?,
    /**
     * P74 third round (T2): a seek let go here still holds on this player (one host). A newer
     * seek let go in [window] waits in the bridge for the player's Full and then goes, so the seek
     * bar takes a press in the window (a drag under way when it opens is not dropped).
     */
    val seekWaits: Boolean = false,
    /**
     * P79: the entry the seek bar belongs to, the bridge's number for it: the same through a seek,
     * a Pause or a minute on that entry; another for another song, queue or player, or the same
     * song again after a Next or its end. (Not [generation]: the player moves that for every
     * command it carries out, this phone's own seek too, and a second drag still under way when
     * the first seek's Full came was thrown away with nothing sent: X18 B3.)
     */
    val entry: Long = generation,
) {
    /** A fresh view can change its handle while it still describes the same peer's queue. */
    fun sameQueueAs(other: Steered): Boolean =
        peer != null && peer == other.peer && queueNumber == other.queueNumber && generation == other.generation

    companion object {
        fun read(envelope: JsonObject): Steered? {
            val handle = envelope.value("handle")?.longOrNull ?: return null
            val view = envelope.obj("view") ?: return null
            val against = view.obj("against") ?: return null
            val player = view.obj("player") ?: return null
            val full = player.obj("full") ?: return null
            val now = full.obj("now")?.let(::songOf)
            val upcoming = (full["queue"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            val songs = upcoming.map(::songOf)
            val more = full.value("more")?.intOrNull ?: 0
            val manual = upcoming.takeWhile { it.value("queued")?.booleanOrNull == true }.size
            // P74: core's summary of this very entry is painted over it (a Pause, Play or seek
            // carried out, before the Full that follows): the bridge says the lines are still the
            // painted entry's, so nothing is drawn as out of date. Core still judges a press.
            val linesCurrent = envelope.value("lines_current")?.booleanOrNull == true
            val coreStale = view.value("stale")?.booleanOrNull == true
            val stale = coreStale && !linesCurrent
            // P74 R12: in that window what the player is doing is core's summary's (a Pause
            // carried out is paused), not the older Full's.
            val summaryPlaying = envelope.value("summary_playing")?.booleanOrNull?.takeIf { linesCurrent }
            val projected = !stale && player.value("playing")?.booleanOrNull == true
            val pending = view.value("pending")?.booleanOrNull == true
            // C48: with the player's sound status for this version, core says whether it means
            // to play and whether it is sounding (the bridge's envelope).
            val wanted = envelope.value("play_wanted")?.booleanOrNull?.takeIf { !stale }
            val sounding = envelope.value("sounding")?.booleanOrNull?.takeIf { !stale }
            val generation = against.obj("at")?.value("generation")?.longOrNull
                ?: (against["at"] as? JsonArray)?.firstOrNull()?.jsonPrimitive?.longOrNull ?: 0
            return Steered(
                handle = handle,
                queueNumber = against.value("queue_number")?.longOrNull ?: return null,
                generation = generation,
                song = now,
                queue = UpNext(
                    songs, manual,
                    full.value("context")?.content.orEmpty(), songs.size + more,
                    // These row keys belong only to the captured Full. The remote move
                    // goes back with that view's handle, so it can't edit a newer queue.
                    songs.indices.map(Int::toLong),
                    totalQueuedAhead = manual.takeIf { more == 0 || it < songs.size },
                ),
                positionMs = envelope.value("position_ms")?.longOrNull ?: 0,
                durationMs = now?.duration?.times(1_000L) ?: 0,
                playing = !stale && (sounding ?: summaryPlaying ?: view.value("confirmed_playing")?.booleanOrNull ?: projected),
                playButtonShowsPause = wanted ?: projected,
                stale = stale,
                window = coreStale && linesCurrent,
                pending = pending,
                shuffle = full.value("shuffle")?.booleanOrNull == true,
                repeat = full.value("repeat")?.intOrNull ?: Repeat.OFF,
                volume = full.value("volume")?.floatOrNull?.takeIf { !stale && view.value("can_set_volume")?.booleanOrNull == true },
                peer = view.obj("peer"),
                seekWaits = envelope.value("seek_waits")?.booleanOrNull == true,
                entry = envelope.value("entry")?.longOrNull ?: generation,
            )
        }

        internal fun songOf(entry: JsonObject): Song {
            val id = entry.value("id")?.content.orEmpty()
            return Song(
                id = id, title = entry.value("title")?.content.orEmpty(),
                artist = entry.value("artist")?.content.orEmpty(),
                album = entry.value("album")?.content.orEmpty(),
                duration = entry.value("duration")?.intOrNull ?: 0,
                coverArt = id,
            )
        }

        private fun JsonObject.obj(key: String) = this[key] as? JsonObject
        private fun JsonObject.value(key: String) = this[key] as? JsonPrimitive
    }
}
