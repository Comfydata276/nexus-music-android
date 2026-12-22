package org.medianexus.music.ui.stats

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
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

@Immutable @Serializable internal data class MonthLink(val label: String, val token: String)
@Immutable @Serializable internal data class HabitBar(
    val tick: String, val text: String, val height: Int, val today: Boolean,
    /** The tallest of its chart, drawn brighter: December's bars only (Your stats' have none). */
    val emphasis: Boolean = false,
)
@Immutable @Serializable internal data class HabitChart(
    val title: String, val range: String, val scale: String,
    val previous: MonthLink? = null, val next: MonthLink? = null, val bars: List<HabitBar>,
)
@Immutable @Serializable internal data class HabitsView(
    val habits: List<HabitChart> = emptyList(),
    @SerialName("habits_note") val habitsNote: String = "",
)

internal data class HabitSlot(val index: Int, val left: Float, val right: Float, val barLeft: Float, val barRight: Float) {
    val width: Float get() = right - left
    val center: Float get() = (left + right) / 2f
    val barWidth: Float get() = barRight - barLeft
}
internal data class HabitBarGeometry(
    val index: Int, val slot: HabitSlot, val barTop: Float, val barBottom: Float,
    val hasBar: Boolean, val todayMarkerTop: Float?, val todayMarkerBottom: Float?,
) {
    val barHeight: Float get() = barBottom - barTop
}
internal data class TickInput(val slotIndex: Int, val label: String, val width: Float)
internal data class PlacedTick(val slotIndex: Int, val label: String, val left: Float, val right: Float, val row: Int, val inputIndex: Int)
internal data class TickLayout(val ticks: List<PlacedTick>, val rowCount: Int)
internal data class ButtonRect(val left: Float, val top: Float, val width: Float, val height: Float) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}
internal data class MonthButtonLayout(val previous: ButtonRect?, val next: ButtonRect?, val stacked: Boolean, val totalHeight: Float)

/** Partitions [0, width] into [count] contiguous slots with centred bars capped at [maxBarWidth]. */
internal fun layoutSlots(width: Float, count: Int, maxBarWidth: Float = HABIT_BAR_MAX_WIDTH_DP, minBarWidth: Float = 1f): List<HabitSlot> {
    if (count <= 0 || width <= 0f) return emptyList()
    return List(count) { i ->
        val left = if (i == 0) 0f else (i * width) / count
        val right = if (i == count - 1) width else ((i + 1) * width) / count
        val slotWidth = right - left
        val barWidth = (slotWidth * HABIT_BAR_FILL_RATIO).coerceAtMost(maxBarWidth).coerceAtMost(slotWidth).coerceAtLeast(minOf(slotWidth, minBarWidth))
        val inset = (slotWidth - barWidth) / 2f
        HabitSlot(i, left, right, left + inset, right - inset)
    }
}

/** Hit-tests [x] against the exact same [slots] boundaries used for drawing, including the last pixel. */
internal fun slotIndexAt(x: Float, slots: List<HabitSlot>): Int = when {
    slots.isEmpty() -> -1
    x <= slots.first().left -> 0
    x >= slots.last().left -> slots.lastIndex
    else -> slots.firstOrNull { x >= it.left && x < it.right }?.index ?: slots.lastIndex
}

/** Converts a core step height (`0..64`) into pixels: zero stays zero; positive steps draw at least 1 px. */
internal fun barHeightPx(steps: Int, plotHeightPx: Float): Float {
    val clamped = steps.coerceIn(0, HABIT_MAX_STEPS)
    if (clamped == 0 || plotHeightPx <= 0f) return 0f
    return maxOf((clamped.toFloat() / HABIT_MAX_STEPS) * plotHeightPx, 1f).coerceAtMost(plotHeightPx)
}

