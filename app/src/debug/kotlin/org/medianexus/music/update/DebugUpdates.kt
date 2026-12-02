package org.medianexus.music.update

import android.content.Context
import java.io.File
import org.medianexus.music.graph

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

    /**
     * The rig's question (P41): may the app open itself right after Android replaced it? With
     * `debug-relaunch.txt` in the app's files, the new build tries to start its screen from
     * Android's word that it is in place, and notes what Android let it do. Nothing else does.
     */
    fun afterReplaced(context: Context) {
        if (!File(context.filesDir, "debug-relaunch.txt").exists()) return
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val outcome = runCatching { context.startActivity(launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        android.util.Log.i("NexusUpdate", "relaunch after replace: ${outcome.exceptionOrNull() ?: "asked"}")
        context.graph.diagnostics.note("Update: (debug) asked to open the app after the install: ${outcome.exceptionOrNull()?.javaClass?.simpleName ?: "asked"}", now = true)
    }

    /** The rig's widened window (review of P41, M1's walk): with `debug-update-window.txt`
     *  holding milliseconds, the updater pauses that long after its check of the file and
     *  before its look again, so that a car or a Play can be made to land inside it. */
    fun windowDelayMs(context: Context): Long =
        runCatching { File(context.filesDir, "debug-update-window.txt").readText().trim().toLong().coerceIn(0, 60_000) }.getOrDefault(0)

    /** The rig's unreadable car (review of P41, round 2, M2's walk): with
     *  `debug-car-read.txt` holding "fail", the updater's read of Android Auto's provider fails
     *  as an error would; holding "hang", it never returns (as a provider that is stuck). */
    fun carRead(context: Context): String? =
        runCatching { File(context.filesDir, "debug-car-read.txt").readText().trim() }.getOrNull()?.takeIf { it == "fail" || it == "hang" }

    /** The rig's forced confirmation (M3's walk): with `debug-update-confirm.txt`, the session
     *  asks Android for the person's tap (USER_ACTION_REQUIRED) instead of asking for none. */
    fun requireConfirm(context: Context): Boolean = File(context.filesDir, "debug-update-confirm.txt").exists()

    fun installerFault(context: Context): String? =
        runCatching { File(context.filesDir, "debug-installer-fault.txt").readText().trim() }.getOrNull()

    private fun parse(text: String): StandIn? {
        val parts = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size < 3 || parts.any { !it.startsWith("https://") }) return null
        return StandIn(parts[0], parts[1], parts.drop(2))
    }
}
