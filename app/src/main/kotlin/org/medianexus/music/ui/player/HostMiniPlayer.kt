package org.medianexus.music.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.abs
import kotlinx.coroutines.launch
import org.medianexus.music.R
import org.medianexus.music.ui.link.DevicesButton
import org.medianexus.music.ui.link.HostDevicesSheet
import org.medianexus.music.ui.link.HostUi
import org.medianexus.music.ui.link.LocalHostLink
import org.medianexus.music.ui.link.MiniHostLine
import org.medianexus.music.ui.link.another
import org.medianexus.music.ui.link.linkSnapshot
import org.medianexus.music.ui.link.others
import org.medianexus.music.ui.parts.Cover
import org.medianexus.music.ui.parts.CoverShape
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.theme.Theme

/**
 * The mini player in one-host mode (design D2 3.1): while another device is the host it
 * shows that host's song, with the host's name as line two in the accent; the devices icon
 * opens the list whenever another device is connected. No "Connect" row when nothing plays.
 */
@Composable
internal fun HostMiniPlayer(modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val player = ui.player
    val link = LocalHostLink.current
    val host = link?.host?.collectAsStateWithLifecycle()?.value
    val follows = host?.another == true
    val snapshot = linkSnapshot()
    val preview = snapshot?.previewSong?.takeIf { follows }
    val remote = snapshot?.remote?.takeIf { follows && preview == null }
    val awaitingFull = follows && snapshot?.awaitingFull == true
    val song by player.song.collectAsStateWithLifecycle()
    val now = if (follows) preview ?: remote?.song else song
    var openDevices by rememberSaveable { mutableStateOf(false) }
    if (openDevices && link != null) HostDevicesSheet(link, org.medianexus.music.ui.link.signedInAs(), org.medianexus.music.ui.jam.joinAJam()) { openDevices = false }
    if (now == null && !awaitingFull && host?.reconnecting != true) return

    val ownPlaying by player.playing.collectAsStateWithLifecycle()
    val ownQueue by player.queue.collectAsStateWithLifecycle()
    // Following: the bridge's one decision for the painted entry (rule C, second closing round).
    val playing = when {
        !follows -> ownPlaying
        else -> snapshot?.shownPlaying ?: if (preview != null) snapshot.previewPlaying else remote?.playButtonShowsPause == true
    }
    val liked by player.liked.collectAsStateWithLifecycle()
    val buffering by player.buffering.collectAsStateWithLifecycle()
    val reported by player.error.collectAsStateWithLifecycle()
    val blocked by ui.graph.localAccess.blocked.collectAsStateWithLifecycle()
    val refusal by ui.graph.refusals.last.collectAsStateWithLifecycle()
    val error = if (reported != null && blocked) stringResource(R.string.local_network_short) else reported ?: refusal?.words
    val position = player.position.collectAsStateWithLifecycle()
    val duration = player.duration.collectAsStateWithLifecycle()
    val res = androidx.compose.ui.platform.LocalResources.current
    val local = !follows
    // Following: the followed player's (the last the bridge gave if a frame has none), never this
    // phone's own; a new song waiting for its Full at 0:00 (P74 second closing round).
    val lastFollowed = remember { ShownClock() }
    val followed = lastFollowed.read(remote, following = true, 0, 0).takeUnless { preview != null } ?: Clock(0, 0, 0)
    val aim = paintedPlayer(ownQueue, host, snapshot, remote)
    // Each press (button, swipe, accessibility action) is aimed at what was painted when its
    // finger went down, or at that moment for an accessibility action (rule A).
    val pressed = rememberPaintedAt(aim)
    MiniPlayerFace(
        cover = now?.coverArt.orEmpty(),
        title = now?.title.orEmpty(),
        artist = now?.artistLabel.orEmpty(),
        host = host,
        status = if (follows) null else error ?: if (buffering) stringResource(R.string.buffering) else null,
        statusIsError = !follows && error != null,
        liked = liked.takeIf { now != null && !follows && !now.isStation },
        onLike = {
            now?.let(player::toggleLike)
            ui.toast(res.getString(if (liked) R.string.removed_from_liked else R.string.added_to_liked))
        },
        // Pressable while an earlier press waits (C50: presses in a row are core's to chain).
        playing = playing,
        playEnabled = true,
        onPlayPause = { player.playPause(pressed.forPress(), wasPlaying = playing) },
        onDevices = { openDevices = true }.takeIf { link != null && host?.others == true },
        position = if (local) position else rememberUpdatedState(followed.positionMs),
        duration = if (local) duration else rememberUpdatedState(followed.durationMs),
        onOpen = { ui.nowPlaying = true },
        onNext = { player.next(pressed.forPress()) },
        onPrevious = { player.previous(pressed.forPress()) },
        modifier = modifier.aimAtFingerDown(pressed),
    )
}

/**
 * What the one-host mini player draws, from plain values: the screens' fixtures use it as it
 * is. `host` null or not another device: line two is the status or the artist, as today.
 */
