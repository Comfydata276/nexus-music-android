package org.medianexus.music.playback

import android.os.SystemClock

/**
 * The library's browsers (a car's screen, the Assistant) that are browsing now (P73). While one
 * is, the server's return is wanted, as it is while a screen of the app is in front: the phone
 * may be in a pocket with its screen off, the app started by the car, nothing playing yet, and
 * the server's first answer late on a slow connection. Without this, nothing asked the server
 * again and the car showed only what is on the phone until the phone itself was looked at.
 *
 * A browser counts from its first request to the library until it disconnects, and no longer
 * than [WINDOW_MILLIS] after its last request: an older car's browser may never be told gone
 * (the legacy bridge does not relay a disconnect), and a car that left must not keep the
 * server asked after for ever. Asking more than a screen would is not done here: this only
 * says whether something wants to know; ServerWatch keeps its own pacing.
 */
internal class Browsing(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private val lock = Any()
    private val lastAsked = HashMap<Any, Long>()

    /** `browser` asked the library for something. True when it was not browsing until now (it
     *  is then as a screen coming to the front: worth one ask of an out-of-reach server). */
    fun asked(browser: Any): Boolean = synchronized(lock) {
        val now = clock()
        val was = lastAsked[browser]?.let { now - it < WINDOW_MILLIS } == true
        lastAsked[browser] = now
        !was
    }

    /** `browser` disconnected. */
    fun gone(browser: Any) = synchronized(lock) { lastAsked.remove(browser); Unit }

    /** The library's session has ended, and every browser with it. */
    fun allGone() = synchronized(lock) { lastAsked.clear() }

    /** Whether any browser is browsing now. */
    fun now(): Boolean = synchronized(lock) {
        val now = clock()
        lastAsked.values.removeAll { now - it >= WINDOW_MILLIS }
        lastAsked.isNotEmpty()
    }

    companion object {
        /** Long enough for a car left on one of its lists, short enough that a car gone
         *  without saying so soon stops counting. */
        const val WINDOW_MILLIS = 5 * 60_000L
    }
}
