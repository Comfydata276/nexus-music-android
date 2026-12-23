package org.medianexus.music.ui.stats

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.scrollToIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import org.medianexus.music.ui.shell.LocalPlaceMemory
import org.medianexus.music.ui.shell.PlaceMemory
import org.medianexus.music.ui.theme.Theme

/**
 * Which bar of each chart is chosen, for one visit to a page: kept while its chart is off screen,
 * and while the page is covered (an artist opened from it, Now Playing), when it isn't composed.
 * In memory only, outside saved instance state, and gone with the visit ([PlaceMemory]).
 */
internal class ChosenBars {
    private var figures: Any? = null
    private val charts = HashMap<Any, Pair<Any, MutableIntState>>()

    /** Every chart starts at its first bar if the page's [figures] (whose, and which period) are
     *  not the ones it had: also when a period is come back to. */
    fun startOver(figures: Any) {
        if (this.figures == figures) return
        this.figures = figures
        startOver()
    }

    fun startOver() = charts.clear()

    /** [chart]'s own choice. [slots]: what its bars are (their days, how many): other bars, even
     *  as many of them (two months of equal length), start at the first. */
    fun chosen(chart: Any, slots: Any): MutableIntState =
        charts[chart]?.takeIf { it.first == slots }?.second ?: mutableIntStateOf(0).also { charts[chart] = slots to it }
}

/** The choice of a chart drawn on its own. */
@Composable
internal fun rememberHabitReadings(chart: HabitChart): MutableIntState = remember(chart.range, chart.bars.size) { mutableIntStateOf(0) }

@Composable
internal fun rememberChosenBars(): ChosenBars {
    val memory = LocalPlaceMemory.current
    return remember(memory) { memory?.keep("chosen-bars", ::ChosenBars) ?: ChosenBars() }
}

@Composable
internal fun HabitReadings(bars: List<HabitBar>, state: MutableIntState) {
    val colors = Theme.colors
    val style = Theme.type.body.copy(color = colors.text, textAlign = TextAlign.Center)
    val shape = RoundedCornerShape(Theme.dimens.radius)
    val minSize = Theme.dimens.touch
    val padding = 8.dp
    val measurer = rememberTextMeasurer(cacheSize = 0)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val inset = if (bars.size == 1) 0.dp else minOf(24.dp, ((maxWidth - minSize) / 2).coerceAtLeast(0.dp))
        val density = LocalDensity.current
        val width = constraints.maxWidth
        // Reserve the tallest wrapped text up front,
        // rounding each inset and padding separately as the row does.
        val height = remember(bars, style, measurer, width, density, inset) {
            with(density) {
                val pad = padding.roundToPx()
                val textWidth = (width - 2 * (inset.roundToPx() + pad)).coerceAtLeast(1)
                val room = Constraints(maxWidth = textWidth)
                val tallest = bars.maxOf { measurer.measure(it.text, style, constraints = room).size.height }
                maxOf(minSize.roundToPx(), tallest + 2 * pad).toDp()
            }
        }
        val gap = 8.dp
        val cell = with(density) { (width - 2 * inset.roundToPx()).coerceAtLeast(1).toDp() }
        val step = with(density) { (cell.roundToPx() + gap.roundToPx()).coerceAtLeast(1) }
        val scroll = remember(state, step, state.intValue) { ScrollState(state.intValue * step) }

        fun select(index: Int): Boolean {
            if (index !in bars.indices) return false
            state.intValue = index
            return true
        }

        val snap = remember(scroll, state) {
            object : FlingBehavior {
                override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
                    val current = state.intValue
                    // Snap to the release point. Only a short flick needs a velocity step.
                    val target = when {
                        kotlin.math.abs(scroll.value - current * step) >= step / 2f -> (scroll.value + step / 2) / step
                        initialVelocity > step -> current + 1
                        initialVelocity < -step -> current - 1
                        else -> current
                    }.coerceIn(bars.indices)
                    animate(scroll.value.toFloat(), (target * step).toFloat(), animationSpec = tween(180)) { value, _ ->
                        scrollBy(value - scroll.value)
                    }
                    state.intValue = target
                    return 0f
                }
            }
        }

        // PageLeft and PageRight make TalkBack skip off-screen entries as pager pages.
        // Keep this a horizontal list and move one whole reading per scroll action.
        Row(
            Modifier.fillMaxWidth().height(height).semantics {
                collectionInfo = CollectionInfo(rowCount = 1, columnCount = bars.size)
                scrollToIndex { select(it) }
                scrollBy { x, _ -> x != 0f && select(state.intValue + if (x > 0f) 1 else -1) }
            }.horizontalScroll(scroll, flingBehavior = snap).padding(horizontal = inset),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            bars.forEachIndexed { index, bar ->
                val chosen = state.intValue == index
                Box(
                    Modifier.width(cell).fillMaxHeight().clip(shape)
                        .background(if (chosen) colors.raised else colors.panel)
                        .border(if (chosen) 2.dp else 1.dp, if (chosen) colors.accentBright else colors.line, shape)
                        .semantics {
                            collectionItemInfo = CollectionItemInfo(rowIndex = 0, rowSpan = 1, columnIndex = index, columnSpan = 1)
                        }
                        .selectable(selected = chosen) { select(index) }
                        .padding(padding),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(bar.text, Modifier.fillMaxWidth(), style = style)
                }
            }
        }
    }
}
