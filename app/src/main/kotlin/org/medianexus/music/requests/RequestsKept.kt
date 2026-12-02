package org.medianexus.music.requests

import org.medianexus.music.nexus.AppSession

/**
 * P43 (C34 point 5, as Windows' `requests_kept_for` and `remember_requests`): **the Requests
 * entry remembered across runs.** The account whose verified session last found Requests
 * available is kept in settings as its folder name (`Account.key`, never an email). Its entry
 * then stays while a later session of it is unverified, or verified with Requests' status not
 * yet answered, so a cold start with the server out still shows it; the page it opens says
 * core's "checking" or "can't be reached" (P39, M2) and fills in when the server is back.
 * Never for another account on the phone, never while Offline; forgotten once Requests is
 * found switched off for that account.
 */
internal object RequestsKept {
    /**
     * Whether the entry stays without a connection: `remembered` is this account's folder, not
     * Offline, and the session unverified, or verified with its Requests status not yet answered
     * as available or switched off (no status asked yet, one out, or "can't be reached").
     */
    fun kept(session: AppSession?, person: String?, folder: String?, offline: Boolean, access: RequestsAccess, remembered: String): Boolean {
        if (session == null || person == null || folder.isNullOrEmpty() || remembered != folder) return false
        if (session.scope.person != person || offline || session.offline) return false
        if (!session.verified) return true
        return !answered(session, access)
    }

    /**
     * The folder to remember after this answer: a verified, not Offline session of this account
     * that found Requests available remembers its folder; found switched off for it, it is
     * forgotten; anything else (unverified, no answer yet, can't be reached, another session's
     * answer) leaves it as it is.
     */
    fun remembered(session: AppSession?, person: String?, folder: String?, offline: Boolean, access: RequestsAccess, remembered: String): String {
        if (session == null || person == null || folder.isNullOrEmpty() || session.scope.person != person) return remembered
        if (!session.verified || session.offline || offline || !answered(session, access)) return remembered
        return when (access.decision) {
            "server" -> folder
            "disabled" -> if (remembered == folder) "" else remembered
            else -> remembered
        }
    }

    /** This session's Requests status has answered: available, or switched off. */
    private fun answered(session: AppSession, access: RequestsAccess) =
        access.scope?.sameSession(session.scope) == true && (access.showsRequests || access.disabled)
}
