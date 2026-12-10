package org.medianexus.music.nexus

import android.app.Activity
import android.app.Application
import android.os.Looper
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveForegroundTest {
    private val foreground = LiveForeground()
    private val clock = shadowOf(Looper.getMainLooper())

    @Test
    fun replacingTheLastActivityKeepsTheProcessVisibleButLeavingEndsItImmediately() {
        val original = activity()
        foreground.onActivityStarted(original)
        original.changing = true
        foreground.onActivityStopped(original)
        assertTrue(foreground.visible.value)
        clock.idleFor(350, MILLISECONDS)
        assertTrue(foreground.visible.value)

        val replacement = activity()
        foreground.onActivityStarted(replacement)
        clock.idleFor(1_000, MILLISECONDS)
        assertTrue(foreground.visible.value)

        foreground.onActivityStopped(replacement)
        assertFalse(foreground.visible.value)
    }

    @Test
    fun anotherStartedActivityKeepsTheProcessVisibleAndAnAbandonedReplacementExpires() {
        val first = activity()
        val last = activity()
        foreground.onActivityStarted(first)
        foreground.onActivityStarted(last)
        foreground.onActivityStopped(first)
        assertTrue(foreground.visible.value)

        last.changing = true
        foreground.onActivityStopped(last)
        assertTrue(foreground.visible.value)
        clock.idleFor(1_000, MILLISECONDS)
        assertFalse(foreground.visible.value)
    }

    @Test
    fun activityLifecycleUpdatesLiveUseStateSynchronouslyWithoutNoEligibilityGap() {
        val useState = LiveUseState()
        val fg = LiveForeground(useState)
        assertFalse("cold start is not eligible", useState.current.eligible)

        val act = activity()
        fg.onActivityStarted(act)
        assertTrue(useState.current.foreground)
        assertTrue(useState.current.eligible)

        fg.onActivityStopped(act)
        assertFalse(useState.current.foreground)
        assertFalse(useState.current.eligible)

        // Configuration change keeps eligible until abandoned replacement fires.
        fg.onActivityStarted(act)
        assertTrue(useState.current.eligible)
        act.changing = true
        fg.onActivityStopped(act)
        assertTrue(useState.current.foreground)
        assertTrue(useState.current.eligible)

        clock.idleFor(1_000, MILLISECONDS)
        assertFalse(useState.current.foreground)
        assertFalse(useState.current.eligible)
    }

    private fun activity() = Robolectric.buildActivity(TestActivity::class.java).get()

    class TestActivity : Activity() {
        var changing = false
        override fun isChangingConfigurations() = changing
    }
}
