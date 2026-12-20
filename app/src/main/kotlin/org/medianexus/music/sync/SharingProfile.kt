package org.medianexus.music.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.medianexus.music.nexus.SharingSession
import org.medianexus.music.store.syncDirOrFail
import org.medianexus.music.store.writeAtomically

/** Live builds pause legacy exchange until this person's Nexus session offers sharing. */
internal fun legacySharingAllowed(person: String?, session: SharingSession?, needsLive: Boolean): Boolean =
    !needsLive || session?.let { it.person == person && it.app.verified && it.capable && !it.app.offline } == true

/** Foreground changes refresh reads but do not repeat a refused seed. */
internal class SharingAttempts {
    private var previous: Pair<SharingSession, Long>? = null

    fun changed(session: SharingSession?, enabled: Boolean, offs: Long, offline: Boolean): Boolean {
        val next = session?.takeIf { enabled && !offline && !it.app.offline && it.app.verified && it.capable }
            ?.let { it to offs }
        val start = next != null && next != previous
        previous = next
        return start
    }
}

/** One admission fence for the legacy playlist and both music-server queue workers.
 * The first durable record snapshot is also the profile's cutover mark. */
internal class SharingProfile(private val file: File) {
    private val unreadable = MutableStateFlow(false)
    val blocked = unreadable.asStateFlow()
    val record = PhoneRecord(file) { unreadable.value = true }
    private val refusalFile = File(file.parentFile, "nexus-seed-refusal.txt")
    private val refused = MutableStateFlow<String?>(null)
    val seedRefusal = refused.asStateFlow()
    private val transition = Mutex()
    private enum class Phase { UNOPENED, LEGACY, DRAINING, CUT_OVER, UNREADABLE }
    @Volatile private var phase = Phase.UNOPENED

    val capturesDates get() = phase == Phase.DRAINING || phase == Phase.CUT_OVER

    val opening get() = phase == Phase.UNOPENED
    val cutOver get() = phase == Phase.CUT_OVER

    /** May schedule work before the file has been opened. Every worker checks [admitLegacy]. */
    val mayScheduleLegacy get() = phase == Phase.UNOPENED || phase == Phase.LEGACY

    suspend fun open() {
        if (phase != Phase.UNOPENED) return
        withContext(Dispatchers.IO) {
            transition.withLock {
                if (phase == Phase.UNOPENED) {
                    phase = readPhase()
                    if (phase == Phase.LEGACY) refused.value = readRefusal()
                }
            }
        }
    }

    suspend fun admitLegacy(): Boolean {
        open()
        return phase == Phase.LEGACY
    }

    suspend fun cutOver(
        drain: suspend () -> Unit,
        before: () -> Unit = {},
        abandoned: () -> Unit = {},
        seed: suspend () -> Boolean,
    ): Boolean =
        withContext(Dispatchers.IO) {
            transition.withLock {
                if (phase == Phase.UNOPENED) phase = readPhase()
                if (blocked.value) return@withLock false
                if (phase != Phase.LEGACY) return@withLock cutOver
                // Anything left by an interrupted attempt is still represented
                // by the local dates. The next seed reads them fresh.
                before()
                phase = Phase.DRAINING
                try {
                    drain()
                    if (!seed()) return@withLock false
                    phase = Phase.CUT_OVER
                    refused.value = null
                    true
                } finally {
                    // A failed directory sync may have left the new file visible. Treat it
                    // as a fence, even if storage still prevents using it.
                    if (phase == Phase.DRAINING) {
                        phase = readPhase()
                        if (phase == Phase.LEGACY) withContext(NonCancellable) { abandoned() }
                    }
                }
            }
        }

    /** Kept beside the checkpoint so a refusal can never fence the released path. */
    fun rememberRefusal(words: String) {
        if (refused.value != words) {
            writeAtomically(refusalFile, words.toByteArray(), durable = true)
            refused.value = words
        }
    }

    suspend fun forgetQueue(person: String): Boolean = try {
        record.forgetQueue(person)
        true
    } catch (_: IOException) {
        false
    } catch (_: org.medianexus.music.core.CoreException) {
        false
    }

    companion object {
        private val profiles = HashMap<File, SharingProfile>()

        fun of(data: File): SharingProfile = synchronized(profiles) {
            val file = File(data, "nexus-shared-record.json")
            profiles.getOrPut(file) { SharingProfile(file) }
        }
    }

    private fun readRefusal(): String? = try {
        refusalFile.readText().takeIf { it.isNotBlank() }
    } catch (_: IOException) {
        null
    }

    private fun readPhase(): Phase = try {
        if (!Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).isRegularFile) {
            throw IOException("The sharing checkpoint is not a file.")
        }
        syncDirOrFail(file.parentFile!!)
        Phase.CUT_OVER
    } catch (_: NoSuchFileException) {
        Phase.LEGACY
    } catch (_: IOException) {
        unreadable.value = true
        Phase.UNREADABLE
    }
}
