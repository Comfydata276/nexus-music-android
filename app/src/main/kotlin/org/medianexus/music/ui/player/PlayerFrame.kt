package org.medianexus.music.ui.player

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.theme.Theme

/** What Now Playing stands in, whoever's music it shows (this phone's, a followed device's, a
 *  Jam's): over everything, closed by a swipe down or by Back, the page following the finger. */
@Composable
internal fun PlayerFrame(onClose: () -> Unit, content: @Composable () -> Unit) {
    val ui = LocalUi.current
    val colors = Theme.colors
    val scope = rememberCoroutineScope()
    val drag = remember { Animatable(0f) }
    var backProgress by remember { mutableFloatStateOf(0f) }

    // Only while it's open: while it slides away a second Back is for the page underneath.
    // (A second Back can arrive before the screen has been redrawn without this handler; it
    // is passed on to the page from here.)
    val activity = androidx.activity.compose.LocalActivity.current
    var closing by remember { mutableStateOf(false) }
    PredictiveBackHandler(enabled = ui.nowPlaying && !ui.queueOpen) { progress ->
        try {
            progress.collect { backProgress = it.progress }
            if (closing) {
                if (ui.navigator.canGoBack) ui.navigator.backPressed() else activity?.finish()
            } else {
                closing = true
                onClose()
            }
        } catch (e: CancellationException) {
            backProgress = 0f
            throw e
        }
    }

    val accent = colors.accent
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationY = drag.value + backProgress * 160.dp.toPx()
                val shrink = 1f - backProgress * 0.08f
                scaleX = shrink
                scaleY = shrink
            }
            .background(colors.base)
            .drawBehind {
                // A wash of the accent behind the cover, as the sign-in screen has.
                drawRect(Brush.radialGradient(listOf(accent.copy(alpha = 0.22f), accent.copy(alpha = 0f)), center = Offset(size.width / 2, size.height * 0.25f), radius = size.width * 0.9f))
            }
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (drag.value > 120.dp.toPx()) onClose() else scope.launch { drag.animateTo(0f, tween(200)) }
                    },
                    onDragCancel = { scope.launch { drag.animateTo(0f, tween(200)) } },
                ) { change, amount ->
                    change.consume()
                    scope.launch { drag.snapTo((drag.value + amount).coerceAtLeast(0f)) }
                }
            }
            // Nothing pressed here reaches the page underneath. A plain catch of taps, not a
            // click: a click would be offered to screen readers as something to do, and would
            // gather everything on the screen (the seek bar's own actions too) into one.
            .pointerInput(Unit) { detectTapGestures { } }
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        content()
    }
}
