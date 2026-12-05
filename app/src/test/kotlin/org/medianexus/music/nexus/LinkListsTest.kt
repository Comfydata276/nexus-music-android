package org.medianexus.music.nexus

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.Song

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

    @Test
    fun anotherAlbumAPlaylistThisAccountHasNotAndAnythingElseAreNot() {
        assertFalse(known("album:al-theirs"))
        assertFalse(known("album:al-ours", null))
        assertFalse(known("playlist:pl-theirs"))
        assertFalse(known("album:"))
        assertFalse(known("liked"))
        assertFalse(known(""))
    }
}
