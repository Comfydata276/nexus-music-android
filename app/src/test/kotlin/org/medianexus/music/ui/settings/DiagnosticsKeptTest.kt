package org.medianexus.music.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** Review of P43, 2: the saved Diagnostics file's part kept on this phone, as the page shows it. */
class DiagnosticsKeptTest {
    private val heading = "Kept on this phone, not sent:"
    private val refusals = "Last refusals of moves (kept on this phone, newest last):"

    @Test
    fun theRefusalsAreInTheSavedFileUnderThePartKeptOnThePhone() {
        val line = "2026-12-02 19:30:00 refused: \"Den\"; decided by this device; cause no-answer"
        assertEquals("$heading\n$refusals\n$line\n\n", keptOnPhone(heading, null, refusals, listOf(line)))
        assertEquals("$heading\nTakeovers: 2\n$refusals\n$line\n\n", keptOnPhone(heading, "Takeovers: 2", refusals, listOf(line)))
        assertEquals("nothing kept: nothing added", "", keptOnPhone(heading, null, refusals, emptyList()))
    }
}
