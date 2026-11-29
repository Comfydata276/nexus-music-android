package org.medianexus.music.ui.parts

import android.app.Activity
import android.app.Dialog
import android.os.Looper
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SecureFieldWindowTest {
    private fun secure(window: Window) = window.attributes.flags and FLAG_SECURE != 0

    @Test
    fun eachRevealedFieldKeepsItsWindowsProtectedUntilItHasHidden() {
        Robolectric.buildActivity(Activity::class.java).setup().use { activity ->
            val host = activity.get()
            val windows = host.window
            val dialog = Dialog(host).apply { show() }
            try {
                val extra = requireNotNull(dialog.window)
                val first = SecureFieldWindow(windows.decorView, listOf(windows))
                val second = SecureFieldWindow(extra.decorView, listOf(windows, extra))
                assertTrue(first.show())
                assertTrue(second.show())
                assertTrue(secure(windows) && secure(extra))

                first.hide()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                assertTrue(secure(windows) && secure(extra))

                second.hide()
                assertTrue(secure(windows) && secure(extra))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                assertFalse(secure(windows) || secure(extra))

                windows.addFlags(FLAG_SECURE)
                assertTrue(first.show())
                first.hide()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                assertTrue(secure(windows))
            } finally {
                dialog.dismiss()
            }
        }
    }
}
