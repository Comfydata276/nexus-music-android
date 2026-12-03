package org.medianexus.music.update

import android.content.Context

/**
 * A release build checks GitHub and nothing else: it has no stand-in to name (the debug
 * build's version of this lets the test rig point the updater at its stand-in for GitHub).
 */
object DebugUpdates {
    @Suppress("UNUSED_PARAMETER")
    fun standIn(context: Context): StandIn? = null

    @Suppress("UNUSED_PARAMETER")
    fun afterReplaced(context: Context) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun windowDelayMs(context: Context): Long = 0

    @Suppress("UNUSED_PARAMETER")
    fun carRead(context: Context): String? = null

    @Suppress("UNUSED_PARAMETER")
    fun requireConfirm(context: Context): Boolean = false
    @Suppress("UNUSED_PARAMETER")
    fun installerFault(context: Context): String? = null
}
