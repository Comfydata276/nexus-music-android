package org.medianexus.music.sync

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.medianexus.music.store.syncDirOrFail

/**
 * The checkpoint consists of a base and ordered, immutable parts, followed by the
 * current append-only tail. Sealing a part only renames it. At seed completion the
 * native state is materialized as a new base, with a fresh generation that supersedes
 * all the old parts. This avoids rewriting the accumulated seed at each boundary.
 */
internal class RecordJournal(base: File, generation: String, private val writes: RecordWrites = RecordWrites()) {
    private val dir = base.absoluteFile.parentFile!!
    private val prefix = "${base.name}.journal.$generation."
    private val tail = File(dir, prefix + "tail")
    private var parts = 0
    private var entries = 0
    var count = 0
        private set

    fun replay(apply: (List<JsonObject>) -> Unit) {
        val sealed = (dir.listFiles() ?: throw IOException("The record folder couldn't be read."))
            .filter { it.name.startsWith(prefix) && it.name != tail.name }
            .sortedBy { it.name }
        for (file in sealed) {
            if (file.name != part(parts).name || replay(file, false, apply) != PART_SIZE) {
                throw IOException("The record journal has a missing or unreadable part.")
            }
            count += PART_SIZE
            parts++
        }
        if (tail.exists()) {
            entries = replay(tail, true, apply)
            if (entries > PART_SIZE) throw IOException("The record journal has an unreadable tail.")
            count += entries
            if (entries == PART_SIZE) seal()
        }
    }

    private fun replay(file: File, mayTrim: Boolean, apply: (List<JsonObject>) -> Unit): Int {
        var total = 0
        RandomAccessFile(file, if (mayTrim) "rw" else "r").use { input ->
            val batch = ArrayList<JsonObject>()
            var batchBytes = 0
            val end = input.length()
            while (input.filePointer < end) {
                val start = input.filePointer
                val left = end - start
                val size = if (left >= 4) input.readInt() else -1
                if (left >= 4 && size !in 1..MAX_ENTRY) throw IOException("A record journal entry has an invalid length.")
                if (size < 0 || left < size.toLong() + 8) {
                    if (!mayTrim) throw IOException("A sealed record journal entry is incomplete.")
                    input.setLength(start)
                    input.fd.sync()
                    writes.fileFlushes++
                    break
                }
                val bytes = ByteArray(size)
                input.readFully(bytes)
                if (input.readInt() != checksum(bytes)) throw IOException("A record journal entry is damaged.")
                val item = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
                    ?: throw IOException("A record journal entry couldn't be read.")
                batch.add(item)
                total++
                batchBytes += size
                if (batchBytes >= REPLAY_BYTES || batch.size == 64) {
                    apply(batch)
                    batch.clear()
                    batchBytes = 0
                }
            }
            if (batch.isNotEmpty()) apply(batch)
        }
        return total
    }

    fun append(entry: JsonObject) {
        val bytes = entry.toString().toByteArray()
        if (bytes.size !in 1..MAX_ENTRY) throw IOException("The record journal entry is too large.")
        val newTail = !tail.exists()
        RandomAccessFile(tail, "rw").use { output ->
            output.seek(output.length())
            output.writeInt(bytes.size)
            output.write(bytes)
            output.writeInt(checksum(bytes))
            output.fd.sync()
        }
        writes.bytes += bytes.size + 8
        writes.fileFlushes++
        if (newTail) {
            syncDirOrFail(dir)
            writes.directoryFlushes++
        }
        entries++
        count++
        if (entries == PART_SIZE) seal()
    }

    private fun seal() {
        Files.move(tail.toPath(), part(parts).toPath(), StandardCopyOption.ATOMIC_MOVE)
        syncDirOrFail(dir)
        writes.directoryFlushes++
        writes.sealedParts++
        parts++
        entries = 0
    }

    fun discard() {
        // Called after a new base and its containing directory are durable.
        // Failure to delete an old part is harmless: the new generation ignores it.
        dir.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    private fun part(index: Int) = File(dir, prefix + index.toString().padStart(8, '0'))

    companion object {
        /** After sign-out checkpoints, no generation with a captured queue should stay on disk. */
        fun discardObsolete(base: File) {
            val dir = base.absoluteFile.parentFile!!
            val files = dir.listFiles() ?: throw IOException("The record folder couldn't be read.")
            for (file in files) if (file.name.startsWith("${base.name}.journal.")) Files.deleteIfExists(file.toPath())
        }

        private const val PART_SIZE = 256
        private const val MAX_ENTRY = 64 * 1024 * 1024
        private const val REPLAY_BYTES = 1024 * 1024
        private fun checksum(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()
    }
}


/** Account-worker counters for measuring writes without tracing every system call. */
internal class RecordWrites {
    var bytes = 0L
    var baseCount = 0L
    var fileFlushes = 0L
    var directoryFlushes = 0L
    var sealedParts = 0L

    fun read(): JsonObject = buildJsonObject {
        put("bytes", bytes)
        put("base_writes", baseCount)
        put("file_flushes", fileFlushes)
        put("directory_flushes", directoryFlushes)
        put("sealed_parts", sealedParts)
    }
}
