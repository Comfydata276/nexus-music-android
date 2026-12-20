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

/** A2: a press on the one-time notice or a recap switch in Settings, About, as core's bridge takes
 *  it (`{"recap_choose":{"press":"ok"}}`). Every press is told; core decides whether anything is sent. */
internal enum class RecapPress(val wire: String, val writes: Boolean = true) {
    OK("ok"),
    SWITCH_OFF("switch_off"),
    SWITCH_ON("switch_on"),
    LEAVE_COMPARISONS("leave_comparisons"),
    REJOIN_COMPARISONS("rejoin_comparisons"),
    /** The notice went away without OK or Switch off (back, a tap outside, the app closing). */
    CLOSED("closed", writes = false),
}

/**
 * A2 (R-A2P must fix 2): **one write press at a time from this phone.** A press that asks the
 * server to write (all but Closed) is let through only while none is out; it is out from the tap
 * until a view of core's from that press's own turn or later says no press is working: the turn
 * itself when core sent nothing, else the answer's, failed or not, even a view equal to the one
 * before. A view from an earlier turn, published late behind the journal, does not free it.
 * Taken on the main thread (two quick taps: the second is not told); the rest on the worker.
 */
internal class RecapPressGate {
    private val out = java.util.concurrent.atomic.AtomicBoolean(false)
    private val kept = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** A write press is out: the notice's OK and Switch off and both switches take no press. */
    val busy: kotlinx.coroutines.flow.StateFlow<Boolean> = kept
    /** The core turn the press out was told in; 0 until told (set on the worker). */
    @Volatile private var turn = 0L

    /** On a tap: whether this press may be told now. */
    fun take(press: RecapPress): Boolean {
        if (!press.writes) return true
        if (!out.compareAndSet(false, true)) return false
        turn = 0L
        kept.value = true
        return true
    }

    /** Worker: the press is being told in core turn [turn] (the next one made). */
    fun told(turn: Long) { this.turn = turn }

    /** Worker: the press was not told after all (another account's view, no machine, no turn). */
    fun dropped() = free()

    /** Worker: core's view as a turn's effects publish it. */
    fun published(turn: Long, view: RecapChoiceView?) {
        if (!out.get() || this.turn == 0L || turn < this.turn) return
        if (view?.working != true) free()
    }

    private fun free() {
        turn = 0L
        out.set(false)
        kept.value = false
    }
}

/** A2: every word of the one-time notice and the two Settings rows, core's (`RecapWords`). */
internal data class RecapWords(
    val title: String,
    val body: String,
    val ok: String,
    val switchOff: String,
    val read: String,
    /** What "Read what is recorded" opens: the existing text, its heading first. */
    val recorded: String,
    val recordingRow: String,
    val on: String,
    val off: String,
    val recordingLine: String,
    val comparisonsRow: String,
    val saving: String,
) {
    companion object {
        fun read(value: JsonObject): RecapWords? {
            fun word(key: String) = (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return RecapWords(
                word("title") ?: return null,
                word("body") ?: return null,
                word("ok") ?: return null,
                word("switch_off") ?: return null,
                word("read") ?: return null,
                word("recorded") ?: return null,
                word("recording_row") ?: return null,
                word("on") ?: return null,
                word("off") ?: return null,
                word("recording_line") ?: return null,
                word("comparisons_row") ?: return null,
                word("saving") ?: return null,
            )
        }
    }
}

/**
 * A2: what the phone shows about recap recording at a server that takes choices, core's view
 * (`RecapChoiceView`, beside `recap_status` in each answer; absent at a server without choices,
 * where the phone shows what it showed before A2). All of it is the server's last answer as core
 * keeps it, never a press: the phone draws it and tells presses, and decides nothing.
 */
internal data class RecapChoiceView(
    val scope: JournalScope,
    /** `accepted`, `on`, `off`, `not_told`, or null while not known. For information only. */
    val recording: String?,
    /** The one-time notice is to be on screen. */
    val noticeWanted: Boolean,
    /** A press's call is out: no button or switch takes a press; [RecapWords.saving] shows. */
    val working: Boolean,
    /** The recording switch's position; null while not known (no position, [unknownLine] under it). */
    val switchOn: Boolean?,
    /** The comparisons switch at `in`; null: not shown. */
    val comparisons: Boolean?,
    /** After a press that was not saved: core's line, until it goes. */
    val line: String?,
    /** While the state is not known: why, under the recording switch. */
    val unknownLine: String?,
    val words: RecapWords,
) {
    companion object {
        fun read(value: JsonObject): RecapChoiceView? {
            val scope = JournalScope.read(value) ?: return null
            val words = (value["words"] as? JsonObject)?.let(RecapWords::read) ?: return null
            fun text(key: String) = (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun flag(key: String) = (value[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            return RecapChoiceView(
                scope,
                recording = text("recording"),
                noticeWanted = flag("notice_wanted") == true,
                working = flag("working") == true,
                switchOn = flag("switch_on"),
                comparisons = flag("comparisons"),
                line = text("line"),
                unknownLine = text("unknown_line"),
                words = words,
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

/** A2: the accounts and lives this core turn leaves switched off (its last Switch for each is Off). */
internal fun recapOffsSaid(out: JsonObject): List<JournalScope> {
    val last = LinkedHashMap<JournalScope, Boolean>()
    for (effect in (out["recap_journal"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
        val (kind, value) = effect.entries.singleOrNull() ?: continue
        if (kind != "switch_on" && kind != "switch_off") continue
        val scope = (value as? JsonObject)?.let(JournalScope::read) ?: continue
        last[scope] = kind == "switch_off"
    }
    return last.filterValues { it }.keys.toList()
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
        // A2: core's view of recap choices, beside the status; absent at a server without choices.
        add(recordingEvent("recap_choice", out["recap_choice"] ?: JsonNull))
    }
}
