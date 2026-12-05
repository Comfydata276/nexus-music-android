package org.medianexus.music.ui.parts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier

internal val interactiveContent: State<Boolean> = mutableStateOf(true)

/** Whether painted content can be used, scroll, or start artwork work. Search can
 * still paint an earlier answer while its input and live work are suspended. */
internal val LocalContentInteractive = staticCompositionLocalOf { interactiveContent }

/** Removing the input modifier also cancels the press it was already tracking. */
@Composable
internal inline fun Modifier.whenContentInteractive(action: @Composable Modifier.() -> Modifier): Modifier =
    if (LocalContentInteractive.current.value) action() else this
