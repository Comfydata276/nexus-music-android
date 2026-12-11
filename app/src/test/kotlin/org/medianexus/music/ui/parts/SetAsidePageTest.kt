package org.medianexus.music.ui.parts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.ApiError

/** P93 B and C: what a failed page says while the music login is set aside, and whether it
 *  offers Try again (core offers no way to ask sooner, so it offers none). */
class SetAsidePageTest {
    private val wrong = ApiError.Server(40L, "").message.orEmpty()

    @Test
    fun theRefusalWhileSetAsideSaysCoreChecksByItselfAndOffersNoTryAgain() {
        assertEquals("Wrong username or password.", wrong)
        assertTrue(SetAsidePage.checkingByItself(wrong, setAside = true))
    }

    @Test
    fun anythingElseKeepsItsWordsAndItsTryAgain() {
        // Not set aside (renewed meanwhile): Try again asks, so it is offered, words as they were.
        assertFalse(SetAsidePage.checkingByItself(wrong, setAside = false))
        // Another failure while set aside: its own words.
        assertFalse(SetAsidePage.checkingByItself(ApiError.Network("gone").message.orEmpty(), setAside = true))
        assertFalse(SetAsidePage.checkingByItself(ApiError.Server(50L, "").message.orEmpty(), setAside = true))
        assertFalse(SetAsidePage.checkingByItself("", setAside = true))
    }

    @Test
    fun theWords() {
        val strings = java.io.File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("""<string name="music_checking_by_itself">The music server didn\'t accept the sign-in. Checking again by itself.</string>"""))
    }
}
