package org.medianexus.music.nexus

import java.util.Collections
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonObject

/** The account's actions for the yearly recap, kept for a test: each press as it is taken,
 *  each record as it is made (also sent to [arrived], for a test to wait on). */
internal class RecordedActions(private val recording: Boolean = true) : ActionRecorder {
    data class Recorded(val press: ActionPress?, val actions: List<RecapAction>, val claim: Boolean)

    val presses: MutableList<ActionPress> = Collections.synchronizedList(mutableListOf())
    val records: MutableList<Recorded> = Collections.synchronizedList(mutableListOf())
    val arrived = Channel<Recorded>(Channel.UNLIMITED)

    override fun press(): ActionPress? {
        if (!recording) return null
        synchronized(presses) {
            val press = ActionPress("%032x".format(presses.size + 1), JsonObject(emptyMap()), 1_000L + presses.size)
            presses += press
            return press
        }
    }

    override fun record(press: ActionPress?, actions: List<RecapAction>, claim: Boolean) {
        val recorded = Recorded(press, actions, claim)
        records += recorded
        arrived.trySend(recorded)
    }

    /** What was recorded with a press (a record with none is nothing). */
    fun actions(): List<RecapAction> = synchronized(records) { records.filter { it.press != null }.flatMap { it.actions } }

    fun clear() = synchronized(records) { records.clear() }
}
