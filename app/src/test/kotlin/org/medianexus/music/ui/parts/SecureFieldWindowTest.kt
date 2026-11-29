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
    fun allPasswordFieldsRemaskOnTheHostPauseEvenWhenTheirFormLifecyclesStayResumed() {
        Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().use { activity ->
            val window = activity.get().window
            val names = listOf("sign-in", "code password", "code repeated password", "present password",
                "new password", "repeated new password", "delete history confirmation")
            val detach = names.map { name ->
                val form = androidx.lifecycle.LifecycleRegistry.createUnsafe(activity.get()).apply {
                    currentState = androidx.lifecycle.Lifecycle.State.RESUMED
                }
                val protection = SecureFieldWindow(window.decorView, listOf(window))
                check(protection.show())
                var revealed = true
                val close = observeFieldBackground(window.decorView, listOf(form, activity.get().lifecycle)) {
                    revealed = false
                    protection.hide()
                }
                Triple(name, close, { revealed })
            }
            assertTrue(secure(window))
            activity.pause().stop().start().resume()
            for ((name, close, shown) in detach) {
                assertFalse(name, shown())
                close()
            }
        }
    }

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
