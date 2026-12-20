package org.medianexus.music.playback

import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.net.Song

class LinkQueueWriterTest {
    @get:Rule val folder = TemporaryFolder()

    private fun queue(taken: String?) = SavedQueue(
        songs = listOf(Song(id = "grain", title = "Grain")),
        order = listOf(0),
        taken = taken,
    )

    @Test
    fun anExactDurableMarkRestoresOnlyItsOwnPreviousOwner() {
        val files = QueueFiles.of(folder.newFolder())
        files.save(queue("earlier-owner"), token = 1)
        val previous = files.markLink(1, "first", "handed", still = { true })
        assertNotNull(previous)
        assertEquals("handed", files.snapshot()?.taken)
        files.undoLink("first", requireNotNull(previous))
        assertEquals("earlier-owner", files.snapshot()?.taken)

        val first = requireNotNull(files.markLink(1, "first", "handed", still = { true }))
        val second = requireNotNull(files.markLink(1, "second", "newer-owner", still = { true }))
        files.undoLink("first", first)
        assertEquals("newer-owner", files.snapshot()?.taken)
        files.undoLink("second", second)
        assertEquals("handed", files.snapshot()?.taken)
    }

    @Test
    fun aDelayedMarkCannotTouchAnOvertakenQueueWithTheSameSong() {
        val files = QueueFiles.of(folder.newFolder())
        files.save(queue(null), token = 1)
        assertNull(files.markLink(1, "cancelled", "handed", still = { false }))
        files.save(queue(null), token = 2)
        assertNull(files.markLink(1, "old-token", "handed", still = { true }))
        assertNull(files.snapshot()?.taken)
    }

    private val claim = SavedSharingClaim(JsonObject(emptyMap()), 8uL, JsonObject(emptyMap()))
    private val original = SavedQueue(
        listOf(Song(id = "a", title = "One"), Song(id = "b", title = "Two")),
        listOf(0, 1), sharingClaim = claim,
    )

    @Test
    fun aRestartIgnoresAnOldTakenClaimInBothReads() {
        val files = QueueFiles.of(folder.root)
        // The unchanged whole writer also writes the old checkpoint, including its claim.
        assertTrue(files.save(original.copy(cursor = 1, position = 16.5, taken = "pc")))
        assertEquals(claim, olderRead(folder.root).sharingClaim)
        assertNull(files.snapshot()?.sharingClaim)
        assertNull(files.load()?.sharingClaim)
        assertEquals("pc", files.load()?.taken)
        assertEquals(16.5, files.load()?.position)
    }

    @Test
    fun anOlderReaderGetsTheMarkedPlaceWithoutTheClaimAndUndoRestoresIt() {
        val files = QueueFiles.of(folder.root)
        assertTrue(files.save(original, token = 3))
        assertTrue(files.savePlace(3, 1, 23.5, 42))
        val previous = checkNotNull(files.markLink(3, "first", "pc") { true })
        assertEquals(claim, previous.sharingClaim)
        assertFalse("sharing_claim" in rawPlace(folder.root))
        val marked = olderRead(folder.root)
        assertEquals("pc", marked.taken)
        assertNull(marked.sharingClaim)
        assertEquals(1, marked.cursor)
        assertEquals(23.5, marked.position, 0.0)
        assertEquals(42L, marked.stamp)

        files.undoLink("first", previous)
        assertEquals(claim, olderRead(folder.root).sharingClaim)
        assertTrue(files.savePlace(3, 1, 25.0, 44))
        assertEquals(claim, olderRead(folder.root).sharingClaim)
        val next = checkNotNull(files.markLink(3, "next", "pc") { true })
        checkNotNull(files.markLink(3, "last", "desk") { true })
        files.undoLink("next", next)
        assertEquals("desk", olderRead(folder.root).taken)
        assertTrue(files.savePlace(3, 1, 26.0, 45))
        assertNull(olderRead(folder.root).sharingClaim)
    }

    @Test
    fun aTakenCheckpointCannotWriteAnExplicitOldClaim() {
        val files = QueueFiles.of(folder.root)
        assertTrue(files.save(original, token = 2))
        assertTrue(files.savePlace(2, 1, 9.5, 14, taken = "pc", sharingClaim = claim))
        assertFalse("sharing_claim" in rawPlace(folder.root))
        assertNull(olderRead(folder.root).sharingClaim)
        assertTrue(files.savePlace(2, 1, 10.0, 15))
        assertNull(olderRead(folder.root).sharingClaim)
    }
}

internal fun rawPlace(data: File) = QueueFiles.json.parseToJsonElement(File(data, "queue-place.json").readText()).jsonObject

/** 1149ce07's unfiltered overlay, using the same serializers on both files. */
internal fun olderRead(data: File): SavedQueue {
    val saved = QueueFiles.json.decodeFromString(SavedQueue.serializer(), QueueFiles.queueFile(data).readText())
    check(saved.valid)
    val place = QueueFiles.json.decodeFromString(QueuePlace.serializer(), File(data, "queue-place.json").readText())
    return if (place.shape == saved.shape() && place.sharingEpoch == saved.sharingEpoch && place.cursor in saved.order.indices) {
        saved.copy(
            cursor = place.cursor, position = place.position, stamp = maxOf(saved.stamp, place.stamp),
            taken = place.taken, sharingClaim = place.sharingClaim,
        )
    } else saved
}
