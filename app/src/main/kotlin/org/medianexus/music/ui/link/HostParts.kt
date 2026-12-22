package org.medianexus.music.ui.link

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import org.medianexus.music.ui.parts.ToastSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.medianexus.music.R
import org.medianexus.music.ui.parts.Icon
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.LinkText
import org.medianexus.music.ui.theme.Theme

/** Another device is the host, reachable or held. */
val HostUi.another: Boolean get() = shown == HostUi.Shown.THERE || shown == HostUi.Shown.HELD

/** Another device of this person's is connected: the devices icon is worth showing. */
val HostUi.others: Boolean get() = another || playingOn != null || playOn.isNotEmpty()

/** How much a held view is dimmed. */
private const val DIMMED = 0.38f

private fun deviceIcon(phone: Boolean) = if (phone) R.drawable.ic_smartphone else R.drawable.ic_monitor_speaker

/** The plain devices icon: opens the list. Accent while another device is the host. */
@Composable
fun DevicesButton(host: HostUi?, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Theme.colors
    IconButton(
        R.drawable.ic_monitor_speaker, stringResource(R.string.host_devices), onOpen, modifier,
        tint = if (host?.another == true) colors.accentBright else colors.text,
        enabled = host?.dim != true,
    )
}

/**
 * The player's device line, bottom left under the controls: the host's name in the accent
 * while another device is the host, else the plain devices icon. The held line still
 * opens the list while the player controls wait.
 */
