package org.medianexus.music.ui.requests

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import org.medianexus.music.R
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.ToastDialog
import org.medianexus.music.ui.parts.Toggle
import org.medianexus.music.ui.settings.ListeningDialogFrame
import org.medianexus.music.ui.settings.ListeningText
import org.medianexus.music.ui.shell.sidewaysPhone
import org.medianexus.music.ui.theme.Theme

@Composable
internal fun BatchEntry(
    includeSingles: Boolean,
    savingPreference: Boolean,
    setSingles: (Boolean) -> Unit,
    close: () -> Unit,
    submit: (String) -> Unit,
) {
    val state = rememberTextFieldState()
    val title = stringResource(R.string.nexus_batch_request)
    val labels = stringResource(R.string.nexus_batch_lines)
    val sideways = sidewaysPhone()
    val actions: @Composable () -> Unit = {
        TextButton(stringResource(R.string.cancel), onClick = close, maxLines = Int.MAX_VALUE)
        TextButton(
            stringResource(R.string.nexus_batch_send),
            primary = true,
            enabled = state.text.isNotBlank() && !savingPreference,
            maxLines = Int.MAX_VALUE,
            onClick = { submit(state.text.toString()) },
        )
    }
    val body: @Composable () -> Unit = {
        ListeningText(stringResource(R.string.nexus_batch_detail))
        BasicTextField(
            state,
            Modifier.fillMaxWidth().background(Theme.colors.base, RoundedCornerShape(8.dp)).padding(8.dp)
                .semantics { contentDescription = labels },
            textStyle = Theme.type.rowDetail.copy(color = Theme.colors.text),
            cursorBrush = SolidColor(Theme.colors.accentBright),
            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = if (sideways) 2 else 4, maxHeightInLines = 8),
        )
        val singles = stringResource(R.string.nexus_batch_singles)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(singles, Modifier.weight(1f), style = Theme.type.rowDetail.copy(color = Theme.colors.text))
            Toggle(includeSingles, setSingles, singles, enabled = !savingPreference)
        }
    }
    if (sideways) {
        // On a phone on its side with the keyboard up, safe height can be as little as 66 dp: keep
        // outer/inner vertical padding minimal and allow the button row to scroll if text scales
        // past the viewport so Cancel and Request stay whole and tappable without closing the IME.
        ToastDialog(
            onDismissRequest = close,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 8.dp),
        ) {
            Row(
                Modifier.widthIn(max = 680.dp).fillMaxWidth().background(Theme.colors.raised, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BasicText(title, Modifier.semantics { heading() }, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
                    body()
                }
                Row(Modifier.verticalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
            }
        }
        return
    }
    ListeningDialogFrame(title, close, scrollAll = true, aboveKeyboard = true, actions = actions, content = body)
}
