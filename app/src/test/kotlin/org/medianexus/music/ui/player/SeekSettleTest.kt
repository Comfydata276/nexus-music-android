package org.medianexus.music.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P74 R8, from the walk rig's film (7 Dec, 30 frames a second): after a seek let go at 5:35 on the
 * followed PC, the bar showed the old place (0:24) for two frames before the player's new word
 * reached the screen, then 5:35, then one frame at 0:22 about 170 ms later, then 5:35 on. The bar
 * now shows where it was let go, running on, over all of that.
 */
class SeekSettleTest {
    private var now = 10_000L
    private val settle = SeekSettle { now }

    @Test
    fun aSeekLetGoIsShownWhereItWasLetGoOverTheOldPlaceAndALateOlderPosition() {
        assertEquals("nothing let go: the player's own", 24_000L, settle.shown(24_000, 600_000))
        settle.letGo(335_712, playing = true)
        // The rig's sequence: the old place, the new word, an older position, the new word on.
        for ((after, given) in listOf(30L to 24_000L, 67L to 335_700L, 200L to 22_000L, 400L to 336_100L, 1_000L to 336_700L)) {
            now = 10_000 + after
            assertEquals("at +$after ms, given $given", 335_712 + after, settle.shown(given, 600_000))
        }
        // Past the hold, with the player near it: the player's own again.
        now = 10_000 + SeekSettle.HOLD_MS + 100
        assertEquals(337_400L, settle.shown(337_400, 600_000))
        now += 200
        assertEquals("ended: what the player says", 22_000L, settle.shown(22_000, 600_000))
    }

    @Test
    fun pausedItStandsWhereItWasLetGo() {
        settle.letGo(120_000, playing = false)
        now += 900
        assertEquals(120_000L, settle.shown(30_000, 600_000))
    }

    /** A seek the player refused: its position never comes near; after the most it holds, the bar
     *  shows where the player is. */
    @Test
    fun aRefusedSeekGoesBackAfterTheMostItHolds() {
        settle.letGo(335_000, playing = true)
        now += 2_000
        assertEquals(337_000L, settle.shown(25_000, 600_000))
        now = 10_000 + SeekSettle.MAX_MS
        assertEquals(29_000L, settle.shown(29_000, 600_000))
    }

    @Test
    fun aNewSongAtTheStartEndsIt() {
        settle.letGo(335_000, playing = true)
        now += 100
        assertEquals(0L, settle.shown(0, 0, atStart = true))
        assertEquals(5_000L, settle.shown(5_000, 600_000))
    }
}
