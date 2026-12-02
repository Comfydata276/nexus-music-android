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
 * stays on the phone. Only the signed-in account's are ever in memory or on screen: a change of
 * account reads that account's own file, and none when signed out.
 */
internal class LinkRefusals(
    /** The account's own folder, by its folder name (`Account.key`). */
    private val folderOf: (String) -> File,
    /** Where the file is written: off the caller's thread, in order. */
    private val write: (Runnable) -> Unit = Runnable::run,
    private val now: () -> LocalDateTime = LocalDateTime::now,
) {
    private val state = MutableStateFlow<List<String>>(emptyList())

    /** The signed-in account's last refusals, newest last. */
    val lines: StateFlow<List<String>> = state.asStateFlow()

    private var account: String? = null

    /** The signed-in account changed (its folder name; null when signed out): its own record. */
    @Synchronized
    fun account(key: String?) {
        if (key == account) return
        account = key
        state.value = if (key == null) emptyList() else read(File(folderOf(key), FILE))
    }

    /** A refusal (core's line) for the signed-in account: kept, the file written whole. */
    @Synchronized
    fun record(line: String) {
        val key = account ?: return
        // (Core's line is one line already; a stray break would bend the file.)
        val stamped = "${now().format(TIME)} ${line.replace('\n', ' ').replace('\r', ' ')}"
        val next = (state.value + stamped).takeLast(KEPT)
        state.value = next
        val file = File(folderOf(key), FILE)
        val bytes = next.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        write(Runnable {
            try {
                file.parentFile?.mkdirs()
                writeAtomically(file, bytes)
            } catch (_: IOException) {
                // Not kept on disk this once: still shown, and the next refusal writes them all.
            }
        })
    }

    private fun read(file: File): List<String> = try {
        file.readLines(Charsets.UTF_8).filter(String::isNotBlank).takeLast(KEPT)
    } catch (_: IOException) {
        emptyList()
    }

    companion object {
        const val KEPT = 20
        const val FILE = "link-refusals.txt"
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }
}
