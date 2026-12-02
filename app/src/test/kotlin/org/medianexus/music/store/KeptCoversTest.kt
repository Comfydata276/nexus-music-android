package org.medianexus.music.store

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.net.Song

/**
 * A song kept because it was played keeps its cover, as one fetched ahead does (P36; the owner's
 * test P11 covered only songs fetched ahead). The service calls [KeptCovers.closed] where a
 * read of a kept song closes; these are its rules.
 */
class KeptCoversTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte()) + ByteArray(1000)
    private val asked = CopyOnWriteArrayList<Pair<String, Int>>()
    private lateinit var index: KeptIndex
    private lateinit var covers: CoverStore
    private lateinit var kept: KeptCovers

    private val played = Song(id = "s1", title = "Harbour Lights", coverArt = "al-1")

    @Before
    fun start() {
        index = KeptIndex(File(folder.root, "kept.json"), scope, Dispatchers.IO)
        covers = CoverStore(folder.newFolder("covers"), scope, Dispatchers.IO, { id, size -> asked += id to size; jpeg },
            budget = 3_000, keep = { index.songs().mapNotNullTo(HashSet()) { it.coverArt.ifEmpty { null } } })
        kept = KeptCovers(index, covers, scope)
    }

    @After
    fun stop() = scope.cancel()

    private fun closed(song: Song, whole: Boolean = true, offline: Boolean = false, dataSaver: Boolean = false, key: String = "song:${song.id}:0") =
        kept.closed(key, song, whole, offline, dataSaver)?.let { runBlocking { withTimeout(10_000) { it.join() } } }

    @Test
    fun aSongJustKeptByBeingPlayedKeepsItsCoverAtTheSizeThePlayerTheLockScreenAndTheCarAskFor() {
        closed(played)
        assertEquals(listOf("al-1" to CoverStore.SIZE), asked)
        assertNotNull(covers.kept("al-1"))
        assertTrue(index.isWhole("song:s1:0"))
    }

    @Test
    fun aSongReadAgainFromWhatIsKeptFetchesNothing() {
        closed(played)
        covers.fileFor("al-1")!!.delete()
        asked.clear()
        // Played again from the phone (or offline): not newly kept, so nothing comes over the
        // network for it, cover or song.
        closed(played)
        assertEquals(emptyList<Pair<String, Int>>(), asked)
    }

    @Test
    fun offlineNothingIsFetched() {
        closed(played, offline = true)
        assertEquals(emptyList<Pair<String, Int>>(), asked)
        assertTrue("the song is still kept", index.isWhole("song:s1:0"))
    }

    @Test
    fun withDataSaverOnNothingIsFetched() {
        // (As fetching ahead fetches nothing then: review of P36, 6.)
        closed(played, dataSaver = true)
        assertEquals(emptyList<Pair<String, Int>>(), asked)
        assertTrue("the song is still kept", index.isWhole("song:s1:0"))
    }

    @Test
    fun aCoverAlreadyOnThePhoneIsNotFetchedAgainAndASongWithoutOneAsksNothing() {
        runBlocking { covers.file("al-1") }
        asked.clear()
        closed(played)
        closed(Song(id = "s2", title = "No picture"))
        assertEquals(emptyList<Pair<String, Int>>(), asked)
    }

    @Test
    fun aReadThatDidNotKeepTheSongWholeFetchesNothingAndTheSongIsNotKept() {
        closed(played, whole = false)
        assertEquals(emptyList<Pair<String, Int>>(), asked)
        assertFalse(index.isWhole("song:s1:0"))
    }

    @Test
    fun theCoverStaysWhileItsSongIsKeptAndNoLonger() = runBlocking {
        closed(played)
        covers.fileFor("al-1")!!.setLastModified(1_000)
        // Other covers, newer, over the budget: the kept song's cover outlasts the trim.
        for (other in listOf("b", "c", "d", "e")) covers.file(other)
        covers.trim()
        assertNotNull(covers.kept("al-1"))
        // The song cleared away for the kept songs' limit: an ordinary cover again.
        closed(played, whole = false)
        covers.trim(budget = 1)
        assertNull(covers.kept("al-1"))
    }

    @Test
    fun keptAgainAfterItWentIsNewAgain() {
        assertTrue(index.kept("k", played))
        assertFalse(index.kept("k", played))
        index.gone("k")
        assertTrue(index.kept("k", played))
    }
}
