package org.medianexus.music.library

import org.medianexus.music.net.Song
import org.medianexus.music.store.SongTable

/**
 * Every song in the library credited to one artist, matched by artist id (never by name, so
 * two artists sharing a name are never mixed): songs on their own albums, EPs and singles,
 * and songs where they are credited on another artist's album or a compilation. No song twice.
 */
object ArtistSongs {
    /** Places in `snapshot.songs` belonging to `artistId`, ordered by title A to Z, each song
     *  id once. Reads only the table's flat columns (no [Song] objects allocated). */
    fun places(snapshot: LibrarySnapshot, artistId: String): IntArray {
        if (artistId.isEmpty()) return IntArray(0)
        val ownAlbums = snapshot.albums.asSequence()
            .filter { it.id.isNotEmpty() && (it.artistId == artistId || it.artists.any { a -> a.id == artistId }) }
            .mapTo(HashSet()) { it.id }
        val table = snapshot.songs
        val picked = ArrayList<Int>()
        val seen = HashSet<String>()
        for (i in 0 until table.size) {
            if (!matches(table, i, artistId, ownAlbums)) continue
            val id = table.id(i)
            if (id.isNotEmpty() && !seen.add(id)) continue
            picked += i
        }
        val titleKeys = HashMap<Int, String>(picked.size)
        for (i in picked) titleKeys[i] = table.title(i).lowercase()
        picked.sortWith(
            compareBy<Int> { titleKeys[it] }
                .thenBy { table.album(it).lowercase() }
                .thenBy { table.disc(it) }
                .thenBy { table.track(it) },
        )
        return picked.toIntArray()
    }

    /** Every song of `artistId` from `snapshot`, as [PlacedSongs] (no [Song] objects made up front). */
    fun of(snapshot: LibrarySnapshot, artistId: String): PlacedSongs =
        PlacedSongs.of(snapshot.songs, places(snapshot, artistId))

    /** Every song of `artistId` from a plain list (offline fallback when no library copy exists),
     *  ordered by title A to Z, each song id once. */
    fun of(songs: List<Song>, artistId: String, ownAlbums: Set<String> = emptySet()): List<Song> {
        if (artistId.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        return songs.filter { song ->
            val credited = song.artistId == artistId ||
                song.artists.any { it.id == artistId } ||
                song.albumArtists.any { it.id == artistId } ||
                (song.albumId.isNotEmpty() && song.albumId in ownAlbums)
            credited && (song.id.isEmpty() || seen.add(song.id))
        }.sortedWith(
            compareBy<Song> { it.title.lowercase() }
                .thenBy { it.album.lowercase() }
                .thenBy { it.discNumber }
                .thenBy { it.track },
        )
    }

    private fun matches(table: SongTable, i: Int, artistId: String, ownAlbums: Set<String>): Boolean =
        table.artistId(i) == artistId ||
            table.credits(i).any { it.id == artistId } ||
            table.albumArtists(i).any { it.id == artistId } ||
            (ownAlbums.isNotEmpty() && table.albumId(i) in ownAlbums)
}
