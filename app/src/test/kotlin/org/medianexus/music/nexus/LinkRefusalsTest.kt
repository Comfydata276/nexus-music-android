package org.medianexus.music.nexus

import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P43 item 3 (C36's M1 and M3 for the phone): each account's last 20 refused moves are kept in
 * its own folder, with the local time, and survive a restart; another account's are never in
 * memory or shown, and none while signed out; a line stays one line whatever the device is
 * called.
 */
class LinkRefusalsTest {
    private val root = Files.createTempDirectory("refusals").toFile()
    private var clock = LocalDateTime.of(2026, 12, 2, 19, 30, 0)
    private fun refusals() = LinkRefusals({ key -> File(root, "accounts/$key") }, now = { clock.also { clock = clock.plusSeconds(1) } })
    private fun line(n: Int) = "refused: \"Pocket $n\"; decided by the other device; cause busy"

    @Test
    fun eachAccountKeepsItsLastTwentyInItsOwnFolderAcrossARestart() {
        val first = refusals()
        first.account("f-wren")
        repeat(25) { first.record(line(it)) }
        assertEquals(LinkRefusals.KEPT, first.lines.value.size)
        assertEquals("2026-12-02 19:30:05 ${line(5)}", first.lines.value.first())
        assertEquals("2026-12-02 19:30:24 ${line(24)}", first.lines.value.last())
        val file = File(root, "accounts/f-wren/${LinkRefusals.FILE}")
        assertEquals(first.lines.value, file.readLines())
        // A restart: the same lines, read from the account's own file.
        val again = refusals()
        again.account("f-wren")
        assertEquals(first.lines.value, again.lines.value)
    }

    @Test
    fun anotherAccountNeverSeesThemAndNoneAreKeptSignedOut() {
        val refusals = refusals()
        refusals.account("f-wren")
        refusals.record(line(1))
        refusals.account("f-gannet")
        assertEquals("gannet sees none of wren's", emptyList<String>(), refusals.lines.value)
        refusals.record(line(2))
        assertEquals(listOf("2026-12-02 19:30:01 ${line(2)}"), refusals.lines.value)
        refusals.account(null)
        assertEquals("signed out: none", emptyList<String>(), refusals.lines.value)
        refusals.record(line(3))
        assertEquals("a refusal while signed out is nobody's", emptyList<String>(), refusals.lines.value)
        refusals.account("f-wren")
        assertEquals(listOf("2026-12-02 19:30:00 ${line(1)}"), refusals.lines.value)
        assertTrue("gannet's file untouched by wren", File(root, "accounts/f-gannet/${LinkRefusals.FILE}").readLines().single().endsWith(line(2)))
    }

    @Test
    fun aLineStaysOneLineWhateverTheName() {
        val refusals = refusals()
        refusals.account("f-wren")
        // Core escapes the name ({:?}); a stray break of any other kind is flattened here.
        refusals.record("refused: \"Pocket \\\"Mini\\\"\\nTwo\"; decided by the other device; cause cannot")
        refusals.record("refused: \"Odd\nName\"; decided by this device; cause no-answer")
        val file = File(root, "accounts/f-wren/${LinkRefusals.FILE}").readLines()
        assertEquals(2, file.size)
        assertTrue(file[0].endsWith("refused: \"Pocket \\\"Mini\\\"\\nTwo\"; decided by the other device; cause cannot"))
        assertTrue(file[1].endsWith("refused: \"Odd Name\"; decided by this device; cause no-answer"))
    }
}
