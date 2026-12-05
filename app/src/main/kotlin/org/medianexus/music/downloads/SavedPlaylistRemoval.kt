package org.medianexus.music.downloads

import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.medianexus.music.store.syncDirOrFail
import org.medianexus.music.store.writeAtomically

/** Only unfinished removals have this file. Song marks, wishes and Media3's index
 *  keep their own formats; a build that does not know this file sweeps it as an extra. */
@Serializable
internal data class SavedPlaylistRemoval(
    val account: String,
    val playlist: String,
    val files: Map<String, String>,
    val covers: Set<String>,
) {
    private fun belongsTo(key: String): Boolean =
        account == key && playlist.startsWith("playlist:") && playlist.length > "playlist:".length &&
            files.isNotEmpty() && files.all { (id, name) ->
                val stem = SongFetch.stem(id)
                stem.isNotEmpty() && name.startsWith("$stem.") && File(name).name == name
            }

    fun record(dir: File) {
        if (!belongsTo(account)) throw IOException("Invalid saved playlist selection")
        writeAtomically(File(dir, NAME), Json.encodeToString(serializer(), this).toByteArray(), durable = true)
    }

    companion object {
        const val NAME = "playlist-removal.json"

        fun read(dir: File, key: String): SavedPlaylistRemoval? {
            val file = File(dir, NAME)
            if (!file.exists()) return null
            val removal = try {
                Json.decodeFromString(serializer(), file.readText())
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IOException) {
                null
            }
            if (removal?.belongsTo(key) == true) return removal
            finish(dir)
            return null
        }

        fun finish(dir: File) {
            val file = File(dir, NAME)
            if (!file.delete() && file.exists()) throw IOException("The playlist removal record could not be removed")
            syncDirOrFail(dir)
        }
    }
}
