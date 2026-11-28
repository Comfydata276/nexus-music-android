package org.medianexus.music.playback

import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.net.Song

class SavedSharingClaimTest {
    @get:Rule val temporary = TemporaryFolder()

    private val owner = buildJsonObject {
        put("backend", "11111111111111111111111111111111")
        put("account", 7)
        put("device", 3)
        put("restore", 2)
    }

    private fun claim(number: ULong, revision: Int) =
        SavedSharingClaim(owner, number, buildJsonObject {
            put("claimed_at", 1_800_000_000L)
            put("observed_revision", revision)
        })

    private fun queue(claim: SavedSharingClaim) = SavedQueue(
        songs = listOf(Song(id = "repeat"), Song(id = "repeat"), Song(id = "other")),
        order = listOf(0, 1, 2), cursor = 1, position = 5.0, sharingClaim = claim,
    )

    @Test fun an_old_place_for_the_same_shape_cannot_restore_a_different_claim() {
        val dir = temporary.newFolder()
        val queueFiles = QueueFiles.of(dir)
        val first = queue(claim(1uL, 4))
        assertTrue(queueFiles.save(first, token = 1))
        val place = File(dir, "queue-place.json")
        val before = place.readBytes()

        val nextClaim = claim(2uL, 5)
        val next = first.copy(listFilter = "changed", cursor = 2, sharingClaim = nextClaim)
        assertEquals(first.shape(), next.shape())
        assertTrue(queueFiles.save(next, token = 2))
        // The whole file reached disk and the process died before replacing the place.
        place.writeBytes(before)
        val loaded = QueueFiles.of(dir).load()
        assertEquals(nextClaim, loaded?.sharingClaim)
        assertEquals(2, loaded?.cursor)
    }

    @Test fun a_clear_place_overrides_the_same_claim_in_the_whole_file() {
        val dir = temporary.newFolder()
        val queueFiles = QueueFiles.of(dir)
        val chosen = claim(1uL, 4)
        assertTrue(queueFiles.save(queue(chosen), token = 1))
        assertEquals(chosen, QueueFiles.of(dir).load()?.sharingClaim)
        assertTrue(queueFiles.savePlace(token = 1, cursor = 2, position = 6.0, stamp = 10, sharingClaim = null))
        val loaded = QueueFiles.of(dir).load()
        assertNull(loaded?.sharingClaim)
        assertEquals(2, loaded?.cursor)
    }
}
