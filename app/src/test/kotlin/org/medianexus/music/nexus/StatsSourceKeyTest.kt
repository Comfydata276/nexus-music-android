package org.medianexus.music.nexus

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.core.Core
import org.medianexus.music.ui.stats.statsSourceKey

/**
 * Verifies through the real compiled core link bridge (`Core.nexusLink`) that scoping the
 * "Your stats" playing-row highlight to `stats-<period>` reports the exact same list (none)
 * to another linked device as `"stats"` did.
 */
class StatsSourceKeyTest : LiveDriverRig(1) {
    @Test
    fun linkedPeerReceivesTheExactSameListForStatsPeriodAsForStats() {
        readyFrame = READY.replace("}],", """},{"place":"$DEN_PLACE","device":2,"name":"Den","kind":"pc","speaks":[1,1]}],""")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var currentList = "liked"
        val player = object {
            val capture: JsonObject
                get() = buildJsonObject {
                    put("playing", true)
                    put("queue_number", 7)
                    put("sounding_queue", 7)
                    put("accepts_control", true)
                    put("song", "song-1")
                    put("list", currentList)
                    put("full", buildJsonObject {
                        put("now", buildJsonObject {
                            put("id", "song-1")
                            put("title", "Harbour Fog")
                            put("duration", 180)
                        })
                    })
                }

            @Suppress("unused")
            fun readSteeredPlayer(): ByteArray = capture.toString().encodeToByteArray()
        }
        val link = PhoneLink(
            scope, { true }, {}, { emptyMap() }, clock = ::elapsed,
            nativeTurn = { input, _ -> Core.nexusLink(JsonObject(input + ("player" to player.capture)), player) },
        )
        try {
            uses.set(uses.get().copy(playing = true))
            begin(enabled = true, link = link)
            state("ready")
            assertEquals("opened", next())

            fun peerListFor(listKey: String, seq: Int): Any? {
                currentList = listKey
                val look = askDen(seq, Json.parseToJsonElement("""{"t":"look","want":"full","speaks":2,"applied_v1":32}""").jsonObject)
                val answer = checkNotNull(answerFor(look, 5_000)) { "peer did not receive full answer for $listKey" }
                val applied = checkNotNull(answer["applied"]?.jsonObject) { "peer answer missing applied object: $answer" }
                return applied["list"]
            }

            // Sanity check: a known list ("liked") IS reported to the peer.
            val likedList = peerListFor("liked", 1)
            assertNotEquals("known list should be sent to peer", null, likedList)
            assertNotEquals("known list should not be JSON null", JsonNull, likedList)

            // Both "stats" and every "stats-<period>" key report the exact same absent/null list.
            val statsBaseline = peerListFor("stats", 2)
            assertTrue("stats should not name a source list: $statsBaseline", statsBaseline == null || statsBaseline == JsonNull)
            for ((index, period) in listOf(0, 3, 2026).withIndex()) {
                val periodList = peerListFor(statsSourceKey(period), 3 + index)
                assertEquals("peer list for stats-$period must match stats", statsBaseline, periodList)
            }
        } finally {
            scope.cancel()
        }
    }
}
