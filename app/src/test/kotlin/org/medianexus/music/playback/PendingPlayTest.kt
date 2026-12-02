package org.medianexus.music.playback

import android.app.Notification
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.view.KeyEvent
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.update.CarControllers
import org.medianexus.music.update.InstallGate
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A Play on its way counts for the updater from its arrival at the real playback service, before
 * the sign-in and the saved queue are loaded and before the player has left idle, until the
 * music sounds or the request comes to nothing (review of P41, round 2, M1: a cold headset Play
 * in the window).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class PendingPlayTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private lateinit var controller: MediaController
    private var serviceEnded = false
    private val server = StandInServer()
    private val gate = InstallGate.app

    private class Android : PlaybackService.Foreground {
        var inIt = false
        override fun isIn() = inIt
        override fun enter(notification: Notification) { inIt = true }
        override fun leave() { inIt = false }
    }

    private val headset = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
        "com.example.headset", 4_321, 10_124, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
    )

    @Before
    fun start() {
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.example.headset"
            applicationInfo = ApplicationInfo().apply { packageName = "com.example.headset"; uid = 10124 }
        })
        shadowOf(app.packageManager).setPackagesForUid(10124, "com.example.headset")
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = Android()
        inside = service.inside()
        server.start()
        server.signIn(app)
        shadowOf(app).setComponentNameAndServiceForBindService(
            android.content.ComponentName(app, PlaybackService::class.java),
            service.onBind(Intent(androidx.media3.session.MediaLibraryService.SERVICE_INTERFACE)),
        )
        val connecting = MediaController.Builder(app, inside.session.token).buildAsync()
        settle()
        controller = connecting.get()
    }

    @After
    fun stop() {
        controller.release()
        if (!serviceEnded) service.onDestroy()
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

    @Test
    fun round_five_service_tracks_the_car_controller_until_disconnect_or_destroy() {
        val car = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            CarPresence.ANDROID_AUTO, 4_322, 10_125, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
        )
        shadowOf(app.packageManager).setPackagesForUid(10125, CarPresence.ANDROID_AUTO)
        assertTrue(inside.callback.onConnect(inside.session, car).isAccepted)
        assertTrue("the updater sees the accepted car controller", CarControllers.isConnected)
        inside.callback.onDisconnected(inside.session, car)
        assertFalse(CarControllers.isConnected)
        assertTrue(inside.callback.onConnect(inside.session, car).isAccepted)
        assertTrue(CarControllers.isConnected)

        serviceEnded = true
        service.onDestroy()
        assertFalse("a controller left connected cannot outlive the service", CarControllers.isConnected)
    }

    @Test
    fun a_play_with_nothing_loaded_counts_from_its_arrival_until_the_music_sounds() {
        app.graph.player.play(List(3) { Song(id = "r$it", title = "R $it") }, 0, "A list")
        until("the list played") { inside.exo.playWhenReady }
        controller.pause()
        settle()
        assertFalse(gate.playPending())
        // The saved queue is slow to come: the Play is on its way, the player not yet asked.
        val loaded = CompletableDeferred<Unit>()
        service.resumptionWaited = { loaded.await() }
        @Suppress("DEPRECATION")
        val resuming = inside.callback.onPlaybackResumption(inside.session, headset, true)
        settle()
        assertTrue("counted from its arrival", gate.playPending())
        assertFalse("not sounding yet", app.graph.sounding.value)
        loaded.complete(Unit)
        until("the resumption answered") { resuming.isDone }
        val answer = resuming.get()
        inside.player.setMediaItems(answer.mediaItems, answer.startIndex, answer.startPositionMs)
        inside.player.prepare()
        inside.player.play()
        until("it plays again") { inside.exo.playWhenReady }
        assertTrue(app.graph.sounding.value)
        inside.callback.onPlayerInteractionFinished(inside.session, headset, androidx.media3.common.Player.Commands.Builder().add(androidx.media3.common.Player.COMMAND_PLAY_PAUSE).build())
        assertFalse("settled once it sounds", gate.playPending())
    }

    @Test
    fun a_play_that_comes_to_nothing_is_settled() {
        // Nothing saved to carry on with: the request fails.
        @Suppress("DEPRECATION")
        val resuming = inside.callback.onPlaybackResumption(inside.session, headset, true)
        until("the resumption answered") { resuming.isDone }
        assertFalse(app.graph.sounding.value)
        assertFalse(gate.playPending())
    }

    @Test
    fun named_list_reserves_during_preparation_and_releases_only_its_own_play() {
        val building = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        service.beforeNamedStart = { started.complete(Unit); building.await() }
        app.graph.player.play(PlayerConnection.pageArgs("playlist:nothing-kept", 0, null, "A list"))
        until("preparing the list") { started.isCompleted }
        assertTrue("reserved before the list is prepared", gate.playPending())
        val unrelated = gate.playAsked()
        building.complete(Unit)
        settle()
        assertTrue("a different request still owns its reservation", gate.playPending())
        gate.playSettled(unrelated)
        until("the empty list settled its own reservation") { !gate.playPending() }
    }

    @Test
    fun a_headset_play_settles_after_dispatch_even_when_media3_changes_controller() {
        val press = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
        inside.callback.onMediaButtonEvent(inside.session, headset, press)
        assertTrue(gate.playPending())
        val forwarded = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            app.packageName, 5_321, app.applicationInfo.uid, 1, 0, true, Bundle.EMPTY, true,
        )
        val unrelated = gate.playAsked()
        val command = androidx.media3.common.Player.Commands.Builder().add(androidx.media3.common.Player.COMMAND_PLAY_PAUSE).build()
        inside.callback.onPlayerInteractionFinished(inside.session, forwarded, command)
        settle()
        assertTrue("the other request remains pending", gate.playPending())
        gate.playSettled(unrelated)
        assertFalse("the raw headset key has finished dispatching", gate.playPending())
    }

    @Test
    fun a_legacy_toggle_reserves_the_whole_double_tap_interval() {
        val toggle = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        inside.callback.onMediaButtonEvent(inside.session, headset, toggle)
        settle()
        val main = shadowOf(Looper.getMainLooper())
        val interval = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
        main.idleFor(interval - 1, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertTrue(gate.playPending())
        main.idleFor(2, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse(gate.playPending())
    }
}
