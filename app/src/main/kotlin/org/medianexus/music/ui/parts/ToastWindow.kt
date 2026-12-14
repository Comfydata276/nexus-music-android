package org.medianexus.music.ui.parts

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.medianexus.music.Toasts
import org.medianexus.music.ui.theme.Theme

internal val LocalToasts = staticCompositionLocalOf<Toasts?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToastSheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState,
    containerColor: Color,
    contentColor: Color,
    dragHandle: @Composable (() -> Unit)? = { BottomSheetDefaults.DragHandle() },
    content: @Composable () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = containerColor,
        contentColor = contentColor,
        dragHandle = dragHandle,
    ) {
        Box {
            content()
            LocalToasts.current?.let { toasts ->
                // The sheet still owns its window while closing. Wait until its successor
                // can actually draw the notice, even if it arrived before disposal.
                Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) {
                    ToastHost(toasts, modal = true,
                        visible = sheetState.currentValue != SheetValue.Hidden && sheetState.targetValue != SheetValue.Hidden)
                }
            }
        }
    }
}

@Composable
internal fun ToastDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest, properties = properties) {
        Box(modifier, contentAlignment = Alignment.Center) {
            content()
            LocalToasts.current?.let {
                Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) { ToastHost(it, modal = true) }
            }
        }
    }
}

/** P95: a toast's time on screen: 3.2 s, longer for words that need it (core's sign-in notice). */
internal fun toastMillis(text: String): Long = maxOf(3_200L, text.length * 50L)

/** Draw the head of the app's queue only in the top window. A timer is owned by this
 * presentation, so a different window starts its own full display time. */
@Composable
internal fun ToastHost(toasts: Toasts, modifier: Modifier = Modifier, modal: Boolean = false, visible: Boolean = true) {
    val window = remember(toasts) { Any() }
    DisposableEffect(toasts, window, modal) {
        val close = toasts.open(window, modal)
        onDispose(close)
    }
    val current by toasts.presentation.collectAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val presentation = current?.takeIf {
        it.window === window && visible && lifecycle.isAtLeast(Lifecycle.State.STARTED)
    } ?: return

    var actionTaken by remember(presentation) { mutableStateOf(presentation.actionTaken) }
    LaunchedEffect(presentation) {
        // Give the new window its draw before starting the time on screen.
        withFrameNanos { }
        withFrameNanos { }
        if (!toasts.painted(presentation)) return@LaunchedEffect
        withContext(Dispatchers.Main.immediate) {
            delay(if (presentation.toast.action != null) 8_000 else toastMillis(presentation.toast.text))
        }
        toasts.finish(presentation)
    }
    ToastPill(presentation.toast, modifier, !actionTaken) {
        if (toasts.takeAction(presentation)) actionTaken = true
    }
}

@Composable
private fun ToastPill(toast: Toasts.Toast, modifier: Modifier, actionAvailable: Boolean, onAction: () -> Unit) {
    val action = toast.action?.takeIf { actionAvailable }
    val colors = Theme.colors
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier
                .padding(horizontal = 24.dp, vertical = 12.dp)
                .widthIn(max = 560.dp)
                .shadow(12.dp, RoundedCornerShape(22.dp))
                .background(colors.text, RoundedCornerShape(22.dp))
                .heightIn(min = 44.dp)
                .padding(start = 20.dp, end = if (action != null) 6.dp else 20.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                toast.text,
                Modifier.padding(vertical = 11.dp).then(if (action != null) Modifier.weight(1f, fill = false) else Modifier),
                style = Theme.type.button.copy(color = colors.base, textAlign = TextAlign.Center),
            )
            action?.let {
                Box(
                    Modifier
                        .padding(start = 8.dp)
                        .heightIn(min = Theme.dimens.touch)
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(role = Role.Button, onClickLabel = action, onClick = onAction)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(action, style = Theme.type.button.copy(color = colors.accent))
                }
            }
        }
    }
}
