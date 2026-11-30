package org.medianexus.music.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.medianexus.music.store.writeAtomically

/** A durable fence for the two local history files. The recent publisher serializes calls. */
internal class HistoryLife(
    private val file: File,
    private val initiallyEmpty: Boolean = false,
    private val erase: suspend () -> Boolean,
) {
    suspend fun accept(life: ULong): Boolean = withContext(Dispatchers.IO) {
        var first = false
        val kept = try {
            String(Files.readAllBytes(file.toPath()), Charsets.UTF_8).toULongOrNull()
        } catch (_: NoSuchFileException) {
            // An unlabelled history may contain earlier plays. Only life zero can
            // adopt it without risking the return of a confirmed deletion.
            first = initiallyEmpty
            if (first) life else 0uL
        } catch (_: IOException) {
            null
        }
        if (!first && kept == life) return@withContext true
        if (kept != life && (kept != null && kept > life || !erase())) return@withContext false
        try {
            writeAtomically(file, life.toString().encodeToByteArray(), durable = true)
            true
        } catch (_: IOException) {
            false
        }
    }
}
