package org.medianexus.music

import android.view.KeyEvent
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class FollowedVolumeKeyTest {
    @get:Rule val databasesClosed = DatabasesClosed()

    /** Runs in both builds. The activity delivers volume keys even with a paused player. */
    @Test
    fun theVisibleActivityGetsTheKeyAndBackgroundLeavesItToAndroid() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val graph = activity.graph
        val presses = mutableListOf<Pair<Int, Boolean>>()
        graph.adjustFollowedVolume = { direction, repeat ->
            presses += direction to repeat
            80
        }
        try {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
            val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN)
            assertTrue(activity.dispatchKeyEvent(down))
            assertTrue(activity.dispatchKeyEvent(up))
            assertEquals(listOf(-1 to false), presses)
            controller.pause()
            activity.dispatchKeyEvent(down)
            assertEquals(listOf(-1 to false), presses)
        } finally {
            controller.stop().destroy()
            graph.nexus?.stop()
            graph.scope.cancel()
        }
    }
}
