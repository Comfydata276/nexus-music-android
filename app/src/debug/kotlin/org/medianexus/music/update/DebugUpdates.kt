package org.medianexus.music.update

import android.content.Context
import java.io.File

/**
 * Debug builds only: the test rig's stand-in for GitHub on devbox (P41's `nexus-p41-github`),
 * by its three origins, kept in a file so a cold start finds it:
 *
 *     adb shell am broadcast -n org.medianexus.music/.playback.DebugControl \
 *         --es updates "https://10.0.2.2:5741 https://10.0.2.2:5742 https://10.0.2.2:5743"
 *
 * (the API, the site with its release pages and download links, the asset store), or ""
 * to forget it. Read as the app starts. A release build has none of this (its
 * `DebugUpdates` gives no stand-in), and `Endpoints.forBuild` takes none outside a debug build.
 */
object DebugUpdates {
    private fun file(context: Context) = File(context.filesDir, "debug-updates.txt")

    fun standIn(context: Context): StandIn? = runCatching { parse(file(context).readText()) }.getOrNull()

    fun set(context: Context, text: String): String {
        val made = parse(text)
        runCatching { if (made == null) file(context).delete() else file(context).writeText(text.trim()) }
        return if (made == null) "updates: GitHub" else "updates: stand-in ${made.api} (applies at the next start)"
    }

    private fun parse(text: String): StandIn? {
        val parts = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size < 3 || parts.any { !it.startsWith("https://") }) return null
        return StandIn(parts[0], parts[1], parts.drop(2))
    }
}
