package org.medianexus.music.ui.player

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.playback.PlayingFrom
import org.medianexus.music.playback.Steered
import org.medianexus.music.playback.UpNext
import org.medianexus.music.ui.link.HostUi
import org.medianexus.music.ui.link.LocalHostLink
import org.medianexus.music.ui.link.another
import org.medianexus.music.ui.link.linkSnapshot
import org.medianexus.music.ui.link.oneHost
import org.medianexus.music.ui.shell.LocalUi

internal fun paintedPlayer(queue: UpNext, host: HostUi?, snapshot: PhoneLink.Snapshot?, remote: Steered?): PlayerAim {
    if (oneHost) {
        // Painted from core's summary (no Full shown): the press quotes that summary.
        if (host?.another == true) return PlayerAim.Host(host.transportDevice, remote?.handle,
            summary = snapshot?.summaryHandle?.takeIf { remote == null })
    } else if (snapshot != null && (snapshot.controlsRemote || snapshot.steering != null)) {
        return PlayerAim.Steered(snapshot.selectedRow, remote?.handle,
            summary = snapshot.summaryHandle?.takeIf { remote == null && snapshot.previewSong != null })
    }
    return PlayerAim.Here(queue)
}

/** For an action drawn outside a player, such as Add to queue on a library page. */
@Composable
internal fun paintedPlayer(): PlayerAim {
    org.medianexus.music.ui.jam.joinedJam()?.let { return PlayerAim.Jam(it.shown.jam?.song?.song) }
    val queue = LocalUi.current.player.queue.collectAsStateWithLifecycle().value
    val host = if (oneHost) LocalHostLink.current?.host?.collectAsStateWithLifecycle()?.value else null
    val snapshot = linkSnapshot()
    return paintedPlayer(queue, host, snapshot, snapshot?.remote?.takeUnless { snapshot.previewSong != null })
}

internal data class ListPlayback(val aim: PlayerAim, val from: PlayingFrom, val shuffle: Boolean)

@Composable
internal fun paintedListPlayback(): ListPlayback {
    val aim = paintedPlayer()
    val player = LocalUi.current.player
    // In a Jam no list of the person's own is what plays.
    if (aim is PlayerAim.Jam) return ListPlayback(aim, PlayingFrom(), false)
    // A remote report has a display name and song IDs, which do not identify the source list.
    return if (aim is PlayerAim.Here) {
        val from = player.from.collectAsStateWithLifecycle().value
        val list = aim.copy(source = from.source.takeIf(String::isNotEmpty), song = from.songId.takeIf(String::isNotEmpty))
        ListPlayback(list, from, player.shuffle.collectAsStateWithLifecycle().value)
    } else {
        remoteListPlayback(aim, linkSnapshot())
    }
}

/** C48: the player shown says which list it plays from (core's facts for that peer and
 *  version): that page offers Pause, the press is aimed at that list, and the page shows the
 *  host's shuffle as it is (P64 read round, ruling 4). */
internal fun remoteListPlayback(aim: PlayerAim, snapshot: PhoneLink.Snapshot?): ListPlayback {
    val list = snapshot?.remoteList ?: return ListPlayback(aim, PlayingFrom(), false)
    val remote = snapshot.remote?.takeUnless { snapshot.previewSong != null }
    val playing = snapshot.shownPlaying ?: snapshot.remotePlayWanted ?: remote?.playButtonShowsPause
        ?: (snapshot.previewSong != null && snapshot.previewPlaying)
    val aimed = when (aim) {
        is PlayerAim.Host -> aim.copy(list = list)
        is PlayerAim.Steered -> aim.copy(list = list)
        is PlayerAim.Here, is PlayerAim.Jam -> aim
    }
    // The host's shuffle is its Full's, for the version painted (none while only core's
    // summary is painted ahead of it).
    // The row the page marks is the song the mini player shows (MARK-P).
    val shown = (snapshot.previewSong ?: remote?.song)?.id.orEmpty()
    return ListPlayback(aimed, PlayingFrom(source = list, songId = snapshot.remoteSong ?: list, paused = !playing, hostSong = shown), remote?.shuffle == true)
}
