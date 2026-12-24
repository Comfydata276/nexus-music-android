package org.medianexus.music.jam

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.BuildConfig
import org.medianexus.music.Graph
import org.medianexus.music.store.SecretBox
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * **Nobody can reach a Jam in a release build** until joining one is accepted, which is a commit of
 * its own that turns this test with it. Every way in (the library's row, the devices list's row, the
 * page, the player and its queue) is there only where there is a [JamLink]. The release build's own
 * [Graph] is made here, as the app makes it: it has no desk, no link, and no thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ReleaseHasNoJamTest {
    @Test
    fun a_release_build_has_no_jam_whatever_the_phone_holds() {
        assertFalse(BuildConfig.DEBUG)
        assertFalse(BuildConfig.NEXUS_JAM_GUEST)
        val app = RuntimeEnvironment.getApplication()
        // (What the debug build's stand-in was kept in, once.)
        File(app.filesDir, "debug-jam.txt").writeText("steering")
        val graph = Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray) = sealed
        })
        try {
            // (First: a desk that was made has no thread until its first job, and no link until
            // somebody signs in.)
            assertNull("nothing that keeps a Jam's machine", graph.jamDesk)
            assertNull(graph.jams.link.value)
            assertNull(graph.jams.joined)
            // A link given to it all the same waits nowhere: the sign-in form has nothing to say of it.
            graph.jamOffered("https://jam.example.org/jam/x")
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNull(graph.jams.offered.value)
            // No other app is offered it for a Jam's link, by a share or from a page.
            val link = ComponentName(app, JamLinkActivity::class.java)
            assertFalse(app.packageManager.getActivityInfo(link, PackageManager.MATCH_DISABLED_COMPONENTS).enabled)
            assertEquals(emptyList<Any>(), app.packageManager.queryIntentActivities(Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(app.packageName), 0))
            assertEquals(emptyList<Any>(), app.packageManager.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("nexusmusic://jam.example.org/jam/x")).setPackage(app.packageName), 0))
            assertTrue("no Jam thread", Thread.getAllStackTraces().keys.none { it.name == JamDesk.THREAD })
        } finally {
            graph.nexus?.stop()
        }
    }

    @Test
    fun no_made_up_jam_is_in_the_release_build() {
        for (name in listOf("JamStandIns", "StandInJam", "DebugJam")) {
            val places = javaClass.classLoader!!.getResources("org/medianexus/music/jam/$name.class").toList()
            assertTrue("$name: $places", places.all { "UnitTest" in it.path })
        }
    }
}