internal fun layoutBars(bars: List<HabitBar>, slots: List<HabitSlot>, plotHeightPx: Float, todayGapPx: Float, todayHeightPx: Float): List<HabitBarGeometry> {
    val markerTop = plotHeightPx + todayGapPx
    val markerBottom = markerTop + todayHeightPx
    return List(minOf(bars.size, slots.size)) { i ->
        val bar = bars[i]
        val height = barHeightPx(bar.height, plotHeightPx)
        HabitBarGeometry(i, slots[i], plotHeightPx - height, plotHeightPx, height > 0f, if (bar.today) markerTop else null, if (bar.today) markerBottom else null)
    }
}

/** Centres nonblank ticks under their slots, clamps inside [0, plotWidth], and staggers collisions to free rows. */
internal fun layoutTicks(inputs: List<TickInput>, slots: List<HabitSlot>, plotWidth: Float, minGap: Float = HABIT_TICK_GAP_DP): TickLayout {
    if (inputs.isEmpty() || slots.isEmpty() || plotWidth <= 0f) return TickLayout(emptyList(), 0)
    val placed = ArrayList<PlacedTick>(inputs.size)
    val rowRight = ArrayList<Float>()
    for ((inputIndex, input) in inputs.withIndex()) {
        if (input.label.isBlank() || input.slotIndex !in slots.indices) continue
        val width = input.width.coerceAtLeast(0f)
        val left = (slots[input.slotIndex].center - width / 2f).coerceIn(0f, (plotWidth - width).coerceAtLeast(0f))
        val right = left + width
        val row = rowRight.indexOfFirst { left >= it + minGap }.let { found ->
            if (found < 0) rowRight.size.also { rowRight.add(right) } else found.also { rowRight[found] = maxOf(rowRight[found], right) }
        }
        placed.add(PlacedTick(input.slotIndex, input.label, left, right, row, inputIndex))
    }
    return TickLayout(placed, rowRight.size)
}

/** Places month buttons (>= 48x48 dp, >= 8 dp gap); measures both slots so a lone button keeps its row and x. */
internal fun layoutMonthButtons(
    availableWidth: Float, previousWidth: Float?, previousHeight: Float?,
    nextWidth: Float?, nextHeight: Float?, gap: Float = HABIT_BUTTON_GAP_DP, minSize: Float = HABIT_BUTTON_MIN_DP,
    showPrevious: Boolean = previousWidth != null, showNext: Boolean = nextWidth != null,
): MonthButtonLayout {
    if (!showPrevious && !showNext) return MonthButtonLayout(null, null, stacked = false, totalHeight = 0f)
    val prev = if (previousWidth != null && previousHeight != null) maxOf(previousWidth, minSize) to maxOf(previousHeight, minSize) else null
    val next = if (nextWidth != null && nextHeight != null) maxOf(nextWidth, minSize) to maxOf(nextHeight, minSize) else null
    val cap = availableWidth.coerceAtLeast(0f)
    return when {
        prev != null && next != null -> {
            val prevW = prev.first.coerceAtMost(cap)
            val nextW = next.first.coerceAtMost(cap)
            if (prev.first + gap + next.first > cap) {
                val p = ButtonRect(0f, 0f, prevW, prev.second)
                val n = ButtonRect((cap - nextW).coerceAtLeast(0f), prev.second + gap, nextW, next.second)
                MonthButtonLayout(if (showPrevious) p else null, if (showNext) n else null, stacked = true, totalHeight = n.bottom)
            } else {
                val h = maxOf(prev.second, next.second)
                val p = ButtonRect(0f, 0f, prevW, h)
                val n = ButtonRect((cap - nextW).coerceAtLeast(0f), 0f, nextW, h)
                MonthButtonLayout(if (showPrevious) p else null, if (showNext) n else null, stacked = false, totalHeight = h)
            }
        }
        showPrevious && prev != null -> ButtonRect(0f, 0f, prev.first.coerceAtMost(cap), prev.second).let { MonthButtonLayout(it, null, false, it.bottom) }
        showNext && next != null -> next.first.coerceAtMost(cap).let { w -> ButtonRect((cap - w).coerceAtLeast(0f), 0f, w, next.second).let { MonthButtonLayout(null, it, false, it.bottom) } }
        else -> MonthButtonLayout(null, null, stacked = false, totalHeight = 0f)
    }
}
