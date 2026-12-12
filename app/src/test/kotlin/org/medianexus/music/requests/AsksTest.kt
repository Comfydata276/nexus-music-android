package org.medianexus.music.requests

import org.junit.Assert.assertEquals
import org.junit.Test

/** P99: when Requests is next asked after. Times in ms, as the router's clock has them. */
class AsksTest {
    private val page = 30_000L
    private val elsewhere = 300_000L

    @Test
    fun anAnswerKeepsTheOrdinaryRhythmFromWhenItWasAskedFor() {
        val kept = Asks().begun(1_000).ended(1_100, kept = true)
        assertEquals(301_000, kept.next(elsewhere))
        assertEquals(31_000, kept.next(page))
    }

    @Test
    fun aLostAskIsAskedAgainSoonThenFurtherOffThenAtTheOrdinaryRhythm() {
        var asks = Asks().begun(1_000).ended(1_200, kept = false)
        assertEquals(4_200, asks.next(elsewhere))
        asks = asks.begun(4_200).ended(4_300, kept = false)
        assertEquals(10_300, asks.next(elsewhere))
        asks = asks.begun(10_300).ended(10_400, kept = false)
        assertEquals(22_400, asks.next(elsewhere))
        repeat(3) {
            asks = asks.begun(22_400).ended(22_500, kept = false)
            assertEquals("no more often than ever", 322_400, asks.next(elsewhere))
            assertEquals(52_400, asks.next(page))
        }
    }

    /** One that took long to fail still leaves the server the whole wait. */
    @Test
    fun theWaitIsCountedFromWhenTheAskWasLost() = assertEquals(33_000, Asks().begun(0).ended(30_000, kept = false).next(page))

    @Test
    fun anAnswerStartsTheCountOver() {
        val asks = Asks().begun(0).ended(10, kept = false).begun(3_010).ended(3_020, kept = false).begun(9_020).ended(9_030, kept = true)
        assertEquals(309_020, asks.next(elsewhere))
        assertEquals(400_010 + 3_000, asks.begun(400_000).ended(400_010, kept = false).next(elsewhere))
    }

    /** The work started over while an ask was out (way c): that ask is lost. With none out, nothing changes. */
    @Test
    fun anAskOvertakenIsLostLikeAnyOther() {
        val over = Asks().begun(0).over(40)
        assertEquals(3_040, over.next(elsewhere))
        assertEquals("started over again while it waits", over, over.over(900))
        val kept = Asks().begun(0).ended(50, kept = true)
        assertEquals(300_000, kept.over(900).next(elsewhere))
    }
}
