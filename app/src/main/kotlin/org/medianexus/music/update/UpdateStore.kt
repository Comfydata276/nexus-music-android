package org.medianexus.music.update

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.medianexus.music.store.writeAtomically

/**
 * What the updater keeps between starts, in one small file of its own: the channel chosen,
 * when it last checked, the verified update waiting (if any), the install handed to Android
 * (to say on the next start whether it went in), and whether its question about the
 * permission has been put. It carries over an update as every file of the app's does.
 */
class UpdateStore(private val file: File) {
    /** A verified update waiting to be installed: its version, the release's SHA-256 and size,
     *  and the file (in the updater's folder). */
    @Serializable
    data class Ready(val version: String, val sha256: String, val size: Long, val file: String)

    /** An install handed to Android: of what, from what, when, whether by "Update now", and
     *  the attempt's session and file (its SHA-256), kept through Android's confirmation to
     *  the new build's first start (review of P41, round 2, M3). */
    @Serializable
    data class Installing(val version: String, val from: String, val at: Long, val byHand: Boolean, val session: Int = -1, val sha256: String = "")

    /** A release whose file was refused: not downloaded again by itself (Download now does). */
    @Serializable
    data class Refused(val version: String, val assetKey: String = "")

    @Serializable
    data class Kept(
        /** "stable", "beta", or "" for the build's own (see [Updater.beta]). */
        val channel: String = "",
        val lastCheckAt: Long = 0,
        val upToDateAt: Long = 0,
        val ready: Ready? = null,
        val installing: Installing? = null,
        val permissionAsked: Boolean = false,
        val refused: Refused? = null,
        /** GitHub said not to ask before this (its rate limit); 0 if it has not. */
        val limitedUntil: Long = 0,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile var kept: Kept = load()
        private set

    private fun load(): Kept = try {
        if (file.isFile) json.decodeFromString(Kept.serializer(), file.readText()) else Kept()
    } catch (_: Exception) {
        Kept()
    }

    /** Changes what is kept and writes it at once (small, and rarely). */
    @Synchronized
    fun change(how: (Kept) -> Kept) {
        val next = how(kept)
        if (next == kept) return
        kept = next
        runCatching { writeAtomically(file, json.encodeToString(Kept.serializer(), next).encodeToByteArray()) }
    }
}
