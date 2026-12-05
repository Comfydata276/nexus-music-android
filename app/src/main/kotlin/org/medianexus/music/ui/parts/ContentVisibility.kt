package org.medianexus.music.ui.parts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier

private val visibleContent: State<Boolean> = mutableStateOf(true)

/** Whether this content can act, scroll or load its artwork. A retained Search answer
 * shares one value with all the parts it contains until the answer is shown again. */
internal val LocalContentShown = staticCompositionLocalOf { visibleContent }

/** Removing the input modifier also cancels the press it was already tracking. */
@Composable
internal inline fun Modifier.whenContentShown(action: @Composable Modifier.() -> Modifier): Modifier =
    if (LocalContentShown.current.value) action() else this
