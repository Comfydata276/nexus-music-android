package org.medianexus.music.ui.stats

import androidx.compose.runtime.Composable
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.ui.shell.Route

/** What a December row does when chosen, and the cover it shows: found again at the tap. */
internal class DecemberRowAction(val cover: String, val run: () -> Unit)

/** Finds a row's live action by its core target, or null: the row is then plain text. */
internal fun interface DecemberTargets {
    fun resolve(target: DecemberView.Target): DecemberRowAction?
}

/** The library as December rows are matched by ID: what is in it now. */
internal class DecemberLibrary(
    val songs: Map<String, Song> = emptyMap(),
    val artists: Map<String, Artist> = emptyMap(),
    val albums: Map<String, Album> = emptyMap(),
    val playlists: Map<String, Playlist> = emptyMap(),
)

/** Your stats' own actions for December's rows: a song plays its list from that song, as a
 *  Your stats song row does; the others open their page. [library] is read at every tap. */
internal fun decemberTargets(
    view: DecemberView,
    library: () -> DecemberLibrary,
    play: (songs: List<Song>, start: Int, context: String) -> Unit,
    open: (Route) -> Unit,
): DecemberTargets = DecemberTargets { null }

/** Headline figure columns: two at 360 dp, three at 640 dp landscape, one at 2.0x text or a
 *  narrow width; never more than there are figures. */
internal fun decemberFigureColumns(availableWidthDp: Float, fontScale: Float, count: Int): Int = 0

/** "Your December 2026": core's [DecemberView] drawn as it is. Unreachable until the route unit. */
@Composable
internal fun DecemberPage(
    view: DecemberView,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    targets: DecemberTargets,
    announce: ((String) -> Unit)? = null,
) {
}
