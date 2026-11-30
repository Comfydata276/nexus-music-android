package org.medianexus.music.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.medianexus.music.AccountGraph.SharingMode
import org.medianexus.music.BuildConfig
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.nexus.NexusShown
import org.medianexus.music.ui.parts.PasswordMatch
import org.medianexus.music.ui.parts.passwordConfirmation
import org.medianexus.music.ui.parts.retryButtonWords
import org.medianexus.music.ui.parts.retryCountdown
import org.medianexus.music.ui.parts.retryRemaining
import org.medianexus.music.ui.parts.Field
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.Toggle
import org.medianexus.music.ui.theme.Theme

/** What the Nexus server's machine shows now; null until it has started. */
@Composable
internal fun nexusShown(graph: Graph): NexusShown? {
    val shown by produceState<NexusShown?>(null, graph) {
        // (It is made once the app has started, off the main thread: looked for until then.)
        while (graph.nexus == null) kotlinx.coroutines.delay(250)
        graph.nexus!!.shown.collect { value = it }
    }
    return shown
}

/**
 * **The account, as the Nexus server's machine shows it** (the backend design's 8.7, 8.10 and
 * section 17): who is signed in, with Sign out; the one row for the server ("Nexus server:
 * connected", "not reachable since 14:02. Your music plays as usual"); what is to be said about
 * the music sign-in; the person's devices, any of which can be forced out; and changing the
 * password. **Every sentence is the machine's**: the phone draws them, in Windows' order, and
 * says what was pressed.
 */
@Composable
internal fun NexusAccount(graph: Graph) {
    val shown = nexusShown(graph) ?: return
    val nexus = graph.nexus ?: return
    val colors = Theme.colors
    SettingRow(shown.who.orEmpty(), shown.row) {
        TextButton(stringResource(R.string.sign_out), onClick = { nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) }) })
    }
    shown.music?.let { said ->
        BasicText(said, Modifier.padding(vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.rowDetail.copy(color = colors.warm))
    }
    // **Where the machine says the local-network permission may be why** (either server's
    // address, whatever asked): a way to give it, here too (6.4).
    if (shown.askPermission || shown.musicAskPermission) {
        val ask = org.medianexus.music.ui.shell.rememberLocalNetworkAsk(graph.localAccess)
        BasicText(stringResource(R.string.local_network_refused), Modifier.padding(vertical = 6.dp), style = Theme.type.rowDetail.copy(color = colors.warm))
        TextButton(stringResource(R.string.allow), onClick = { ask(null) })
    }

    val requests by graph.requestsRouter.access.collectAsStateWithLifecycle()
    val activeAccount by graph.accounts.state.collectAsStateWithLifecycle()
    if (requests.disabled && requests.scope?.person == activeAccount?.account?.nexusPerson) {
        BasicText(org.medianexus.music.requests.RequestsWords["disabled"], Modifier.padding(vertical = 6.dp),
            style = Theme.type.rowDetail.copy(color = colors.muted))
    }

    val liveSupported by nexus.liveSupported.collectAsStateWithLifecycle()
    if (graph.phoneLink != null && liveSupported) {
        val settings by graph.settings.state.collectAsStateWithLifecycle()
        val status = nexus.liveStatus?.collectAsStateWithLifecycle()?.value
        val link = stringResource(R.string.link_my_devices)
        val help = stringResource(R.string.link_my_devices_detail)
        SettingRow(link, listOfNotNull(help, status?.words).joinToString(" ")) {
            Toggle(settings.linkMyDevices, { on ->
                if (!on) graph.phoneLink.detachLocal()
                graph.settings.update { it.copy(linkMyDevices = on) }
            }, link)
        }
        if (settings.linkMyDevices) {
            val volume = stringResource(R.string.link_volume_permission)
            SettingRow(volume, stringResource(R.string.link_volume_permission_detail), nested = true) {
                Toggle(settings.linkVolume, { on -> graph.settings.update { it.copy(linkVolume = on) } }, volume)
            }
        }
    }

    KeepInStep(graph)
    HistorySetting(graph)
    DeviceNameSetting(graph, shown.devices.rows.firstOrNull { it.thisOne }?.name)

    // ---- Your devices -------------------------------------------------------------------
    SettingHeading(stringResource(R.string.your_devices))
    val devices = shown.devices
    if (devices.state == "not_asked") {
        SettingRow(stringResource(R.string.your_devices), stringResource(R.string.your_devices_detail)) {
            TextButton(stringResource(R.string.show), onClick = { nexus.press(buildJsonObject { put("open_devices", buildJsonObject {}) }) })
        }
    } else {
        for (row in devices.rows) {
            SettingRow(row.name, row.seen) {
                if (row.canForceOut) {
                    TextButton(
                        stringResource(if (row.working) R.string.forcing_out else R.string.force_out),
                        onClick = { nexus.press(buildJsonObject { put("force_out", buildJsonObject { put("device", row.id) }) }) },
                        danger = true,
                        enabled = !row.working,
                        loading = row.working,
                    )
                }
            }
        }
        if (devices.words.isNotEmpty()) {
            BasicText(devices.words, Modifier.padding(vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.rowDetail.copy(color = colors.muted))
        }
        TextButton(
            stringResource(R.string.refresh),
            onClick = { nexus.press(buildJsonObject { put("open_devices", buildJsonObject {}) }) },
            loading = devices.state == "working",
        )
    }

    // ---- Change password ----------------------------------------------------------------
    SettingHeading(stringResource(R.string.change_password))
    ChangePassword(graph, shown.password)
}

@Composable
private fun DeviceNameSetting(graph: Graph, registeredName: String?) {
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val defaultName = remember(context) { Graph.deviceName(context) }
    val name = settings.deviceName.ifBlank { registeredName ?: defaultName }
    val field = remember(name) { TextFieldState(name) }
    val title = stringResource(R.string.device_name)
    val typed = field.text.toString()
    fun save() {
        val chosen = typed.trim().take(64).ifEmpty { defaultName }
        graph.settings.update { it.copy(deviceName = chosen) }
        field.setTextAndPlaceCursorAtEnd(chosen)
    }
    SettingRow(title, stringResource(R.string.device_name_detail), stacked = true) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Field(field, title, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), onKeyboardAction = { save() })
            TextButton(stringResource(R.string.save), onClick = ::save, enabled = typed != name)
        }
    }
}

