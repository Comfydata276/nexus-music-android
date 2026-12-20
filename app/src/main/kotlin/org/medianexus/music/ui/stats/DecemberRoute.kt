package org.medianexus.music.ui.stats

import androidx.compose.runtime.Composable
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.ui.shell.Route

internal const val DECEMBER_SOURCE_KEY = "december-2026"

internal fun matchStatsLibrary(
    library: LibrarySnapshot,
    playlists: Map<String, Playlist>,
    songIds: Set<String>,
    artistIds: Set<String>,
    albumIds: Set<String>,
): DecemberLibrary = DecemberLibrary()

@Composable
internal fun DecemberRoute(
    route: Route.December,
    viewOverride: DecemberView? = null,
    playlistsOverride: Map<String, Playlist>? = null,
    onPlay: ((songs: List<Song>, start: Int, context: String, source: String) -> Unit)? = null,
) {
    // Stub for tests-first commit.
}
