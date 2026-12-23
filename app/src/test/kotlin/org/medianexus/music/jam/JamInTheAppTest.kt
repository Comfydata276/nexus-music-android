package org.medianexus.music.jam

import android.app.Notification
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Looper
import androidx.media3.session.MediaLibraryService
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.BuildConfig
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.playback.PlaybackService
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowSystemClock

/**
 * What the app itself tells the Jam's machine ([org.medianexus.music.Graph]): who is signed in, what
 * this phone's own player does, the network, whether anybody looks, Offline mode and Sign out. The
 * graph, the desk, the playback service and the line are the app's own; the Jam is a door on this
 * machine.
 *
 * **Runs only in a build with `-PnexusJamGuest=true`**: every other has no machine to tell
 * (`ReleaseHasNoJamTest`). With the commit that opens joining it runs in all of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class JamInTheAppTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    companion object {
        // (The door's certificate is the same one.)
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private class Android : PlaybackService.Foreground {
        var inIt = false
        override fun isIn() = inIt
        override fun enter(notification: Notification) { inIt = true }
        override fun leave() { inIt = false }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val graph get() = app.graph
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val door = JamDoor()
    private var service: PlaybackService? = null
    private lateinit var inside: PlaybackService.Inside
    /** Android's clock stands still in a test, and with it all the Jam's machine waits for (a goodbye
     *  too waits its turn): it goes here as on a phone. */
    private val clock = Thread {
        try {
            while (true) {
                Thread.sleep(20)
                ShadowSystemClock.advanceBy(Duration.ofMillis(20))
            }
        } catch (_: InterruptedException) {
        }
    }.apply { isDaemon = true }

    @Before
    fun start() {
        assumeTrue(BuildConfig.NEXUS_JAM_GUEST)
        standIn.backendThere = true
        standIn.start()
        kotlinx.coroutines.runBlocking { graph.session.restored() }
        val made = Robolectric.buildService(PlaybackService::class.java).create().get()
        service = made
        made.foreground = Android()
        inside = made.inside()
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, PlaybackService::class.java),
            made.onBind(Intent(MediaLibraryService.SERVICE_INTERFACE)),
        )
        graph.front.value = true
        graph.resumed.value = true
        settle()
    }

    @After
    fun stop() {
        val made = service ?: return door.close()
        clock.interrupt()
        clock.join()
        graph.settings.update { it.copy(offline = false) }
        graph.player.release()
        made.onDestroy()
        settle()
        graph.nexus?.stop()
        standIn.stop()
        door.close()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, holds: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!holds()) {
            settle()
            if (System.nanoTime() > limit) throw AssertionError("never: $what (${graph.jams.link.value?.shown?.value})")
            Thread.sleep(5)
        }
        settle()
    }

    private fun JamLink.reaches(stage: Stage) = until("$stage") { shown.value.stage == stage }

    private fun JamLink.stays(what: String) {
        val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < limit) { settle(); Thread.sleep(5) }
        assertEquals(what, Stage.IN, shown.value.stage)
    }

    private fun JamLink.join(): JamDoor.Guest {
        press(Press.Join(door.link, "Ash"))
        val guest = door.guest()
        guest.pressed()
        guest.welcome()
        reaches(Stage.IN)
        return guest
    }

    private fun JamDoor.Guest.saysGoodbye() = assertEquals("""{"leave":{}}""", pressed().toString())

    @Test
    fun theMachineIsToldEverythingThePhoneKnows() {
        assertNotNull("this build has the desk", graph.jamDesk)
        assertNull("nobody is signed in", graph.jams.link.value)
        standIn.signIn(app, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(20)) })
        clock.start()
        until("a machine for whoever signed in") { graph.jams.link.value != null }
        val link = graph.jams.link.value!!
        assertEquals("their name in the box", graph.nexus!!.appSession.value!!.name, link.shown.value.door.name)

        // This phone's own player, playing as the Jam begins: paused by it, and not a reason to leave.
        inside.player.play(List(3) { Song(id = "s$it", title = "Song $it", artist = "Own", duration = 200) }, 0, "Own list", playNow = true)
        until("own music") { graph.sounding.value }
        var guest = link.join()
        until("it paused") { !inside.session.player.playWhenReady && !graph.sounding.value }
        link.stays("paused by the Jam")
        // Played again, by whatever way: out of the Jam.
        inside.session.player.play()
        link.reaches(Stage.DOOR)
        guest.saysGoodbye()
        until("and it plays") { graph.sounding.value }
        inside.session.player.pause()
        until("own music off") { !graph.sounding.value }

        // The network goes, and comes back.
        guest = link.join()
        link.stays("begun")
        val android = shadowOf(app.getSystemService(ConnectivityManager::class.java)).networkCallbacks.toList()
        val route = ShadowNetwork.newInstance(43)
        android.forEach { it.onAvailable(route) }
        settle()
        android.forEach { it.onLost(route) }
        until("no network") { !graph.network.state.value.connected && link.shown.value.jam?.line == Line.RECONNECTING }
        android.forEach { it.onAvailable(ShadowNetwork.newInstance(44)) }
        settle()
        guest = door.guest()
        assertEquals("""{"resume":{"proof":"${JamDoor.PROOF}"}}""", guest.pressed().toString())
        guest.welcome(view = JamDoor.view(n = 2, title = "Back"))
        until("back") { link.shown.value.jam?.let { it.line == Line.STEADY && it.song?.title == "Back" } == true }

        // Nobody looks for longer than a line is kept for: it is let go, and the place with it kept.
        graph.front.value = false
        Thread.sleep(200)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        guest.says(JamDoor.view(n = 3, title = "Unseen"))
        assertEquals(JamDoor.CLOSE, generateSequence { guest.hears() }.first { it == JamDoor.CLOSE || it == JamDoor.GONE })
        link.stays("the place is kept")
        graph.front.value = true
        guest = door.guest()
        assertEquals("""{"resume":{"proof":"${JamDoor.PROOF}"}}""", guest.pressed().toString())
        guest.welcome(view = JamDoor.view(n = 4, title = "Seen again"))
        until("seen again") { link.shown.value.jam?.line == Line.STEADY }

        // Offline mode is the person's own word, and leaves.
        graph.settings.update { it.copy(offline = true) }
        link.reaches(Stage.DOOR)
        guest.saysGoodbye()
        graph.settings.update { it.copy(offline = false) }
        until("online again") { graph.jams.link.value != null }

        // Sign out says goodbye when it is pressed.
        val last = graph.jams.link.value!!
        guest = last.join()
        graph.signOutPressed()
        guest.saysGoodbye()
        until("nothing of that Jam is left") { graph.jams.link.value !== last }
        assertFalse(graph.jams.placeHeld)
    }
}
