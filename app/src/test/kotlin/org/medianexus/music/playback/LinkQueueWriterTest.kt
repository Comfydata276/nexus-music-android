package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
}
