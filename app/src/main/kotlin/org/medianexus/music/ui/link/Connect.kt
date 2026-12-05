package org.medianexus.music.ui.link

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.json.*
import org.medianexus.music.R
import org.medianexus.music.nexus.ConnectShows
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.ui.parts.Icon
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.LinkToastHost
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.theme.Theme

@Composable
internal fun linkSnapshot(): PhoneLink.Snapshot? {
    val link = LocalUi.current.graph.phoneLink ?: return null
    val snapshot by link.state.collectAsStateWithLifecycle()
    return snapshot
}

@Composable
internal fun canConnect(): Boolean {
    val graph = LocalUi.current.graph
    if (graph.phoneLink == null) return false
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val nexus = graph.nexus ?: return false
    val shows by nexus.connectShows.collectAsStateWithLifecycle()
    // Once signed in the button stays (W28, P40 item 2): offline, out of reach, too old or a
    // server without linking, the panel says why. Core says whether there is a Connect at all
    // (nobody signed in, or a different server answering: none). The live app enables
    // linkMyDevices at startup and has no Settings switch for it.
    return settings.linkMyDevices && shows?.hidden == false
}

@Composable
internal fun SteeringLine(snapshot: PhoneLink.Snapshot?, onOpen: () -> Unit) {
    val name = snapshot?.steering ?: return
    val current = snapshot.remote
    Row(
        Modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val colors = Theme.colors
        Icon(R.drawable.ic_monitor_speaker, size = 18.dp, tint = if (current?.stale == true) colors.muted else colors.accentBright)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                steeringLabel(name, snapshot.steeringStatus),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = Theme.type.label.copy(color = colors.text),
            )
        }
        Icon(R.drawable.ic_chevron_down, size = 18.dp, tint = colors.muted)
    }
}

@Composable
private fun steeringLabel(name: String, status: String): String {
    val heading = stringResource(R.string.link_steering, name)
    return if (status.isEmpty()) heading else "$heading · $status"
}

