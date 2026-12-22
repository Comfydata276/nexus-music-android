package org.medianexus.music.ui.jam

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.jam.By
import org.medianexus.music.jam.JamLink
import org.medianexus.music.jam.JamSong
import org.medianexus.music.jam.JamWord
import org.medianexus.music.jam.JamWords
import org.medianexus.music.jam.Name
import org.medianexus.music.jam.Picture
import org.medianexus.music.jam.Shown
import org.medianexus.music.jam.Stage
import org.medianexus.music.ui.parts.Icon
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.theme.Theme

/** The Jam machine and what it shows now; null where there is none to be had. */
internal data class JamNow(val link: JamLink, val shown: Shown)

private val NO_VIEW = MutableStateFlow(Shown())

@Composable
internal fun jamNow(graph: Graph = LocalUi.current.graph): JamNow? {
    val link by graph.jams.link.collectAsStateWithLifecycle()
    val shown by (link?.shown ?: NO_VIEW).collectAsStateWithLifecycle()
    return link?.let { JamNow(it, shown) }
}

/** The same, while this person is in a Jam: its player, mini player and queue are what the screens
 *  show then, whatever this phone's own player or a device it follows is doing. */
@Composable
internal fun joinedJam(graph: Graph = LocalUi.current.graph): JamNow? = jamNow(graph)?.takeIf { it.shown.stage == Stage.IN && it.shown.jam != null }

/** The song's picture, 64 dots square: drawn at the size it is given, which is never the width of
 *  the screen. The placeholder's disc until it comes, or where there is none. */
@Composable
internal fun JamPicture(picture: Picture?, modifier: Modifier = Modifier, placeholder: Dp = 22.dp) {
    val image = remember(picture) { picture?.let(::bitmapOf) }
    Box(
        modifier.clip(RoundedCornerShape(Theme.dimens.rowCoverRadius)).background(Theme.colors.raised),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) Image(image, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(R.drawable.ic_disc_3, size = placeholder, tint = Theme.colors.faint)
    }
}

/** Null for a picture of any other size than the wire's: never a crash over a stranger's bytes. */
internal fun bitmapOf(picture: Picture): ImageBitmap? {
    val side = Picture.SIDE
    val rgb = picture.rgb
    if (rgb.size != side * side * 3) return null
    val dots = IntArray(side * side) { at ->
        val from = at * 3
        (0xFF shl 24) or ((rgb[from].toInt() and 0xFF) shl 16) or ((rgb[from + 1].toInt() and 0xFF) shl 8) or (rgb[from + 2].toInt() and 0xFF)
    }
    return android.graphics.Bitmap.createBitmap(dots, side, side, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** Someone's name on one line. The end of a long one is cut; the number that tells one Sam from
 *  another never is. */
@Composable
internal fun NameText(name: Name, style: TextStyle, modifier: Modifier = Modifier) {
    Row(modifier) {
        BasicText(name.start, Modifier.weight(1f, fill = false), style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (name.number.isNotEmpty()) BasicText(name.number, style = style, maxLines = 1, softWrap = false)
    }
}

/** "You", "Host" and "Someone who left": a look no name somebody typed can have. */
@Composable
internal fun Mark(words: String, modifier: Modifier = Modifier) {
    val colors = Theme.colors
    BasicText(
        words,
        modifier.background(colors.accent.copy(alpha = 0.28f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
        style = Theme.type.caption.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** "Picked by …", on one line. */
@Composable
internal fun PickedBy(by: By, words: JamWords, modifier: Modifier = Modifier) {
    val style = Theme.type.rowDetail.copy(color = Theme.colors.muted)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(words[JamWord.PICKED_BY], style = style, maxLines = 1, softWrap = false)
        when (by) {
            By.You -> Mark(words[JamWord.YOU], Modifier.weight(1f, fill = false))
            By.Gone -> Mark(words[JamWord.GONE], Modifier.weight(1f, fill = false))
            is By.Guest -> NameText(by.name, style, Modifier.weight(1f, fill = false))
        }
    }
}

/** "In a Jam · 3 people here": opens the Jam's page. Its words are read out as they change
 *  ("Reconnecting…"). */
@Composable
internal fun JamStrip(words: String, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Theme.colors
    Row(
        modifier.heightIn(min = Theme.dimens.touch).clip(RoundedCornerShape(Theme.dimens.radius))
            .clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 8.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(R.drawable.ic_users_round, size = 18.dp, tint = colors.accentBright)
        BasicText(words, Modifier.weight(1f, fill = false), style = Theme.type.label.copy(color = colors.accentBright), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** What was pressed and has no answer yet ("Skipping…"), or `otherwise`, on a line that is always
 *  there, so nothing below it moves as it comes and goes. */
@Composable
internal fun WorkingLine(working: String, modifier: Modifier = Modifier, otherwise: String = "") {
    BasicText(
        working.ifEmpty { otherwise },
        modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        style = Theme.type.rowDetail.copy(color = if (working.isEmpty()) Theme.colors.muted else Theme.colors.accentBright),
        minLines = 1, maxLines = 2, overflow = TextOverflow.Ellipsis,
    )
}

/** Where the Jam's song is, counted on here from what the machine last said: four times a second,
 *  and only while it runs and the screen is in front. */
@Composable
internal fun rememberJamPosition(link: JamLink, song: JamSong?): State<Long> {
    val at = remember { mutableLongStateOf(0L) }
    val now = { song?.position?.now(link.now(), song.durationMs) ?: 0L }
    // (Also as this is composed: a new view is drawn at its own place at once.)
    remember(link, song?.song, song?.position, song?.durationMs) { at.longValue = now() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(link, song?.song, song?.position, song?.durationMs, lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            do {
                at.longValue = now()
                delay(TICK_MILLIS)
            } while (song?.position?.runs == true)
        }
    }
    return at
}

private const val TICK_MILLIS = 250L

/** "Join a Jam" for the foot of a list of devices, or null where there is no Jam machine. */
@Composable
internal fun joinAJam(): Pair<String, () -> Unit>? {
    val ui = LocalUi.current
    return jamNow()?.let { it.link.words[JamWord.JOIN_A_JAM] to ui::openJam }
}

@Composable
internal fun JoinAJamRow(words: String, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(Theme.dimens.radius))
            .clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(R.drawable.ic_users_round, size = 22.dp, tint = Theme.colors.muted)
        BasicText(words, style = Theme.type.rowTitle.copy(color = Theme.colors.text), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
