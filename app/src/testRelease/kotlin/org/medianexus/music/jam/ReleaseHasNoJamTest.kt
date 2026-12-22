package org.medianexus.music.jam

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.BuildConfig
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * **Nobody can reach a Jam in a release build** until the machine is joined on (P2, which takes this
 * test away). Every way in (the library's row, the devices list's row, the page, the player and its
 * queue) is there only where there is a [JamLink]; the release build's own classes have none, even
 * with the debug build's file in place, no way to be given one, and none of the made-up Jams.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ReleaseHasNoJamTest {
    @Test
    fun a_release_build_has_no_jam_whatever_the_phone_holds() {
        assertFalse(BuildConfig.DEBUG)
        val app = RuntimeEnvironment.getApplication()
        File(app.filesDir, "debug-jam.txt").writeText("steering")
        DebugJam.load(app)
        assertNull(DebugJam.link.value)
        assertTrue("no way to set one", DebugJam::class.java.declaredMethods.none { it.name == "set" })
        for (name in listOf("JamStandIns", "StandInJam", "StandInWords")) {
            assertTrue(name, runCatching { Class.forName("org.medianexus.music.jam.$name") }.exceptionOrNull() is ClassNotFoundException)
        }
    }
}
