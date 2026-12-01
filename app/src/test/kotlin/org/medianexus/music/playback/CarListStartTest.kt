package org.medianexus.music.playback

import android.app.Notification
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.graph
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Starting a list from the car (P29, its review's 2 to 4), on the real playback service: what
 * "Shuffle" and "Play all" save for the list, and when; and a list's own Play.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, shadows = [LegacyMediaCallerShadow::class])
class CarListStartTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private val server = StandInServer()

    private fun songs(prefix: String) = (0 until 4).joinToString(",") { """{"id":"$prefix$it","title":"Song $prefix$it","duration":180}""" }

    @Before
    fun start() {
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
        server.holdStreams = true
        server.answersById["getPlaylist p1"] = """"playlist":{"id":"p1","name":"First","songCount":4,"entry":[${songs("a")}]}"""
        server.answersById["getPlaylist p2"] = """"playlist":{"id":"p2","name":"Second","songCount":4,"entry":[${songs("b")}]}"""
        server.start()
        server.signIn(app)
        // A car: another app, trusted by Android as Android Auto is (it may read notifications).
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.example.car"
            applicationInfo = ApplicationInfo().apply { packageName = "com.example.car"; uid = 10123 }
        })
        shadowOf(app.packageManager).setPackagesForUid(10123, "com.example.car")
        android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "com.example.car/.Listener")
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = object : PlaybackService.Foreground {
            var inIt = false
            override fun isIn() = inIt
            override fun enter(notification: Notification) { inIt = true }
            override fun leave() { inIt = false }
        }
        inside = service.inside()
        service.addSession(inside.session)
        settle()
    }

    @After
    fun stop() {
        service.onDestroy()
        app.graph.settings.update { it.copy(offline = false, lists = emptyMap()) }
        android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "")
        settle()
        server.stop()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + 30_000_000_000L
        while (!done()) {
            settle()
            check(System.nanoTime() < limit) { "$what: not within thirty seconds" }
            Thread.sleep(5)
        }
    }

    /** The car chooses an id, as Android Auto does (the platform session's playFromMediaId). */
    private fun car(id: String) {
        val implementation = ReflectionHelpers.getField<Any>(inside.session, "impl")
        val stub = ReflectionHelpers.getField<Any>(implementation, "sessionLegacyStub")
        ReflectionHelpers.callInstanceMethod<Any?>(stub, "onPlayFromMediaId", ClassParameter.from(String::class.java, id), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))
        settle()
    }

    private fun saved(source: String) = app.graph.settings.value.lists[source]

    private fun queued(source: String) = until("$source never queued") { inside.player.queue.source == source && inside.exo.playWhenReady }

    @Test
    fun eachRowSavesItsValueForTheListAndItsOtherDevices() {
        car("shuffle/playlist/p1")
        queued("playlist:p1")
        assertEquals(true, inside.player.queue.shuffle)
        until("Shuffle never saved") { saved("playlist:p1")?.shuffle == true }
        // With its time: how the other devices take it as the newer choice (sync/Chosen.kt).
        assertNotNull(saved("playlist:p1")!!.at)
        car("play/playlist/p1")
        until("Play all never played in order") { inside.player.queue.source == "playlist:p1" && !inside.player.queue.shuffle && inside.exo.playWhenReady }
        until("Play all never saved") { saved("playlist:p1")?.shuffle == false }
        assertNotNull(saved("playlist:p1")!!.at)
    }

    @Test
    fun anOfflinePlayAllThatCannotPlaySavesNothing() {
        car("shuffle/playlist/p1")
        queued("playlist:p1")
        until("Shuffle never saved") { saved("playlist:p1")?.shuffle == true }
        // Offline, nothing of the list on the phone: it cannot play, and the list is still
        // set to play shuffled, here and everywhere.
        app.graph.settings.update { it.copy(offline = true) }
        settle()
        car("play/playlist/p1")
        Thread.sleep(500)
        settle()
        assertEquals(true, saved("playlist:p1")?.shuffle)
    }

    @Test
    fun aStartOvertakenBeforeItPlaysSavesNothing() {
        // Shuffle on the first list is chosen, but its list is slow to come; Play all on the
        // second is chosen meanwhile and plays. The first never plays: it saves nothing.
        val gate = CountDownLatch(1)
        server.holdOnce["getPlaylist p1"] = gate
        car("shuffle/playlist/p1")
        car("play/playlist/p2")
        queued("playlist:p2")
        gate.countDown()
        Thread.sleep(500)
        settle()
        assertEquals("playlist:p2", inside.player.queue.source)
        assertNull(saved("playlist:p1"))
        // (A list never shuffled, played in order: nothing to change for it.)
        org.junit.Assert.assertNotEquals(true, saved("playlist:p2")?.shuffle)
    }

    @Test
    fun aListsOwnPlayPlaysItAsItIsSetAndSavesNothingFromACarOrAnyOtherController() {
        // Set to play shuffled (Shuffle chosen once).
        car("shuffle/playlist/p1")
        queued("playlist:p1")
        until("Shuffle never saved") { saved("playlist:p1")?.shuffle == true }
        val at = saved("playlist:p1")!!.at
        // The car sends the playlist's own id: all of it, shuffled as it is set, nothing saved.
        car("playlist/p2")
        queued("playlist:p2")
        assertEquals(false, inside.player.queue.shuffle)
        assertNull(saved("playlist:p2"))
        car("playlist/p1")
        queued("playlist:p1")
        assertEquals(true, inside.player.queue.shuffle)
        assertEquals(4, inside.player.queue.order.size)
        assertEquals(at, saved("playlist:p1")!!.at)
        // The same from a Media3 controller of the app's own (not a car).
        val connecting = MediaController.Builder(app, inside.session.token).buildAsync()
        until("controller") { connecting.isDone }
        val controller = connecting.get()
        try {
            controller.setMediaItem(MediaItem.Builder().setMediaId("playlist/p2").build())
            controller.prepare()
            controller.play()
            settle()
            queued("playlist:p2")
            assertEquals(4, inside.player.queue.order.size)
            assertNull(saved("playlist:p2"))
        } finally {
            controller.release()
        }
    }
}
