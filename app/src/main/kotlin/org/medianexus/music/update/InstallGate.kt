package org.medianexus.music.update

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * **The one lock between the updater's last look and everything that makes it the wrong moment**
 * (review of P41, round 2, M1). The updater takes it for its last decision and Android's
 * `session.commit()`, with nothing between; whatever starts the music, brings the screens to
 * the front, starts a song download or a write, or changes the channel publishes that under
 * the same lock. So either the change came first and the last look sees it (nothing is
 * committed), or the commit came first: then the change waits for the lock, for as long as
 * the commit call takes (Diagnostics notes how long it was held), and is carried out after,
 * while Android replaces the app.
 *
 * **A Play asked for and not yet sounding** counts as sounding from the moment it arrives: a
 * headset button with the player not running (`PlayButtonReceiver`, before the service is even
 * started), a button or a car's request arriving at the service (before the sign-in and the
 * saved queue are loaded), a Play pressed on a controller. It is kept until the music sounds,
 * the request fails or is overtaken (a Pause, a Stop), or at the longest [PLAY_HELD_MS].
 *
 * The lock is only ever held for in-memory reads and the one commit call: nothing that waits on
 * the network or on another app is done under it (the car's provider is read before).
 */
class InstallGate(private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val lock = ReentrantLock()
    /** Plays asked for and not yet settled: their number, and until when each counts. */
    private class Play(val deadline: Long, var preparing: () -> Boolean = { false })
    private val plays = HashMap<Long, Play>()
    private var next = 1L
    private var writes = 0
    private var applyingPeerPauses = 0
    private val playingSoon = kotlinx.coroutines.flow.MutableStateFlow(false)
    val pendingPlay: kotlinx.coroutines.flow.StateFlow<Boolean> = playingSoon
    @Volatile var playLeak: (() -> Unit)? = null
    /** How long the lock was last held for a commit (ms), for Diagnostics. */
    @Volatile var lastHeldMs: Long = 0
        private set
    /** A Play arrived while the lock was held for a commit (it waited, then was carried out). */
    @Volatile var playWaited: Boolean = false
        private set
    @Volatile private var committing = false

    /** This thread holds the gate (for tests of the order of things). */
    fun lockedHere(): Boolean = lock.isHeldByCurrentThread

    /** `what` under the lock: every change the last look must see whole, before or after it. */
    fun <T> locked(what: () -> T): T = lock.withLock(what)

    /** The updater's last look and commit: `what` under the lock, timed. */
    fun <T> commit(what: () -> T): T = lock.withLock {
        val began = elapsedMs()
        committing = true
        try {
            what()
        } finally {
            committing = false
            lastHeldMs = elapsedMs() - began
        }
    }

    /** From admission through arming the hold, even if the player has already gone quiet.
     * The player and the line run outside the gate, as Play preparation does. */
    fun <T> duringPeerPause(apply: () -> T): T {
        locked { applyingPeerPauses++ }
        try {
            return apply()
        } finally {
            locked { applyingPeerPauses-- }
        }
    }

    fun peerPausePending(): Boolean = locked { applyingPeerPauses != 0 }

    /** A Play was asked for. Waits while a commit holds the lock. Its number, to settle it. */
    fun playAsked(): Long {
        if (committing) playWaited = true
        return lock.withLock {
            val id = next++
            plays[id] = Play(elapsedMs() + PLAY_HELD_MS)
            playingSoon.value = true
            id
        }
    }

    /** An active preparation keeps its own reservation even past the leak deadline. */
    fun preparingPlay(id: Long, preparing: () -> Boolean) = lock.withLock {
        plays[id]?.preparing = preparing
    }

    /** That Play came to nothing (refused, failed, overtaken). */
    fun playSettled(id: Long) = lock.withLock {
        plays.remove(id)
        playingSoon.value = plays.isNotEmpty()
    }

    /** A Play is asked for and not yet sounding. The deadline is a leak guard. */
    fun playPending(): Boolean = lock.withLock {
        val now = elapsedMs()
        if (plays.values.removeAll { it.deadline <= now && !it.preparing() }) playLeak?.invoke()
        (plays.isNotEmpty()).also { playingSoon.value = it }
    }

    /** A write of the person's things begins: counted from now, under the lock. */
    fun writeBegins() = lock.withLock { writes++ }

    fun writeEnds() = lock.withLock { if (writes > 0) writes-- }

    val writing: Boolean get() = lock.withLock { writes > 0 }

    companion object {
        /** Every normal completion releases its own reservation. This bounds a leaked one. */
        const val PLAY_HELD_MS = 5 * 60_000L

        /** The app's one gate. */
        val app = InstallGate()
    }
}