@Composable
fun PlayerDeviceLine(
    host: HostUi, onOpen: () -> Unit, modifier: Modifier = Modifier,
    /** The host's sound words after its name (Now Playing says them on its own line instead). */
    sound: Boolean = true,
    nameLaidOut: (TextLayoutResult) -> Unit = {},
) {
    if (!host.another) {
        DevicesButton(host, onOpen, modifier)
        return
    }
    val colors = Theme.colors
    val choose = stringResource(R.string.host_choose_device)
    val name = if (host.reconnecting) host.reconnectingWords() else host.hostName
    val words = if (host.reconnecting) name else host.line.ifEmpty { host.hostName }
    val color = if (host.reconnecting) colors.muted else colors.accentBright
    Row(
        modifier
            .heightIn(min = Theme.dimens.touch)
            .alpha(if (host.dim && !host.reconnecting) DIMMED else 1f)
            .clip(RoundedCornerShape(Theme.dimens.radius))
            .clickable(enabled = !host.dim || host.reconnecting, role = Role.Button, onClickLabel = choose, onClick = onOpen)
            .padding(horizontal = 8.dp)
            .clearAndSetSemantics { contentDescription = words },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(deviceIcon(host.hostPhone), size = 18.dp, tint = color)
        // The host's name is measured first and keeps its room; the words take what is left.
        BasicText(name, style = Theme.type.label.copy(color = color), maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = nameLaidOut)
        if (sound && !host.reconnecting && host.sound.isNotEmpty()) {
            BasicText("\u00B7 ${host.sound}", Modifier.weight(1f, fill = false), style = Theme.type.label.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The mini player's second line while another device is the host: its name, in the accent. */
@Composable
fun MiniHostLine(
    host: HostUi, modifier: Modifier = Modifier, nameLaidOut: (TextLayoutResult) -> Unit = {},
    wordsLaidOut: (TextLayoutResult) -> Unit = {},
) {
    val colors = Theme.colors
    val name = if (host.reconnecting) host.reconnectingWords() else host.hostName
    val words = if (host.reconnecting) name else host.line.ifEmpty { host.hostName }
    val color = if (host.reconnecting) colors.muted else colors.accentBright
    val sound = host.sound.takeIf { !host.reconnecting && it.isNotEmpty() }
    val wordsStyle = Theme.type.rowDetail.copy(color = colors.muted)
    // Where the ordinary words went last (C50): core's waiting cue takes that same place, on one
    // line, so the mini player keeps its height when the cue comes and goes.
    val ownLine = remember { BooleanArray(1) }
    val cue = host.cue && sound != null
    // Both must be read (P64 read round, ruling 5): the words go beside the name when both fit
    // whole; otherwise they take a line of their own, so neither is ever squeezed to nothing.
    Layout(
        content = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(deviceIcon(host.hostPhone), size = 14.dp, tint = color)
                BasicText(name, style = Theme.type.rowDetail.copy(color = color), maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = nameLaidOut)
            }
            if (sound != null) {
                BasicText("\u00B7 $sound", style = wordsStyle, maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = wordsLaidOut)
                BasicText(sound, style = wordsStyle, maxLines = 1, overflow = TextOverflow.Ellipsis, onTextLayout = wordsLaidOut)
            }
        },
        modifier = modifier.alpha(if (host.dim && !host.reconnecting) DIMMED else 1f).clearAndSetSemantics { contentDescription = words },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val nameRow = measurables[0]
        if (measurables.size == 1) {
            ownLine[0] = false
            val placed = nameRow.measure(loose)
            return@Layout layout(placed.width, placed.height) { placed.place(0, 0) }
        }
        val gap = 6.dp.roundToPx()
        val beside = measurables[1]
        val nameWidth = nameRow.maxIntrinsicWidth(constraints.maxHeight)
        val besideWidth = beside.maxIntrinsicWidth(constraints.maxHeight)
        val fits = nameWidth + gap + besideWidth <= constraints.maxWidth
        if (!cue) ownLine[0] = !fits
        if (cue && !ownLine[0]) {
            // The cue beside the name, cut to the room left on that one line.
            val first = nameRow.measure(loose.copy(maxWidth = minOf(nameWidth, constraints.maxWidth / 2)))
            val second = beside.measure(loose.copy(maxWidth = (constraints.maxWidth - first.width - gap).coerceAtLeast(0)))
            val height = maxOf(first.height, second.height)
            layout(first.width + gap + second.width, height) {
                first.place(0, (height - first.height) / 2)
                second.place(first.width + gap, (height - second.height) / 2)
            }
        } else if (!cue && fits) {
            val first = nameRow.measure(loose.copy(maxWidth = nameWidth))
            val second = beside.measure(loose.copy(maxWidth = besideWidth))
            val height = maxOf(first.height, second.height)
            layout(first.width + gap + second.width, height) {
                first.place(0, (height - first.height) / 2)
                second.place(first.width + gap, (height - second.height) / 2)
            }
        } else {
            val first = nameRow.measure(loose)
            // Under the name, after the icon, the words have the whole width.
            val indent = (14.dp + 6.dp).roundToPx().coerceAtMost(constraints.maxWidth / 4)
            val second = measurables[2].measure(loose.copy(maxWidth = (constraints.maxWidth - indent).coerceAtLeast(0)))
            layout(maxOf(first.width, indent + second.width), first.height + second.height) {
                first.place(0, 0)
                second.place(indent, first.height)
            }
        }
    }
}

@Composable
private fun HostUi.reconnectingWords(): String =
    if (hostName.isEmpty()) stringResource(R.string.host_reconnecting)
    else stringResource(R.string.host_reconnecting_to, hostName)

/** The line under the controls for a press that did not get through, and its one action. */
@Composable
fun HostTroubleLine(trouble: HostUi.Trouble, onTake: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = Theme.colors
    Row(
        modifier.fillMaxWidth().heightIn(min = Theme.dimens.touch),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            trouble.words,
            Modifier.weight(1f).padding(vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = Theme.type.label.copy(color = colors.text), maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        if (trouble.offer.isNotEmpty() && trouble.press != null) LinkText(trouble.offer, { onTake(trouble.press) }, color = colors.accentBright)
    }
}

/** The muted Settings line when the server cannot link devices. */
@Composable
fun HostSettingsLine(words: String, modifier: Modifier = Modifier) {
    if (words.isEmpty()) return
    BasicText(
        words, modifier.padding(vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = Theme.type.rowDetail.copy(color = Theme.colors.muted),
    )
}

/**
 * Whether the queue sheet offers the music another device left: the [LastPlayedRow] in
 * one-host mode, test7's "Continue here" card otherwise.
 *
 * One-host mode: only with nobody the host, as Windows' queue panel (Q-ROW). While this phone
 * is the host it is playing, and "Play here" would throw that away for the other device's
 * older place; while another device is the host, its queue is on show. With no host known
 * ([host] null, the link not up) nobody is the host, as on Windows. test7: not while steering.
 */
internal fun offersLeftMusic(oneHost: Boolean, host: HostUi?, steering: Boolean): Boolean =
    if (oneHost) host == null || host.shown == HostUi.Shown.NOBODY else !steering

/**
 * The queue's one quiet row with nobody the host: what another device played last, and
 * "Play here" (today's Continue here, reworded).
 */
@Composable
fun LastPlayedRow(by: String?, title: String, artist: String, onPlayHere: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Theme.colors
    Row(
        modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).heightIn(min = Theme.dimens.touch).padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            BasicText(
                by?.let { stringResource(R.string.host_last_played_on, it) } ?: stringResource(R.string.host_last_played_elsewhere),
                style = Theme.type.caption.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                if (artist.isEmpty()) title else stringResource(R.string.elsewhere_song, title, artist),
                style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        LinkText(stringResource(R.string.link_play_here), onPlayHere, color = colors.accentBright)
    }
}

/** The list of devices in a sheet from the bottom; `signedInAs`, the account as Settings
 *  shows it, heads it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostDevicesSheet(link: HostLink, signedInAs: String = "", joinAJam: Pair<String, () -> Unit>? = null, onClose: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = Theme.colors
    ToastSheet(onDismissRequest = onClose, sheetState = sheet, containerColor = colors.base, contentColor = colors.text) {
        HostDevicesPane(link, signedInAs, joinAJam, onClose)
    }
}

/** The muted first line of a device list: which account's devices these are, by its email
 *  (what tells two accounts apart), or its name when there is no email; one line, cut at
 *  the end. */
@Composable
internal fun SignedInAs(who: String) {
    BasicText(
        stringResource(R.string.link_signed_in_as, accountShown(who)),
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
        style = Theme.type.rowDetail.copy(color = Theme.colors.muted),
        maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
    )
}

/** The account as Settings shows it ("Name (email)"): the email, or the name with none. */
internal fun accountShown(who: String): String {
    val match = Regex("^(.*) \\(([^()]*)\\)$").find(who.trim()) ?: return who.trim()
    return match.groupValues[2].trim().ifEmpty { match.groupValues[1].trim() }
}

/** The list as the link has it; closes when the chosen row has the music, or the link has nothing to show. */
@Composable
fun HostDevicesPane(link: HostLink, signedInAs: String = "", joinAJam: Pair<String, () -> Unit>? = null, onClose: () -> Unit) {
    val state by link.host.collectAsStateWithLifecycle()
    var chosen by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(link) { link.devicesOpened() }
    val host = state
    LaunchedEffect(host, chosen) {
        if (host == null) onClose()
        else if (chosen?.let { host.hasMusic(it) } == true) onClose()
    }
    if (host != null) HostDevicesList(host, onChoose = { row -> chosen = row; link.choose(row, host.takeAim) }, signedInAs = signedInAs,
        // (The list goes first: the page would open behind it.)
        joinAJam = joinAJam?.let { (words, open) -> words to { onClose(); open() } })
}

/** The row has the music and nothing is moving: a choice of it is done. (The music left here
 *  with nobody the host is not yet a device's music: PH1.) */
internal fun HostUi.hasMusic(row: Long): Boolean =
    moving == null && if (row == HostUi.HERE) shown == HostUi.Shown.HERE else playingOn?.key == row && shown != HostUi.Shown.NOBODY

/** The list's content: "Playing on", "Play on" and "Not here just now" (design D2 3.1). */
@Composable
fun HostDevicesList(
    host: HostUi, onChoose: (Long) -> Unit, modifier: Modifier = Modifier, signedInAs: String = "",
    /** "Join a Jam" and what it does, at the foot: only where there is one to be had. */
    joinAJam: Pair<String, () -> Unit>? = null,
) {
    val colors = Theme.colors
    val thisPhone = host.thisPhone.copy(name = stringResource(R.string.link_this_phone), phone = true)
    LazyColumn(
        modifier.fillMaxWidth().heightIn(max = 620.dp),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp),
    ) {
        if (signedInAs.isNotEmpty()) item(key = "account") { SignedInAs(signedInAs) }
        val top = host.playingOn ?: thisPhone.takeIf { host.shown == HostUi.Shown.HERE }
        // PH1: with nobody the host, the row core gives at the top is the music a restarted host
        // left here. It is not a host: no "Playing on", no tick or accent; a tap starts it there,
        // as its row under "Play on" did (Windows' Connect the same).
        val left = host.playingOn?.takeIf { host.shown == HostUi.Shown.NOBODY }
        if (host.reconnecting && top == null) {
            item(key = "held") {
                BasicText(
                    host.reconnectingWords(),
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp).semantics {
                        heading()
                        liveRegion = LiveRegionMode.Polite
                    },
                    style = Theme.type.heading.copy(color = colors.muted),
                )
            }
        } else if (left != null) {
            item(key = "left") {
                HostDeviceRow(left, current = false, moving = host.moving == left.key, dim = false, onChoose = { onChoose(left.key) })
            }
        } else if (top != null) {
            item(key = "h-playing") { GroupHeading(stringResource(R.string.host_playing_on)) }
            item(key = "playing") {
                val row = if (host.reconnecting) top.copy(about = host.reconnectingWords()) else top
                HostDeviceRow(row, current = true, moving = false, dim = host.dim, onChoose = {})
            }
        } else if (host.nothingPlaying.isNotEmpty()) {
            item(key = "nothing") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    BasicText(host.nothingPlaying, Modifier.semantics { heading() }, style = Theme.type.heading.copy(color = colors.text))
                    if (host.playsHere.isNotEmpty()) BasicText(host.playsHere, style = Theme.type.body.copy(color = colors.muted))
                }
            }
        }
        // P74 item 7 (W74): a row under "Play on" is the device's name alone, this phone or another.
        // Choosing it moves the music playing now there, so what that device last played is not
        // what would play (this phone's own player keeps its queue from before it followed), and
        // Windows' Connect shows nothing under "This computer". (Its update words stay.)
        val playOn = (listOfNotNull(thisPhone.takeIf { host.shown != HostUi.Shown.HERE }) + host.playOn).map { it.copy(about = "") }
        item(key = "h-play-on") {
            GroupHeading(stringResource(R.string.host_play_on),
                rule = top != null || host.reconnecting || host.nothingPlaying.isNotEmpty())
        }
        items(playOn, key = { "p${it.key}" }) { row ->
            HostDeviceRow(row, current = false, moving = host.moving == row.key, dim = false, onChoose = { onChoose(row.key) })
        }
        if (host.notHere.isNotEmpty()) {
            item(key = "h-not-here") { GroupHeading(stringResource(R.string.host_not_here), rule = true) }
            items(host.notHere, key = { "n${it.key}" }) { row ->
                HostDeviceRow(row.copy(tappable = false), current = false, moving = false, dim = true, onChoose = {})
            }
        }
        if (joinAJam != null) item(key = "jam") { org.medianexus.music.ui.jam.JoinAJamRow(joinAJam.first, joinAJam.second) }
    }
}

