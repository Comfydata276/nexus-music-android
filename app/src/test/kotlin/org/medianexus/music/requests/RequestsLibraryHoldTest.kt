package org.medianexus.music.requests

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.core.LibraryAlbum
import org.medianexus.music.core.LibraryLists

/**
 * P107b: what was asked for is read once the phone has its library copy, so an album that
 * has arrived is never drawn first as on its way and then moved up to "Arrived".
 */
class RequestsLibraryHoldTest {
    // (Bounds that can't be missed on a busy machine: "at once" is a hold of 30 s that comes
    // back within 5 s; "waited the hold" is at least the hold, and within several seconds of it.)
    private fun lists(vararg albums: String) = LibraryLists(
        albums = albums.mapIndexed { at, name -> LibraryAlbum("al-$at", name, "Amber", "") },
        songs = albums.map { listOf("$it song", "Amber") },
        artists = if (albums.isEmpty()) emptyList() else listOf("Amber"),
    )

    private fun withPages(body: suspend CoroutineScope.(RequestsPages, MutableSharedFlow<LibraryLists>) -> Unit) {
        val dir = java.nio.file.Files.createTempDirectory("p107b-hold").toFile()
        val job = SupervisorJob()
        val library = MutableSharedFlow<LibraryLists>(replay = 1)
        val pages = RequestsPages(
            RequestsRouter(MutableStateFlow(false), { true }), "person", null, CoroutineScope(job), dir,
            library, { emptyList() }, { emptyList() },
        )
        try {
            runBlocking { body(pages, library) }
        } finally {
            pages.close()
            job.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun p107bTheListWaitsForThePhonesFirstLibraryCopy() = withPages { pages, library ->
        assertEquals(0, pages.libraryPlaced.value)
        val held = async(Dispatchers.IO) { pages.libraryIn(LONG) }
        delay(300)
        assertFalse("the list went to be read with no library copy to tell what has arrived", held.isCompleted)
        library.emit(lists("Saltwater Hours", "Linen Coast"))
        assertTrue(withTimeout(20_000) { held.await() })
        assertEquals(1, pages.libraryPlaced.value)
        // In from then on: no wait at all.
        assertTrue(withTimeout(AT_ONCE) { pages.libraryIn(LONG) })
    }

    @Test
    fun p107bEveryLibraryCopyIsCountedSoTheOpenPageReadsAgain() = withPages { pages, library ->
        library.emit(lists("Saltwater Hours"))
        withTimeout(20_000) { pages.libraryPlaced.first { it == 1 } }
        // A newer copy (the library renewed while Requests is open).
        library.emit(lists("Saltwater Hours", "Linen Coast"))
        withTimeout(20_000) { pages.libraryPlaced.first { it == 2 } }
        // A library with nothing in it is a copy too: nothing to wait for.
        library.emit(lists())
        withTimeout(20_000) { pages.libraryPlaced.first { it == 3 } }
        assertTrue(withTimeout(AT_ONCE) { pages.libraryIn(LONG) })
    }

    @Test
    fun p107bWithNoCopyComingTheListWaitsOnlyOnceAndNoLongerThanTheHold() = withPages { pages, _ ->
        val began = System.nanoTime()
        assertFalse(pages.libraryIn(400))
        val first = (System.nanoTime() - began) / 1_000_000
        assertTrue("the first read did not wait for the copy (${first} ms)", first >= 400)
        assertTrue("the first read waited past the hold (${first} ms)", first < 400 + 8_000)
        // Asked again later (the page's own read, or pulled down): the hold is not begun again,
        // not even a long one.
        assertFalse("a later read waited again", withTimeout(AT_ONCE) { pages.libraryIn(LONG) })
        assertEquals(0, pages.libraryPlaced.value)
    }

    private companion object {
        const val LONG = 30_000L
        const val AT_ONCE = 5_000L
    }
}
