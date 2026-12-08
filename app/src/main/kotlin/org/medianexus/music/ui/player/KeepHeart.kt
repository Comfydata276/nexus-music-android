package org.medianexus.music.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.medianexus.music.AccountGraph
import org.medianexus.music.net.Song
import org.medianexus.music.ui.link.LocalHostLink
import org.medianexus.music.ui.link.another
import org.medianexus.music.ui.link.linkSnapshot
import org.medianexus.music.ui.link.oneHost
import org.medianexus.music.ui.shell.LocalUi

/**
 * P76 R2: tells the account which song's heart Now Playing and the mini player draw, and
 * whether the app is in front with the screen on, so that heart is read with the server at
 * core's pace (`KeepingUp`). Drawn once, under the whole app.
 */
@Composable
fun KeepHeartUp(account: AccountGraph?) {
    val keeping = account?.keepingUp ?: return
    val id = heartSong()?.id
    LaunchedEffect(keeping, id) { keeping.song.value = id }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(keeping, lifecycle) {
        lifecycle.currentStateFlow.collect { keeping.front.value = it.isAtLeast(Lifecycle.State.STARTED) }
    }
    DisposableEffect(keeping) { onDispose { keeping.front.value = false } }
}

/** The song the heart on Now Playing is for, worked out as Now Playing works it out: the
 *  followed (or steered) player's song while following, the new song by the bridge's id while
 *  it is drawn ahead of its Full, else this phone's own. Null when none, or not known yet. */
@Composable
internal fun heartSong(): Song? {
    val snapshot = linkSnapshot()
    val hostState = if (oneHost) LocalHostLink.current?.host?.collectAsStateWithLifecycle()?.value else null
    val follows = !oneHost || hostState?.another == true
    val preview = snapshot?.previewSong?.takeIf { follows }
    val remote = snapshot?.remote.takeUnless { preview != null }?.takeIf { follows }
    val local by LocalUi.current.player.song.collectAsStateWithLifecycle()
    val steered = if (oneHost) hostState?.another == true else snapshot?.steering != null
    val drawn = (if (steered) preview ?: remote?.song else local) ?: return null
    return likeTarget(drawn, steered && preview != null, snapshot?.previewEntry)
}
