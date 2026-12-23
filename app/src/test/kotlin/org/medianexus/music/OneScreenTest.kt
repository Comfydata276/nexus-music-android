package org.medianexus.music

import android.content.ComponentName
import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The app's screen opened again while it is open is the same one: of two, the one underneath stops
 *  last, and takes the other's "in front" and its player with it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class OneScreenTest {
    @Test
    fun openedAgainWhileOpenItIsTheSameScreen() {
        val app = RuntimeEnvironment.getApplication()
        val screen = app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, screen.launchMode)
    }
}
