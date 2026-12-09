package org.medianexus.music.ui.player

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import org.medianexus.music.R
import org.medianexus.music.playback.Repeat
import org.medianexus.music.playback.Steered
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.ui.link.ConnectSheet
import org.medianexus.music.ui.link.SteeringLine
import org.medianexus.music.ui.link.canConnect
import org.medianexus.music.ui.link.linkSnapshot
import org.medianexus.music.ui.link.HostDevicesSheet
import org.medianexus.music.ui.link.HostTroubleLine
import org.medianexus.music.ui.link.HostUi
import org.medianexus.music.ui.link.LocalHostLink
import org.medianexus.music.ui.link.PlayerDeviceLine
import org.medianexus.music.ui.link.another
import org.medianexus.music.ui.link.oneHost
import org.medianexus.music.ui.parts.Cover
import org.medianexus.music.ui.parts.Icon
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.Slider
import org.medianexus.music.ui.parts.clock
import org.medianexus.music.ui.shell.LocalNetworkBar
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.theme.Theme

/**
 * Now Playing, over everything: the cover large with a soft shadow, the song in the display
 * face, its artist (which opens the artist), the format line as Windows shows it, the seek
 * bar, and shuffle / previous / play / next / repeat, then like and the queue. Swipe down or
 * go back to close it; back is predictive, the page following the finger.
 */
