package org.medianexus.music.requests

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.AppSession

/**
 * P43 (C34 point 5), Windows' `the_requests_entry_is_kept_while_unverified_and_while_its_status_is_asked`
 * on the phone: the entry stays for the remembered account while its session is unverified, or
 * verified with Requests' status still being asked; not for another account, nor Offline, nor
 * once the status has answered. And what is remembered: an answer of "available" from a verified
 * session remembers this account's folder; "switched off" forgets it; nothing else changes it.
 */
class RequestsKeptTest {
    private fun scope(account: Int, session: Int = 3) = AppScope(buildJsonObject {
        put("backend", "0123456789abcdef0123456789abcdef"); put("account", account); put("session", session); put("life", 1)
    })
    private val mine = scope(7)
    private val person = mine.person!!
    private val folder = "f-wren"
    private fun session(verified: Boolean, offline: Boolean = false, checking: Boolean = !verified, of: AppScope = mine) =
        AppSession(of, offline, verified, checking = checking)
    private fun access(decision: String?, of: AppScope? = mine) = RequestsAccess(of, decision)

    @Test
    fun theEntryIsKeptWhileUnverifiedAndWhileItsStatusIsAsked() {
        val none = access(null)
        assertTrue("unverified, checking", RequestsKept.kept(session(false), person, folder, false, none, folder))
        assertTrue("unverified, not checking (can't reach)", RequestsKept.kept(session(false, checking = false), person, folder, false, none, folder))
        assertTrue("unverified with an earlier run's answer of available", RequestsKept.kept(session(false), person, folder, false, access("server"), folder))
        assertTrue("verified, its status still being asked", RequestsKept.kept(session(true), person, folder, false, none, folder))
        assertTrue("verified, its status could not be reached", RequestsKept.kept(session(true), person, folder, false, access("unavailable"), folder))
        assertTrue("verified, the answer another session's", RequestsKept.kept(session(true), person, folder, false, access("server", scope(7, session = 4)), folder))
        assertFalse("verified and answered available: the connection decides", RequestsKept.kept(session(true), person, folder, false, access("server"), folder))
        assertFalse("verified and answered switched off", RequestsKept.kept(session(true), person, folder, false, access("disabled"), folder))
        assertFalse("Offline (the switch)", RequestsKept.kept(session(false), person, folder, true, none, folder))
        assertFalse("Offline (the session's)", RequestsKept.kept(session(false, offline = true), person, folder, false, none, folder))
        assertFalse("another account remembered", RequestsKept.kept(session(false), person, folder, false, none, "f-gannet"))
        assertFalse("another account signed in: its own folder, the first one's remembered",
            RequestsKept.kept(session(false, of = scope(8)), scope(8).person, "f-gannet", false, none, folder))
        assertFalse("a session that is not this account's", RequestsKept.kept(session(false, of = scope(8)), person, folder, false, none, folder))
        assertFalse("never remembered", RequestsKept.kept(session(false), person, folder, false, none, ""))
        assertFalse("signed out", RequestsKept.kept(null, null, null, false, none, folder))
    }

    @Test
    fun availableRemembersTheFolderAndSwitchedOffForgetsIt() {
        assertEquals("verified, available", folder, RequestsKept.remembered(session(true), person, folder, false, access("server"), ""))
        assertEquals("available replaces another account's", folder, RequestsKept.remembered(session(true), person, folder, false, access("server"), "f-gannet"))
        assertEquals("switched off for it: forgotten", "", RequestsKept.remembered(session(true), person, folder, false, access("disabled"), folder))
        assertEquals("switched off for it, another's remembered: kept", "f-gannet",
            RequestsKept.remembered(session(true), person, folder, false, access("disabled"), "f-gannet"))
        for ((why, s, a) in listOf(
            Triple("unverified", session(false), access("server")),
            Triple("unverified, switched off from an earlier answer", session(false), access("disabled")),
            Triple("no answer yet", session(true), access(null)),
            Triple("can't be reached", session(true), access("unavailable")),
            Triple("another session's answer", session(true), access("disabled", scope(7, session = 4))),
            Triple("Offline", session(true, offline = true), access("disabled")),
        )) assertEquals(why, folder, RequestsKept.remembered(s, person, folder, false, a, folder))
        assertEquals("Offline switch", folder, RequestsKept.remembered(session(true), person, folder, true, access("disabled"), folder))
        assertEquals("signed out", folder, RequestsKept.remembered(null, null, null, false, access("disabled"), folder))
    }
}
