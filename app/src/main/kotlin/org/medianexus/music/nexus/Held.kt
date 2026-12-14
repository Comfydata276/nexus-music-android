package org.medianexus.music.nexus

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core

/**
 * H1: the server was put back to an older copy, which has listening history this person had
 * deleted, and holds it until they say what becomes of it. This is what core says of that
 * (`HeldStatus`), read whole from each of its answers; there is none while nothing is held. Core
 * decides when to ask the server, whether the question is to be up, what waits meanwhile and
 * every word of it.
 */
internal data class HeldStatus(
    val backend: String,
    val account: String,
    /** The question is to be on screen: not put off, not Offline. */
    val ask: Boolean,
    /** An answer is on its way: no other press is taken. */
    val working: Boolean,
    /** Why the last answer was not taken. */
    val words: String? = null,
) {
    fun isOf(scope: JournalScope?) = scope != null && scope.backend.content == backend && scope.number.content == account

    companion object {
        fun read(value: JsonObject): HeldStatus? {
            val owner = value["account"] as? JsonObject ?: return null
            return HeldStatus(
                (owner["backend_id"] as? JsonPrimitive)?.contentOrNull ?: return null,
                (owner["account"] as? JsonPrimitive)?.contentOrNull ?: return null,
                (value["ask"] as? JsonPrimitive)?.booleanOrNull == true,
                (value["working"] as? JsonPrimitive)?.booleanOrNull == true,
                (value["words"] as? JsonPrimitive)?.contentOrNull,
            )
        }
    }
}

/** What core's answer says of a held history, after what it keeps and forgets: always the status
 *  as it is now (or that there is none), and how the question ended, once. */
internal fun heldEffects(out: JsonObject): List<JsonObject> = listOfNotNull(
    recordingEvent("held_status", out["held_status"] ?: JsonNull),
    out["held_said"]?.let { recordingEvent("held_said", it) },
)

/** The question's own words: core's, the ones Windows shows. */
internal object HeldWords {
    private val words by lazy { Core.nexusForm(buildJsonObject { put("kind", "held") }) }
    private fun word(name: String) = (words.getValue(name) as JsonPrimitive).content
    val title get() = word("title")
    val question get() = word("question")
    val meanwhile get() = word("meanwhile")
    val keep get() = word("keep")
    val delete get() = word("delete")
    val later get() = word("later")
    val password get() = word("password")
    val working get() = word("working")
    /** Where the history itself would be shown, and the way to the question from there. */
    val stats get() = word("stats")
    val answer get() = word("answer")
}
