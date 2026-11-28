package org.medianexus.music.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.medianexus.music.store.syncDirOrFail

/** One admission fence for the legacy playlist and both music-server queue workers.
 * The first durable record snapshot is also the profile's cutover mark. */
internal class SharingProfile(private val file: File) {
    val record = PhoneRecord(file)
    private val transition = Mutex()
    private enum class Phase { UNOPENED, LEGACY, DRAINING, CUT_OVER, UNREADABLE }
    @Volatile private var phase = Phase.UNOPENED

    val capturesDates get() = phase == Phase.DRAINING || phase == Phase.CUT_OVER

    val cutOver get() = phase == Phase.CUT_OVER

    /** May schedule work before the file has been opened. Every worker checks [admitLegacy]. */
    val mayScheduleLegacy get() = phase == Phase.UNOPENED || phase == Phase.LEGACY

    suspend fun open() {
        if (phase != Phase.UNOPENED) return
        withContext(Dispatchers.IO) {
            transition.withLock {
                if (phase == Phase.UNOPENED) phase = readPhase()
            }
        }
    }

    suspend fun admitLegacy(): Boolean {
        open()
        return phase == Phase.LEGACY
    }

    suspend fun cutOver(drain: suspend () -> Unit, seed: suspend () -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            transition.withLock {
                if (phase == Phase.UNOPENED || phase == Phase.UNREADABLE) phase = readPhase()
                if (phase != Phase.LEGACY) return@withLock cutOver
                phase = Phase.DRAINING
                try {
                    drain()
                    if (!seed()) return@withLock false
                    phase = Phase.CUT_OVER
                    true
                } finally {
                    // A failed directory sync may have left the new file visible. Treat it
                    // as a fence, even if storage still prevents using it.
                    if (phase == Phase.DRAINING) phase = readPhase()
                }
            }
        }

    private fun readPhase(): Phase = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        syncDirOrFail(file.parentFile!!)
        Phase.CUT_OVER
    } catch (_: NoSuchFileException) {
        Phase.LEGACY
    } catch (_: IOException) {
        Phase.UNREADABLE
    }
}