@Composable
private fun KeepInStep(graph: Graph) {
    if (!org.medianexus.music.sync.InStepBuild.on) return
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val inStep = stringResource(R.string.keep_in_step)
    // Said under it while this phone's clock disagrees with the server's: what changes here
    // is kept, and shared once the clock is right.
    val account by graph.accounts.state.collectAsStateWithLifecycle()
    val clockWrong by (account?.step?.clockWrong ?: androidx.compose.runtime.remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsStateWithLifecycle()
    val route by (account?.sharingMode ?: androidx.compose.runtime.remember {
        kotlinx.coroutines.flow.MutableStateFlow(SharingMode.LEGACY)
    }).collectAsStateWithLifecycle()
    val refusal by (account?.sharingProfile?.seedRefusal ?: androidx.compose.runtime.remember {
        kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    }).collectAsStateWithLifecycle()
    val blocked by (account?.sharingProfile?.blocked ?: androidx.compose.runtime.remember {
        kotlinx.coroutines.flow.MutableStateFlow(false)
    }).collectAsStateWithLifecycle()
    val mode = if (blocked) SharingMode.BLOCKED else route
    val words = when (mode) {
        SharingMode.BLOCKED -> stringResource(R.string.sharing_blocked)
        SharingMode.OFFLINE -> stringResource(R.string.sharing_offline)
        SharingMode.BUILD -> stringResource(R.string.sharing_build)
        SharingMode.HELLO -> stringResource(R.string.sharing_hello)
        SharingMode.UNAVAILABLE -> stringResource(R.string.sharing_unavailable)
        SharingMode.LEGACY -> if (settings.sync) {
            if (BuildConfig.NEXUS_LIVE && refusal != null) refusal.orEmpty()
            else if (clockWrong) stringResource(R.string.keep_in_step_clock) else ""
        } else ""
        SharingMode.NEXUS -> ""
    }
    val recordNotice by (account?.sharingRecordNotice ?: androidx.compose.runtime.remember {
        kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    }).collectAsStateWithLifecycle()
    val waiting = when (recordNotice) {
        "clock" -> stringResource(R.string.keep_in_step_clock)
        "future_edit" -> stringResource(R.string.sharing_held_future)
        "account_full" -> stringResource(R.string.sharing_held_full)
        "before_horizon" -> stringResource(R.string.sharing_held_older)
        else -> ""
    }
    val detail = if (mode == SharingMode.LEGACY) R.string.keep_in_step_detail else R.string.keep_in_step_nexus_detail
    SettingRow(inStep, listOf(stringResource(detail), words, waiting).filter { it.isNotBlank() }.joinToString(" ")) {
        Toggle(settings.sync, { on -> graph.settings.update { it.copy(sync = on) } }, inStep)
    }
}

/**
 * The present password and a new one typed twice. **Kept in memory only, and only for as long as
 * this is on the screen** (the design's R5: the app keeps a session, never a password): not in
 * the saved state Android may write out, and wiped, with its undo history, when it goes, and as
 * soon as it has been handed to the machine.
 */
@Composable
private fun ChangePassword(graph: Graph, said: NexusShown.Said) {
    val nexus = graph.nexus ?: return
    val current = remember { TextFieldState() }
    val new = remember { TextFieldState() }
    val again = remember { TextFieldState() }
    DisposableEffect(Unit) {
        onDispose { listOf(current, new, again).forEach { it.clearText(); it.undoState.clearHistory() } }
    }
    var open by rememberSaveable { mutableStateOf(false) }
    var claimed by remember { mutableStateOf(false) }
    val working = said.state == "working"
    val wait = retryCountdown(said.retryAt)
    LaunchedEffect(said.attempt, said.state) {
        claimed = false
        if (said.state == "changed") open = false
    }
    LaunchedEffect(claimed) {
        if (claimed) {
            kotlinx.coroutines.delay(2_000)
            claimed = false
        }
    }
    if (!open) {
        SettingRow(stringResource(R.string.change_password), stringResource(R.string.change_password_detail)) {
            TextButton(stringResource(R.string.change), onClick = { open = true })
        }
        return
    }
    val confirmation = passwordConfirmation(new, again)
    val ready = !working && !claimed && wait == 0L && current.text.isNotEmpty() && confirmation.canSubmit
    fun wipe() = listOf(current, new, again).forEach { it.clearText(); it.undoState.clearHistory() }
    fun submit() {
        if (!ready || claimed || retryRemaining(said.retryAt) != 0L) return
        claimed = true
        nexus.press(buildJsonObject {
            put("change_password", buildJsonObject {
                put("current", current.text.toString())
                put("new", new.text.toString())
                put("again", again.text.toString())
            })
        })
        wipe()
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val password = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next)
        BasicText(stringResource(R.string.current_password), style = Theme.type.label.copy(color = Theme.colors.text))
        Field(current, stringResource(R.string.current_password), secret = true, keyboardOptions = password, enabled = !working)
        BasicText(stringResource(R.string.new_password), style = Theme.type.label.copy(color = Theme.colors.text))
        Field(new, stringResource(R.string.new_password), secret = true, keyboardOptions = password, enabled = !working)
        BasicText(stringResource(R.string.password_again), style = Theme.type.label.copy(color = Theme.colors.text))
        Field(again, stringResource(R.string.password_again), secret = true, keyboardOptions = password.copy(imeAction = ImeAction.Done),
            onKeyboardAction = { submit() }, enabled = !working)
        PasswordMatch(confirmation)
        if (wait > 0L) {
            BasicText(said.words, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.rowDetail.copy(color = Theme.colors.danger))
        }
        TextButton(
            if (wait > 0L) remember(wait) { retryButtonWords(wait) } else stringResource(if (working) R.string.saving else R.string.change_password),
            onClick = ::submit,
            modifier = Modifier.fillMaxWidth(),
            primary = true,
            enabled = ready,
            loading = working,
        )
        TextButton(stringResource(R.string.cancel), onClick = {
            wipe()
            claimed = false
            open = false
        }, modifier = Modifier.fillMaxWidth(), enabled = !working)
        Spacer(Modifier.height(4.dp))
    }
}
