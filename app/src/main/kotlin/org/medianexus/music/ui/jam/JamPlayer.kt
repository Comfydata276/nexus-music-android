package org.medianexus.music.ui.jam

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.medianexus.music.R
import org.medianexus.music.jam.Can
import org.medianexus.music.jam.Jam
import org.medianexus.music.jam.JamLink
import org.medianexus.music.jam.JamSong
import org.medianexus.music.jam.JamWord
import org.medianexus.music.jam.Line
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.playback.Repeat
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.LinkText
import org.medianexus.music.ui.parts.Slider
import org.medianexus.music.ui.parts.clock
import org.medianexus.music.ui.player.BigPlay
import org.medianexus.music.ui.player.MiniPlayerFace
import org.medianexus.music.ui.player.PlayerFrame
import org.medianexus.music.ui.player.aimAtFingerDown
import org.medianexus.music.ui.player.rememberPaintedAt
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.theme.Theme

/*
 * The mini player and Now Playing while in a Jam: the Jam's own song, picture and place, painted
 * from what the machine says and from nothing of this phone's player. Heart, lyrics, sleep timer,
 * download, volume and the ways to an album or an artist are not there: the Jam names no song of
 * this person's server.
 */

/** What is shown is the last there was (the line is lost, or the host away). */
internal val Jam.faded: Float get() = if (line == Line.STEADY) 1f else 0.5f

/** Greyed is a look alone: it is pressed all the same, and the Jam says why it does nothing. */
internal val Can.look: Float get() = if (this == Can.GREY) 0.45f else 1f

/** The mini player: the song and artist, and below them "In a Jam · 3 people here". */
@Composable
internal fun JamMiniPlayer(now: JamNow, modifier: Modifier = Modifier) {
    val ui = LocalUi.current
    val player = ui.player
    val jam = now.shown.jam ?: return
    val song = jam.song
    // Each press is aimed at what was painted when its finger went down.
    val pressed = rememberPaintedAt(PlayerAim.Jam(song?.song))
    val playing = jam.controls.sounding
    MiniPlayerFace(
        cover = "",
        title = when {
            song == null -> jam.instead
            song.artist.isEmpty() -> song.title
            else -> stringResource(R.string.host_song_by, song.title, song.artist)
        },
        artist = "",
        host = null,
        status = jam.strip,
        statusIsError = false,
        liked = null,
        onLike = {},
        playing = playing,
        playEnabled = true,
        onPlayPause = { player.playPause(pressed.forPress(), wasPlaying = playing) },
        onDevices = null,
        position = rememberJamPosition(now.link, song),
        duration = rememberUpdatedState(song?.durationMs ?: 0L),
        onOpen = { ui.nowPlaying = true },
        onNext = { player.next(pressed.forPress()) },
        onPrevious = { player.previous(pressed.forPress()) },
        modifier = modifier.aimAtFingerDown(pressed),
        // (Greyed is drawn so and still pressed: the Jam says why it does nothing.)
        dimmed = jam.controls.playPause == Can.GREY,
        faded = jam.faded,
        picture = { JamPicture(song?.picture, it) },
    )
}

/** Now Playing in a Jam. The picture is drawn small: it is 64 dots square. */
@Composable
internal fun JamNowPlaying(now: JamNow, onClose: () -> Unit) = PlayerFrame(onClose) {
    val ui = LocalUi.current
    val colors = Theme.colors
    val jam = now.shown.jam ?: return@PlayerFrame
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(R.drawable.ic_chevron_down, stringResource(R.string.close_now_playing), onClose, tint = colors.text, iconSize = 26.dp)
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { JamStrip(jam.strip, ui::openJam) }
            org.medianexus.music.ui.parts.LocalTitlePill.current()
            // On its side the queue button sits up here, where it is always in sight.
            val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
            if (window.width > window.height) {
                IconButton(R.drawable.ic_list_music, stringResource(R.string.queue), { ui.queueOpen = true }, tint = colors.text)
            } else {
                Spacer(Modifier.width(Theme.dimens.touch))
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth
            val tall = maxHeight
            if (wide > tall) {
                Row(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                    JamPicture(jam.song?.picture, Modifier.size((tall - 16.dp).coerceAtMost(PICTURE)).alpha(jam.faded), placeholder = 48.dp)
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { JamControls(now.link, jam, queueButton = false) }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = tall).padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Spacer(Modifier.height(8.dp))
                    JamPicture(jam.song?.picture, Modifier.size(PICTURE).alpha(jam.faded), placeholder = 48.dp)
                    Column(Modifier.padding(top = 16.dp, bottom = 8.dp)) { JamControls(now.link, jam, queueButton = true) }
                }
            }
        }
    }
}

private val PICTURE = 168.dp

