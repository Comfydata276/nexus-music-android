package org.medianexus.music.ui.link

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q-ROW: the queue sheet's "Last played on <device> · Play here" row shows only with nobody the
 * host, as Windows' queue panel does. While this phone is the host it is playing, and "Play here"
 * would throw that away for the other device's older place (the tester's K1 case: the PC's
 * Copper Four offered while the phone played on); while another device is the host, its queue is
 * on show and nothing is offered. test7 mode is as before.
 */
class LeftMusicRowTest {
    /** As the sheet works it out: in one-host mode, steering is "another device is the host". */
    private fun offered(shown: HostUi.Shown?): Boolean {
        val host = shown?.let { HostUi(it) }
        return offersLeftMusic(oneHost = true, host = host, steering = host?.another == true)
    }

    @Test
    fun noRowWhileThisPhoneIsTheHost() {
        assertFalse(offered(HostUi.Shown.HERE))
    }

    @Test
    fun noRowWhileAnotherDeviceIsTheHost() {
        assertFalse(offered(HostUi.Shown.THERE))
        assertFalse("nor while its line is held", offered(HostUi.Shown.HELD))
    }

    @Test
    fun theRowWithNobodyTheHost() {
        assertTrue(offered(HostUi.Shown.NOBODY))
        assertTrue("nor any host known yet: as Windows, offered", offered(null))
    }

    @Test
    fun test7ModeIsAsBefore() {
        assertTrue(offersLeftMusic(oneHost = false, host = null, steering = false))
        assertFalse(offersLeftMusic(oneHost = false, host = null, steering = true))
    }

    /** The sheet asks [offersLeftMusic], and the row's tap takes the left music as it did. */
    @Test
    fun theSheetAsksItAndTheTapTakesAsToday() {
        val sheet = File("src/main/kotlin/org/medianexus/music/ui/player/QueueSheet.kt").readText()
        for (line in listOf(
            "(sharedElsewhere ?: elsewhere)?.takeIf { offersLeftMusic(oneHost, host, steering) }?.let { there ->",
            "val take = { if (sharedElsewhere != null) ui.account?.sharingQueue?.continueHere(there) else ui.account?.queueStep?.continueHere() }",
            "if (oneHost) LastPlayedRow(there.by, there.title, there.artist, { take() })",
            "else ElsewhereCard(there, shared = sharedElsewhere != null) { take() }",
        )) assertTrue("QueueSheet.kt no longer has: $line", sheet.contains(line))
        assertTrue("the elsewhere row is offered in one place only", Regex("""key = "elsewhere"""").findAll(sheet).count() == 1)
    }
}
