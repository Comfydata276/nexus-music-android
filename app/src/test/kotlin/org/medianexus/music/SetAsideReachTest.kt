package org.medianexus.music

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.ServerWatch.Heard
import org.medianexus.music.net.ApiError

/**
 * P93 A: while the music login is set aside (the music server refused it; core checks it again
 * by itself), no "Can't reach server" pill over a server that did answer, also after Offline
 * on and off; a server that truly can't be reached still shows it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SetAsideReachTest {
    private var answer: suspend () -> Unit = {}
    private var aside = false
    private var pings = 0
    private var online = 0
    private var caughtUp = 0

    private fun TestScope.watch() = ServerWatch(
        backgroundScope,
        ping = { pings++; answer() },
        cameOnline = { online++ },
        signInGone = {},
        caughtUp = { caughtUp++ },
        setAside = { aside },
    )

    /** The pill as the title bar shows it (home network not out of bounds). */
    private fun ServerWatch.pill() = state.value.pill(blocked = false)

    // ---- Pure: what an ask heard, what core's check heard, the pill ----------------------------

    @Test
    fun whatAnAskHeard() {
        assertEquals(Heard.THERE, ServerWatch.heard(null, asideBefore = false))
        // A refusal the server sent is the server answering (Windows' check_connection).
        assertEquals(Heard.THERE, ServerWatch.heard(ApiError.Server(40, ""), asideBefore = false))
        assertEquals(Heard.THERE, ServerWatch.heard(ApiError.Server(41, ""), asideBefore = false))
        // The phone's own refusal of a login already set aside: nothing was sent.
        assertEquals(Heard.NOTHING, ServerWatch.heard(ApiError.Server(40, ""), asideBefore = true))
        assertEquals(Heard.GONE, ServerWatch.heard(ApiError.Network("gone"), asideBefore = true))
        assertEquals(Heard.GONE, ServerWatch.heard(ApiError.NotSubsonic("502"), asideBefore = false))
        assertEquals(Heard.GONE, ServerWatch.heard(ApiError.Server(0, "broke"), asideBefore = false))
    }

    @Test
    fun whatCoresCheckHeard() {
        assertEquals(Heard.THERE, ServerWatch.checked("refused", asked = true))
        assertEquals(Heard.THERE, ServerWatch.checked("accepted", asked = true))
        assertEquals(Heard.GONE, ServerWatch.checked("no_answer", asked = true))
        assertEquals(Heard.NOTHING, ServerWatch.checked("no_answer", asked = false))
        assertEquals(Heard.NOTHING, ServerWatch.checked(null, asked = true))
    }

    @Test
    fun thePill() {
        assertFalse(Reach().pill(blocked = false))
        assertTrue(Reach(unreachable = true).pill(blocked = false))
        assertFalse(Reach(unreachable = true, sure = false).pill(blocked = false))
        assertFalse(Reach(unreachable = true).pill(blocked = true))
        assertTrue(Reach(manual = true).pill(blocked = true))
        assertTrue(Reach(manual = true, unreachable = true, sure = false).pill(blocked = false))
    }

    // ---- The watch ------------------------------------------------------------------------------

    @Test
    fun offlineOnAndOffWhileSetAsideShowsNoCantReachAndTheCheckSettlesIt() = runTest {
        val watch = watch()
        // Refused and set aside; every ask is the phone's own refusal, unsent.
        aside = true
        answer = { throw ApiError.Server(40, "") }
        watch.manual(true)
        watch.manual(false)
        runCurrent()
        assertFalse("no pill: nothing was heard from the server", watch.pill())
        // Core's check is answered "no" by the server: it is there; caught up, nothing said.
        watch.musicChecked(Heard.THERE)
        assertFalse(watch.state.value.offline)
        assertFalse(watch.pill())
        assertEquals(1, caughtUp)
        assertEquals(0, online)
    }

    @Test
    fun offlineOnAndOffWhileSetAsideWithTheServerStoppedShowsThePillOnceTheCheckFails() = runTest {
        val watch = watch()
        aside = true
        answer = { throw ApiError.Server(40, "") }
        watch.manual(true)
        watch.manual(false)
        runCurrent()
        watch.musicChecked(Heard.GONE)
        assertTrue(watch.pill())
        // The watch's own asks stay the phone's own refusal: they change nothing.
        advanceTimeBy(ServerWatch.AGAIN_MILLIS * 3)
        assertTrue(watch.pill())
        // The server answers core's next check: back.
        watch.musicChecked(Heard.THERE)
        assertFalse(watch.pill())
    }

    @Test
    fun aRefusalTheServerSentIsTheServerThere() = runTest {
        val watch = watch()
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        assertTrue(watch.pill())
        // It answers again, refusing the sign-in (a lockout): it is there.
        answer = { throw ApiError.Server(40, "Wrong username or password") }
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        assertFalse(watch.pill())
        assertFalse(watch.state.value.unreachable)
    }

    @Test
    fun aCheckWhileOfflineByHandChangesNothing() = runTest {
        val watch = watch()
        watch.manual(true)
        watch.musicChecked(Heard.GONE)
        watch.musicChecked(Heard.THERE)
        assertTrue(watch.state.value.manual)
        assertFalse(watch.state.value.unreachable)
        assertEquals(0, caughtUp + online)
    }

    @Test
    fun nothingWrongNothingChanges() = runTest {
        val watch = watch()
        watch.check()
        runCurrent()
        assertFalse(watch.pill())
        assertEquals(1, pings)
        assertEquals(0, caughtUp + online)
    }

    // ---- P93b: no "Back online" while the sign-in is still refused -----------------------------

    @Test
    fun aRefusalAfterAnOutageSaysNoBackOnlineUntilTheSignInIsAccepted() = runTest {
        val watch = watch()
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        assertTrue(watch.pill())
        // The server answers again, refusing the sign-in (a lockout): that answer sets the login aside.
        answer = { aside = true; throw ApiError.Server(40, "Wrong username or password") }
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        assertFalse(watch.pill())
        assertEquals("no Back online while the pages say the sign-in was refused", 0, online)
        assertEquals("the pages asked again, quietly (they say the refusal)", 1, caughtUp)
        // Core's check is accepted, then the login renewed: Back online now, and its catching up.
        watch.musicChecked(Heard.THERE)
        assertEquals(0, online)
        aside = false
        assertTrue(watch.renewed())
        assertEquals(1, online)
        assertFalse("said once", watch.renewed())
        assertEquals(1, online)
    }

    @Test
    fun coresCheckFindingTheServerBackWhileRefusedSaysBackOnlineAtTheRenewal() = runTest {
        val watch = watch()
        aside = true
        answer = { throw ApiError.Server(40, "") }
        watch.musicChecked(Heard.GONE)
        assertTrue(watch.pill())
        watch.musicChecked(Heard.THERE)
        assertFalse(watch.pill())
        assertEquals(0, online)
        assertEquals(1, caughtUp)
        aside = false
        assertTrue(watch.renewed())
        assertEquals(1, online)
    }

    @Test
    fun aRenewalWithNoReturnHeldBackSaysNothing() = runTest {
        val watch = watch()
        watch.check()
        runCurrent()
        assertFalse(watch.renewed())
        // Back while not refused: Back online at once, as before; the renewal after says nothing more.
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        answer = {}
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        assertEquals(1, online)
        assertFalse(watch.renewed())
        assertEquals(1, online)
    }

    @Test
    fun offlineByHandOrTheAccountGoneMeanwhileOwesNoBackOnline() = runTest {
        val watch = watch()
        aside = true
        watch.musicChecked(Heard.GONE)
        watch.musicChecked(Heard.THERE)
        watch.manual(true)
        aside = false
        assertFalse(watch.renewed())
        watch.manual(false)
        aside = true
        watch.musicChecked(Heard.GONE)
        watch.musicChecked(Heard.THERE)
        watch.reset()
        aside = false
        assertFalse(watch.renewed())
        assertEquals(0, online)
    }
}
