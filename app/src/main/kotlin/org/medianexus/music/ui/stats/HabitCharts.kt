package org.medianexus.music.ui.stats

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import org.medianexus.music.ui.theme.Theme

/** Standalone listening-habit charts and trailing warning note; respects the parent viewport. */
@Composable
internal fun HabitChartsSection(view: HabitsView, onMonth: (String) -> Unit, modifier: Modifier = Modifier) {
    if (view.habits.isEmpty() && view.habitsNote.isBlank()) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        view.habits.forEach { chart -> HabitChartCard(chart, onMonth) }
        if (view.habitsNote.isNotBlank()) HabitsNote(view.habitsNote)
    }
}

@Composable
internal fun HabitChartCard(
    chart: HabitChart,
    onMonth: (String) -> Unit,
    modifier: Modifier = Modifier,
    readings: PagerState = rememberHabitReadings(chart),
) {
    Column(
        modifier.fillMaxWidth().semantics { isTraversalGroup = true }
            .padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (chart.title.isNotBlank()) {
            BasicText(chart.title, Modifier.semantics { heading() }, style = Theme.type.heading.copy(color = Theme.colors.text))
        }
        if (chart.range.isNotBlank()) {
            BasicText(
                chart.range,
                Modifier.semantics {
                    if (chart.previous != null || chart.next != null) liveRegion = LiveRegionMode.Polite
                },
                style = Theme.type.rowDetail.copy(color = Theme.colors.muted),
            )
        }
        if (chart.scale.isNotBlank()) BasicText(chart.scale, style = Theme.type.caption.copy(color = Theme.colors.muted))
        // Month controls and readings follow the time axis even when the page is RTL.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            if (chart.previous != null || chart.next != null) MonthButtonRow(chart.previous, chart.next, onMonth)
            if (chart.bars.isNotEmpty()) {
                HabitPlot(chart.bars, readings.currentPage) { readings.requestScrollToPage(it) }
                HabitTicks(chart.bars)
                HabitReadings(chart.bars, readings)
            }
        }
    }
}

@Composable
internal fun HabitsNote(note: String, modifier: Modifier = Modifier) {
    BasicText(note, modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp), style = Theme.type.body.copy(color = Theme.colors.muted))
}

private class LabelMemo(var text: String)

@Composable
private fun MonthButtonRow(previous: MonthLink?, next: MonthLink?, onMonth: (String) -> Unit) {
    val back = remember { FocusRequester() }
    val forward = remember { FocusRequester() }
    val focused = remember { mutableStateOf<FocusRequester?>(null) }
    fun target(button: FocusRequester) = Modifier.focusRequester(button).onFocusChanged {
        if (it.isFocused) focused.value = button else if (focused.value === button) focused.value = null
    }
    // Capture keyboard focus before the old node is removed. A touch turn
    // without keyboard focus leaves traversal to the range's live region.
    val transfer = when {
        previous == null && focused.value === back -> forward
        next == null && focused.value === forward -> back
        else -> null
    }
    LaunchedEffect(previous != null, next != null) { transfer?.requestFocus() }

    val prevMemo = remember { LabelMemo("Previous month") }.apply { if (previous != null) text = previous.label }
    val nextMemo = remember { LabelMemo("Next month") }.apply { if (next != null) text = next.label }
    Layout(
        content = {
            if (previous != null) MonthLinkButton(previous, onMonth, target(back)) else MonthLinkMeasureSlot(prevMemo.text)
            if (next != null) MonthLinkButton(next, onMonth, target(forward)) else MonthLinkMeasureSlot(nextMemo.text)
        },
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) { measurables, constraints ->
        val minPx = HABIT_BUTTON_MIN_DP.dp.roundToPx()
        val gapPx = HABIT_BUTTON_GAP_DP.dp.roundToPx()
        val maxW = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val childConstraints = Constraints(minWidth = minPx.coerceAtMost(maxW), maxWidth = maxW, minHeight = minPx)
        val prevP = measurables[0].measure(childConstraints)
        val nextP = measurables[1].measure(childConstraints)
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else prevP.width + gapPx + nextP.width
        val placed = layoutMonthButtons(
            width.toFloat(), prevP.width.toFloat(), prevP.height.toFloat(),
            nextP.width.toFloat(), nextP.height.toFloat(), gapPx.toFloat(), minPx.toFloat(),
            showPrevious = previous != null, showNext = next != null,
        )
        layout(width, placed.totalHeight.roundToInt()) {
            placed.previous?.let { r -> prevP.placeRelative(r.left.roundToInt(), (r.top + (r.height - prevP.height) / 2f).roundToInt()) }
            placed.next?.let { r -> nextP.placeRelative(r.left.roundToInt(), (r.top + (r.height - nextP.height) / 2f).roundToInt()) }
        }
    }
}

@Composable
private fun MonthLinkMeasureSlot(label: String) {
    Box(
        Modifier.defaultMinSize(minWidth = Theme.dimens.touch, minHeight = Theme.dimens.touch)
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) { BasicText(label, style = Theme.type.button) }
}

