package org.medianexus.music.nexus

import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.net.Song
import org.medianexus.music.store.PageCache
import org.medianexus.music.store.PageSpec

/** C48 (P64 Part A): a list a peer's start names is installed only if it is this account's. */
class LinkListsTest {
    private val start = Song(id = "s1", title = "First Light", albumId = "al-ours")
    private val playlists = setOf("pl-ours")
    private fun known(key: String, song: Song? = start) = runBlocking { LinkLists.known(key, song) { it in playlists } }

    @Test
    fun theStartingSongsAlbumAndTheAccountsOwnPlaylistsAreKnown() {
        assertTrue(known("album:al-ours"))
        assertTrue(known("playlist:pl-ours"))
        assertTrue(known("songs"))
        assertTrue(known("downloads"))
    }

    @get:Rule val folder = TemporaryFolder()

    /**
     * P64 audit, MUST 5: the optional list never holds up a start. The playlist check reads
     * only the account's list of playlists held in memory: with the page cache's disk held
     * (a large cache being cleared), it answers at once, from memory when the list is held
     * and "unknown" when it is not, where reading the kept copy would wait for the disk.
     */
    @Test
    fun aNamedPlaylistNeverWaitsForThePageCachesDisk() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val spec = PageSpec("playlists", ListSerializer(String.serializer())) { listOf("pl-ours") }
        val warm = PageCache(folder.root, scope, Dispatchers.IO, clock = { 0L })
        warm.fresh(spec)
        // The same files, nothing yet in memory (the app started again, or the page let go of).
        val cold = PageCache(folder.root, scope, Dispatchers.IO, clock = { 0L })
        val field = PageCache::class.java.getDeclaredField("diskAccess").apply { isAccessible = true }
        val release = CountDownLatch(1)
        val held = CountDownLatch(2)
        val holders = listOf(warm, cold).map { cache ->
            Thread {
                val lock = field.get(cache) as ReentrantReadWriteLock
                lock.writeLock().lock()
                held.countDown()
                release.await()
                lock.writeLock().unlock()
            }.apply { start() }
        }
        try {
            held.await()
            val kept = async(Dispatchers.IO) { cold.kept(spec) }
            delay(300)
            assertFalse("the kept copy waits for the disk", kept.isCompleted)
            withTimeout(1_000) {
                assertTrue(LinkLists.known("playlist:pl-ours", null) { id -> warm.held(spec)?.contains(id) == true })
                assertFalse(LinkLists.known("playlist:pl-ours", null) { id -> cold.held(spec)?.contains(id) == true })
            }
            release.countDown()
            kept.await()
        } finally {
            release.countDown()
            holders.forEach { it.join() }
            scope.cancel()
        }
    }

    @Test
    fun anotherAlbumAPlaylistThisAccountHasNotAndAnythingElseAreNot() {
        assertFalse(known("album:al-theirs"))
        assertFalse(known("album:al-ours", null))
        assertFalse(known("playlist:pl-theirs"))
        assertFalse(known("album:"))
        assertFalse(known(""))
    }

    /** PIN-L (core MARK-L): Liked songs is always this account's; an artist's "All songs" is
     *  known when the starting song is credited to that artist (its artist, a credit, or the
     *  album artist), as Windows' `remote_source_known` has it. */
    @Test
    fun likedSongsAndAnArtistsSongsTheStartIsCreditedToAreKnown() {
        assertTrue(known("liked"))
        val credited = Song(id = "s2", artistId = "ar-main",
            artists = listOf(org.medianexus.music.net.Credit(id = "ar-guest", name = "Guest")),
            albumArtists = listOf(org.medianexus.music.net.Credit(id = "ar-album", name = "Album")))
        for (id in listOf("ar-main", "ar-guest", "ar-album")) assertTrue(id, known("artist-songs:$id", credited))
        assertFalse(known("artist-songs:ar-other", credited))
        assertFalse(known("artist-songs:", credited))
        assertFalse(known("artist-songs:ar-main", null))
    }

    /** PIN-L (core MARK 2): a take names the host's list; its starting song is the queue's
     *  entry at its beginning, as the bridge hands it (`ready.queue`: entries, begin). */
    @Test
    fun aTakesStartingSongIsTheEntryItBeginsAt() {
        val ready = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"queue": [[["s1", false], ["s2", false], ["s3", true]], 1]}""")
        org.junit.Assert.assertEquals("s2", LinkLists.takenStart(ready))
        org.junit.Assert.assertNull(LinkLists.takenStart(kotlinx.serialization.json.Json.parseToJsonElement("{}")))
        org.junit.Assert.assertNull(LinkLists.takenStart(null))
    }
}
