package org.medianexus.music.ui.stats

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

internal const val HABIT_MAX_STEPS = 64
internal const val HABIT_PLOT_HEIGHT_DP = 64f
internal const val HABIT_BAR_MAX_WIDTH_DP = 40f
internal const val HABIT_BAR_FILL_RATIO = 2f / 3f
internal const val HABIT_TODAY_GAP_DP = 4f
internal const val HABIT_TODAY_HEIGHT_DP = 2f
internal const val HABIT_TICK_GAP_DP = 4f
internal const val HABIT_BUTTON_MIN_DP = 48f
internal const val HABIT_BUTTON_GAP_DP = 8f

@Immutable
@Serializable
internal data class MonthLink(
    val label: String,
    val token: String,
)

@Immutable
@Serializable
internal data class HabitBar(
    val tick: String,
    val text: String,
    val height: Int,
    val today: Boolean,
)

@Immutable
@Serializable
internal data class HabitChart(
    val title: String,
    val range: String,
    val scale: String,
    val previous: MonthLink? = null,
    val next: MonthLink? = null,
    val bars: List<HabitBar> = emptyList(),
)

@Immutable
@Serializable
internal data class HabitsView(
    val habits: List<HabitChart> = emptyList(),
    val habitsNote: String = "",
)

internal data class HabitSlot(
    val index: Int,
    val left: Float,
    val right: Float,
    val barLeft: Float,
    val barRight: Float,
) {
    val width: Float get() = right - left
    val center: Float get() = (left + right) / 2f
    val barWidth: Float get() = barRight - barLeft
}

internal data class HabitBarGeometry(
    val index: Int,
    val slot: HabitSlot,
    val barTop: Float,
    val barBottom: Float,
    val hasBar: Boolean,
    val todayMarkerTop: Float?,
    val todayMarkerBottom: Float?,
) {
    val barHeight: Float get() = barBottom - barTop
}

internal data class TickInput(
    val slotIndex: Int,
    val label: String,
    val width: Float,
)

internal data class PlacedTick(
    val slotIndex: Int,
    val label: String,
    val left: Float,
    val right: Float,
    val row: Int,
)

internal data class TickLayout(
    val ticks: List<PlacedTick>,
    val rowCount: Int,
)

internal data class ButtonRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

internal data class MonthButtonLayout(
    val previous: ButtonRect?,
    val next: ButtonRect?,
    val stacked: Boolean,
    val totalHeight: Float,
)

internal fun layoutSlots(
    width: Float,
    count: Int,
    maxBarWidth: Float = HABIT_BAR_MAX_WIDTH_DP,
    minBarWidth: Float = 1f,
): List<HabitSlot> = emptyList()

internal fun slotIndexAt(x: Float, slots: List<HabitSlot>): Int = -1

internal fun barHeightPx(steps: Int, plotHeightPx: Float): Float = 0f

internal fun layoutBars(
    bars: List<HabitBar>,
    slots: List<HabitSlot>,
    plotHeightPx: Float,
    todayGapPx: Float,
    todayHeightPx: Float,
): List<HabitBarGeometry> = emptyList()

internal fun layoutTicks(
    inputs: List<TickInput>,
    slots: List<HabitSlot>,
    plotWidth: Float,
    minGap: Float = HABIT_TICK_GAP_DP,
): TickLayout = TickLayout(emptyList(), 0)

internal fun layoutMonthButtons(
    availableWidth: Float,
    previousWidth: Float?,
    previousHeight: Float?,
    nextWidth: Float?,
    nextHeight: Float?,
    gap: Float = HABIT_BUTTON_GAP_DP,
    minSize: Float = HABIT_BUTTON_MIN_DP,
): MonthButtonLayout = MonthButtonLayout(null, null, stacked = false, totalHeight = 0f)
