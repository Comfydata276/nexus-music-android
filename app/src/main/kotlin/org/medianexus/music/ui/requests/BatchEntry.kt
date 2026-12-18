package org.medianexus.music.ui.requests

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import org.medianexus.music.R
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.ToastDialog
import org.medianexus.music.ui.parts.Toggle
import org.medianexus.music.ui.settings.ListeningText
import org.medianexus.music.ui.theme.Theme

/** Minimum available width for placing Cancel and Request beside the batch field (leaves >= 220 dp
 *  for the field even at 2.0x text scale, where the two buttons plus padding take ~349 dp). */
internal val BATCH_SIDEWAYS_MIN_WIDTH = 560.dp

/** Maximum available height below which the sideways layout is preferred when wide enough. */
internal val BATCH_SIDEWAYS_MAX_HEIGHT = 480.dp

/** Choose the sideways layout only when the box actually gets enough width beside the pinned
 *  buttons and vertical height is tight; never from device orientation alone. */
internal fun useSidewaysBatchLayout(availableWidth: Dp, availableHeight: Dp): Boolean =
    availableWidth >= BATCH_SIDEWAYS_MIN_WIDTH && availableHeight < BATCH_SIDEWAYS_MAX_HEIGHT

/** The narrowest phone on its side, once the bars, a cutout and the margins are off: a 16:9 phone
 *  at the Largest display size (492x277 dp) is 396 dp. Under 360 the buttons would crowd the field. */
internal val BATCH_SIDEWAYS_PHONE_MIN_WIDTH = 360.dp

/** How much wider than tall the box is on a phone on its side: 1.57 at the least (a 16:9 phone
 *  with its bar and a cutout at the side, 460x289 dp at Large), 1.6 to 2.0 otherwise. A box closer
 *  to square (411x365, 444x380) is a split screen or a window, never a phone on its side. */
internal const val BATCH_SIDEWAYS_PHONE_SHAPE = 1.4f

/**
 * B2: the rule with the window's place. Split screen, picture-in-picture and free windows keep the
 * 560 dp line exactly ([useSidewaysBatchLayout] above): a third of an upright phone in split screen
 * can be as wide and short as a small phone on its side, and is upright as before. With the whole
 * screen, a box under 480 dp tall (the keyboard added back) and at least 1.4 times as wide as it
 * is tall can only be a phone on its side: sideways from 360 dp, so a small 16:9 phone at a large
 * display size, under 560 dp once its navigation bar's side inset is off, gets its field and
 * buttons side by side (the upright card left it a sliver with the keyboard up). Upright phones
 * are taller than wide; tablets and open foldables are 480 dp tall or more: neither changes.
 */
internal fun useSidewaysBatchLayout(availableWidth: Dp, availableHeight: Dp, wholeScreen: Boolean): Boolean =
    useSidewaysBatchLayout(availableWidth, availableHeight) ||
        (wholeScreen && availableHeight < BATCH_SIDEWAYS_MAX_HEIGHT &&
            availableWidth >= availableHeight * BATCH_SIDEWAYS_PHONE_SHAPE && availableWidth >= BATCH_SIDEWAYS_PHONE_MIN_WIDTH)

/** Whether the app has the whole screen (not split screen, picture-in-picture or a free window). */
@Composable
private fun wholeScreen(): Boolean {
    androidx.compose.ui.platform.LocalConfiguration.current // read again on every configuration change
    var context = androidx.compose.ui.platform.LocalContext.current
    while (context !is android.app.Activity && context is android.content.ContextWrapper) context = context.baseContext
    return (context as? android.app.Activity)?.isInMultiWindowMode != true
}

