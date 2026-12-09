package org.medianexus.music.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Credit
import org.medianexus.music.net.Song
import org.medianexus.music.store.ListPrefs
import org.medianexus.music.store.SongTable

/**
 * Choosing every song in the library credited to one artist (P83): own albums, EPs and singles,
 * credits on another artist's album and compilations, no duplicates, no mixing of two artists
 * who share a name, default Title A–Z order, and zero upfront [Song] allocation on large lists.
 */
class ArtistSongsTest {
    private fun snapshot(albums: List<Album>, songs: List<Song>, artists: List<Artist> = emptyList()): LibrarySnapshot {
        val builder = SongTable.Builder(distinct = true)
        for (song in songs) builder.add(song)
        return LibrarySnapshot(builder.build(), albums, artists, CopyStamp(songs.size.toLong(), "", 1L), complete = true)
    }

    @Test
    fun choosesOwnAlbumsEpsSinglesOtherAlbumsAndCompilations() {
        val albums = listOf(
            Album(id = "al-full", name = "Harbour", artist = "Juniper Vale", artistId = "ar-1"),
            Album(id = "al-ep", name = "Tide EP", artist = "Juniper Vale", artistId = "ar-1", releaseTypes = listOf("EP")),
            Album(id = "al-single", name = "Lantern", artist = "Juniper Vale", artistId = "ar-1", releaseTypes = listOf("Single")),
            Album(id = "al-other", name = "North", artist = "Rowan Reed", artistId = "ar-2"),
            Album(id = "al-comp", name = "Autumn Sampler", artist = "Various Artists", artistId = "ar-va", releaseTypes = listOf("Compilation")),
        )
        val songs = listOf(
            Song(id = "s-album", title = "Harbour Lights", album = "Harbour", albumId = "al-full", artist = "Juniper Vale", artistId = "ar-1"),
            Song(id = "s-ep", title = "Low Tide", album = "Tide EP", albumId = "al-ep", artist = "Juniper Vale", artistId = "ar-1"),
            Song(id = "s-single", title = "Lantern", album = "Lantern", albumId = "al-single", artist = "Juniper Vale", artistId = "ar-1"),
            // Guest track on Juniper's own album where the guest is the primary track artist.
            Song(id = "s-own-guest", title = "Interlude", album = "Harbour", albumId = "al-full", artist = "Rowan Reed", artistId = "ar-2"),
            // Credited on another artist's album.
            Song(
                id = "s-feat", title = "Duet North", album = "North", albumId = "al-other",
                artist = "Rowan Reed", artistId = "ar-2",
                artists = listOf(Credit("ar-2", "Rowan Reed"), Credit("ar-1", "Juniper Vale")),
            ),
            // Unrelated track on that other artist's album.
            Song(id = "s-other", title = "Solo North", album = "North", albumId = "al-other", artist = "Rowan Reed", artistId = "ar-2"),
            // Compilation track credited to Juniper Vale.
            Song(
                id = "s-comp", title = "Amber Leaf", album = "Autumn Sampler", albumId = "al-comp",
                artist = "Juniper Vale", artistId = "ar-1",
                artists = listOf(Credit("ar-1", "Juniper Vale")),
            ),
            // Unrelated compilation track.
            Song(id = "s-comp-other", title = "Winter Wind", album = "Autumn Sampler", albumId = "al-comp", artist = "Other", artistId = "ar-3"),
        )
        val snap = snapshot(albums, songs)
        val expected = listOf("s-comp", "s-feat", "s-album", "s-own-guest", "s-single", "s-ep")
        assertEquals(expected, ArtistSongs.of(snap, "ar-1").map { it.id })
        val ownAlbumIds = setOf("al-full", "al-ep", "al-single")
        assertEquals(expected, ArtistSongs.of(songs, "ar-1", ownAlbumIds).map { it.id })
    }

    @Test
    fun aSongReachableTwoWaysAppearsOnce() {
        val albums = listOf(Album(id = "al-1", name = "Harbour", artistId = "ar-1", artists = listOf(Credit("ar-1", "Juniper Vale"))))
        val song = Song(
            id = "s-1", title = "Beacon", album = "Harbour", albumId = "al-1",
            artist = "Juniper Vale", artistId = "ar-1",
            artists = listOf(Credit("ar-1", "Juniper Vale"), Credit("ar-1", "Juniper Vale")),
            albumArtists = listOf(Credit("ar-1", "Juniper Vale")),
        )
        val snap = snapshot(albums, listOf(song, song))
        assertEquals(listOf("s-1"), ArtistSongs.of(snap, "ar-1").map { it.id })
        assertEquals(listOf("s-1"), ArtistSongs.of(listOf(song, song), "ar-1", setOf("al-1")).map { it.id })
    }

