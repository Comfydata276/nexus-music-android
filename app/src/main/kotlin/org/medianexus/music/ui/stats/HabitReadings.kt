package org.medianexus.music.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import org.medianexus.music.ui.theme.Theme

/**
 * The current page is the selected slot. Call above the list to retain it while the chart
 * is off screen. A new day range starts at the first returned slot, even for two equal-length
 * months. Keep it in this composition only, outside saved instance state.
 */
@Composable
internal fun rememberHabitReadings(chart: HabitChart): PagerState {
    val count = chart.bars.size
    return remember(chart.range, count) { PagerState { count } }
}

@Composable
internal fun HabitReadings(bars: List<HabitBar>, state: PagerState) {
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
        // rounding each side separately just as contentPadding and padding do.
        val height = remember(bars, style, measurer, width, density, inset) {
            with(density) {
                val pad = padding.roundToPx()
                val textWidth = (width - 2 * (inset.roundToPx() + pad)).coerceAtLeast(1)
                val room = Constraints(maxWidth = textWidth)
                val tallest = bars.maxOf { measurer.measure(it.text, style, constraints = room).size.height }
                maxOf(minSize.roundToPx(), tallest + 2 * pad).toDp()
            }
        }
        HorizontalPager(
            state = state,
            beyondViewportPageCount = bars.lastIndex,
            modifier = Modifier.fillMaxWidth().height(height).semantics {
                collectionInfo = CollectionInfo(rowCount = 1, columnCount = bars.size)
            },
            contentPadding = PaddingValues(horizontal = inset),
            pageSpacing = 8.dp,
        ) { index ->
            val chosen = state.currentPage == index
            Box(
                Modifier.fillMaxSize().clip(shape)
                    .background(if (chosen) colors.raised else colors.panel)
                    .border(if (chosen) 2.dp else 1.dp, if (chosen) colors.accentBright else colors.line, shape)
                    .semantics {
                        collectionItemInfo = CollectionItemInfo(rowIndex = 0, rowSpan = 1, columnIndex = index, columnSpan = 1)
                    }
                    .selectable(selected = chosen) { state.requestScrollToPage(index) }
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(bars[index].text, Modifier.fillMaxWidth(), style = style)
            }
        }
    }
}
