package org.medianexus.music.nexus

import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.medianexus.music.store.writeAtomically

/**
 * P43 item 3 (C36 for the phone): **the phone's record of refused moves**, as Windows keeps it.
 * Each ending of a move with who decided and the cause word comes from core
 * (`Said::refusal_line`: `refused: "Pocket"; decided by the other device; cause busy`, the
 * device's name escaped so it stays one line). The last [KEPT] of each account are kept on disk
 * in the account's own folder ([FILE]), with the local time, and shown in Diagnostics' part that
 * stays on the phone.
 *
 * **A refusal is the account's whose turn made it** (review of P43, 1; C36's one MUST on
 * Windows): [record] is given that account's folder by the link, and writes there whoever is
 * signed in when it arrives. Only the signed-in account's lines are ever shown ([lines]); a
 * change of account shows that account's own record, and none when signed out.
 */
internal class LinkRefusals(
    /** The account's own folder, by its folder name (`Account.key`). */
    private val folderOf: (String) -> File,
    /** Where the file is written: off the caller's thread, in order. */
    private val write: (Runnable) -> Unit = Runnable::run,
    private val now: () -> LocalDateTime = LocalDateTime::now,
    /** A refusal could not be written to disk (a full disk, say): noted in Diagnostics' own log,
     *  so that it does not look like "no refusals". */
    private val failed: () -> Unit = {},
) {
    private val state = MutableStateFlow<List<String>>(emptyList())

    /** The signed-in account's last refusals, newest last. */
    val lines: StateFlow<List<String>> = state.asStateFlow()

    /** The signed-in account's folder; null when signed out. */
    private var shown: String? = null

    /** Each account's lines as last read or written this run (so a write still queued is never
     *  read back stale). */
    private val kept = HashMap<String, List<String>>()

    /** The signed-in account changed (its folder name; null when signed out): its own record. */
    @Synchronized
    fun account(key: String?) {
        if (key == shown) return
        shown = key
        state.value = key?.let(::linesOf).orEmpty()
    }

    /**
     * A refusal (core's line) made in the turn of the account whose folder is [key]: kept in
     * that account's own record and file, whoever is signed in now; shown only if it is the
     * signed-in account's. A refusal no account's turn made (null) is nobody's.
     */
    @Synchronized
    fun record(line: String, key: String?) {
        if (key.isNullOrEmpty()) return
        // (Core's line is one line already; a stray break would bend the file.)
        val stamped = "${now().format(TIME)} ${line.replace('\n', ' ').replace('\r', ' ')}"
        val next = (linesOf(key) + stamped).takeLast(KEPT)
        kept[key] = next
        if (key == shown) state.value = next
        val file = File(folderOf(key), FILE)
        val bytes = next.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        write(Runnable {
            try {
                file.parentFile?.mkdirs()
                writeAtomically(file, bytes)
            } catch (_: IOException) {
                // Still kept in memory and shown; the next refusal writes them all.
                failed()
            }
        })
    }

    private fun linesOf(key: String): List<String> = kept.getOrPut(key) { read(File(folderOf(key), FILE)) }

    private fun read(file: File): List<String> = try {
        file.readLines(Charsets.UTF_8).filter(String::isNotBlank).takeLast(KEPT)
    } catch (_: IOException) {
        emptyList()
    }

    companion object {
        const val KEPT = 20
        const val FILE = "link-refusals.txt"
        /** Diagnostics' own note when a write failed. */
        const val WRITE_FAILED_NOTE = "Link: a refused move could not be kept on this phone (the write failed)"
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }
}
