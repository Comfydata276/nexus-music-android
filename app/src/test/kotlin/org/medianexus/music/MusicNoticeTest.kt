package org.medianexus.music

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.NexusShown

/**
 * P95: core's music notice (`music_needs_attention`, C80) is told as the app's toast once for
 * each set of words, only where it is seen (in front, not in the car): at once if it comes on
 * there, else when the app next comes to the front while it is still on. The words last told
 * are remembered until core's words go (the sign-in good again, or signed out): the flag
 * going off and on with the same words is not told again; new words while on are.
 */
class MusicNoticeTest {
    private companion object {
        const val W = "Your music server turned down your sign-in, and your Nexus server has no newer one. Ask whoever runs your server. What's downloaded plays meanwhile."
    }

    /** Steps of (on, seen), with core's words W throughout: which steps toast. */
    private fun toasts(vararg steps: Pair<Boolean, Boolean>): List<Int> =
        told(*steps.map { (on, seen) -> Triple(on, W, seen) }.toTypedArray())

    /** Steps of (on, core's words, seen): which steps toast. */
    private fun told(vararg steps: Triple<Boolean, String?, Boolean>): List<Int> {
        var told: String? = null
        return steps.withIndex().mapNotNull { (i, step) ->
            val (on, words, seen) = step
            val due = MusicNotice.due(on, words, seen, told)
            told = MusicNotice.told(on, words, seen, told)
            i.takeIf { due }
        }
    }

    @Test
    fun onInFrontToastsOnceAndNotAgainWhileItStaysOn() {
        assertEquals(listOf(1), toasts(false to true, true to true, true to true, true to true))
        // Behind and in front again while still on: not again.
        assertEquals(listOf(1), toasts(false to true, true to true, true to false, true to true))
    }

    @Test
    fun onWhileBehindToastsOnceWhenTheAppNextComesToTheFront() {
        assertEquals(listOf(2), toasts(false to false, true to false, true to true, true to false, true to true))
    }

    @Test
    fun clearedBeforeTheAppCameToTheFrontNeverToasts() {
        assertEquals(emptyList<Int>(), toasts(true to false, false to false, false to true))
    }

    @Test
    fun goodAgainThenRefusedAgainToastsOnceMore() {
        // The words go (the sign-in is good again), then come back on: once more.
        assertEquals(listOf(0, 2), told(Triple(true, W, true), Triple(false, null, true), Triple(true, W, true), Triple(true, W, true)))
    }

    @Test
    fun theFlagBlippingOffAndOnWithTheSameWordsDoesNotToastAgain() {
        // A network change: core asks again, the ask fails (other words, flag off), then "no newer" again.
        val reachable = "Your music sign-in needs renewing. It will be, when your Nexus server can be reached."
        assertEquals(listOf(0), told(Triple(true, W, true), Triple(false, reachable, true), Triple(true, W, true), Triple(false, W, true), Triple(true, W, true)))
    }

    @Test
    fun newWordsWhileOnToastOnceWithTheNewWords() {
        val renew = "Your music sign-in needs renewing. Sign in to your Nexus server to renew it. What's downloaded plays meanwhile."
        val steps = arrayOf(Triple(true, W, true), Triple(true, renew, true), Triple(true, renew, true), Triple(true, renew, false), Triple(true, renew, true))
        assertEquals(listOf(0, 1), told(*steps))
        // Behind when they change: the new words once, when next in front.
        assertEquals(listOf(0, 2), told(Triple(true, W, true), Triple(true, renew, false), Triple(true, renew, true), Triple(true, renew, true)))
    }

    @Test
    fun neverFromTheBackgroundOrTheCar() {
        // "seen" is in front and not in the car: off in either, nothing, however long it is on.
        assertEquals(emptyList<Int>(), toasts(true to false, true to false, true to false))
        assertFalse(MusicNotice.due(on = true, words = W, seen = false, told = null))
        assertTrue(MusicNotice.due(on = true, words = W, seen = true, told = null))
    }

    @Test
    fun theFlagIsReadFromWhatCoreShows() {
        fun shown(json: String) = NexusShown.of(Json.parseToJsonElement(json).jsonObject)
        assertTrue(shown("""{"music":"Words.","music_needs_attention":true}""").musicNeedsAttention)
        assertFalse(shown("""{"music":"Words.","music_needs_attention":false}""").musicNeedsAttention)
        assertFalse(shown("""{"music":"Words."}""").musicNeedsAttention)
    }

    @Test
    fun aLongNoticeStaysLongEnoughToReadAndShortToastsAreAsEver() {
        val notice = "Your music server turned down your sign-in, and your Nexus server has no newer one. Ask whoever runs your server. What's downloaded plays meanwhile."
        assertEquals(3_200L, org.medianexus.music.ui.parts.toastMillis("Added to queue"))
        assertEquals(3_200L, org.medianexus.music.ui.parts.toastMillis("Just checked. Checking again by itself."))
        assertTrue(org.medianexus.music.ui.parts.toastMillis(notice) >= 7_000L)
    }

    @Test
    fun theWords() {
        val strings = java.io.File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("""<string name="music_just_checked">Just checked. Checking again by itself.</string>"""))
    }
}
