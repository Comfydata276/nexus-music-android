package org.medianexus.music.update

import android.content.Intent

/**
 * **One install attempt**, from the decision to install to Android's last word on it (review
 * of P41, round 2): what was offered, the exact file authorised (its SHA-256 and size), whether
 * the person asked for it ("Update now"), Android's session for it, and where it stands. The
 * updater holds at most one; while it does, no other session is made. Every event that bears on
 * it is put to it (a Play, the car, a download or write, the screens, the channel, a new answer
 * from GitHub, Android's answers, the app starting again), and only the updater ends it.
 *
 * The updater changes its phase under the gate. The installer records the session as soon as
 * it opens and the handoff under the same gate as commit. Ending retains ownership until
 * both the worker and Android have let go.
 */
class Attempt(
    /** The core's offer it is for. */
    val offer: Offer,
    /** The bytes authorised: the release's SHA-256 (hex) and size. Nothing else is installed
     *  by this attempt; another file for the same version ends it. */
    val sha256: String,
    val size: Long,
    /** The file, in the updater's folder. */
    val file: String,
    /** "Update now" (or Android's own confirmation tapped): the person asked for it. */
    val byHand: Boolean,
) {
    /** The version offered and authorised. */
    val version: String get() = offer.version.toString()

    enum class State {
        /** The file is being checked again before the copy. */
        VERIFYING,
        /** Being copied into Android's session; the last look comes at its end. */
        COPYING,
        /** Committed: Android has it and has not answered yet. */
        COMMITTED,
        /** Android asks the person to confirm: its screen, shown only on ours, unlocked. */
        AWAITING_CONFIRMATION,
        /** Revoked or finished, while the worker or Android can still own the session. */
        ENDING,
        /** Over (installed, declined, failed, vetoed or superseded). */
        ENDED,
    }

    @Volatile var state: State = State.VERIFYING

    /** Android's session for it, once made (−1 before). */
    @Volatile var session: Int = -1

    /** Android's confirmation screen for the session, while it waits for one. */
    @Volatile var confirm: Intent? = null

    /** That screen was started, and the app has not left the front since. */
    @Volatile var confirmShown: Boolean = false

    /** When it was committed (elapsed ms), to see when Android's answer is overdue. */
    @Volatile var committedAt: Long = 0

    /** The file this attempt authorises is `sha256` (hex, any case) of `size` bytes. */
    fun authorises(sha256: String?, size: Long): Boolean =
        sha256 != null && sha256.removePrefix("sha256:").equals(this.sha256, ignoreCase = true) && size == this.size

    var workerActive = true
    var sessionGone = false
    var ending: End? = null

    sealed interface End {
        data class Retry(val reason: Moment.Why? = null) : End
        data class Failed(val status: Int = -1) : End
        data object Refused : End
        data object Installed : End
    }

    override fun toString(): String = "attempt $version (${state.name.lowercase()}${if (session >= 0) ", session $session" else ""})"
}