@Composable
fun MiniPlayerFace(
    cover: String,
    title: String,
    artist: String,
    host: HostUi?,
    status: String?,
    statusIsError: Boolean,
    liked: Boolean?,
    onLike: () -> Unit,
    playing: Boolean,
    playEnabled: Boolean,
    onPlayPause: () -> Unit,
    onDevices: (() -> Unit)?,
    position: State<Long>,
    duration: State<Long>,
    onOpen: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    modifier: Modifier = Modifier,
    /** For the screens' tests: the host line's name and words as laid out. */
    hostTextLaidOut: (name: Boolean, androidx.compose.ui.text.TextLayoutResult) -> Unit = { _, _ -> },
    /** Play is drawn greyed and still pressed (in a Jam, which says why it does nothing). */
    dimmed: Boolean = false,
    /** How strongly what plays is drawn: less where it is only the last that was known. */
    faded: Float = 1f,
    /** A picture that is not the server's, in the cover's place (a Jam's). */
    picture: (@Composable (Modifier) -> Unit)? = null,
) {
    val colors = Theme.colors
    val follows = host?.another == true
    val held = host?.dim == true
    val reconnecting = host?.reconnecting == true
    val trouble = host?.trouble
    val scope = rememberCoroutineScope()
    val slide = remember { Animatable(0f) }
    val openLabel = stringResource(R.string.open_now_playing)
    val nextLabel = stringResource(R.string.next)
    val previousLabel = stringResource(R.string.previous)
    val shape = RoundedCornerShape(Theme.dimens.radius)
    val gestureButtons by rememberUpdatedState(Triple(onOpen, onNext, onPrevious))
    Box(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            // Taller only when the host's words need a line of their own (ruling 5).
            .heightIn(min = Theme.dimens.miniPlayer)
            .clip(shape)
            .background(colors.overlay)
            .progressLine(position, duration, colors.text, colors.track)
            .pointerInput(held, reconnecting) {
                var dx = 0f
                var dy = 0f
                var pressed = gestureButtons
                detectDragGestures(
                    onDragStart = {
                        dx = 0f
                        dy = 0f
                        pressed = gestureButtons
                    },
                    onDragEnd = {
                        val wide = size.width * 0.25f
                        when {
                            dy < -48.dp.toPx() && abs(dy) > abs(dx) -> pressed.first()
                            held && !reconnecting -> Unit
                            dx < -wide -> pressed.second()
                            dx > wide -> pressed.third()
                        }
                        scope.launch { slide.animateTo(0f, tween(180)) }
                    },
                    onDragCancel = { scope.launch { slide.animateTo(0f, tween(180)) } },
                ) { change, drag ->
                    change.consume()
                    dx += drag.x
                    dy += drag.y
                    if (!held && abs(dx) > abs(dy)) scope.launch { slide.snapTo(dx * 0.6f) }
                }
            }
            .clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) {
                onClick(openLabel) { onOpen(); true }
                if (!held || reconnecting) customActions = listOf(
                    CustomAccessibilityAction(nextLabel) { onNext(); true },
                    CustomAccessibilityAction(previousLabel) { onPrevious(); true },
                )
            },
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = Theme.dimens.miniPlayer).graphicsLayer { translationX = slide.value }.padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val at = Modifier.size(44.dp)
            if (picture != null) picture(at.alpha(faded)) else Cover(cover, at, CoverShape.ROW)
            Column(Modifier.weight(1f).alpha(faded), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // With the host's name on line two, the artist joins the title (as in 3.1).
                val first = when {
                    title.isEmpty() && reconnecting -> host?.hostName?.takeIf(String::isNotEmpty)
                        ?: stringResource(R.string.host_reconnecting)
                    title.isEmpty() -> stringResource(R.string.nothing_playing)
                    follows && artist.isNotEmpty() -> stringResource(R.string.host_song_by, title, artist)
                    else -> title
                }
                BasicText(first, style = Theme.type.rowTitle.copy(color = colors.text, fontSize = Theme.type.cardTitle.fontSize), maxLines = 1, overflow = TextOverflow.Ellipsis)
                when {
                    host?.reconnecting == true -> MiniHostLine(host)
                    trouble != null -> BasicText(trouble.words, style = Theme.type.rowDetail.copy(color = colors.warm), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    follows -> MiniHostLine(host, nameLaidOut = { hostTextLaidOut(true, it) }, wordsLaidOut = { hostTextLaidOut(false, it) })
                    else -> BasicText(
                        status ?: artist,
                        style = Theme.type.rowDetail.copy(color = if (statusIsError) colors.warm else colors.muted),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onDevices != null) DevicesButton(host, onDevices)
            if (liked != null) IconButton(
                if (liked) R.drawable.ic_heart_fill else R.drawable.ic_heart,
                stringResource(if (liked) R.string.remove_from_liked else R.string.add_to_liked),
                onLike,
                tint = if (liked) colors.warm else colors.muted,
            )
            IconButton(
                if (playing) R.drawable.ic_pause_fill else R.drawable.ic_play_fill,
                stringResource(if (playing) R.string.pause else R.string.play),
                onPlayPause,
                tint = colors.text,
                iconSize = 24.dp,
                enabled = reconnecting || playEnabled && !held,
                dimmed = held || dimmed,
            )
        }
    }
}
