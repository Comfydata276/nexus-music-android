package org.medianexus.music.ui.parts

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
 * P98b: the sign-in was refused and is accepted again. Until the page's own reload has answered, its
 * last failure is still "Wrong username or password.", which is no longer so: nothing is said.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class JustAcceptedTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val wrong = ApiError.Server(40L, "").message.orEmpty()

    private fun pass(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    /** Draws it with `message` and a stand-in for the login's "set aside"; `drawn` is each answer it drew with. */
    private fun drawn(message: String, aside: Boolean, patience: Long = 30_000, check: (MutableState<Boolean>, drawn: MutableList<Boolean>) -> Unit) {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val setAside = mutableStateOf(aside)
        val drawn = mutableListOf<Boolean>()
        try {
            window.get().setContent { drawn += SetAsidePage.justAccepted(message, setAside.value, patience) }
            pass(100)
            check(setAside, drawn)
        } finally {
            window.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun aRefusalThatIsOverIsNotSaidWhileThePageIsAskedAgain() = drawn(wrong, aside = true) { aside, drawn ->
        assertEquals("still refused: said (as the check by itself)", listOf(false), drawn)
        drawn.clear(); aside.value = false
        pass(100)
        assertTrue("not one frame of the old words", drawn.isNotEmpty() && drawn.all { it })
        // Refused again: said again at once, and over again at the next acceptance.
        aside.value = true
        pass(100)
        assertFalse(drawn.last())
        aside.value = false
        pass(100)
        assertTrue(drawn.last())
    }

    /** A page the reload never reached must not stay without its words and Try again. */
    @Test
    fun aRefusalThatStandsAfterHalfAMinuteIsSaidAgain() = drawn(wrong, aside = true, patience = 300) { aside, drawn ->
        aside.value = false
        pass(100)
        assertTrue(drawn.last())
        val end = System.nanoTime() + 5_000_000_000L       // (a delay runs on real time here)
        while (drawn.last() && System.nanoTime() < end) { Thread.sleep(20); pass(20) }
        assertFalse("said again, with its Try again", drawn.last())
    }

    @Test
    fun anyOtherFailureIsSaidAsEver() = drawn(ApiError.Network("gone").message.orEmpty(), aside = false) { _, drawn ->
        pass(1_000)
        assertTrue(drawn.isNotEmpty() && drawn.none { it })
    }
}
