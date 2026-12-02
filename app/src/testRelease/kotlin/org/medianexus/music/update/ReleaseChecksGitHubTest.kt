package org.medianexus.music.update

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
 * **A release build has no way to point its updater anywhere but GitHub.** Run on the release
 * build's own classes (`./gradlew :app:testReleaseUnitTest --tests '*ReleaseChecksGitHubTest*'`):
 * its `DebugUpdates` names no stand-in even with the debug build's file in place and has no
 * way to be given one, and `Endpoints.forBuild` takes none outside a debug build.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ReleaseChecksGitHubTest {
    @Test
    fun the_release_build_names_no_stand_in_whatever_the_phone_holds() {
        assertFalse(BuildConfig.DEBUG)
        val app = RuntimeEnvironment.getApplication()
        File(app.filesDir, "debug-updates.txt").writeText("https://10.0.2.2:5741 https://10.0.2.2:5742 https://10.0.2.2:5743")
        assertNull(DebugUpdates.standIn(app))
        assertTrue("no way to set one", DebugUpdates::class.java.declaredMethods.none { it.name == "set" })
    }

    @Test
    fun whatever_a_stand_in_would_be_a_release_build_takes_github() {
        assertNull(Endpoints.forBuild(BuildConfig.DEBUG, StandIn("https://10.0.2.2:5741", "https://10.0.2.2:5742", listOf("https://10.0.2.2:5743"))))
    }
}
