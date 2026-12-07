package org.medianexus.music.nexus

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.medianexus.music.downloads.DownloadedViews
import org.medianexus.music.net.Credit
import org.medianexus.music.net.Song

/** Sample time facts for a recap observation, including recovery. The zone
 *  and a whole-minute offset are independent facts. */
internal data class RecapTime(val offset: Int?, val zone: String?) {
    fun wire() = buildJsonObject {
        offset?.let { put("offset_min", it) }
        zone?.let { put("zone", it) }
    }

    companion object {
        val unknown = RecapTime(null, null)

        fun at(millis: Long, zone: ZoneId? = runCatching { ZoneId.systemDefault() }.getOrNull()): RecapTime {
            if (zone == null) return unknown
            val seconds = runCatching { zone.rules.getOffset(Instant.ofEpochMilli(millis)).totalSeconds }.getOrNull()
            return RecapTime(seconds?.takeIf { it % 60 == 0 }?.div(60)?.takeIf { it in -840..840 }, zone.id.takeUnless { zone is ZoneOffset })
        }
    }
}

internal data class RecapStatus(
    val scope: JournalScope,
    val confirmed: Boolean,
    val notice: String?,
    /** An Accept is out or held in core (C53): the dialog takes no other Accept meanwhile. */
    val accepting: Boolean,
    val accountFull: Boolean,
    /** What the notice's dialog says beside its buttons, in core's words exactly (C53):
     *  "Accepting…", or why the last Accept ended without the server's yes. */
    val words: String? = null,
    /** The last Accept ended without the server's yes and nothing is held (C53). */
    val unreachable: Boolean = false,
    /** Which Settings' one recap row this is (C54 `RecapRow`, as core names it: `checking`,
     *  `offered`, `accepted`, `offline`, `unreached`, `stranger`, `too_old`). */
    val row: String? = null,
    /** What that row says, core's words exactly (`RecapStatus.row_words`). */
    val rowWords: String? = null,
    /** The row has a notice to open: core's `RecapRow::readable`, told by the bridge beside the
     *  status (P74 R14), never worked out here from the row's name. Offered opens the notice
     *  with Later and Accept, Accepted the accepted text with Done; the others open nothing. */
    val readable: Boolean = false,
    /** Accepted: the text read with Done, core's (the body of its `RECAP_TEXT`, as Windows shows
     *  it), told by the bridge (P74 R14), so an accepted row can always be opened. */
    val acceptedText: String? = null,
) {
    companion object {
        fun read(value: JsonObject): RecapStatus? {
            val scope = JournalScope.read(value) ?: return null
            return RecapStatus(
                scope,
                (value["confirmed"] as? JsonPrimitive)?.booleanOrNull == true,
                (value["notice"] as? JsonPrimitive)?.contentOrNull,
                (value["accepting"] as? JsonPrimitive)?.booleanOrNull == true,
                (value["account_full"] as? JsonPrimitive)?.booleanOrNull == true,
                (value["words"] as? JsonPrimitive)?.contentOrNull,
                (value["unreachable"] as? JsonPrimitive)?.booleanOrNull == true,
                (value["row"] as? JsonPrimitive)?.contentOrNull,
                (value["row_words"] as? JsonPrimitive)?.contentOrNull,
                (value["readable"] as? JsonPrimitive)?.booleanOrNull == true,
                (value["accepted_text"] as? JsonPrimitive)?.contentOrNull,
            )
        }
    }
}

/** The Downloads tab has its own known label even when the player retained only its route. */
internal fun recapSourceName(source: String?, context: String, downloadsLabel: () -> String): String? = when {
    source == null -> null
    context.isNotBlank() -> context
    source == DownloadedViews.SOURCE -> downloadsLabel()
    else -> null
}

internal data class RecapStartFacts(
    val song: Song,
    val source: String?,
    val sourceName: String?,
    val soundedLengthMs: Long?,
    val carConnected: Boolean?,
    val offline: Boolean,
    val shuffle: Boolean,
    val repeat: String,
    val began: PlayBegan,
    val sound: PlaySound,
    val origin: PlayOrigin? = null,
) {
    override fun toString() = "RecapStartFacts"

    fun wire() = buildJsonObject {
        fun credits(values: List<Credit>) = buildJsonArray {
            values.forEach { credit ->
                add(buildJsonObject {
                    credit.id.takeIf(String::isNotEmpty)?.let { put("id", it) }
                    put("name", credit.name)
                    credit.musicBrainzId?.let { put("mbid", it) }
                })
            }
        }
        put("artists", credits(song.artists))
        put("album_artists", credits(song.albumArtists))
        song.albumId.takeIf(String::isNotEmpty)?.let { put("album_id", it) }
        song.year.takeIf { it in 1..9999 }?.let { put("release_year", it) }
        soundedLengthMs?.takeIf { it in 1..604_800_000 }?.let { put("track_length_ms", it) }
        song.track.takeIf { it in 1..65535 }?.let { put("track_number", it) }
        song.discNumber.takeIf { it in 1..65535 }?.let { put("disc_number", it) }
        song.musicBrainzId?.let { put("recording_mbid", it) }
        song.albumMusicBrainzId?.let { put("album_mbid", it) }
        sourceName?.takeIf(String::isNotBlank)?.let { put("source_name", it) }
        if (source != null && source.substringBefore(':') == DownloadedViews.SOURCE) {
            put("from_downloads", true)
            source.substringAfter(':', "").takeIf(String::isNotEmpty)?.let { put("downloads_id", it) }
        }
        carConnected?.let { put("car_connected", it) }
        put("offline_mode", offline)
        put("shuffle", shuffle)
        put("repeat", repeat)
    }
}

/** Preserve lifecycle barriers from this core turn and put its status after
 *  the durable account effects. */
internal fun withRecapEffects(ordinary: List<JsonObject>, out: JsonObject): List<JsonObject> {
    val effects = Array(ordinary.size + 1) { mutableListOf<JsonObject>() }
    for (effect in (out["recap_journal"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
        val (kind, value) = effect.entries.singleOrNull() ?: continue
        val body = value as? JsonObject ?: continue
        val after = (body["after"] as? JsonPrimitive)?.content?.toIntOrNull() ?: ordinary.size
        if (after !in effects.indices) continue
        effects[after] += recordingEvent("recap_journal", recordingEvent(kind, JsonObject(body - "after")))
    }
    return buildList {
        addAll(effects[0])
        ordinary.forEachIndexed { index, effect ->
            add(effect)
            addAll(effects[index + 1])
        }
        add(recordingEvent("recap_status", out["recap_status"] ?: JsonNull))
    }
}
