package org.medianexus.music.playback

import android.app.Notification
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionResult
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.DatabasesClosed
import org.medianexus.music.net.Song
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * PHONE-VOICE: a song asked for by voice arrives as three commands in one breath: this song, get
 * ready, play. Media3 asks the service about all three before it carries out the first, so with
 * nothing queued the Play was noted as one with nothing loaded, and then refused as older than
 * the very song it came with. The song stood in the player, paused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, shadows = [LegacyMediaCallerShadow::class])
class VoiceStartTest {
    @get:Rule val databasesClosed = DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private val server = StandInServer()
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private val controllers = ArrayList<MediaController>()

    /** Android's foreground, which lets the service in. */
    private class Android : PlaybackService.Foreground {
        var inIt = false
        override fun isIn() = inIt
        override fun enter(notification: Notification) { inIt = true }
        override fun leave() { inIt = false }
    }

    @Before
    fun start() {
        server.answers["search3"] = """"searchResult3":{"song":[{"id":"s1","title":"Paper Lantern","artist":"Tin Orchard","duration":200}]}"""
        server.holdStreams = true
        server.start()
        server.signIn(app)
        installTheCar()
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = Android()
        inside = service.inside()
        // (The voice screen asks the player by binding to it, as on a phone.)
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, PlaybackService::class.java),
            service.onBind(Intent(MediaSessionService.SERVICE_INTERFACE).setClass(app, PlaybackService::class.java)),
        )
        // (The account taken on and its saved queue read, there being none: other threads' work.)
        until("the service took the account on") { inside.session.sessionExtras.getBoolean(PlaybackService.EXTRA_SETTLED) }
        server.asked.clear()
    }

    @After
    fun stop() {
        controllers.forEach { it.release() }
        service.onDestroy()
        settle()
        server.stop()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!done()) {
            settle()
            check(System.nanoTime() < limit) { "$what: not within twenty seconds" }
            Thread.sleep(2)
        }
        settle()
    }

    private fun controller(): MediaController {
        val connecting = MediaController.Builder(app, inside.session.token).buildAsync()
        until("the connection") { connecting.isDone }
        return connecting.get().also(controllers::add)
    }

    private fun spoken(words: String) =
        MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(words).build()).build()

    private fun MediaController.ask(words: String) {
        setMediaItem(spoken(words))
        prepare()
        play()
    }

    private fun queued() = inside.player.queue.current()?.id

    /** As the Assistant hands it over: the app's own voice screen. */
    @Test
    fun aSongAskedForByVoiceWithNothingQueuedPlays() {
        assertTrue(inside.player.queue.isEmpty)
        Robolectric.buildActivity(VoiceActivity::class.java, Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra("query", "Paper Lantern")).create()
        until("the song") { queued() == "s1" }
        assertTrue("the song asked for stands paused", inside.exo.playWhenReady)
    }

    /** Any other app with a controller sends the same three. */
    @Test
    fun aSongSentWithItsPlayByAControllerPlays() {
        val other = controller()
        assertTrue(inside.player.queue.isEmpty)
        other.ask("Paper Lantern")
        until("the song") { queued() == "s1" }
        assertTrue("the song sent with its Play stands paused", inside.exo.playWhenReady)
    }

    /** The order of choices still holds: what was chosen while the words were looked up stands, and is not started by this Play. */
    @Test
    fun aNewerChoiceMadeDuringTheLookupStandsAndIsNotStarted() {
        val gate = CountDownLatch(1)
        server.holdOnce["search3"] = gate
        val other = controller()
        other.ask("Paper Lantern")
        until("the words are being looked up") { "search3" in server.asked }
        inside.player.play(List(2) { Song(id = "n$it", title = "Newer $it") }, 0, "A list", playNow = false)
        settle()
        gate.countDown()
        repeat(100) { settle(); Thread.sleep(4) }
        assertEquals("n0", queued())
        assertFalse("an overtaken Play started the newer choice", inside.exo.playWhenReady)
    }

    /**
     * What the note is for: a Play pressed on an empty player, by a sender that asked for no song,
     * gives way to a song chosen before it could be carried out.
     */
    @Test
    fun aLonePlayOnAnEmptyPlayerOvertakenByAChoiceStartsNothing() {
        assertTrue(inside.player.queue.isEmpty)
        assertEquals(SessionResult.RESULT_SUCCESS, inside.callback.onPlayerCommandRequest(inside.session, car, Player.COMMAND_PLAY_PAUSE))
        inside.player.play(List(2) { Song(id = "n$it", title = "Newer $it") }, 0, "A list", playNow = false)
        inside.player.play()
        settle()
        assertEquals("n0", queued())
        assertFalse("a Play older than the choice started it", inside.exo.playWhenReady)
        // The next Play is a new one, and is carried out.
        assertEquals(SessionResult.RESULT_SUCCESS, inside.callback.onPlayerCommandRequest(inside.session, car, Player.COMMAND_PLAY_PAUSE))
        inside.player.play()
        assertTrue(inside.exo.playWhenReady)
    }

    /** The car's words arrive as one command of the platform's older kind: found, loaded and played, as before. */
    @Test
    fun aSongAskedForInTheCarPlaysAsBefore() {
        assertTrue(inside.player.queue.isEmpty)
        val stub = ReflectionHelpers.getField<Any>(ReflectionHelpers.getField<Any>(inside.session, "impl"), "sessionLegacyStub")
        ReflectionHelpers.callInstanceMethod<Any?>(
            stub, "onPlayFromSearch", ClassParameter.from(String::class.java, "Paper Lantern"), ClassParameter.from(Bundle::class.java, Bundle.EMPTY),
        )
        until("the song") { queued() == "s1" }
        assertTrue("the song asked for in the car stands paused", inside.exo.playWhenReady)
    }

    /** A car, as Media3 describes one that speaks the platform's older protocol (see [LegacyMediaCallerShadow]). */
    private val car = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
        "com.example.car", 4321, 10123, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
    )

    private fun installTheCar() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.example.car"
            applicationInfo = ApplicationInfo().apply { packageName = "com.example.car"; uid = 10123 }
        })
        shadowOf(app.packageManager).setPackagesForUid(10123, "com.example.car")
        android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "com.example.car/.Listener")
    }
}