    @Test
    fun anArtistWithNoSongsReturnsEmpty() {
        val snap = snapshot(
            listOf(Album(id = "al-1", name = "Harbour", artistId = "ar-1")),
            listOf(Song(id = "s-1", title = "Beacon", albumId = "al-1", artistId = "ar-1")),
        )
        assertTrue(ArtistSongs.of(snap, "ar-missing").isEmpty())
        assertTrue(ArtistSongs.of(snap, "").isEmpty())
        assertTrue(ArtistSongs.of(listOf(Song(id = "s-1", title = "Beacon", artistId = "ar-1")), "ar-missing").isEmpty())
        assertTrue(ArtistSongs.of(listOf(Song(id = "s-1", title = "Beacon", artistId = "ar-1")), "").isEmpty())
    }

    @Test
    fun twoArtistsWithTheSameNameAndDifferentIdsAreNotMixed() {
        val albums = listOf(
            Album(id = "al-a", name = "Northern Sky", artist = "Aurora", artistId = "ar-aurora-1"),
            Album(id = "al-b", name = "Southern Sea", artist = "Aurora", artistId = "ar-aurora-2"),
            Album(id = "al-comp", name = "Mix Tape", artist = "Various Artists", artistId = "ar-va"),
        )
        val songs = listOf(
            Song(id = "s-a1", title = "Dawn", album = "Northern Sky", albumId = "al-a", artist = "Aurora", artistId = "ar-aurora-1"),
            Song(id = "s-a2", title = "Frost", album = "Mix Tape", albumId = "al-comp", artist = "Aurora", artistId = "ar-va", artists = listOf(Credit("ar-aurora-1", "Aurora"))),
            Song(id = "s-b1", title = "Coral", album = "Southern Sea", albumId = "al-b", artist = "Aurora", artistId = "ar-aurora-2"),
            Song(id = "s-b2", title = "Tide", album = "Mix Tape", albumId = "al-comp", artist = "Aurora", artistId = "ar-va", artists = listOf(Credit("ar-aurora-2", "Aurora"))),
        )
        val snap = snapshot(albums, songs)
        assertEquals(listOf("s-a1", "s-a2"), ArtistSongs.of(snap, "ar-aurora-1").map { it.id })
        assertEquals(listOf("s-b1", "s-b2"), ArtistSongs.of(snap, "ar-aurora-2").map { it.id })
    }

    @Test
    fun defaultsToTitleAToZAndArrangesThousandsWithoutAllocatingSongs() {
        val key = "${Library.ARTIST_SONGS_PREFIX}ar-big"
        assertTrue(ListView.findable(key))
        assertEquals(ListView(ListView.TITLE, false), ListView.opening(key, null))
        assertEquals(ListView(ListView.TITLE, false), ListView.opening(key, ListPrefs(shuffle = true)))
        assertEquals(
            ListView(ListView.ALBUM, false),
            ListView.opening(key, ListView.remember(null, ListView(ListView.ALBUM, false), at = 10)),
        )

        val builder = SongTable.Builder(distinct = true)
        for (i in 0 until 6_000) {
            val mine = i % 2 == 0
            builder.add(
                Song(
                    id = "s-$i",
                    title = "Track ${6000 - i}",
                    album = "Album ${i % 40}",
                    albumId = if (mine) "al-mine-${i % 40}" else "al-other-${i % 40}",
                    artist = if (mine) "Prolific" else "Other",
                    artistId = if (mine) "ar-big" else "ar-other",
                    created = "2024-03-09T10:15:00Z",
                ),
            )
        }
        val table = builder.build()
        val snap = LibrarySnapshot(table, emptyList(), emptyList(), CopyStamp(6_000, "", 1L), complete = true)
        val placed = ArtistSongs.of(snap, "ar-big")
        assertEquals(3_000, placed.size)
        val shown = ListOrder.shown(placed, ListView(ListView.TITLE, false), { ListOrder.dates(key, it) { _, l -> LongArray(l.size) } })
        assertEquals(3_000, shown.order.size)
        val byDate = ListOrder.shown(placed, ListView(ListView.ADDED, true), { ListOrder.dates(key, it) { _, l -> LongArray(l.size) } })
        assertEquals(3_000, byDate.order.size)
        assertEquals("no Song objects allocated during selection or sorting", 0L, table.made)
    }
}
