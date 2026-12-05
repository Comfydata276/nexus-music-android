package org.medianexus.music.ui.parts

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.medianexus.music.R
import org.medianexus.music.ui.theme.Theme
import kotlin.math.abs

/** A gesture belongs to the row only after starting rightwards, clear of Android's back edge. */
internal class QueueSwipeGesture(start: Float, edge: Float, private val slop: Float, private val threshold: Float) {
    enum class State { WAITING, MOVING, IGNORED }

    var state = if (start < edge) State.IGNORED else State.WAITING
        private set
    var distance = 0f
        private set
    val ready get() = state == State.MOVING && distance >= threshold

    fun move(horizontal: Float, vertical: Float): State {
        if (state == State.WAITING) {
            state = when {
                horizontal <= -slop || abs(vertical) >= slop && abs(vertical) >= horizontal -> State.IGNORED
                horizontal >= slop && horizontal >= abs(vertical) * 1.5f -> State.MOVING
                else -> State.WAITING
            }
        }
        if (state == State.MOVING) distance = horizontal.coerceAtLeast(0f)
        return state
    }

    fun finish(add: () -> Unit) {
        val commit = ready
        state = State.IGNORED
        if (commit) add()
    }
}

/** The translated row keeps its ordinary click and long-press listeners. Until the row
 * wins the drag, the edge, the scrolling parent and the pressed child keep their input. */
@Composable
internal fun QueueSwipeRow(modifier: Modifier, add: (() -> Unit)?, content: @Composable (Modifier) -> Unit) {
    if (add == null) {
        content(modifier)
        return
    }
    val onAdd by rememberUpdatedState(add)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val haptics = LocalHapticFeedback.current
    val edge = maxOf(WindowInsets.systemGestures.getLeft(density, direction).toFloat(), with(density) { 24.dp.toPx() })
    val trigger = with(density) { 112.dp.toPx() }
    val colors = Theme.colors
    val placement = remember { SwipePlacement() }
    var shift by remember { mutableFloatStateOf(0f) }

    val moving = shift > 0f
    Box(
        modifier.fillMaxWidth().then(if (moving) Modifier.clipToBounds() else Modifier)
            .onPlaced { placement.coordinates = it }
            .pointerInput(edge, trigger, haptics) {
                var returning: Job? = null
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val aimed = onAdd
                    val row = placement.coordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                    val start = row.positionInWindow().x + down.position.x
                    val gesture = QueueSwipeGesture(start, edge, viewConfiguration.touchSlop, minOf(trigger, size.width * .4f))
                    if (gesture.state == QueueSwipeGesture.State.IGNORED) return@awaitEachGesture
                    var buzzed = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                            if (change.changedToUpIgnoreConsumed()) {
                                if (gesture.state == QueueSwipeGesture.State.MOVING) {
                                    change.consume()
                                    gesture.finish { aimed() }
                                }
                                break
                            }
                            if (gesture.state == QueueSwipeGesture.State.WAITING &&
                                change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
                            ) break
                            val moved = change.position - down.position
                            when (gesture.move(moved.x, moved.y)) {
                                QueueSwipeGesture.State.IGNORED -> break
                                QueueSwipeGesture.State.WAITING -> Unit
                                QueueSwipeGesture.State.MOVING -> {
                                    returning?.cancel()
                                    change.consume()
                                    shift = gesture.distance.coerceAtMost(size.width.toFloat())
                                    if (gesture.ready && !buzzed) {
                                        buzzed = true
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                }
                            }
                        }
                    } finally {
                        if (shift > 0f && returning?.isActive != true) {
                            returning = scope.launch {
                                animate(shift, 0f, animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) { value, _ ->
                                    shift = value.coerceAtLeast(0f)
                                }
                            }
                        }
                    }
                }
            },
    ) {
        if (moving) {
            Box(Modifier.matchParentSize()) {
                Box(
                    Modifier.fillMaxHeight().width(with(density) { shift.toDp() }).background(colors.accentBright)
                        .clipToBounds().absolutePadding(left = 20.dp),
                    contentAlignment = AbsoluteAlignment.CenterLeft,
                ) {
                    Icon(R.drawable.ic_list_end, size = 24.dp, tint = colors.base)
                }
            }
        }
        // Vertical scrolling can draw the resting row directly into its parent.
        content(if (moving) Modifier.graphicsLayer { translationX = shift } else Modifier)
    }
}

private class SwipePlacement(var coordinates: LayoutCoordinates? = null)
