package org.medianexus.music.sync

import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.system.measureNanoTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.core.Change
import org.medianexus.music.core.Core
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.store.writeAtomically

class PhoneRecordTest {
    @get:Rule val folder = TemporaryFolder()

    private val owner = Json.parseToJsonElement(
        """{"backend":"11111111111111111111111111111111","account":7,"device":3,"restore":2}""",
    ).jsonObject
    private val capture = Json.parseToJsonElement(
        """{"queue":{"ids":["song"],"current":"song","index":0,"position_ms":333,"queued":0,"context":""},"observed_revision":4,"claimed_at":1800000000,"captured_at":1800000003,"sounding":false,"place":null}""",
    ).jsonObject
    private val allowed = { true }

    @Test
    fun writerReplayAndCheckpointReplacementKeepOneNumberStream() = runBlocking {
        val path = folder.root.resolve("record.json")
        val opened = opened(3)
        writeAtomically(path, opened.toString().toByteArray(), durable = true)
        val phone = PhoneRecord(path)
        val first = checkNotNull(phone.reserveQueue(owner, JsonPrimitive(8), capture, 1_800_000_003, null, allowed))
        assertEquals(opened, Json.parseToJsonElement(path.readText()))
        assertNull(phone.reserve(owner, 1_800_000_003, allowed))

        val restarted = PhoneRecord(path)
        assertEquals(first.body, restarted.reserveQueue(owner, JsonPrimitive(8), capture, 1_800_000_003, null, allowed)?.body)
        assertEquals(true, restarted.choice(owner, Change.Theme("Ocean"), 1_800_000_004, allowed))
        assertEquals(opened, Json.parseToJsonElement(path.readText()))
        val newer = PhoneRecord(path)
        assertNull(newer.reserve(owner, 1_800_000_005, allowed))
        newer.abandonQueueWrite(owner, allowed)
        val next = checkNotNull(PhoneRecord(path).reserve(owner, 1_800_000_005, allowed))
        val write = Json.parseToJsonElement(next.body).jsonObject["write"]?.jsonObject
        assertEquals(JsonPrimitive(2), write?.get("number"))
    }

    @Test
    fun failedQueueSendLetsAPendingRecordUseTheNextNumberAfterRestart() = runBlocking {
        val path = folder.root.resolve("record.json")
        writeAtomically(path, opened(1).toString().toByteArray(), durable = true)
        val phone = PhoneRecord(path)
        assertNotNull(phone.reserveQueue(owner, JsonPrimitive(8), capture, 1_800_000_003, null, allowed))
        val scope = AppScope(JsonObject(owner.filterKeys { it != "device" } + ("life" to JsonPrimitive(1))))
        assertNull(phone.settleQueueWrite(owner, scope, allowed) { null })
        val next = checkNotNull(PhoneRecord(path).reserve(owner, 1_800_000_004, allowed))
        val write = Json.parseToJsonElement(next.body).jsonObject.getValue("write").jsonObject
        assertEquals(JsonPrimitive(2), write["number"])
    }

    @Test
    fun signOutDropsTheCaptureAndItsJournalButKeepsThePendingRecord() = runBlocking {
        val path = folder.root.resolve("record.json")
        writeAtomically(path, opened(1).toString().toByteArray(), durable = true)
        val phone = PhoneRecord(path)
        val captured = Json.parseToJsonElement(capture.toString().replace("\"song\"", "\"discarded-queue-song\"")).jsonObject
        assertNotNull(phone.reserveQueue(owner, JsonPrimitive(8), captured, 1_800_000_003, null, allowed))
        assertEquals(true, phone.choice(owner, Change.Theme("Ocean"), 1_800_000_004, allowed))
        val longGoneJournal = folder.root.resolve("record.json.journal.old.tail").apply { writeText(captured.toString()) }
        phone.forgetQueue("a-different-person")
        assertTrue(longGoneJournal.exists())
        assertNull(phone.reserve(owner, 1_800_000_005, allowed))
        val person = org.medianexus.music.nexus.Folders.personOf(
            org.medianexus.music.nexus.KeptAccount("", "11111111111111111111111111111111", "7"),
        )
        phone.forgetQueue(person)
        assertFalse(folder.root.listFiles()!!.any { it.name.startsWith("record.json.journal.") })
        assertFalse(path.readText().contains("discarded-queue-song"))
        val restarted = PhoneRecord(path)
        assertEquals(owner, restarted.keptOwner(allowed))
        assertEquals(JsonPrimitive("Ocean"), restarted.shown(owner, allowed)?.get("theme"))
        val next = checkNotNull(restarted.reserve(owner, 1_800_000_005, allowed))
        assertEquals(JsonPrimitive(2), Json.parseToJsonElement(next.body).jsonObject.getValue("write").jsonObject["number"])
    }

    @Test
    fun queueSavesKeepOnlyTheJournalAtLargeProfileSizes() = runBlocking {
        for (rows in listOf(5_000, 20_000)) {
            val path = folder.root.resolve("record-$rows.json")
            val writer = folder.root.resolve("record-$rows.json.journal.before-split.tail")
            val opened = opened(rows)
            val keptNanos = measureNanoTime {
                writeAtomically(path, opened.toString().toByteArray(), durable = true)
            }
            val before = Files.readAttributes(path.toPath(), BasicFileAttributes::class.java)
            val phone = PhoneRecord(path)
            assertEquals(owner, phone.keptOwner(allowed))
            val queueNanos = measureNanoTime {
                assertNotNull(phone.reserveQueue(owner, JsonPrimitive(8), capture, 1_800_000_003, null, allowed))
            }
            val after = Files.readAttributes(path.toPath(), BasicFileAttributes::class.java)
            assertEquals(before.fileKey(), after.fileKey())
            assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
            println("Nexus record $rows rows, ${before.size()} checkpoint bytes, ${keptNanos / 1_000_000.0} ms keep, " +
                "${writer.length()} writer bytes, ${queueNanos / 1_000_000.0} ms queue reserve")
        }
    }

    private fun opened(rows: Int): JsonObject {
        val note = Json.parseToJsonElement("""{"at":1799999999,"times":[1799999999]}""")
        val work = buildJsonObject {
            put("kind", "seed")
            put("enabled", true)
            put("local", buildJsonObject {
                put("now", 1_800_000_000)
                put("choices_owned", true)
                put("added_owned", true)
                put("waiting_tag", "adopted")
                put("choices", JsonObject(emptyMap()))
                put("added", buildJsonObject {
                    put("list", buildJsonObject {
                        repeat(rows) { put("song-$it", note) }
                    })
                })
            })
        }
        return Core.nexusSharing(buildJsonObject {
            put("step", "record_state")
            put("turn", buildJsonObject {
                put("owner", owner)
                put("state", JsonNull)
                put("work", work)
            })
        }).jsonObject.getValue("state").jsonObject
    }
}