@Composable
private fun MonthLinkButton(link: MonthLink, onMonth: (String) -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(Theme.dimens.radius)
    Box(
        modifier.defaultMinSize(minWidth = Theme.dimens.touch, minHeight = Theme.dimens.touch)
            .clip(shape).background(Theme.colors.raised).border(1.dp, Theme.colors.line, shape)
            .clickable(role = Role.Button, onClick = { onMonth(link.token) }).padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(link.label, style = Theme.type.button.copy(color = Theme.colors.text))
    }
}

@Composable
private fun HabitPlot(bars: List<HabitBar>, selected: Int, onSelect: (Int) -> Unit) {
    val select = rememberUpdatedState(onSelect)
    val colors = Theme.colors
    val totalHeight = (HABIT_PLOT_HEIGHT_DP + HABIT_TODAY_GAP_DP + HABIT_TODAY_HEIGHT_DP).dp
    Canvas(
        Modifier.fillMaxWidth().padding(top = 4.dp).height(totalHeight)
            .semantics {
                testTag = "habit-plot"
                hideFromAccessibility()
            }
            .pointerInput(bars) {
                detectTapGestures { at ->
                    val slots = layoutSlots(size.width.toFloat(), bars.size, HABIT_BAR_MAX_WIDTH_DP.dp.toPx())
                    val index = slotIndexAt(at.x, slots)
                    if (index >= 0) select.value(index)
                }
            },
    ) {
        val plotPx = HABIT_PLOT_HEIGHT_DP.dp.toPx()
        val slots = layoutSlots(size.width, bars.size, HABIT_BAR_MAX_WIDTH_DP.dp.toPx(), minBarWidth = 1f)
        val geometry = layoutBars(bars, slots, plotPx, HABIT_TODAY_GAP_DP.dp.toPx(), HABIT_TODAY_HEIGHT_DP.dp.toPx())
        drawLine(colors.line, Offset(0f, plotPx), Offset(size.width, plotPx), strokeWidth = 1.dp.toPx())
        for (bar in geometry) {
            val chosen = bar.index == selected
            if (bar.hasBar) {
                val fill = if (chosen) colors.accentBright else colors.accent
                drawRect(fill, Offset(bar.slot.barLeft, bar.barTop), Size(bar.slot.barWidth, bar.barHeight))
            }
            if (chosen) {
                // Put the lower edge in the gap. Inside the plot it would cover
                // the entire first step and make one start look like zero.
                val stroke = 2.dp.toPx().coerceAtMost(bar.slot.width / 2)
                drawRect(
                    colors.text, Offset(bar.slot.left + stroke / 2, stroke / 2),
                    Size(bar.slot.width - stroke, plotPx), style = Stroke(stroke),
                )
            }
            if (bar.todayMarkerTop != null && bar.todayMarkerBottom != null) {
                drawRect(colors.accentBright, Offset(bar.slot.barLeft, bar.todayMarkerTop), Size(bar.slot.barWidth, bar.todayMarkerBottom - bar.todayMarkerTop))
            }
        }
    }
}

@Composable
private fun HabitTicks(bars: List<HabitBar>) {
    val nonBlank = bars.mapIndexedNotNull { index, bar -> bar.tick.takeIf { it.isNotBlank() }?.let { index to it } }
    if (nonBlank.isEmpty()) return
    Layout(
        content = {
            nonBlank.forEach { (_, label) ->
                BasicText(label, Modifier.semantics { hideFromAccessibility() }, style = Theme.type.caption.copy(color = Theme.colors.muted))
            }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val maxW = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val placeables = measurables.map { it.measure(Constraints(minWidth = 0, maxWidth = maxW)) }
        val gapPx = HABIT_TICK_GAP_DP.dp.roundToPx()
        val widthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else placeables.sumOf { it.width } + gapPx * (placeables.size - 1).coerceAtLeast(0)
        val slots = layoutSlots(widthPx.toFloat(), bars.size, HABIT_BAR_MAX_WIDTH_DP.dp.toPx(), minBarWidth = 1f)
        val tickLayout = layoutTicks(nonBlank.mapIndexed { i, (slot, label) -> TickInput(slot, label, placeables[i].width.toFloat()) }, slots, widthPx.toFloat(), gapPx.toFloat())
        if (tickLayout.rowCount == 0) return@Layout layout(widthPx, 0) {}
        val rowHeights = IntArray(tickLayout.rowCount)
        tickLayout.ticks.forEach { tick -> rowHeights[tick.row] = maxOf(rowHeights[tick.row], placeables[tick.inputIndex].height) }
        val rowY = IntArray(tickLayout.rowCount)
        for (r in 1 until tickLayout.rowCount) rowY[r] = rowY[r - 1] + rowHeights[r - 1] + gapPx
        layout(widthPx, rowY.last() + rowHeights.last()) {
            tickLayout.ticks.forEach { tick -> placeables[tick.inputIndex].place(tick.left.roundToInt(), rowY[tick.row]) }
        }
    }
}
