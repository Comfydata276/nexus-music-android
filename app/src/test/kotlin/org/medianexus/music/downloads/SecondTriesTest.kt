package org.medianexus.music.downloads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.Song

class SecondTriesTest {
    private val tries = SecondTries()
    private fun failed(id: String) = Failed(Song(id = id, title = id), "It couldn't be downloaded.")
    private fun shown(vararg written: String) = tries.besides(written.associateWith(::failed)).map { it.song.id }

    @Test
    fun aRowStaysUntilItsFailureIsWrittenAndIsNeverThereTwice() {
        tries.begin(listOf(failed("a"), failed("b")))
        assertTrue(tries.areAll(2))
        assertFalse("another song is under way", tries.areAll(3))
        assertEquals(listOf("b", "a"), shown())
        // Failed again: no longer under way, still shown.
        tries.failedAgain("a")
        assertFalse("a" in tries)
        assertTrue(tries.areAll(1))
        assertEquals(listOf("b", "a"), shown())
        // In the catalogue's list, before this has been told so.
        assertEquals(listOf("b"), shown("a"))
        tries.written("a")
        assertEquals(listOf("b"), shown())
        tries.end("b")
        assertFalse("nothing is under way", tries.areAll(0))
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun aSongAskedForOnceMoreBeforeItsFailureWasWrittenStays() {
        tries.begin(listOf(failed("a")))
        tries.failedAgain("a")
        tries.begin(listOf(failed("a")))
        tries.written("a")
        assertTrue("a" in tries)
        assertEquals(listOf("a"), shown())
    }
}
