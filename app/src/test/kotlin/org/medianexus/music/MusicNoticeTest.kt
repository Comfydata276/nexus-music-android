package org.medianexus.music

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.NexusShown

/**
 * P95: core's music notice (`music_needs_attention`, C80) is told as the app's toast once each
 * time it comes on, only where it is seen (in front, not in the car): at once if it comes on
 * there, else when the app next comes to the front while it is still on. Never again while it
 * stays on, and never once it has cleared.
 */
class MusicNoticeTest {
    /** Steps of (on, seen): which steps toast. */
    private fun toasts(vararg steps: Pair<Boolean, Boolean>): List<Int> {
        var told = false
        return steps.withIndex().mapNotNull { (i, step) ->
            val (on, seen) = step
            val due = MusicNotice.due(on, seen, told)
            told = MusicNotice.told(on, seen, told)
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
    fun onAgainAfterItClearedToastsOnceMore() {
        assertEquals(listOf(0, 2), toasts(true to true, false to true, true to true, true to true))
    }

    @Test
    fun neverFromTheBackgroundOrTheCar() {
        // "seen" is in front and not in the car: off in either, nothing, however long it is on.
        assertEquals(emptyList<Int>(), toasts(true to false, true to false, true to false))
        assertFalse(MusicNotice.due(on = true, seen = false, told = false))
        assertTrue(MusicNotice.due(on = true, seen = true, told = false))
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
