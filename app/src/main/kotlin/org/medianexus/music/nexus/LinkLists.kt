package org.medianexus.music.nexus

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.medianexus.music.net.Song

/**
 * C48: whether a list a peer's start named (`with.list`, by its route key) is one of this
 * account's, as the applied player contract asks before the phone installs it with the
 * queue: an album the starting song belongs to, a playlist in the account's own list of
 * playlists, the fixed Songs, Downloads and Liked songs pages, or an artist's "All songs"
 * the starting song is credited to (its artist, a credit, or the album artist). Anything
 * else is unknown (as Windows checks, `remote_source_known`).
 */
internal object LinkLists {
    fun known(key: String, start: Song?, knowsPlaylist: (String) -> Boolean): Boolean = when {
        key == SONGS || key == DOWNLOADS || key == LIKED -> true
        key.startsWith(ARTIST_SONGS) -> key.removePrefix(ARTIST_SONGS).let { id -> id.isNotEmpty() && start != null &&
            (start.artistId == id || start.artists.any { it.id == id } || start.albumArtists.any { it.id == id }) }
        key.startsWith(ALBUM) -> key.length > ALBUM.length && start?.albumId == key.removePrefix(ALBUM)
        key.startsWith(PLAYLIST) -> key.length > PLAYLIST.length && knowsPlaylist(key.removePrefix(PLAYLIST))
        else -> false
    }

    /** MARK 2: the song a take's queue begins at (`ready.queue`: entries of id and queued, then
     *  the beginning), for the check above. */
    fun takenStart(ready: JsonElement?): String? = ((ready as? JsonObject)?.get("queue") as? JsonArray)?.let { queue ->
        ((queue.getOrNull(0) as? JsonArray)?.getOrNull((queue.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: -1) as? JsonArray)
            ?.firstOrNull()?.let { (it as? JsonPrimitive)?.content }
    }

    private const val SONGS = "songs"
    private const val DOWNLOADS = "downloads"
    private const val ALBUM = "album:"
    private const val PLAYLIST = "playlist:"
    private const val LIKED = "liked"
    private const val ARTIST_SONGS = "artist-songs:"
}
