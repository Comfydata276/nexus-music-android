package org.medianexus.music.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.theme.Theme

/**
 * The saved file's part kept on this phone and not sent (review of P43, 2): the Play takeovers'
 * count and the signed-in account's last refusals, under [heading]; nothing when there are none.
 */
internal fun keptOnPhone(heading: String, fallbacks: String?, refusalsHeading: String, refusals: List<String>): String {
    val parts = listOfNotNull(fallbacks, refusals.takeIf { it.isNotEmpty() }?.let { (listOf(refusalsHeading) + it).joinToString("\n") })
    return if (parts.isEmpty()) "" else (listOf(heading) + parts).joinToString("\n") + "\n\n"
}

/**
 * The car record and the app's detailed log as kept on this phone (P77), in plain words and
 * with nothing identifying: shown on the page and put in the saved file, never sent. Read off
 * the main thread.
 */
internal fun carParts(graph: Graph): String =
    graph.carLog.section() + "\n\n" + graph.linkLog.section() + "\n\n" + org.medianexus.music.KeptLines.section(graph.diagnostics.entries()) + "\n\n"

/** The canonical report stored on this phone, with an export of the same UTF-8 text. */
@Composable
fun DiagnosticsPage(graph: Graph, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val diagnostics = graph.recording.diagnostics
    val report by diagnostics.page.collectAsStateWithLifecycle()
    LaunchedEffect(diagnostics) { diagnostics.refresh() }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) diagnostics.export(kept = {
            // The part kept on this phone, as the page shows it, at the top of the saved file.
            val linked = graph.phoneLink != null
            keptOnPhone(
                resources.getString(R.string.diagnostics_kept_heading),
                (if (linked) graph.diagnostics.entries().firstOrNull { it.text == Graph.LINK_FALLBACK_NOTE }?.count ?: 0 else 0)
                    .takeIf { it > 0 }?.let { resources.getString(R.string.diagnostics_link_fallbacks, it) },
                resources.getString(R.string.diagnostics_link_refusals),
                if (linked) graph.linkRefusals.lines.value else emptyList(),
            ) + carParts(graph)
        }) { context.contentResolver.openOutputStream(uri, "wt") }
    }
    Column(Modifier.fillMaxSize()) {
        TitleBar(stringResource(R.string.diagnostics_what_sent), onBack = onBack) {
            if (report != null) TextButton(stringResource(R.string.diagnostics_export), onClick = { export.launch("Nexus Music Diagnostics.txt") })
        }
        SelectionContainer(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            val style = Theme.type.rowDetail.copy(color = Theme.colors.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp)
            Column(Modifier.padding(horizontal = Theme.dimens.pagePad).padding(bottom = 32.dp)) {
                // The car record and the detailed log, kept on this phone (P77).
                val logRevision by graph.diagnostics.changes.collectAsStateWithLifecycle()
                val car by produceState<String?>(null, logRevision) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { carParts(graph) }
                }
                car?.let { BasicText(it.trimEnd(), Modifier.padding(bottom = 12.dp), style = style) }
                if (graph.phoneLink != null) {
                    val local = graph.diagnostics
                    val revision by local.changes.collectAsStateWithLifecycle()
                    val fallbacks = remember(local, revision) {
                        local.entries().firstOrNull { it.text == Graph.LINK_FALLBACK_NOTE }?.count ?: 0
                    }
                    if (fallbacks > 0) {
                        BasicText(stringResource(R.string.diagnostics_link_fallbacks, fallbacks), Modifier.padding(bottom = 12.dp), style = style)
                    }
                    // The signed-in account's last refused moves (P43 item 3, C36): kept on this
                    // phone, in the account's own folder.
                    val refusals by graph.linkRefusals.lines.collectAsStateWithLifecycle()
                    if (refusals.isNotEmpty()) {
                        BasicText((listOf(stringResource(R.string.diagnostics_link_refusals)) + refusals).joinToString("\n"),
                            Modifier.padding(bottom = 12.dp), style = style)
                    }
                }
                BasicText(report ?: stringResource(R.string.diagnostics_loading_report), style = style)
            }
        }
    }
}
