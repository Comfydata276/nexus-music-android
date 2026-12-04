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
        if (host?.another == true) return PlayerAim.Host(host.transportDevice, remote?.handle)
    } else if (snapshot != null && (snapshot.controlsRemote || snapshot.steering != null)) {
        return PlayerAim.Steered(snapshot.selectedRow, remote?.handle)
    }
    return PlayerAim.Here(queue)
}

/** For an action drawn outside a player, such as Add to queue on a library page. */
@Composable
internal fun paintedPlayer(): PlayerAim {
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
    // A remote report has a display name and song IDs, which do not identify the source list.
    return if (aim is PlayerAim.Here) {
        val from = player.from.collectAsStateWithLifecycle().value
        val list = aim.copy(source = from.source.takeIf(String::isNotEmpty), song = from.songId.takeIf(String::isNotEmpty))
        ListPlayback(list, from, player.shuffle.collectAsStateWithLifecycle().value)
    } else {
        ListPlayback(aim, PlayingFrom(), false)
    }
}
