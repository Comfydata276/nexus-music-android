package org.medianexus.music.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P73: which library browsers count as browsing, and for how long. */
class BrowsingTest {
    private var now = 1_000L
    private val browsing = Browsing { now }

    @Test
    fun aBrowserCountsFromItsFirstRequestUntilItDisconnects() {
        assertFalse("nobody browsing", browsing.now())
        assertTrue("the first request starts browsing (one nudge)", browsing.asked("car"))
        assertFalse("its next request does not start it again", browsing.asked("car"))
        assertTrue(browsing.now())
        browsing.gone("car")
        assertFalse("gone: no longer a reason", browsing.now())
    }

    @Test
    fun aBrowserNeverToldGoneStopsCountingFiveMinutesAfterItsLastRequest() {
        browsing.asked("old car")
        now += Browsing.WINDOW_MILLIS - 1
        assertTrue(browsing.now())
        browsing.asked("old car")
        now += Browsing.WINDOW_MILLIS - 1
        assertTrue("each request keeps it", browsing.now())
        now += 1
        assertFalse("five minutes without a request: not browsing", browsing.now())
        assertTrue("browsing again is a new start", browsing.asked("old car"))
    }

    @Test
    fun theSessionEndingEndsEveryBrowser() {
        browsing.asked("car")
        browsing.asked("assistant")
        browsing.allGone()
        assertFalse(browsing.now())
    }
}
