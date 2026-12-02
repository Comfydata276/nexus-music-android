package org.medianexus.music.ui.settings

import org.medianexus.music.ui.shell.Confirmations
import org.medianexus.music.ui.shell.ConfirmWords
import org.medianexus.music.ui.shell.Host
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
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.nexus.LiveDriver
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
    val appSession by nexus.appSession.collectAsStateWithLifecycle()
    val confirmation = remember(nexus, shown.who, appSession?.scope) { Confirmations() }
    fun askAccount(question: org.medianexus.music.ui.shell.Question, deed: () -> Unit) {
        val session = nexus.appSession.value?.scope
        val owner = nexus.shown.value?.who
        confirmation.ask(question, valid = {
            nexus.shown.value?.screen == "signed_in" && nexus.shown.value?.who == owner &&
                nexus.appSession.value?.scope == session
        }, deed = deed)
    }
    SettingRow(shown.who.orEmpty(), shown.row) {
        TextButton(stringResource(R.string.sign_out), onClick = {
            val pending = graph.accounts.state.value?.downloads?.pendingCount() ?: 0
            askAccount(ConfirmWords.signOut(pending)) {
                nexus.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
            }
        })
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
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val status = nexus.liveStatus?.collectAsStateWithLifecycle()?.value
    // (One-host mode: linking off at the server is said by core's line below, not twice.)
    val linkingOff = org.medianexus.music.ui.link.oneHost && status?.state == "unsupported"
    if (!settings.offline) SharingStatus(graph, status?.takeUnless { linkingOff }, linkingOff)
    if (org.medianexus.music.ui.link.oneHost) {
        // Core's words, kept with no line too: linking off at the server opens none (X6 fault 6).
        val line = org.medianexus.music.ui.link.LocalHostLink.current?.settingsLine?.collectAsStateWithLifecycle()?.value
        org.medianexus.music.ui.link.HostSettingsLine(line.orEmpty())
    }
    if (graph.phoneLink != null && liveSupported) {
        val volume = stringResource(R.string.link_volume_permission)
        SettingRow(volume, stringResource(R.string.link_volume_permission_detail)) {
            Toggle(settings.linkVolume, { on -> graph.settings.update { it.copy(linkVolume = on) } }, volume)
        }
    }

    HistorySetting(graph)
    DeviceNameSetting(graph, shown.devices.rows.firstOrNull { it.thisOne }?.name)

    // ---- Your devices -------------------------------------------------------------------
    SettingHeading(stringResource(R.string.your_devices))
    val devices = shown.devices
    if (devices.state == "not_asked") {
        SettingRow(stringResource(R.string.your_devices), stringResource(R.string.your_devices_detail)) {
            TextButton(stringResource(R.string.show), onClick = { nexus.waitingForServer(); nexus.press(buildJsonObject { put("open_devices", buildJsonObject {}) }) })
        }
    } else {
        for (row in devices.rows) {
            SettingRow(row.name, row.seen) {
                if (row.canForceOut) {
                    TextButton(
                        stringResource(if (row.working) R.string.forcing_out else R.string.force_out),
                        onClick = {
                            askAccount(ConfirmWords.device(row.name)) {
                                nexus.waitingForServer()
                                nexus.press(buildJsonObject { put("force_out", buildJsonObject { put("device", row.id) }) })
                            }
                        },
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
            onClick = { nexus.waitingForServer(); nexus.press(buildJsonObject { put("open_devices", buildJsonObject {}) }) },
            loading = devices.state == "working",
        )
    }

    // ---- Change password ----------------------------------------------------------------
    SettingHeading(stringResource(R.string.change_password))
    ChangePassword(graph, shown.password)
    confirmation.Host()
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
private fun SharingStatus(graph: Graph, status: LiveDriver.Status?, linkingOff: Boolean = false) {
    val account by graph.accounts.state.collectAsStateWithLifecycle()
    val mode = account?.sharingMode?.collectAsStateWithLifecycle()?.value
    val refusal = account?.sharingProfile?.seedRefusal?.collectAsStateWithLifecycle()?.value
    val blocked = account?.sharingProfile?.blocked?.collectAsStateWithLifecycle()?.value == true
    val recordNotice = account?.sharingRecordNotice?.collectAsStateWithLifecycle()?.value
    val clockWrong = account?.step?.clockWrong?.collectAsStateWithLifecycle()?.value == true
    val context = androidx.compose.ui.platform.LocalContext.current
    val words = sharingIssue(mode, refusal, blocked, recordNotice, clockWrong, status, context::getString, linkingOff)
    words?.let {
        BasicText(it, Modifier.padding(vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
    }
}

/** Pick one account issue, preferring a local problem that needs the person's attention. */
internal fun sharingIssue(
    mode: SharingMode?,
    refusal: String?,
    blocked: Boolean,
    recordNotice: String?,
    clockWrong: Boolean,
    status: LiveDriver.Status?,
    words: (Int) -> String,
    /** One-host mode with linking off at the server: core's own line says it, and only that
     *  (the lead's ruling on P28's question 3), not also that sharing waits. */
    linkingOff: Boolean = false,
): String? = when {
    blocked || mode == SharingMode.BLOCKED -> words(R.string.sharing_blocked)
    !refusal.isNullOrBlank() -> refusal
    clockWrong || recordNotice == "clock" -> words(R.string.keep_in_step_clock)
    recordNotice == "future_edit" -> words(R.string.sharing_held_future)
    recordNotice == "account_full" -> words(R.string.sharing_held_full)
    recordNotice == "before_horizon" -> words(R.string.sharing_held_older)
    mode == SharingMode.UNAVAILABLE && !linkingOff -> words(R.string.sharing_unavailable)
    linkingOff -> null
    mode == SharingMode.HELLO -> words(R.string.sharing_hello)
    status?.state == "unsupported" || status?.state == "unavailable" ||
        status?.state == "reopening" -> status.words
    else -> null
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
        nexus.waitingForServer()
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
        BasicText(ConfirmWords.passwordChange(), style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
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
