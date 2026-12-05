package org.medianexus.music.downloads

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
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
        writeAtomically(File(dir, NAME), json.encodeToString(serializer(), this).toByteArray(), durable = true)
    }

    companion object {
        const val NAME = "playlist-removal.json"
        private val json = Json { ignoreUnknownKeys = true }

        fun read(dir: File, key: String): SavedPlaylistRemoval? {
            val text = try {
                Files.newBufferedReader(File(dir, NAME).toPath()).use { it.readText() }
            } catch (_: NoSuchFileException) {
                return null
            }
            val removal = try {
                json.decodeFromString(serializer(), text)
            } catch (_: IllegalArgumentException) {
                null
            }
            if (removal?.belongsTo(key) == true) return removal
            finish(dir)
            return null
        }

        fun finish(dir: File, durable: Boolean = false) {
            val removed = Files.deleteIfExists(File(dir, NAME).toPath())
            if (removed && durable) syncDirOrFail(dir)
        }
    }
}
