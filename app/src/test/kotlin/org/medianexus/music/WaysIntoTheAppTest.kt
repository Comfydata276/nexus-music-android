package org.medianexus.music

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.PlaybackException
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSessionService
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.downloads.DownloadKeeper
import org.medianexus.music.downloads.DownloadsState
import org.medianexus.music.net.RefusedLogin
import org.medianexus.music.net.Song
import org.medianexus.music.playback.PlaybackService
import org.medianexus.music.playback.StandInServer
import org.medianexus.music.playback.StreamFailure
import org.medianexus.music.playback.VoiceActivity
import org.medianexus.music.requests.SignInService
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * PHONE-ICON: every way into the app asks for its screen in the icon's own words. Android then
 * brings the app forward as it stands. Asked in other words with one of Android's questions over
 * our screen, it adds a second screen, and the first takes the player away as it stops.
 * (The second screen itself is seen only on a phone: briefs/phone-icon.md.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class WaysIntoTheAppTest {
    @get:org.junit.Rule val databasesClosed = DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private val server = StandInServer()
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside

    @Before
    fun start() {
        server.start()
        server.signIn(app)
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        inside = service.inside()
        // (The voice screen asks the player by binding to it, as on a phone.)
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, PlaybackService::class.java),
            service.onBind(Intent(MediaSessionService.SERVICE_INTERFACE).setClass(app, PlaybackService::class.java)),
        )
        settle()
        inside.player.play(List(2) { Song(id = "s$it", title = "Song $it") }, 0, "A list", playNow = false)
        settle()
    }

    @After
    fun stop() {
        service.onDestroy()
        settle()
        server.stop()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun asTheIcon(way: String, asked: Intent?) {
        assertNotNull(way, asked)
        assertEquals("$way: the screen", MainActivity::class.java.name, asked!!.component?.className)
        assertEquals("$way: the action", Intent.ACTION_MAIN, asked.action)
        assertEquals("$way: the category", setOf(Intent.CATEGORY_LAUNCHER), asked.categories)
        assertTrue("$way: a task of its own", asked.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals("$way: nothing that would clear what is open", 0, asked.flags and (Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        assertNull("$way: no address", asked.data)
        assertNull("$way: nothing told", asked.extras)
    }

    /** What stands behind a tap; its own request code, so that no two lend each other their words. */
    private fun asTheIcon(way: String, code: Int, tap: PendingIntent?) {
        assertNotNull(way, tap)
        assertTrue("$way: nobody else may fill it in", tap!!.isImmutable)
        assertEquals("$way: its request code", code, shadowOf(tap).requestCode)
        asTheIcon(way, shadowOf(tap).savedIntent)
    }

    @Test
    fun theMusicsNotificationAndTheSystemsMediaControls() {
        service.addSession(inside.session)
        settle()
        inside.player.prepare()
        settle()
        asTheIcon("the session", 0, inside.session.sessionActivity)
        val posted = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.lastOrNull()
        assertNotNull("no media notification was posted", posted)
        asTheIcon("the music's notification", 0, posted!!.contentIntent)
    }

    @Test
    fun theTwoButtonsOnTheCarsErrorScreen() {
        fun behind(extras: Bundle?): PendingIntent? =
            @Suppress("DEPRECATION") extras?.getParcelable(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT)
        val refused = StreamFailure.of(RefusedLogin())
        val told = service.explain(PlaybackException(refused.message, refused, PlaybackException.ERROR_CODE_IO_UNSPECIFIED), null)
        asTheIcon("Open Nexus Music", 0, behind(told?.extras))
        val signIn = PlaybackService::class.java.getDeclaredMethod("signInButton").apply { isAccessible = true }.invoke(service) as Bundle
        asTheIcon("Sign in", 0, behind(signIn))
    }

    @Test
    fun theDownloadsNotification() =
        asTheIcon("the downloads' notification", 1, DownloadKeeper.notification(app, DownloadsState()).contentIntent)

    @Test
    fun theNotificationOfASignInUnderWay() {
        val hold = SignInService.hold(app)
        val signing = Robolectric.buildService(SignInService::class.java).create().startCommand(0, 1)
        try {
            asTheIcon("the sign-in's notification", 0x7369676e, shadowOf(signing.get()).lastForegroundNotification?.contentIntent)
        } finally {
            hold.release()
            signing.destroy()
        }
    }

    @Test
    fun aSongAskedForByVoice() {
        val asked = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra("query", "Song 1")
        val activity = Robolectric.buildActivity(VoiceActivity::class.java, asked).create().get()
        assertTrue(activity.isFinishing)
        asTheIcon("by voice", shadowOf(activity).nextStartedActivity)
    }

    /** The one place that names the screen; a new way in is made there too. */
    @Test
    fun nobodyAsksForTheScreenInWordsOfTheirOwn() {
        val main = File("src/main/kotlin/org/medianexus/music")
        val naming = main.walkTopDown().filter { it.extension == "kt" && "MainActivity::class" in it.readText() }.map { it.relativeTo(main).path }.toList()
        assertEquals(listOf("OpenApp.kt"), naming)
    }
}