@Composable
internal fun ConnectSheet(onClose: () -> Unit) {
    val nexus = LocalUi.current.graph.nexus ?: return
    val shows by nexus.connectShows.collectAsStateWithLifecycle()
    ConnectSheet(shows, onClose)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectSheet(shows: ConnectShows?, onClose: () -> Unit) {
    val graph = LocalUi.current.graph
    val link = graph.phoneLink ?: return
    val nexus = graph.nexus ?: return
    val snap by link.state.collectAsStateWithLifecycle()
    val account by nexus.shown.collectAsStateWithLifecycle()
    val status = nexus.liveStatus?.collectAsStateWithLifecycle()?.value
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = Theme.colors
    val canShow = settings.linkMyDevices && shows?.hidden == false
    val linking = shows?.linking == true
    LaunchedEffect(nexus, canShow, linking) {
        if (!canShow) onClose() else if (linking) nexus.press(PhoneLink.effect("open_devices") {})
    }
    if (!canShow) return
    // Why it can't link just now, in core's words (W28): said in place of what could not act,
    // with no devices listed as if they were here.
    val reason = shows?.takeIf { !it.linking && !it.hidden }

    val snapshot = snap
    val roster = account?.devices?.rows.orEmpty()
    val own = roster.firstOrNull { it.thisOne }
    val configuredName = remember(graph, settings.deviceName) { settings.deviceName.ifBlank { android.os.Build.MODEL.orEmpty() } }
    val localName = own?.name ?: configuredName
    val rows = snapshot?.rows.orEmpty().mapNotNull { raw ->
        val envelope = raw as? JsonObject ?: return@mapNotNull null
        val row = envelope["row"] as? JsonObject ?: return@mapNotNull null
        val peer = row["peer"] as? JsonObject ?: return@mapNotNull null
        val id = peer.text("device")
        Device(
            id, row.text("name"), envelope.text("kind"), row.text("about"), envelope.text("detail"),
            row.text("update"), envelope.text("handle").toLongOrNull(), row["ready"]?.jsonPrimitive?.booleanOrNull == true,
            row["playing"]?.jsonPrimitive?.booleanOrNull == true, away = false,
        )
    }
    val onlineIds = rows.map { it.id }.toSet()
    val devices = rows + roster.filter { !it.thisOne && it.id.content !in onlineIds }.map {
        Device(it.id.content, it.name, it.kind, snapshot?.away.orEmpty(), "", "", null, ready = false, playing = false, away = true)
    }
    val counts = (devices.map { it.name } + localName).groupingBy { it }.eachCount()
    val ownName = if (own != null && counts.getOrDefault(localName, 0) > 1) {
        val detail = stringResource(R.string.link_phone_number, own.id.content)
        "$localName ($detail)"
    } else localName
    val steering = snapshot?.steering
    val selected = snapshot?.selected?.text("device")
    val contents: @Composable () -> Unit = {
        LazyColumn(
            Modifier.fillMaxWidth().heightIn(max = 620.dp), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp),
        ) {
            account?.who?.takeIf { it.isNotEmpty() }?.let { who -> item { SignedInAs(who) } }
            item {
                BasicText(
                    stringResource(R.string.link_connect),
                    Modifier.padding(start = 8.dp, end = 8.dp, bottom = 12.dp).semantics { heading() },
                    style = Theme.type.heading.copy(color = colors.text),
                )
            }
            item {
                DeviceRow(
                    ownName, stringResource(R.string.link_this_phone),
                    ready = false, away = false, playing = false, onChoose = {}, onPause = {},
                )
            }
            if (reason != null) {
                item {
                    BasicText(
                        reason.words.orEmpty(), Modifier.padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = Theme.type.body.copy(color = colors.text),
                    )
                }
                if (reason.offline) item {
                    Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                        TextButton(
                            stringResource(R.string.turn_off_offline), primary = true, maxLines = Int.MAX_VALUE,
                            onClick = { graph.settings.update { it.copy(offline = false) } },
                        )
                    }
                }
            } else {
            if (steering != null) item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp)) {
                    BasicText(
                        steeringLabel(steering, snapshot.steeringStatus),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = Theme.type.rowTitle.copy(color = colors.text),
                    )
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (snapshot.controlsRemote) {
                            val playHere = stringResource(R.string.link_play_here)
                            val waiting = snapshot.playHereWaiting
                            TextButton(
                                playHere,
                                onClick = { link.playHere(snapshot.selected) },
                                enabled = !waiting,
                            )
                        }
                        TextButton(stringResource(R.string.link_stop_steering), onClick = link::detachLocal)
                    }
                }
            }
            val note = snapshot?.note ?: status?.words
            if (!note.isNullOrEmpty()) item {
                BasicText(note, Modifier.padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.body.copy(color = colors.muted))
            }
            val other = devices.filter { it.id != selected }
            items(other, key = { it.id }) { row ->
                val detail = if (counts.getOrDefault(row.name, 0) > 1) {
                    row.detail.ifEmpty {
                        stringResource(if (row.kind == "phone") R.string.link_phone_number else R.string.link_pc_number, row.id)
                    }
                } else null
                val name = if (detail == null) row.name else "${row.name} ($detail)"
                DeviceRow(
                    name, row.about,
                    ready = row.ready, away = row.away, playing = row.playing,
                    onChoose = { row.handle?.let { link.post(PhoneLink.effect("choose") { put("row", it) }) } },
                    onPause = { row.handle?.let { link.post(PhoneLink.effect("pause_row") { put("row", it) }) } },
                )
                if (row.update.isNotEmpty()) BasicText(
                    row.update, Modifier.padding(start = 42.dp, end = 8.dp, bottom = 8.dp),
                    style = Theme.type.caption.copy(color = colors.muted),
                )
            }
            if (devices.isEmpty()) item {
                BasicText(
                    stringResource(R.string.link_no_devices), Modifier.padding(8.dp),
                    style = Theme.type.body.copy(color = colors.muted),
                )
            }
            }
        }
    }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = sheet, containerColor = colors.base, contentColor = colors.text) {
        Box {
            contents()
            LinkToastHost(Modifier.align(Alignment.BottomCenter))
        }
    }
}

private data class Device(
    val id: String, val name: String, val kind: String, val about: String, val detail: String, val update: String,
    val handle: Long?, val ready: Boolean, val playing: Boolean, val away: Boolean,
)

@Composable
private fun DeviceRow(
    name: String,
    about: String,
    ready: Boolean,
    away: Boolean,
    playing: Boolean,
    onChoose: () -> Unit,
    onPause: () -> Unit,
) {
    val colors = Theme.colors
    Row(Modifier.fillMaxWidth().alpha(if (away) 0.58f else 1f), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 56.dp)
                .then(if (ready) Modifier.clickable(role = Role.Button, onClick = onChoose) else Modifier)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(R.drawable.ic_monitor_speaker, size = 22.dp, tint = colors.muted)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(name, style = Theme.type.rowTitle.copy(color = colors.text), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (about.isNotEmpty()) BasicText(about, style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (ready && playing) IconButton(R.drawable.ic_pause_fill, stringResource(R.string.link_pause_device, name), onPause, iconSize = 20.dp)
    }
}

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

/** The account as Settings shows it ("Name (email)"), for the head of a device list. */
@Composable
internal fun signedInAs(): String {
    val nexus = LocalUi.current.graph.nexus ?: return ""
    return nexus.shown.collectAsStateWithLifecycle().value?.who.orEmpty()
}
