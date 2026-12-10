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
    fun linkLogSamplesOffMainAndMatchesBaselineUnderThrowingAndStalledObservers() {
        val sampleThread = java.util.concurrent.CompletableFuture<String>()
        val dir = java.nio.file.Files.createTempDirectory("lf-oracle").toFile()
        val normalLog = LinkLog(
            java.io.File(dir, "normal.json"),
            wall = System::currentTimeMillis, since = System::currentTimeMillis, awake = System::currentTimeMillis,
            screenState = { sampleThread.complete(Thread.currentThread().name); true to false },
        )
        val throwingLog = LinkLog(
            java.io.File(dir, "throw.json"),
            wall = { throw RuntimeException("wall") }, since = { throw RuntimeException("mono") },
            awake = { throw RuntimeException("awake") }, screenState = { throw RuntimeException("screen") },
            inline = true,
        )
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val stalledLog = LinkLog(
            java.io.File(dir, "stalled.json"),
            wall = System::currentTimeMillis, since = System::currentTimeMillis, awake = System::currentTimeMillis,
            screenState = { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS); true to false },
        )
        stalledLog.activity(true)
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))

        fun trace(log: LinkLog?): List<Boolean> {
            val lf = LiveForeground(log)
            val seen = mutableListOf<Boolean>()
            val a = activity()
            lf.onActivityStarted(a); seen += lf.visible.value
            a.changing = true
            lf.onActivityStopped(a); seen += lf.visible.value
            clock.idleFor(1_000, MILLISECONDS); seen += lf.visible.value
            val b = activity()
            lf.onActivityStarted(b); seen += lf.visible.value
            lf.onActivityStopped(b); seen += lf.visible.value
            return seen
        }

        val baseline = trace(null)
        try {
            org.junit.Assert.assertEquals(baseline, trace(normalLog))
            org.junit.Assert.assertEquals(baseline, trace(throwingLog))
            org.junit.Assert.assertEquals(baseline, trace(stalledLog))
        } finally {
            release.countDown()
        }
        org.junit.Assert.assertEquals("link-record", sampleThread.get(2, java.util.concurrent.TimeUnit.SECONDS))
    }

    private fun activity() = Robolectric.buildActivity(TestActivity::class.java).get()

    class TestActivity : Activity() {
        var changing = false
        override fun isChangingConfigurations() = changing
    }
}
