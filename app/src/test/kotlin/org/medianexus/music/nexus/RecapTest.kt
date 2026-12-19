package org.medianexus.music.nexus

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.Credit
import org.medianexus.music.net.Song

class RecapTest {
    private val scope = JournalScope(JsonPrimitive("01".repeat(16)), JsonPrimitive(1), JsonPrimitive(8))
    private val id = EventId(0, 1)
    private val song = Song(id = "song", artists = listOf(Credit("artist", "Pale Ferry")))

    @Test fun offsetUsesEventInstantAndDoesNotInventAZone() {
        val summer = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val winter = Instant.parse("2026-07-01T00:00:00Z").toEpochMilli()
        val zone = ZoneId.of("Australia/Sydney")
        assertEquals(RecapTime(660, zone.id), RecapTime.at(summer, zone))
        assertEquals(RecapTime(600, zone.id), RecapTime.at(winter, zone))
        assertEquals(RecapTime(90, null), RecapTime.at(winter, ZoneOffset.ofHoursMinutes(1, 30)))
        assertEquals(RecapTime(null, "Europe/Paris"), RecapTime.at(0 - 2_208_988_800_000,
            ZoneId.of("Europe/Paris")))
        assertEquals(RecapTime.unknown, RecapTime.at(winter, null))
    }

    @Test fun recapFactsNeverReachLegacyAndKeepDownloadsSeparateFromOffline() {
        val start = Listening.Start(song, PlayOrigin.from("downloads:album:one"),
            PlayBegan.HERE, PlaySound.STREAM, 420L, RecapStartFacts(
                song, "downloads:album:one", "First", 61_000L, null, false, true, "all",
                PlayBegan.REMOTE, PlaySound.UNKNOWN,
            ))
        val capture = Captured(scope, id, 42L, start, RecapTime(600, "Australia/Brisbane"))
        val legacy = capture.wire()
        val recap = capture.wire(recap = true)
        val original = (legacy["data"] as JsonObject)["start"] as JsonObject
        val actual = (recap["data"] as JsonObject)["start"] as JsonObject
        assertFalse("local" in legacy)
        assertFalse("facts" in legacy)
        assertEquals(JsonPrimitive("pressed_here"), original["began"])
        assertEquals(JsonPrimitive("streamed"), original["sound"])
        assertEquals(JsonPrimitive("another_device"), actual["began"])
        assertEquals(JsonPrimitive("unknown"), actual["sound"])
        val facts = recap["facts"] as JsonObject
        assertEquals(JsonPrimitive(false), facts["offline_mode"])
        assertEquals(JsonPrimitive(true), facts["from_downloads"])
        assertFalse("car_connected" in facts)
    }

    @Test fun theMainDownloadsPageHasItsOwnSourceWithoutInventingAListId() {
        val facts = RecapStartFacts(song, "downloads", "Downloads", 61_000L, null, true, false, "off",
            PlayBegan.HERE, PlaySound.DOWNLOAD).wire()
        assertEquals(JsonPrimitive(true), facts["from_downloads"])
        assertEquals(JsonPrimitive("Downloads"), facts["source_name"])
        assertFalse("downloads_id" in facts)
    }

    @Test fun aRootDownloadsStartUsesThePageLabelWhenThePlayerHasOnlyTheRoute() {
        assertEquals("Saved music", recapSourceName("downloads", "") { "Saved music" })
        assertEquals("Page label", recapSourceName("downloads", "Page label") { error("Already known") })
        assertNull(recapSourceName("playlist:one", "") { error("Unknown list label") })
    }

    @Test fun knownStopWithoutDurationSurvivesOnlyInRecap() {
        val stop = Listening.Stop(id, 1000, null, 930, StopReason.NEXT)
        fun why(recap: Boolean): JsonObject =
            ((stop.wire(recap)["stop"] as JsonObject)["why"] as JsonObject)
        assertEquals(JsonPrimitive("unknown"), why(false)["kind"])
        assertEquals(JsonPrimitive("next"), why(true)["kind"])
    }

    @Test fun statusRequiresItsOwnAccountAndHistoryLife() {
        val read = RecapStatus.read(JsonObject(scope.wire() + ("confirmed" to JsonPrimitive(true))))
        assertEquals(scope, read?.scope)
        assertTrue(read?.confirmed == true)
        assertNull(RecapStatus.read(JsonObject(mapOf("confirmed" to JsonPrimitive(true)))))
    }

    @Test fun aRecapLifeMoveRunsAtThePositionChosenByThatCoreTurn() {
        val reply = Json.parseToJsonElement("""
            {"recap_journal":[
              {"life_moved":{"after":1,"life":8}},
              {"read":{"read":9}}
            ],"recap_status":{"confirmed":true}}
        """).jsonObject
        val ordinary = listOf(recordingEvent("move_legacy", JsonPrimitive(true)),
            recordingEvent("keep_account", JsonPrimitive(true)))
        val result = withRecapEffects(ordinary, reply)
        assertEquals(listOf("move_legacy", "recap_journal", "keep_account", "recap_journal", "recap_status", "recap_choice"),
            result.map { it.keys.single() })
        // A2: core's choice view follows the status; none from this core (a server without choices).
        assertEquals(kotlinx.serialization.json.JsonNull, result.last().getValue("recap_choice"))
        val life = result[1].getValue("recap_journal").jsonObject.getValue("life_moved").jsonObject
        assertEquals(mapOf("life" to JsonPrimitive(8)), life)
    }
}
