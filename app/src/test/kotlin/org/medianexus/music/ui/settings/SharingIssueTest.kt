package org.medianexus.music.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.medianexus.music.AccountGraph.SharingMode
import org.medianexus.music.R
import org.medianexus.music.nexus.LiveDriver

class SharingIssueTest {
    @Test
    fun sharingReportsOneIssueEvenWithoutLiveAndIsQuietWhenConnected() {
        val noLive = LiveDriver.Status("unsupported", "Live unavailable")
        fun issue(
            mode: SharingMode, refusal: String? = null, blocked: Boolean = false,
            notice: String? = null, clockWrong: Boolean = false,
            status: LiveDriver.Status = noLive,
        ) = sharingIssue(mode, refusal, blocked, notice, clockWrong, status, Int::toString)

        assertEquals(R.string.sharing_unavailable.toString(), issue(SharingMode.UNAVAILABLE))
        assertEquals(R.string.sharing_hello.toString(), issue(SharingMode.HELLO))
        assertEquals(R.string.sharing_blocked.toString(), issue(SharingMode.UNAVAILABLE, "refused", blocked = true))
        assertEquals("refused", issue(SharingMode.UNAVAILABLE, "refused"))
        assertEquals(R.string.keep_in_step_clock.toString(), issue(SharingMode.UNAVAILABLE, clockWrong = true))
        assertEquals(R.string.sharing_held_full.toString(), issue(SharingMode.UNAVAILABLE, notice = "account_full"))
        assertNull(issue(SharingMode.NEXUS, status = LiveDriver.Status("connected", "Connected")))
    }

    @Test
    fun withLinkingOffAtTheServerOnlyCoresLineIsSaidNotThatSharingWaits() {
        // The lead's ruling on P28's question 3 (one-host mode): problems that need the
        // person still show.
        fun issue(mode: SharingMode, clockWrong: Boolean = false) =
            sharingIssue(mode, null, false, null, clockWrong, null, Int::toString, linkingOff = true)
        assertNull(issue(SharingMode.UNAVAILABLE))
        assertNull(issue(SharingMode.HELLO))
        assertEquals(R.string.keep_in_step_clock.toString(), issue(SharingMode.UNAVAILABLE, clockWrong = true))
    }
}
