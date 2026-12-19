package org.medianexus.music.nexus

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A2 stage 1: a fake of core's JSON bridge for recap choices, until the core half merges. It
 * yields `recap_choice` exactly as the A2-CORE report's app section gives it (snake case, the
 * view's fields, `recording` a string or null, `words` an object), worked out from the server's
 * state the way core's `recap_choice()` works it out (33fd620d, recap_recording.rs): so a test
 * of the phone sees what core would send for each state, and the Kotlin view it should become.
 */
internal object FakeRecapBridge {
    val words = RecapWords(
        title = "Your yearly recap",
        body = "Nexus Music keeps a detailed record of what you play. It starts when you press OK.\n\nYou can switch this off at any time in Settings, About.",
        ok = "OK",
        switchOff = "Switch off",
        read = "Read what is recorded",
        recorded = "What this server records\n\nThis server records what you play.\n\nIt also records the words you type into search.",
        recordingRow = "Yearly recap recording",
        on = "On",
        off = "Off",
        recordingLine = "Off stops the detailed record for your yearly recap.",
        comparisonsRow = "Include me in comparisons",
        saving = "Saving…",
    )
    const val NOT_SAVED = "That couldn't be saved, so nothing has changed. Try again when your Nexus server can be reached."
    const val CHECKING = "Checking…"

    /** One state as the server last answered it (`recording`, null: not known yet), and core's
     *  own facts for this run: the notice put off by a close, a press out, a press not saved. */
    data class State(
        val scope: JournalScope,
        val recording: String?,
        val putOff: Boolean = false,
        val working: Boolean = false,
        val notSaved: Boolean = false,
        val inComparisons: Boolean = true,
        val unknownLine: String = CHECKING,
    ) {
        private val recorded get() = recording == "accepted" || recording == "on"

        /** The JSON core's bridge puts beside `recap_status`. */
        fun json(): JsonObject = buildJsonObject {
            put("account", scope.account)
            put("life", scope.life)
            put("recording", recording?.let(::JsonPrimitive) ?: JsonNull)
            put("form", when (recording) { null -> "as_kept"; "accepted", "on" -> "recap"; else -> "old" })
            put("notice_wanted", recording == "not_told" && !putOff)
            put("working", working)
            put("switch_on", recording?.let { JsonPrimitive(recorded) } ?: JsonNull)
            put("comparisons", if (recorded) JsonPrimitive(inComparisons) else JsonNull)
            put("line", if (notSaved) JsonPrimitive(NOT_SAVED) else JsonNull)
            put("unknown_line", if (recording == null) JsonPrimitive(unknownLine) else JsonNull)
            put("words", buildJsonObject {
                put("title", words.title)
                put("body", words.body)
                put("ok", words.ok)
                put("switch_off", words.switchOff)
                put("read", words.read)
                put("recorded", words.recorded)
                put("recording_row", words.recordingRow)
                put("on", words.on)
                put("off", words.off)
                put("recording_line", words.recordingLine)
                put("comparisons_row", words.comparisonsRow)
                put("saving", words.saving)
            })
        }

        /** The view the phone should make of [json]. */
        fun view() = RecapChoiceView(
            scope = scope,
            recording = recording,
            form = when (recording) { null -> "as_kept"; "accepted", "on" -> "recap"; else -> "old" },
            noticeWanted = recording == "not_told" && !putOff,
            working = working,
            switchOn = recording?.let { recorded },
            comparisons = if (recorded) inComparisons else null,
            line = if (notSaved) NOT_SAVED else null,
            unknownLine = if (recording == null) unknownLine else null,
            words = words,
        )
    }

    /** `recap_status` at a server that takes choices: core no longer offers the old notice. */
    fun status(scope: JournalScope, recording: String?) = RecapStatus(
        scope, confirmed = recording == "accepted" || recording == "on", notice = null, accepting = false, accountFull = false,
        row = if (recording == "accepted") "accepted" else "unreached", rowWords = "Couldn't reach your Nexus server.", readable = recording == "accepted",
        acceptedText = "Accepted, in core's words.",
    )
}