@Composable
private fun GroupHeading(text: String, rule: Boolean = false) {
    val colors = Theme.colors
    Column(Modifier.fillMaxWidth()) {
        if (rule) Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp).height(1.dp).background(colors.line))
        BasicText(
            text, Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp).semantics { heading() },
            style = Theme.type.label.copy(color = colors.muted),
        )
    }
}

@Composable
private fun HostDeviceRow(row: HostUi.Row, current: Boolean, moving: Boolean, dim: Boolean, onChoose: () -> Unit) {
    val colors = Theme.colors
    val accent = current && !dim
    val movingLabel = stringResource(R.string.host_moving, row.name)
    val said = when {
        current -> stringResource(R.string.host_playing_now, row.name)
        else -> row.name
    }
    Column(
        Modifier.fillMaxWidth()
            .alpha(if (dim) 0.58f else 1f)
            .clip(RoundedCornerShape(Theme.dimens.radius))
            .then(if (row.tappable && !moving) Modifier.clickable(role = Role.Button, onClick = onChoose) else Modifier)
            .semantics(mergeDescendants = true) {
                contentDescription = listOf(said, row.about, row.update).filter { it.isNotEmpty() }.joinToString(". ")
                if (moving) stateDescription = movingLabel
            }
            .heightIn(min = 56.dp)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(deviceIcon(row.phone), size = 22.dp, tint = if (accent) colors.accentBright else colors.muted)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(row.name, style = Theme.type.rowTitle.copy(color = if (accent) colors.accentBright else colors.text), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (row.about.isNotEmpty()) BasicText(row.about, style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            when {
                // (Still in previews and tests: an endless one never lets Robolectric settle.)
                moving && LocalInspectionMode.current -> CircularProgressIndicator({ 0.7f }, Modifier.size(18.dp), color = colors.accentBright, strokeWidth = 2.dp)
                moving -> CircularProgressIndicator(Modifier.size(18.dp), color = colors.accentBright, strokeWidth = 2.dp)
                current -> Icon(R.drawable.ic_check, size = 20.dp, tint = if (accent) colors.accentBright else colors.muted)
                else -> Spacer(Modifier.size(0.dp))
            }
        }
        if (row.update.isNotEmpty()) BasicText(
            row.update, Modifier.padding(start = 34.dp, top = 4.dp),
            style = Theme.type.caption.copy(color = colors.muted),
        )
    }
}
