package org.medianexus.music.nexus

import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P43 item 3 (C36's M1 and M3 for the phone): each account's last 20 refused moves are kept in
 * its own folder, with the local time, and survive a restart; a refusal is the account's whose
 * turn made it, whoever is signed in when it arrives (review of P43, 1); only the signed-in
 * account's are shown, none while signed out; a line stays one line whatever the device is
 * called; a failed write is noted.
 */
class LinkRefusalsTest {
    private val root = Files.createTempDirectory("refusals").toFile()
    private var clock = LocalDateTime.of(2026, 12, 2, 19, 30, 0)
    private var failures = 0
    private fun refusals(folderOf: (String) -> File = { key -> File(root, "accounts/$key") }) =
        LinkRefusals(folderOf, now = { clock.also { clock = clock.plusSeconds(1) } }, failed = { failures++ })
    private fun line(n: Int) = "refused: \"Pocket $n\"; decided by the other device; cause busy"
    private fun file(key: String) = File(root, "accounts/$key/${LinkRefusals.FILE}")

    @Test
    fun eachAccountKeepsItsLastTwentyInItsOwnFolderAcrossARestart() {
        val first = refusals()
        first.account("f-wren")
        repeat(25) { first.record(line(it), "f-wren") }
        assertEquals(LinkRefusals.KEPT, first.lines.value.size)
        assertEquals("2026-12-02 19:30:05 ${line(5)}", first.lines.value.first())
        assertEquals("2026-12-02 19:30:24 ${line(24)}", first.lines.value.last())
        assertEquals(first.lines.value, file("f-wren").readLines())
        // A restart: the same lines, read from the account's own file.
        val again = refusals()
        again.account("f-wren")
        assertEquals(first.lines.value, again.lines.value)
    }

    @Test
    fun aRefusalIsTheAccountsWhoseTurnMadeItWhoeverIsSignedInWhenItArrives() {
        val refusals = refusals()
        refusals.account("f-wren")
        refusals.record(line(1), "f-wren")
        // gannet signs in; a refusal from wren's turn arrives after.
        refusals.account("f-gannet")
        assertEquals("gannet sees none of wren's", emptyList<String>(), refusals.lines.value)
        refusals.record(line(2), "f-wren")
        assertEquals("not in gannet's list", emptyList<String>(), refusals.lines.value)
        assertFalse("not in gannet's file", file("f-gannet").exists())
        assertEquals("in wren's file", listOf(line(1), line(2)), file("f-wren").readLines().map { it.substringAfter(" ").substringAfter(" ") })
        // gannet's own refusal is his.
        refusals.record(line(3), "f-gannet")
        assertEquals(listOf("2026-12-02 19:30:02 ${line(3)}"), refusals.lines.value)
        // Signed out: a refusal from wren's turn is still written to her file, and shown to nobody.
        refusals.account(null)
        assertEquals("signed out: none shown", emptyList<String>(), refusals.lines.value)
        refusals.record(line(4), "f-wren")
        assertEquals("signed out: still none shown", emptyList<String>(), refusals.lines.value)
        assertTrue("signed out: written to wren's file", file("f-wren").readLines().last().endsWith(line(4)))
        // A refusal no account's turn made is nobody's.
        refusals.record(line(5), null)
        refusals.account("f-wren")
        assertEquals(listOf(line(1), line(2), line(4)), refusals.lines.value.map { it.substringAfter(" ").substringAfter(" ") })
        assertEquals("gannet's file: his one", 1, file("f-gannet").readLines().size)
    }

    @Test
    fun aLineStaysOneLineWhateverTheName() {
        val refusals = refusals()
        refusals.account("f-wren")
        // Core escapes the name ({:?}); a stray break of any other kind is flattened here.
        refusals.record("refused: \"Pocket \\\"Mini\\\"\\nTwo\"; decided by the other device; cause cannot", "f-wren")
        refusals.record("refused: \"Odd\nName\"; decided by this device; cause no-answer", "f-wren")
        val lines = file("f-wren").readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("refused: \"Pocket \\\"Mini\\\"\\nTwo\"; decided by the other device; cause cannot"))
        assertTrue(lines[1].endsWith("refused: \"Odd Name\"; decided by this device; cause no-answer"))
    }

    @Test
    fun aFailedWriteIsNotedAndTheRefusalStillShown() {
        // The account's folder cannot be made: a file stands where it should be.
        val blocked = File(root, "blocked").apply { writeText("not a folder") }
        val refusals = refusals { File(blocked, it) }
        refusals.account("f-wren")
        refusals.record(line(1), "f-wren")
        assertEquals(1, failures)
        assertEquals("still shown", 1, refusals.lines.value.size)
    }
}