@Composable
fun NowPlaying(onClose: () -> Unit) {
    val ui = LocalUi.current
    val player = ui.player
    val snapshot = linkSnapshot()
    // One-host mode: the host's player is shown while another device is the host.
    val hostLink = if (oneHost) LocalHostLink.current else null
    val hostState = hostLink?.host?.collectAsStateWithLifecycle()?.value
    val follows = !oneHost || hostState?.another == true
    val preview = snapshot?.previewSong?.takeIf { follows }
    val remote = snapshot?.remote.takeUnless { preview != null }?.takeIf { follows }
    val host = hostState?.copy(transportView = remote?.handle)
    val awaitingFull = follows && snapshot?.awaitingFull == true
    // P74 R10: a summary of another song waiting for its Full, with a Full of the song before it
    // known: the new song's title and artist; everything else keeps its place, with the last
    // known look, and takes no press (`lastFull` is that older Full, for the look only).
    val lastFull = snapshot?.remote?.takeIf { follows }
    val previewing = awaitingFull && preview != null && lastFull != null
    val localSong by player.song.collectAsStateWithLifecycle()
    val localQueue by player.queue.collectAsStateWithLifecycle()
    val aim = paintedPlayer(localQueue, host, snapshot, remote)
    val steered = if (oneHost) host?.another == true else snapshot?.steering != null
    val song = if (steered) preview ?: remote?.song else localSong
    val queue = remote?.queue ?: lastFull?.queue?.takeIf { previewing } ?: localQueue.takeIf { !steered } ?: org.medianexus.music.playback.UpNext()
    val connect = !oneHost && canConnect()
    var connectOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (!oneHost) LaunchedEffect(connect) {
        if (!connect) connectOpen = false
    }
    if (connectOpen && connect) ConnectSheet { connectOpen = false }
    if (connectOpen && hostLink != null) HostDevicesSheet(hostLink, org.medianexus.music.ui.link.signedInAs()) { connectOpen = false }
    val colors = Theme.colors
    val scope = rememberCoroutineScope()
    val drag = remember { Animatable(0f) }
    var backProgress by remember { mutableFloatStateOf(0f) }

    // Only while it's open: while it slides away a second Back is for the page underneath.
    // (A second Back can arrive before the screen has been redrawn without this handler; it
    // is passed on to the page from here.)
    val activity = androidx.activity.compose.LocalActivity.current
    var closing by remember { mutableStateOf(false) }
    // The lyrics in the cover's place (Windows' lyrics button), until turned off again.
    var lyrics by LyricsChoice::shown
    PredictiveBackHandler(enabled = ui.nowPlaying && !ui.queueOpen) { progress ->
        try {
            progress.collect { backProgress = it.progress }
            if (closing) {
                if (ui.navigator.canGoBack) ui.navigator.backPressed() else activity?.finish()
            } else {
                closing = true
                onClose()
            }
        } catch (e: CancellationException) {
            backProgress = 0f
            throw e
        }
    }

    val accent = colors.accent
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationY = drag.value + backProgress * 160.dp.toPx()
                val shrink = 1f - backProgress * 0.08f
                scaleX = shrink
                scaleY = shrink
            }
            .background(colors.base)
            .drawBehind {
                // A wash of the accent behind the cover, as the sign-in screen has.
                drawRect(Brush.radialGradient(listOf(accent.copy(alpha = 0.22f), accent.copy(alpha = 0f)), center = Offset(size.width / 2, size.height * 0.25f), radius = size.width * 0.9f))
            }
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (drag.value > 120.dp.toPx()) onClose() else scope.launch { drag.animateTo(0f, tween(200)) }
                    },
                    onDragCancel = { scope.launch { drag.animateTo(0f, tween(200)) } },
                ) { change, amount ->
                    change.consume()
                    scope.launch { drag.snapTo((drag.value + amount).coerceAtLeast(0f)) }
                }
            }
            // Nothing pressed here reaches the page underneath. A plain catch of taps, not a
            // click: a click would be offered to screen readers as something to do, and would
            // gather everything on the screen (the seek bar's own actions too) into one.
            .pointerInput(Unit) { detectTapGestures { } }
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        val now = song
        val from by player.from.collectAsStateWithLifecycle()
        // "Playing from" names the album when the queue came from it: then it is the link.
        val fromAlbum = now != null && now.albumId.isNotEmpty() && from.source == "album:${now.albumId}"
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(R.drawable.ic_chevron_down, stringResource(R.string.close_now_playing), onClose, tint = colors.text, iconSize = 26.dp)
                val album = now?.takeIf { fromAlbum }
                val link = if (album != null) {
                    Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.go_to_album)) {
                        ui.open(Route.Album(album.albumId, album.album, album.artistLabel, album.coverArt))
                    }
                } else {
                    Modifier
                }
                Column(Modifier.weight(1f).heightIn(min = Theme.dimens.touch).then(link), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    if (queue.context.isNotEmpty()) {
                        BasicText(stringResource(R.string.playing_from), style = Theme.type.caption.copy(color = colors.muted), maxLines = 1)
                        BasicText(queue.context, style = Theme.type.label.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (connect) {
                    IconButton(R.drawable.ic_monitor_speaker, stringResource(R.string.link_connect), { ui.waitingForServer(); connectOpen = true }, tint = colors.text)
                }
                // Offline, the same pill as every page's title bar.
                org.medianexus.music.ui.parts.LocalTitlePill.current()
                // On its side the queue button sits up here, where it is always in sight.
                val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
                if (now != null && window.width > window.height) {
                    IconButton(R.drawable.ic_list_music, stringResource(R.string.queue), { ui.queueOpen = true }, tint = colors.text)
                }
                if (now != null && !awaitingFull) {
                    IconButton(R.drawable.ic_ellipsis, stringResource(R.string.more_options_for, now.title), { ui.menu = ui.playerSongMenu(now, aim) }, tint = colors.text)
                } else {
                    Spacer(Modifier.width(Theme.dimens.touch))
                }
            }
            // The same word as every page has, when the home network is out of bounds.
            LocalNetworkBar(ui.graph)
            if (!oneHost) SteeringLine(snapshot) { ui.waitingForServer(); connectOpen = true }
            if (now == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (awaitingFull || host?.reconnecting == true) {
                        Column(Modifier.width(360.dp).padding(horizontal = 24.dp)) {
                            TransportControls(
                                playing = false, shuffle = false, repeat = Repeat.OFF, canPrevious = true,
                                modesEnabled = false, host = host, aim = aim,
                            )
                            if (host?.reconnecting == true) PlayerDeviceLine(host, onOpen = { connectOpen = true })
                            else host?.trouble?.let { HostTroubleLine(it, hostLink::takeOffer) }
                        }
                    } else {
                        BasicText(stringResource(R.string.nothing_playing), style = Theme.type.section.copy(color = colors.muted))
                    }
                }
                return@Column
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth
                val tall = maxHeight
                if (wide > tall) {
                    // Turned on its side: the cover beside the controls, which scroll if large
                    // type makes them taller than a short screen.
                    Row(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                        val side = (tall - 16.dp).coerceAtMost(wide * 0.45f)
                        if (lyrics && previewing) Box(Modifier.size(side)) else if (lyrics && !awaitingFull) LyricsPanel(now, Modifier.size(side), aim, remote) else Art(now.coverArt, side)
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { Controls(now, remote, awaitingFull, aim = aim, lastFull = lastFull.takeIf { previewing }, previewDrawn = steered && preview != null, showAlbum = !fromAlbum, queueButton = false, lyrics = lyrics, onLyrics = { lyrics = !lyrics }, host = host, onDevices = { if (host?.reconnecting != true) ui.waitingForServer(); connectOpen = true }, onTakeOffer = { hostLink?.takeOffer(it) }) }
                    }
                } else {
                    // The cover takes what the controls leave; if large type leaves it too
                    // little, the whole screen scrolls instead of pushing the controls off.
                    val side = (wide - 48.dp).coerceAtMost(tall - 360.dp).coerceAtLeast(140.dp)
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = tall).padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Spacer(Modifier.height(8.dp))
                        if (lyrics && previewing) Box(Modifier.fillMaxWidth().height(side)) else if (lyrics && !awaitingFull) LyricsPanel(now, Modifier.fillMaxWidth().height(side), aim, remote) else Art(now.coverArt, side)
                        Column(Modifier.padding(top = 16.dp, bottom = 8.dp)) { Controls(now, remote, awaitingFull, aim = aim, lastFull = lastFull.takeIf { previewing }, previewDrawn = steered && preview != null, showAlbum = !fromAlbum, lyrics = lyrics, onLyrics = { lyrics = !lyrics }, host = host, onDevices = { if (host?.reconnecting != true) ui.waitingForServer(); connectOpen = true }, onTakeOffer = { hostLink?.takeOffer(it) }) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Art(cover: String, side: Dp) {
    val shape = RoundedCornerShape(Theme.dimens.radius)
    Box(Modifier.size(side).shadow(32.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)) {
        // The larger copy, fetched for this screen only; the usual one shows until it's here.
        Cover(cover, Modifier.fillMaxSize(), large = true, placeholder = R.drawable.ic_disc_3)
    }
}

@Composable
private fun ColumnScope.Controls(
    now: org.medianexus.music.net.Song, remote: Steered?, awaitingFull: Boolean, aim: PlayerAim, showAlbum: Boolean,
    /** P74 R10: the Full of the song before, while a summary of another song waits for its own. */
    lastFull: Steered? = null,
    /** The song drawn is a followed player's new song ahead of its Full (its id is the bridge's
     *  `previewEntry`, not the song's own field). */
    previewDrawn: Boolean = false,
    queueButton: Boolean = true, lyrics: Boolean = false, onLyrics: () -> Unit = {},
    host: HostUi? = null, onDevices: () -> Unit = {}, onTakeOffer: (String) -> Unit = {},
) {
    val ui = LocalUi.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val player = ui.player
    val snapshot = linkSnapshot()
    val colors = Theme.colors
    val likedSongs by player.likedSongs.collectAsStateWithLifecycle()
    val localPlaying by player.playing.collectAsStateWithLifecycle()
    // Another player: the bridge's one decision for the painted entry (rule C, second closing round).
    val playing = when {
        aim is PlayerAim.Here -> localPlaying
        else -> snapshot?.shownPlaying ?: if (remote != null) remote.playButtonShowsPause
            else snapshot?.previewSong != null && snapshot.previewPlaying
    }
    val buffering by player.buffering.collectAsStateWithLifecycle()
    val reported by player.error.collectAsStateWithLifecycle()
    // The service words it for the car ("When it's safe, open Nexus Music…"); on the phone
    // itself, it's said plainly.
    val blocked by ui.graph.localAccess.blocked.collectAsStateWithLifecycle()
    // What the server itself said when it refused something the car asked for: shown here,
    // where the phone shows a playback error, and nowhere outside the app (see Refusals).
    val refusal by ui.graph.refusals.last.collectAsStateWithLifecycle()
    val error = if (reported != null && blocked) stringResource(R.string.local_network_short) else reported ?: refusal?.words
    val format by player.format.collectAsStateWithLifecycle()
    val localShuffle by player.shuffle.collectAsStateWithLifecycle()
    // (P74 R10: with no Full of the new song yet, the last known look.)
    val modes = remote ?: lastFull
    val shuffle = if (aim is PlayerAim.Here) localShuffle else modes?.shuffle == true
    val localRepeat by player.repeat.collectAsStateWithLifecycle()
    val repeat = if (aim is PlayerAim.Here) localRepeat else modes?.repeat ?: Repeat.OFF
    // P74 R9: in the window before the followed player's next Full (or, R10, before the new
    // song's Full), the seek bar and the modes keep their place and look and take no press.
    val previewing = lastFull != null
    val takesPress = remote?.window != true && !previewing
    val canPrevious by player.canPrevious.collectAsStateWithLifecycle()
    // P79-2: the song a like is for, the one shown (X18 fault 4: the heart was this phone's own
    // player's while following).
    val likes = likeTarget(now, previewDrawn, snapshot?.previewEntry)
    val liked = likes != null && likes.id in likedSongs
    // (Taken as the finger goes down: the song can change in the tap itself, when the PC's answer
    // to a Next just pressed lands before the finger lifts; the person saw the one before.)
    val likePress = remember { TakenAtPress<Pair<org.medianexus.music.net.Song?, Boolean>>() }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                now.title,
                Modifier.semantics { heading() },
                style = Theme.type.title.copy(color = colors.text, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // The artist and (unless "Playing from" above already is) the album, each a link
            // to its page as on Windows, with a full-size place to tap.
            val artistLink = if (now.artistId.isNotEmpty()) {
                Modifier.clickable(role = Role.Button) { ui.open(Route.Artist(now.artistId, now.artist)) }
            } else {
                Modifier
            }
            Box(artistLink.heightIn(min = Theme.dimens.touch), contentAlignment = Alignment.CenterStart) {
                BasicText(now.artistLabel, style = Theme.type.body.copy(color = colors.muted, fontSize = 16.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (showAlbum && (now.album.isNotEmpty() || previewing && lastFull?.song?.album?.isNotEmpty() == true)) {
                val albumLink = if (now.albumId.isNotEmpty()) {
                    Modifier.clickable(role = Role.Button) { ui.open(Route.Album(now.albumId, now.album, now.artistLabel, now.coverArt)) }
                } else {
                    Modifier
                }
                Box(albumLink.heightIn(min = Theme.dimens.touch), contentAlignment = Alignment.CenterStart) {
                    BasicText(now.album, style = Theme.type.body.copy(color = colors.muted, fontSize = 15.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        // P76 F3: a radio station has no heart (as in its menu and the mini player): it can't
        // be liked, and a heart there would only pretend.
        if (!now.isStation) IconButton(
            if (liked) R.drawable.ic_heart_fill else R.drawable.ic_heart,
            stringResource(if (liked) R.string.remove_from_liked else R.string.add_to_liked),
            {
                val (song, wasLiked) = likePress.take(likes to liked, android.os.SystemClock.uptimeMillis())
                // As on Windows, a like says so.
                if (song == null) {
                    ui.toast(res.getString(R.string.like_not_known_yet))
                } else {
                    // (What the heart showed under the finger is what the press changes.)
                    player.setLike(song, !wasLiked)
                    ui.toast(res.getString(if (wasLiked) R.string.removed_from_liked else R.string.added_to_liked))
                }
            },
            tint = if (liked) colors.warm else colors.muted,
            iconSize = 26.dp,
            // (P76 R1: it always takes a press, for the song drawn under the finger, or says
            // in words that that song is not known yet; never a press dropped unsaid.)
            onPressStart = { likePress.down(likes to liked, android.os.SystemClock.uptimeMillis()) },
        )
    }
    // What the player is waiting on, in words, where the format line goes; else the format.
    // C48 (one-host): the host's sound words, here where there is a whole line for them; the
    // device line below keeps the host's name.
    val hostWords = host?.takeIf { it.another && !it.reconnecting }?.sound?.ifEmpty { null }
    // C50: core's waiting cue is one of these words; it keeps to one line, so nothing moves.
    val cue = if (oneHost) host?.cue == true else snapshot?.shownWords?.isNotEmpty() == true
    val waiting = when {
        oneHost && hostWords != null -> hostWords
        // C48 (steer): the steered player's sound words.
        remote != null || awaitingFull -> snapshot?.remoteWords?.takeIf { !oneHost }
        error != null -> error
        buffering -> stringResource(R.string.buffering)
        else -> null
    }
    // P70 closing round, ruling 3: while core's cue shows (one line), the line keeps the room the
    // words before it took, so a two-line line stays two lines high and nothing below it moves.
    val holdsRoom = cue && waiting != null
    var wordsHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val wordsStyle = Theme.type.label.copy(
        color = when {
            error != null -> colors.warm
            waiting != null -> colors.muted
            format.lossless -> colors.accentBright
            else -> colors.muted
        },
    )
    // P74: with nothing to say the line still takes one whole line of words (an empty line is a
    // pixel shorter), so words coming (core's cue, a player's sound) move nothing below it.
    val measurer = rememberTextMeasurer()
    val oneLine = remember(wordsStyle, density) { measurer.measure("Ag", wordsStyle).size.height }
    BasicText(
        waiting ?: if (remote == null && !awaitingFull) format.text else "",
        Modifier.fillMaxWidth().padding(top = 4.dp)
            .heightIn(min = with(density) { (if (holdsRoom) maxOf(wordsHeight, oneLine) else oneLine).toDp() })
            .onSizeChanged { if (!holdsRoom) wordsHeight = it.height }
            .semantics { liveRegion = LiveRegionMode.Polite },
        style = wordsStyle,
        maxLines = if (holdsRoom) 1 else 2,
        overflow = TextOverflow.Ellipsis,
    )
    val held = host?.dim == true
    // (P74 third round, T2: a newer seek in that window waits in the bridge while one let go here
    // still holds, so the bar takes it; a drag under way when the window opens is not dropped.)
    val seekTakesPress = takesPress || !previewing && remote?.seekWaits == true
    if (!awaitingFull || previewing) SeekBar(remote, aim, held, takesPress = seekTakesPress, atStart = previewing)
    TransportControls(playing, shuffle, repeat, canPrevious, modesEnabled = !awaitingFull || previewing, host = host, aim = aim, modesTakePress = takesPress)
    if (host?.reconnecting != true) host?.trouble?.let { HostTroubleLine(it, onTakeOffer) }
    // The sleep timer and the lyrics (Windows' player bar has both), then the queue.
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        // One-host mode: the device line, bottom left (design D2 3.1).
        if (host != null) Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { PlayerDeviceLine(host, onDevices, sound = false) }
        SleepButton()
        IconButton(R.drawable.ic_mic_vocal, stringResource(if (lyrics) R.string.hide_lyrics else R.string.lyrics), onLyrics, active = lyrics)
        if (host == null) Spacer(Modifier.weight(1f))
        if (queueButton) IconButton(R.drawable.ic_list_music, stringResource(R.string.queue), { ui.queueOpen = true }, tint = colors.text)
    }
}

@Composable
private fun TransportControls(
    playing: Boolean, shuffle: Boolean, repeat: Int, canPrevious: Boolean, modesEnabled: Boolean,
    host: HostUi?, aim: PlayerAim, modesTakePress: Boolean = true,
) {
    val player = LocalUi.current.player
    val colors = Theme.colors
    val held = host?.dim == true
    val reconnecting = host?.reconnecting == true
    // Each press is aimed at what was painted when its finger went down (rule A).
    val pressed = rememberPaintedAt(aim)
    Row(Modifier.fillMaxWidth().aimAtFingerDown(pressed), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            R.drawable.ic_shuffle,
            stringResource(if (shuffle) R.string.shuffle_off else R.string.shuffle),
            { player.setShuffle(!shuffle, pressed.forPress()) },
            active = shuffle,
            enabled = reconnecting || (modesEnabled && !held),
            dimmed = held,
            iconSize = 24.dp,
            takesPress = reconnecting || modesTakePress,
        )
        IconButton(
            R.drawable.ic_prev_fill, stringResource(R.string.previous), { player.previous(pressed.forPress()) },
            modifier = Modifier.size(56.dp), tint = colors.text, iconSize = 30.dp,
            enabled = reconnecting || (canPrevious && !held), dimmed = held,
        )
        // Pressable while an earlier press waits (C50: presses in a row are core's to chain).
        BigPlay(
            playing, enabled = reconnecting || !held,
            dimmed = held, onClick = { player.playPause(pressed.forPress(), wasPlaying = playing) },
        )
        IconButton(
            R.drawable.ic_next_fill, stringResource(R.string.next), { player.next(pressed.forPress()) },
            modifier = Modifier.size(56.dp), tint = colors.text, iconSize = 30.dp,
            enabled = reconnecting || !held, dimmed = held,
        )
        IconButton(
            if (repeat == Repeat.ONE) R.drawable.ic_repeat_1 else R.drawable.ic_repeat,
            stringResource(
                when (repeat) {
                    Repeat.OFF -> R.string.repeat
                    Repeat.ALL -> R.string.repeat_one
                    else -> R.string.repeat_off
                },
            ),
            { player.cycleRepeat(pressed.forPress(), wasRepeat = repeat) },
            active = repeat != Repeat.OFF,
            enabled = reconnecting || (modesEnabled && !held),
            dimmed = held,
            iconSize = 24.dp,
            takesPress = reconnecting || modesTakePress,
        )
    }
}

/** The play button of Now Playing: a large circle in the text colour, as Windows' transport. */
@Composable
internal fun BigPlay(playing: Boolean, enabled: Boolean, dimmed: Boolean = false, onClick: () -> Unit) {
    val colors = Theme.colors
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val label = stringResource(if (playing) R.string.pause else R.string.play)
    Box(
        Modifier
            .size(72.dp)
            .clip(CircleShape)
            .background(if (pressed || !enabled || dimmed) colors.muted else colors.text)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(if (playing) R.drawable.ic_pause_fill else R.drawable.ic_play_fill, size = 30.dp, tint = colors.base)
    }
}

/** The seek bar and the times either side of it. Only this reads the position, so only this
 *  redraws as the song plays. A drag belongs to the queue entry it began on, not the song (the
 *  same song twice in a row is two): when the entry changes it is abandoned, the bar starts
 *  afresh, and nothing is sent. The time shown while dragging goes whenever the drag ends,
 *  however it ends. */
private data class SeekAim(val player: PlayerAim, val duration: Long)

@Composable
internal fun SeekBar(remote: Steered?, aim: PlayerAim, held: Boolean, takesPress: Boolean = true, atStart: Boolean = false) {
    val player = LocalUi.current.player
    val colors = Theme.colors
    val localPosition by player.position.collectAsStateWithLifecycle()
    val localDuration by player.duration.collectAsStateWithLifecycle()
    val localEntry by player.entry.collectAsStateWithLifecycle()
    // P74 R8: after a seek here the bridge holds the followed player's position where it was let
    // go, until that player says better; the bar draws what the bridge gives, and never this
    // phone's own player while following (second closing round).
    val clock = remember { ShownClock() }.read(remote, following = aim !is PlayerAim.Here, localPosition, localDuration, localEntry)
    // Let go here while following: where it was let go until the bridge has taken the press
    // (waited for only while one is out).
    val letGo = remember((aim as? PlayerAim.Host)?.device, (aim as? PlayerAim.Steered)?.row) { SeekLetGo() }
    val link = LocalUi.current.graph.phoneLink
    val waiting = letGo.waiting
    if (link != null && waiting != null) {
        // (With the window's lifecycle, as every flow here: never a wait that outlives it.)
        val upTo by link.taken.collectAsStateWithLifecycle()
        SideEffect { letGo.taken(upTo) }
    }
    // (P74 R10: a new song whose Full has not come: at 0:00, its length not yet known.)
    val position = if (atStart) 0L else if (aim is PlayerAim.Here) clock.positionMs else letGo.shown(clock.positionMs)
    val duration = if (atStart) 0L else clock.durationMs
    val entry = clock.entry
    key((aim as? PlayerAim.Host)?.device, (aim as? PlayerAim.Steered)?.row, remote?.queueNumber, entry) {
        val drag = remember { SeekDrag(entry) }
        val paint = SeekAim(aim, duration)
        var captured by remember { mutableStateOf<SeekAim?>(null) }
        val shown = drag.at?.let { (it * duration).toLong() } ?: position
        Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Slider(
                value = if (duration > 0) position.toFloat() / duration else 0f,
                label = stringResource(R.string.seek),
                onMove = {
                    if (drag.at == null) captured = paint
                    drag.move(it)
                },
                onRelease = { place ->
                    // Let go after the entry has changed: the old view still owns the seek.
                    val aim = captured ?: paint
                    captured = null
                    val stillOnRail = if (oneHost || remote != null) entry else player.entry.value
                    drag.end(place, stillOnRail)?.let {
                        val shownDuration = if (oneHost) aim.duration else duration
                        if (shownDuration > 0 || held) {
                            val positionMs = (it * shownDuration).toLong()
                            player.seek(positionMs, aim.player)
                            if (aim.player !is PlayerAim.Here && link != null) letGo.letGo(positionMs, link.lastAsked)
                        }
                    }
                },
                onCancel = {
                    captured = null
                    drag.cancel()
                },
                enabled = held || atStart || duration > 0 && remote?.stale != true,
                dimmed = held,
                takesPress = takesPress,
            )
            Row(Modifier.fillMaxWidth()) {
                BasicText(clock((shown / 1000).toInt()), style = Theme.type.caption.copy(color = colors.muted))
                Spacer(Modifier.weight(1f))
                BasicText(
                    if (duration > 0) clock((duration / 1000).toInt()) else "",
                    style = Theme.type.caption.copy(color = colors.muted, textAlign = TextAlign.End),
                )
            }
        }
    }
}

/**
 * A seek let go here on a player this phone follows: the bar stands where it was let go from the
 * release until the bridge has taken the press (its turn, [org.medianexus.music.nexus.PhoneLink.taken]),
 * and from then is the bridge's: its hold (R8), or, a seek refused, where the player is. Without it the
 * bar showed the snapshot from before the press, the old place, for the frames between (the walk
 * rig, 7 Dec, second closing round). No clock of its own.
 */
@androidx.compose.runtime.Stable
internal class SeekLetGo {
    private var place by mutableStateOf<Long?>(null)
    /** The press's turn while the bridge has not taken it. */
    var waiting by mutableStateOf<Long?>(null)
        private set

    /** Let go at `at`, the press being turn `press` ([org.medianexus.music.nexus.PhoneLink.lastAsked]). */
    fun letGo(at: Long, press: Long) {
        place = at
        waiting = press
    }

    /** The bridge has taken its turns up to `upTo`: from the press's on, the bar is the bridge's. */
    fun taken(upTo: Long) {
        if (waiting?.let { upTo >= it } != true) return
        place = null
        waiting = null
    }

    /** What the bar shows: where it was let go while the press is out, else `bridge`'s position. */
    fun shown(bridge: Long): Long = place ?: bridge
}

/**
 * P79-2: the song a like pressed on Now Playing is for: the one shown at the press. Shown as a new
 * song waiting for its Full (a Next, or the player's own next song), the bridge's ID for it
 * (`previewEntry`); null when the bridge does not know it yet, and the like is then said not to
 * have been made, never put on the song before (`now`'s ID may still be that one's). Otherwise
 * the song shown.
 */
/** P79-2: what was shown when a finger went down on a control, for the press it makes as it lifts
 *  (`current` when no finger went down just before, as for a screen reader's click, or after a
 *  touch that never became a press). */
internal class TakenAtPress<T> {
    private var atDown: Pair<T, Long>? = null

    fun down(shown: T, atMs: Long) {
        atDown = shown to atMs
    }

    fun take(current: T, nowMs: Long): T {
        val taken = atDown?.takeIf { (_, at) -> nowMs - at in 0..PRESS_HELD_MS }?.first ?: current
        atDown = null
        return taken
    }

    private companion object {
        /** Longer than any tap: a finger down this long before the click was another touch. */
        const val PRESS_HELD_MS = 3_000L
    }
}

/** The song a heart press is for: the song drawn, by its own id; or, while a followed player's
 *  new song is drawn ahead of its Full (`previewDrawn`), the bridge's id for it (null while not
 *  known: the press then says so). A radio station: null. */
internal fun likeTarget(now: org.medianexus.music.net.Song, previewDrawn: Boolean, previewEntry: String?): org.medianexus.music.net.Song? =
    // (A radio station is never one: no heart is drawn for it, and none is read for it.)
    (if (!previewDrawn) now.takeIf { it.id.isNotEmpty() }
    else previewEntry?.let { id -> now.copy(id = id, coverArt = now.coverArt.ifEmpty { id }) })?.takeUnless { it.isStation }

/** A radio station: played here (its stream's address), or on a followed device, whose linked
 *  entry says so only by its id (`radio:…`, as Windows sends it). */
internal val org.medianexus.music.net.Song.isStation: Boolean get() = radioUrl.isNotEmpty() || id.startsWith("radio:")

/** A player surface's clock: position, length and entry. */
internal data class Clock(val positionMs: Long, val durationMs: Long, val entry: Long)

/**
 * What a player surface (Now Playing's bar, the small player's line) draws as the position:
 * the followed player's, as the bridge gives it, while this phone follows another device; if a
 * frame has none, the last it gave stays. Never this phone's own player's while following
 * (P74, second closing round). Not following: this phone's own. Read during composition.
 */
internal class ShownClock {
    private var last: Clock? = null

    fun read(remote: Steered?, following: Boolean, localPosition: Long, localDuration: Long, localEntry: Long = 0): Clock {
        if (remote != null) return Clock(remote.positionMs, remote.durationMs, remote.entry).also { last = it }
        return if (following) last ?: Clock(0, 0, 0) else Clock(localPosition, localDuration, localEntry)
    }
}

/**
 * A seek being dragged on Now Playing: the queue entry it began on, and where the finger is
 * (shown as the time, until the drag ends). Plain state, so it can be tested without a
 * screen.
 */
@androidx.compose.runtime.Stable
class SeekDrag(val entry: Long) {
    /** Where the finger is, 0 to 1, while dragging. */
    var at: Float? by mutableStateOf(null)
        private set

    fun move(to: Float) {
        at = to
    }

    /** Let go at `place`, with `entryNow` playing: where to seek, or null if the entry has
     *  changed since the drag began. Either way the drag is over. */
    fun end(place: Float, entryNow: Long): Float? {
        at = null
        return place.takeIf { entryNow == entry }
    }

    /** Ended some other way: nothing to seek to. */
    fun cancel() {
        at = null
    }
}
