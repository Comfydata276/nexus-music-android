package org.medianexus.music.nexus

import org.medianexus.music.net.Song

/**
 * C48: whether a list a peer's start named (`with.list`, by its route key) is one of this
 * account's, as the applied player contract asks before the phone installs it with the
 * queue: an album the starting song belongs to, a playlist in the account's own list of
 * playlists, or the fixed Songs and Downloads pages. Anything else is unknown (as Windows
 * checks, `remote_source_known`).
 */
internal object LinkLists {
    suspend fun known(key: String, start: Song?, knowsPlaylist: suspend (String) -> Boolean): Boolean = when {
        key == SONGS || key == DOWNLOADS -> true
        key.startsWith(ALBUM) -> key.length > ALBUM.length && start?.albumId == key.removePrefix(ALBUM)
        key.startsWith(PLAYLIST) -> key.length > PLAYLIST.length && knowsPlaylist(key.removePrefix(PLAYLIST))
        else -> false
    }

    private const val SONGS = "songs"
    private const val DOWNLOADS = "downloads"
    private const val ALBUM = "album:"
    private const val PLAYLIST = "playlist:"
}