@OptIn(ExperimentalLayoutApi::class)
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
    val detail = stringResource(R.string.nexus_batch_detail)
    val labels = stringResource(R.string.nexus_batch_lines)
    val singles = stringResource(R.string.nexus_batch_singles)
    val uprightScroll = rememberScrollState()
    val bodyScroll = rememberScrollState()
    val actionsScroll = rememberScrollState()
    val whole = wholeScreen()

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

    // One dialog window and one Layout holding the content column in a fixed slot so switching
    // between upright and sideways on rotation never detaches the BasicTextField, preserving
    // focus, cursor position, and whether the on-screen keyboard is up or down.
    ToastDialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 8.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val density = LocalDensity.current
            val barsAndCutout = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            val imeExtraHeight = with(density) {
                WindowInsets.ime.exclude(barsAndCutout).let { it.getTop(density) + it.getBottom(density) }.toDp()
            }
            val sideways = useSidewaysBatchLayout(maxWidth, maxHeight + imeExtraHeight, whole)
            val cardModifier = if (sideways) {
                // On a wide, short window (e.g. a phone on its side with the keyboard up, where
                // safe height can be as little as 66 dp): keep outer/inner vertical padding minimal
                // so Cancel and Request stay whole and tappable beside the field.
                Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .background(Theme.colors.raised, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 2.dp)
            } else {
                Modifier
                    .padding(vertical = 8.dp)
                    .widthIn(max = 320.dp)
                    .fillMaxWidth()
                    .heightIn(max = 620.dp)
                    .background(Theme.colors.raised, RoundedCornerShape(12.dp))
                    .verticalScroll(uprightScroll)
                    .padding(20.dp)
            }
            Layout(
                modifier = cardModifier,
                content = {
                    Column(
                        Modifier.then(if (sideways) Modifier.verticalScroll(bodyScroll).padding(vertical = 6.dp) else Modifier),
                        verticalArrangement = Arrangement.spacedBy(if (sideways) 8.dp else 12.dp),
                    ) {
                        BasicText(title, Modifier.semantics { heading() }, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
                        ListeningText(detail)
                        BasicTextField(
                            state,
                            Modifier.fillMaxWidth().background(Theme.colors.base, RoundedCornerShape(8.dp)).padding(8.dp)
                                .semantics { contentDescription = labels },
                            textStyle = Theme.type.rowDetail.copy(color = Theme.colors.text),
                            cursorBrush = SolidColor(Theme.colors.accentBright),
                            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = if (sideways) 2 else 4, maxHeightInLines = 8),
                        )
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            BasicText(singles, Modifier.weight(1f), style = Theme.type.rowDetail.copy(color = Theme.colors.text))
                            Toggle(includeSingles, setSingles, singles, enabled = !savingPreference)
                        }
                    }
                    if (sideways) {
                        Row(Modifier.verticalScroll(actionsScroll), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            actions()
                        }
                    } else {
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) { actions() }
                    }
                },
            ) { measurables, constraints ->
                val contentMeasurable = measurables[0]
                val actionsMeasurable = measurables[1]
                if (sideways) {
                    val gapPx = 12.dp.roundToPx()
                    val actionsPlaceable = actionsMeasurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                    val contentWidth = (constraints.maxWidth - actionsPlaceable.width - gapPx).coerceAtLeast(0)
                    val contentPlaceable = contentMeasurable.measure(
                        constraints.copy(minWidth = contentWidth, maxWidth = contentWidth, minHeight = 0),
                    )
                    val height = maxOf(contentPlaceable.height, actionsPlaceable.height)
                        .coerceIn(constraints.minHeight, constraints.maxHeight)
                    layout(constraints.maxWidth, height) {
                        contentPlaceable.placeRelative(0, (height - contentPlaceable.height) / 2)
                        actionsPlaceable.placeRelative(contentWidth + gapPx, (height - actionsPlaceable.height) / 2)
                    }
                } else {
                    val gapPx = 14.dp.roundToPx()
                    val childConstraints = constraints.copy(
                        minWidth = constraints.maxWidth,
                        maxWidth = constraints.maxWidth,
                        minHeight = 0,
                    )
                    val contentPlaceable = contentMeasurable.measure(childConstraints)
                    val actionsPlaceable = actionsMeasurable.measure(childConstraints)
                    val height = (contentPlaceable.height + gapPx + actionsPlaceable.height)
                        .coerceIn(constraints.minHeight, constraints.maxHeight)
                    layout(constraints.maxWidth, height) {
                        contentPlaceable.placeRelative(0, 0)
                        actionsPlaceable.placeRelative(0, contentPlaceable.height + gapPx)
                    }
                }
            }
        }
    }
}
