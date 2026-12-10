package org.medianexus.music.nexus

import android.app.Activity
import android.app.Application
import android.os.Looper
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        val now = AtomicLong(10_000L)
        val useState = LiveUseState { now.get() }
        val fg = LiveForeground(useState)
        assertNull("cold start has no quietSince", useState.current.quietSince)

        val act = activity()
        fg.onActivityStarted(act)
        assertTrue(useState.current.foreground)
        assertNull(useState.current.quietSince)

        now.set(25_000L)
        fg.onActivityStopped(act)
        assertFalse(useState.current.foreground)
        assertEquals(25_000L, useState.current.quietSince)

        // Configuration change keeps eligible until abandoned replacement fires.
        fg.onActivityStarted(act)
        assertNull(useState.current.quietSince)
        act.changing = true
        now.set(40_000L)
        fg.onActivityStopped(act)
        assertTrue(useState.current.foreground)
        assertNull(useState.current.quietSince)

        now.set(41_000L)
        clock.idleFor(1_000, MILLISECONDS)
        assertFalse(useState.current.foreground)
        assertEquals(41_000L, useState.current.quietSince)
    }

    private fun activity() = Robolectric.buildActivity(TestActivity::class.java).get()

    class TestActivity : Activity() {
        var changing = false
        override fun isChangingConfigurations() = changing
    }
}
