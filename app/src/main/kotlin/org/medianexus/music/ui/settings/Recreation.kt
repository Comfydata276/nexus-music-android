package org.medianexus.music.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/** The activity a composition's context belongs to, through any wrappers. */
internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * RECAP-A1c, shared by the recap notice and A2's one-time notice: true while the activity is being
 * made anew for a configuration change (text size, language), when [survives]: a dialog its host
 * keeps across that must not tell core it went. Android sets it before the old activity pauses, so
 * every edge of the old one (pause, focus, dispose) reads true; never for a real hide.
 */
@Composable
internal fun rememberRecreating(survives: Boolean): () -> Boolean {
    val context = LocalContext.current
    return remember(context, survives) { { survives && context.findActivity()?.isChangingConfigurations == true } }
}

/** True once the activity is finishing for good (not a recreation): the app closing. */
@Composable
internal fun rememberFinishing(): () -> Boolean {
    val context = LocalContext.current
    return remember(context) { { context.findActivity()?.isFinishing == true } }
}
