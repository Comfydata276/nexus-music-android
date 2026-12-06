package org.medianexus.music.ui.settings

import org.medianexus.music.ui.shell.Confirmations
import org.medianexus.music.ui.shell.ConfirmWords
import org.medianexus.music.ui.shell.Host
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.medianexus.music.ui.parts.ToastDialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.ListeningResult
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.parts.retryCountdown
import org.medianexus.music.ui.parts.retryButtonWords
import org.medianexus.music.ui.parts.retryRemaining
import org.medianexus.music.ui.parts.Field
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.theme.Theme

@Composable
internal fun RecordingSetting(graph: Graph) {
    val nexus = graph.nexus ?: return
    val words by nexus.recordingWords.collectAsStateWithLifecycle()
    val recap by nexus.recapStatus.collectAsStateWithLifecycle()
    val notice = recap?.notice ?: words ?: return
    var open by remember(recap?.scope) { mutableStateOf(false) }
    val status = recap
    val detail = when {
        status == null -> ""
        status.accountFull -> stringResource(R.string.nexus_recap_full)
        status.confirmed -> stringResource(R.string.nexus_recap_accepted)
        status.notice != null -> stringResource(R.string.nexus_recap_available)
        else -> stringResource(R.string.nexus_recap_checking)
    }
    SettingRow(stringResource(R.string.nexus_records_title), detail) {
        TextButton(stringResource(R.string.nexus_records_read), onClick = {
            open = true
            status?.let { nexus.refreshRecap(it.scope) }
        })
    }
    if (open) {
        val close = { open = false }
        val ask = status?.takeIf { !it.confirmed && it.notice != null }
        ListeningDialogFrame(stringResource(R.string.nexus_records_title), close, actions = {
            if (ask == null) {
                TextButton(stringResource(R.string.nexus_listening_done), onClick = close, primary = true)
            } else {
                TextButton(stringResource(R.string.nexus_recap_later), onClick = close, enabled = !ask.accepting)
                TextButton(
                    stringResource(if (ask.accepting) R.string.nexus_recap_accepting else R.string.nexus_recap_accept),
                    enabled = !ask.accepting,
                    onClick = { nexus.acceptRecap(ask.scope) },
                    primary = true,
                )
            }
        }) {
            notice.substringAfter("\n\n").split("\n\n").forEach { paragraph ->
                ListeningText(paragraph)
            }
        }
    }
}

private data class HistoryMessage(val scope: AppScope, val words: String, val until: Long = 0)

@Composable
internal fun HistorySetting(graph: Graph) {
    val nexus = graph.nexus ?: return
    // (The session without `checking`: this setting does not show it, so a flip of it alone does
    // not redraw it. Review of P39, M3.)
    val whole = nexus.appSession.collectAsStateWithLifecycle()
    val session by remember(whole) { derivedStateOf { whole.value?.copy(checking = false) } }
    val scope = session?.scope
    val work = rememberCoroutineScope()
    var message by remember { mutableStateOf<HistoryMessage?>(null) }
    var deleteOpen by remember { mutableStateOf<AppScope?>(null) }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(scope, deleting) {
        if (!deleting && deleteOpen != scope) deleteOpen = null
    }

    val confirmation = remember(nexus) { Confirmations() }
    confirmation.Host()
    val currentMessage = message?.takeIf { it.scope == scope }
    val waitUntil = currentMessage?.until ?: 0L
    val waiting = retryCountdown(waitUntil)
    SettingRow(stringResource(R.string.nexus_history_title), stringResource(R.string.nexus_history_setting_detail)) {
        TextButton(StatsWords["delete_history"], onClick = {
            confirmation.ask(ConfirmWords.history(), valid = { scope != null && nexus.appSession.value?.scope == scope }) {
                message = null
                deleteOpen = scope
            }
        },
            enabled = session?.verified == true && session?.offline == false && !deleting && waiting == 0L,
            danger = true)
    }
    val deletion = deleteOpen
    if (deletion == null) {
        currentMessage?.let { ListeningText(it.words, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        return
    }
    if (!deleting && deletion != scope) return
    DeleteHistory(deleting, currentMessage?.words.orEmpty(), waiting, waitUntil,
        close = { if (!deleting) { deleteOpen = null; if (waiting == 0L) message = null } },
        delete = { password ->
            if (!deleting && nexus.appSession.value?.scope == deletion) {
                deleting = true
                message = null
                work.launch {
                    val outcome = nexus.listening.delete(deletion, password)
                    val now = nexus.appSession.value?.scope
                    when {
                        outcome is ListeningResult.Done && now == outcome.value -> {
                            message = HistoryMessage(outcome.value, StatsWords["deleted"])
                            deleteOpen = null
                        }
                        outcome is ListeningResult.Error && now != null && now == outcome.owner -> {
                            message = HistoryMessage(now, outcome.words)
                            deleteOpen = null
                        }
                        outcome is ListeningResult.Error && now == deletion -> {
                            val until = outcome.waitS?.let { android.os.SystemClock.elapsedRealtime() + it * 1_000 } ?: 0L
                            message = HistoryMessage(deletion, outcome.words, until)
                        }
                        else -> deleteOpen = null
                    }
                    deleting = false
                }
            }
        },
    )
}

@Composable
private fun DeleteHistory(
    working: Boolean, words: String, wait: Long, waitUntil: Long, close: () -> Unit, delete: (String) -> Unit,
) {
    val password = remember { TextFieldState() }
    fun clear() {
        password.clearText()
        password.undoState.clearHistory()
    }
    DisposableEffect(password) { onDispose { clear() } }
    val submit = {
        if (!working && retryRemaining(waitUntil) == 0L && password.text.isNotEmpty()) {
            delete(password.text.toString())
            clear()
        }
    }
    ListeningDialogFrame(ConfirmWords.history().title, close, dismissible = false, scrollAll = true, actions = {
        TextButton(stringResource(R.string.cancel), onClick = close, enabled = !working)
        TextButton(
            if (wait > 0L) remember(wait) { retryButtonWords(wait) }
            else stringResource(if (working) R.string.nexus_history_deleting else R.string.nexus_history_delete),
            onClick = submit, enabled = !working && wait == 0L && password.text.isNotEmpty(), danger = true, loading = working, maxLines = Int.MAX_VALUE,
        )
    }) {
        ListeningText(ConfirmWords.historyPassword())
        val label = stringResource(R.string.nexus_history_password)
        Field(password, label, placeholder = label, secret = true, enabled = !working,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done))
        if (words.isNotEmpty()) ListeningText(words, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ListeningDialogFrame(
    title: String,
    close: () -> Unit,
    dismissible: Boolean = true,
    scrollAll: Boolean = false,
    actions: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    ToastDialog(onDismissRequest = close, properties = DialogProperties(dismissOnBackPress = dismissible, dismissOnClickOutside = dismissible)) {
        val scroll = rememberScrollState()
        val frameScroll = if (scrollAll) Modifier.verticalScroll(scroll) else Modifier
        Column(
            Modifier.fillMaxWidth().heightIn(max = 620.dp)
                .background(Theme.colors.raised, RoundedCornerShape(12.dp))
                .then(frameScroll)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BasicText(title, Modifier.semantics { heading() }, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
            val bodyScroll = if (scrollAll) Modifier else Modifier.weight(1f, fill = false).verticalScroll(scroll)
            Column(bodyScroll, verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { actions() }
        }
    }
}

@Composable
internal fun ListeningText(text: String, modifier: Modifier = Modifier) {
    BasicText(text, modifier, style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
}
