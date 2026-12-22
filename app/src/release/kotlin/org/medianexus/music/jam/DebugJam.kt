package org.medianexus.music.jam

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A release build has no Jam to join until the machine is joined on (see the debug build's
 *  version): never a page, a row or a player of one. */
object DebugJam {
    val link: StateFlow<JamLink?> = MutableStateFlow(null)
    @Suppress("UNUSED_PARAMETER")
    fun load(context: Context) = Unit
}
