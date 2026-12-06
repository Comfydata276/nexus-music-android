package org.medianexus.music.ui.player

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.launch

/**
 * What an aimed control acts on: what its surface painted when the finger went down, not
 * what is painted by the time it comes up (P64 second closing round, rule A). A tap held while
 * the other device moves to the next song still names the song it began on, so the bridge
 * refuses it in words instead of skipping the newer one.
 *
 * Every control that sends an aimed press takes its aim from one of these: the mini players
 * (button, swipe and accessibility actions), Now Playing's transport, a matching collection's
 * header and the queue's playing row. [rememberPaintedAt] keeps what is painted, [aimAtFingerDown]
 * notes it at each gesture's first finger down, and [forPress] hands the press that one. An
 * accessibility action has one moment and no finger: it gets what is painted at that moment.
 * A source test (`AimedControlsTest`) holds every aimed call on the screens to [forPress].
 */
@Stable
internal class PaintedAt<T>(initial: T) {
    /** What the surface shows now (set once each composition is applied). */
    internal var painted: T = initial
    private var atDown: Held<T>? = null
    private var gesture = 0L

    private class Held<T>(val value: T)

    internal fun fingerDown(): Long {
        atDown = Held(painted)
        return ++gesture
    }

    internal fun gestureEnded(token: Long) {
        if (gesture == token) atDown = null
    }

    /** The aim for a press now: what was painted when this gesture's finger went down, or,
     *  with no finger down (an accessibility action), what is painted now. */
    fun forPress(): T = atDown?.value ?: painted
}

/** Keeps what this surface paints, for its aimed controls (see [PaintedAt]). */
@Composable
internal fun <T> rememberPaintedAt(value: T): PaintedAt<T> {
    val at = remember { PaintedAt(value) }
    SideEffect { at.painted = value }
    return at
}

/**
 * Notes what is painted at the first finger down of each gesture on this element or inside it
 * (seen on the way in, before any control below takes the touch), and forgets it once the
 * gesture is over and its press, if any, has been made.
 */
internal fun Modifier.aimAtFingerDown(at: PaintedAt<*>): Modifier = composed {
    val scope = rememberCoroutineScope()
    pointerInput(at) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val token = at.fingerDown()
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
            } finally {
                // The click or swipe this gesture made ran as its last finger lifted; let go after it.
                scope.launch { at.gestureEnded(token) }
            }
        }
    }
}