@Composable
private fun ColumnScope.JamControls(link: JamLink, jam: Jam, queueButton: Boolean) {
    val ui = LocalUi.current
    val colors = Theme.colors
    val song = jam.song
    Column(Modifier.fillMaxWidth().alpha(jam.faded), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(
            song?.title ?: jam.instead,
            Modifier.semantics { heading() },
            style = Theme.type.title.copy(color = colors.text, fontWeight = FontWeight.ExtraBold, fontSize = if (song == null) 20.sp else 24.sp),
            // (The sentence in a song's place is said whole.)
            maxLines = if (song == null) Int.MAX_VALUE else 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (song != null && song.artist.isNotEmpty()) {
            BasicText(song.artist, style = Theme.type.body.copy(color = colors.muted, fontSize = 16.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        song?.by?.let { PickedBy(it, link.words) }
    }
    WorkingLine(jam.working, Modifier.padding(top = 8.dp))
    // No bar without a song, nor where its length is not known.
    if (song != null && song.durationMs > 0 && jam.controls.seek != Can.HIDDEN) JamSeekBar(link, song, moves = jam.controls.seek == Can.YES)
    JamTransport(jam)
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        LinkText(link.words[JamWord.FIND_A_SONG], ui::openJam, color = colors.text)
        Spacer(Modifier.weight(1f))
        if (queueButton) IconButton(R.drawable.ic_list_music, stringResource(R.string.queue), { ui.queueOpen = true }, tint = colors.text)
    }
}

@Composable
private fun JamTransport(jam: Jam) {
    val player = LocalUi.current.player
    val colors = Theme.colors
    val controls = jam.controls
    // Each press is aimed at what was painted when its finger went down. A greyed one is still
    // pressed: the Jam says why it does nothing.
    val pressed = rememberPaintedAt(PlayerAim.Jam(jam.song?.song))
    val playing = controls.sounding
    val shuffle = controls.shuffleOn
    val repeat = controls.repeatIs
    Row(Modifier.fillMaxWidth().aimAtFingerDown(pressed), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            R.drawable.ic_shuffle, stringResource(if (shuffle) R.string.shuffle_off else R.string.shuffle),
            { player.setShuffle(!shuffle, pressed.forPress()) },
            active = shuffle, dimmed = controls.shuffle != Can.YES, iconSize = 24.dp,
        )
        IconButton(
            R.drawable.ic_prev_fill, stringResource(R.string.previous), { player.previous(pressed.forPress()) },
            modifier = Modifier.size(56.dp), tint = colors.text, iconSize = 30.dp, dimmed = controls.back != Can.YES,
        )
        BigPlay(playing, enabled = true, dimmed = controls.playPause != Can.YES, onClick = { player.playPause(pressed.forPress(), wasPlaying = playing) })
        IconButton(
            R.drawable.ic_next_fill, stringResource(R.string.next), { player.next(pressed.forPress()) },
            modifier = Modifier.size(56.dp), tint = colors.text, iconSize = 30.dp, dimmed = controls.skip != Can.YES,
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
            active = repeat != Repeat.OFF, dimmed = controls.repeat != Can.YES, iconSize = 24.dp,
        )
    }
}

/** The song a seek is of and its length, as they were when the finger went down. */
private data class SeekPaint(val aim: PlayerAim.Jam, val durationMs: Long)

/**
 * The Jam's seek bar. Let go, it stands where the Jam last said the song is, and moves when the Jam
 * says it has: never by itself. Where it cannot be moved it shows the position, and a tap on it is
 * handed over to be answered.
 */
@Composable
private fun JamSeekBar(link: JamLink, song: JamSong, moves: Boolean) {
    val player = LocalUi.current.player
    val colors = Theme.colors
    val position by rememberJamPosition(link, song)
    val pressed = rememberPaintedAt(SeekPaint(PlayerAim.Jam(song.song), song.durationMs))
    var dragged by remember { mutableStateOf<Pair<Float, SeekPaint>?>(null) }
    fun send(place: Float, of: SeekPaint) = player.seek((place * of.durationMs).toLong(), of.aim)
    Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Box(Modifier.aimAtFingerDown(pressed)) {
            Slider(
                value = position.toFloat() / song.durationMs,
                label = stringResource(R.string.seek),
                // (Its song is the one under the finger as it went down, however long the drag.)
                onMove = { dragged = it to (dragged?.second ?: pressed.forPress()) },
                onRelease = { place ->
                    val of = dragged?.second ?: pressed.forPress()
                    dragged = null
                    send(place, of)
                },
                onCancel = { dragged = null },
                enabled = moves,
            )
            if (!moves) {
                Box(
                    Modifier.matchParentSize().pointerInput(Unit) {
                        detectTapGestures { send((it.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f), pressed.forPress()) }
                    },
                )
            }
        }
        Row(Modifier.fillMaxWidth()) {
            val style = Theme.type.caption.copy(color = colors.muted)
            val shown = dragged?.let { (place, of) -> (place * of.durationMs).toLong() } ?: position
            BasicText(clock((shown / 1000).toInt()), style = style)
            Spacer(Modifier.weight(1f))
            BasicText(clock((song.durationMs / 1000).toInt()), style = style)
        }
    }
}
