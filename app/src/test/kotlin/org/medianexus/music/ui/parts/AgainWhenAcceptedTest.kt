package org.medianexus.music.ui.parts

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.net.ApiError
import org.medianexus.music.ui.ComposeAwake
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * P93b: a page that is not a feed (Search, the album grids' "more albums" strip) said "Checking
 * again by itself" while the sign-in was set aside: when it is accepted it asks again once, by
 * itself, instead of falling back to "Wrong username or password." with Try again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class AgainWhenAcceptedTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val wrong = ApiError.Server(40L, "").message.orEmpty()

    private fun frames() = shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)

    /** The "set aside" whose effects last ran: "nothing was asked" counts only once what would have
     *  asked has had its turn (P100). */
    private var drawnWith: Boolean? = null

    private fun accepted(aside: MutableState<Boolean>) {
        aside.value = false
        frames()
        assertEquals("the page took the accepted sign-in", false, drawnWith)
    }

    /** Draws it with `message` and a stand-in for the login's "set aside"; `asked()` counts its asks. */
    private fun drawn(message: String?, aside: Boolean, check: (MutableState<Boolean>, asked: () -> Int) -> Unit) {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val setAside = mutableStateOf(aside)
        var asked = 0
        try {
            window.get().setContent {
                SetAsidePage.AgainWhenAccepted(message, { asked++ }, setAside.value)
                LaunchedEffect(setAside.value) { drawnWith = setAside.value }
            }
            frames()
            assertEquals("drawn", aside, drawnWith)
            check(setAside) { asked }
        } finally {
            window.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun theRefusedPageAsksAgainOnceWhenTheSignInIsAccepted() = drawn(wrong, aside = true) { aside, asked ->
        assertEquals("nothing while still refused", 0, asked())
        aside.value = false
        frames()
        assertEquals("once, by itself, when accepted", 1, asked())
        frames()
        assertEquals(1, asked())
        // Refused again and accepted again: once more.
        aside.value = true
        frames()
        aside.value = false
        frames()
        assertEquals(2, asked())
    }

    @Test
    fun anotherFailureAsksNothingByItself() = drawn(ApiError.Network("gone").message, aside = true) { aside, asked ->
        accepted(aside)
        assertEquals(0, asked())
    }

    @Test
    fun aRefusalNeverSetAsideAsksNothingByItself() = drawn(wrong, aside = false) { aside, asked ->
        frames()
        aside.value = false
        frames()
        assertEquals(0, asked())
    }

    @Test
    fun noFailureAsksNothing() = drawn(null, aside = true) { aside, asked ->
        accepted(aside)
        assertEquals(0, asked())
    }
}
