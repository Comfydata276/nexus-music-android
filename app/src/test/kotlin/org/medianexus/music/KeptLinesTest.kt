package org.medianexus.music

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The detailed log in the export (P77): the file 0.9.10 (bfde860b) wrote is read as it is after
 * the update, shown for the player, car apps, updates and sound, and masked.
 */
class KeptLinesTest {
    @get:Rule val folder = TemporaryFolder()
    private val scheduler = TestCoroutineScheduler()
    private val io = StandardTestDispatcher(scheduler)
    private val scope = CoroutineScope(SupervisorJob() + io)

    @After
    fun stop() = scope.cancel()

    /**
     * A file as bfde860b's Diagnostics writes it: `first\tlast\tcount\ttext`, one line each,
     * joined by newlines, no newline after the last (Diagnostics.save; the class is unchanged
     * since bfde860b). Made-up times and lines of the kinds it writes.
     */
    private val written0910 = listOf(
        "1796000000000\t1796000000000\t1\tUpdate: installed 0.9.10 (was 0.9.9; by itself, session 1234567)",
        "1796000100000\t1796000100000\t1\tUpdate: Android put 0.9.10 in place",
        "1796100000000\t1796150000000\t3\tplayer started by a media browser connecting (a car, or the system), with the app not running",
        "1796150000500\t1796150000500\t1\tconnection from com.google.android.projection.gearhead by Android's own media session and browser: let in. Android trusts it: yes; known host: yes",
        "1796150001000\t1796150001000\t1\tlibrary opened by com.google.android.projection.gearhead (recent: no; offline: no; suggested: no)",
        "1796150002000\t1796150002000\t1\tforeground: entered at once by a car, 586 ms after the player was made",
        "1796150003000\t1796150003000\t1\tthe shared library couldn't be loaded: dlopen failed: /data/app/~~x/lib/arm64/libcore.so not found",
        "1796150004000\t1796150004000\t1\tUpdate: the check failed (network, https://api.example.org/repos/x failed at 192.168.1.20:443)",
        "1796150005000\t1796150005000\t1\tUpdate: the check failed (refused, 'Owner Name' at owner@example.com)",
        "1796150006000\t1796150006000\t1\tdownloads: the job was stopped by Android (reason 3); they wait until it runs again",
        "1796150007000\t1796150007000\t1\tplayback error: ERROR_CODE_IO_NETWORK_CONNECTION_FAILED (the server answered 502)",
    ).joinToString("\n")

    @Test
    fun theFileTheLastVersionWroteIsReadAndShownMasked() {
        val file = File(folder.root, "diagnostics.txt")
        file.writeText(written0910)
        val log = Diagnostics(file, scope, io)
        scheduler.advanceUntilIdle()
        assertEquals(11, log.entries().size)
        val section = KeptLines.section(log.entries())
        assertTrue(section, section.contains("2026-11-30 00:55:00  Update: Android put 0.9.10 in place"))
        assertTrue(section, section.contains("connection from com.google.android.projection.gearhead by Android's own media session and browser: let in."))
        assertTrue(section, section.contains("library opened by com.google.android.projection.gearhead"))
        assertTrue(section, section.contains("player started by a media browser connecting (a car, or the system), with the app not running  (3 times since"))
        assertTrue(section, section.contains("playback error: ERROR_CODE_IO_NETWORK_CONNECTION_FAILED (the server answered 502)"))
        // Masked: an address, a host, an email, quoted words. Left out: other kinds of line.
        assertTrue(section, section.contains("Update: the check failed (network, [address] failed at [address])"))
        assertTrue(section, section.contains("Update: the check failed (refused, [words] at [address])"))
        assertFalse(section, section.contains("example"))
        assertFalse(section, section.contains("192.168"))
        assertFalse(section, section.contains("Owner Name"))
        assertFalse(section, section.contains("libcore"))
        assertFalse(section, section.contains("downloads:"))
        assertTrue(section, section.contains("(2 lines of other kinds left out)"))
    }

    @Test
    fun maskLeavesPackageNamesVersionsAndContractionsAlone() {
        assertEquals("connection from com.android.car.media: let in", KeptLines.mask("connection from com.android.car.media: let in"))
        assertEquals("Update: installed 0.9.11 (was 0.9.10)", KeptLines.mask("Update: installed 0.9.11 (was 0.9.10)"))
        assertEquals("playing could not be started: Android wouldn't allow it", KeptLines.mask("playing could not be started: Android wouldn't allow it"))
        assertEquals("sound: to [address]", KeptLines.mask("sound: to music.example.net:4533"))
        assertEquals("a [path] here", KeptLines.mask("a /storage/emulated/0/Music here"))
    }
}
