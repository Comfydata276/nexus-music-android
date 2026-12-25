package org.medianexus.music.playback

import android.content.Intent
import android.net.Uri
import android.app.Notification
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Looper
import android.os.Process
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.flow.first
import androidx.media3.session.MediaSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.R
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * What the playback service does when it is asked for music from somewhere Android may not
 * let it play: the service itself, on Media3's real session service, with a stand-in for the
 * one thing that can say no (Android's foreground). Nothing here waits: the main thread only
 * moves when a test says so, which is what holds a request at its arrival, before anything
 * has been looked up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class StartingTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private val android = Android()

    /** Android's foreground: it lets the service in, or (`allows` false) refuses as Android
     *  12 and later refuse a service that has no standing to enter it. */
    private class Android : PlaybackService.Foreground {
        var allows = true
        var inIt = false
        var entered = 0
        var asked = 0

        override fun isIn() = inIt

        override fun enter(notification: Notification) {
            asked++
            if (!allows) throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
            inIt = true
            entered++
        }

        override fun leave() {
            inIt = false
        }
    }

    /** A car, as Media3 describes one that speaks the platform's older protocol. */
    private val car = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
        "com.example.car", 4_321, 10_123, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
    )

    @Before
    fun start() {
        // The saved sign-in has been read (there is none: nobody is signed in on this
        // stand-in phone), so nothing a test does waits on another thread for it.
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = android
        inside = service.inside()
    }

    @After
    fun stop() {
        service.onDestroy()
        settle()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun songs(count: Int) = List(count) { Song(id = "s$it", title = "Song $it") }

    private fun noted() = app.graph.diagnostics.entries().map { it.text }

    @Test
    fun soundWithNoRecordingScopeStillArmsTheNextGaplessStart() {
        assertNull(app.graph.recording.scope())
        inside.player.play(songs(2), 0, "An album", playNow = false)
        val entry = inside.player.queue.currentUid()!!
        val first = inside.exo.getMediaItemAt(0)
        val second = inside.exo.getMediaItemAt(1)
        val slot = ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType!!, entry)
        // This is the point where the audio sink has already confirmed the first item.
        ReflectionHelpers.callInstanceMethod<Unit>(service, "observeSounding", slot)
        ReflectionHelpers.getField<SinkClock>(service, "sinkClock").positioned(6_000_000L)
        inside.watcher.onPositionDiscontinuity(
            Player.PositionInfo(null, 0, first, null, 0, 6_000, 6_000, C.INDEX_UNSET, C.INDEX_UNSET),
            Player.PositionInfo(null, 1, second, null, 1, 0, 0, C.INDEX_UNSET, C.INDEX_UNSET),
            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
        )
        assertTrue(ReflectionHelpers.getField<Any?>(service, "journalGapless") != null)
    }

    /** P64 round-2 witness, for later: one-host, the phone's screen shows Play for an entry
     *  the player gave up on and left idle while Media3 still means to play it; that Play
     *  tries the entry again rather than answering success with nothing done. */
    @Test
    fun aScreenPlayOnAnIdleFailedEntryStillMeantToPlayTriesItAgain() {
        org.junit.Assume.assumeTrue(org.medianexus.music.BuildConfig.NEXUS_ONE_HOST)
        inside.player.play(songs(2), 0, "An album", playNow = false)
        settle()
        inside.exo.playWhenReady = true
        inside.exo.stop()
        settle()
        assertEquals(Player.STATE_IDLE, inside.exo.playbackState)
        assertTrue(inside.exo.playWhenReady)
        val screens = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            app.packageName, Process.myPid(), Process.myUid(), androidx.media3.common.MediaLibraryInfo.VERSION_INT, 0, false, Bundle.EMPTY, true,
        )
        val queue = inside.player.queue
        val args = Bundle().apply {
            putString("control", AppCommands.Control.PLAY.name)
            AppCommands.aim(this, UpNext(revision = queue.revision, currentEntry = queue.currentUid() ?: AppCommands.NONE))
        }
        val answer = inside.callback.onCustomCommand(inside.session, screens, AppCommands.CONTROL_HERE, args)
        assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, answer.get().resultCode)
        assertNotEquals("the Play tried the entry again", Player.STATE_IDLE, inside.exo.playbackState)
    }

    @Test
    fun aSongChosenInTheCarIsInTheForegroundBeforeAnythingIsLookedUp() {
        val asked = inside.callback.onSetMediaItems(
            inside.session, car, listOf(MediaItem.Builder().setMediaId("track/2/s2/album/a1").build()), C.INDEX_UNSET, C.TIME_UNSET,
        )
        // The request has only arrived. Who is signed in has not been asked, no list has
        // been looked for, and the main thread has not moved on: and the service is already
        // in the foreground. (It used to enter it only when the queue was built and Play was
        // on its way, by when Android's allowance for a command from a car may have gone.)
        assertFalse("answered before the main thread moved", asked.isDone)
        assertEquals(1, android.entered)
        assertTrue(noted().any { it.startsWith("foreground: entered at once for a choice") })
    }

    @Test
    fun aSpokenRequestIsInTheForegroundBeforeItsSevenSeconds() {
        val words = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery("slow rivers").build()).build()
        val asked = inside.callback.onSetMediaItems(inside.session, car, listOf(words), C.INDEX_UNSET, C.TIME_UNSET)
        assertFalse(asked.isDone)
        assertEquals(1, android.entered)
    }

    @Test
    fun playWithNothingLoadedIsInTheForegroundBeforeTheSavedQueueIsWaitedFor() {
        // The system asking what it would resume, to draw its card: nothing is to play, so
        // nothing is entered.
        inside.callback.onPlaybackResumption(inside.session, car, false)
        assertEquals(0, android.asked)
        // Play: twice three seconds may be waited from here, for the sign-in and the queue.
        val asked = inside.callback.onPlaybackResumption(inside.session, car, true)
        assertFalse(asked.isDone)
        assertEquals(1, android.entered)
    }

    @Test
    fun whenAndroidRefusesTheForegroundNothingIsPlayedAndTheCarIsToldWhy() {
        inside.player.play(songs(5), 2, "A list", playNow = false)
        settle()
        android.allows = false
        // Play, from the car's screen or its wheel.
        inside.player.play()
        settle()
        // Not played: it used to be noted, and played all the same, in a service Android
        // would silence (Android 17) or give no sound to (15 and 16).
        assertFalse("asked to play from the background", inside.exo.playWhenReady)
        assertFalse(inside.player.playWhenReady)
        assertTrue(noted().any { it.startsWith("foreground: Android refused it") })
        // The queue is as it was chosen, and the car has the reason in words, on a player
        // that still offers Play.
        assertEquals("s2", inside.player.queue.current()?.id)
        assertEquals(app.getString(R.string.car_open_to_play), inside.player.playerError?.message)
        assertTrue(inside.player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
        // The next Play that Android allows (the app was opened; or the car asks again and
        // this time it may) plays, and the words go.
        android.allows = true
        inside.player.play()
        settle()
        assertTrue(inside.exo.playWhenReady)
        assertNotEquals(app.getString(R.string.car_open_to_play), inside.player.playerError?.message)
        assertEquals("s2", inside.player.queue.current()?.id)
    }

    @Test
    fun whenAndroidWillNotGiveTheSoundStraightAfterPlayTheCarIsToldWhy() {
        inside.player.play(songs(5), 0, "A list", playNow = false)
        settle()
        // Play is pressed, and at once the player is told it may not have the sound (what
        // Android 15 and later do to an app with no standing to be heard).
        inside.watcher.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        inside.watcher.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        settle()
        assertTrue(noted().any { it.startsWith("audio focus: refused") })
        assertFalse(inside.exo.playWhenReady)
        assertEquals(app.getString(R.string.car_open_to_play), inside.player.playerError?.message)
        // Later on, another app taking the sound is only that: nothing is said to the car.
        android.allows = true
        inside.player.play()
        settle()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(3))
        inside.watcher.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        settle()
        assertNotEquals(app.getString(R.string.car_open_to_play), inside.player.playerError?.message)
        assertNull(noted().firstOrNull { it.contains("could not be started") && it.contains("another app") })
    }

    @Test
    fun whenAndroidRefusesMediaThreesForegroundTheCarIsToldWhyAsAtTheStart() {
        inside.player.play(songs(5), 1, "A list", playNow = false)
        settle()
        inside.player.play()
        settle()
        assertTrue(inside.exo.playWhenReady)
        // Later, Media3 goes to put the service in the foreground (the player buffering again
        // after a dropout, say) and Android refuses it: Media3 catches that and tells the
        // service's listener. It used to be paused with nothing said, where a refusal at the
        // start says what will put it right.
        val hook = androidx.media3.session.MediaSessionService::class.java.getDeclaredMethod("onForegroundServiceStartNotAllowedException").apply { isAccessible = true }
        hook.invoke(service)
        settle()
        assertFalse(inside.exo.playWhenReady)
        assertEquals(app.getString(R.string.car_open_to_play), inside.player.playerError?.message)
        assertTrue(inside.player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
        assertEquals("s1", inside.player.queue.current()?.id)
    }

    @Test
    fun aTryAtTheServerThatAndroidWillNotLetBackIntoTheForegroundSaysWhy() {
        val server = StandInServer().also { it.start() }
        try {
            server.signIn(app)
            settle()
            inside.player.play(songs(5), 2, "A list", playNow = false)
            settle()
            inside.player.play()
            settle()
            // Playing: Media3's notification holds the foreground from here.
            service.onUpdateNotificationAsync(inside.session, true)
            settle()
            assertTrue(noted().any { it.startsWith("foreground: playing in it") })
            val before = android.asked
            // The server goes out of reach part-way: the player has failed, and waits where it
            // is to try again. (The player's own failure stood in for: the stream is not what
            // is being tested.)
            service.failedNow = { true }
            inside.watcher.onPlayerError(androidx.media3.common.PlaybackException("gone", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
            settle()
            // Meanwhile Media3 has let the foreground go with the player idle, and Android
            // will not have the service back in it: nobody has pressed anything.
            android.inIt = false
            android.allows = false
            shadowOf(Looper.getMainLooper()).idleFor(16, java.util.concurrent.TimeUnit.SECONDS)
            // The try is not made from the background, where the player would ask for the
            // sound with no standing to have it; it is the same recoverable error as a
            // refusal at the start, with Play still offered.
            assertTrue("no try at the foreground", android.asked > before)
            assertFalse(inside.exo.playWhenReady)
            assertEquals(app.getString(R.string.car_open_to_play), inside.player.playerError?.message)
            assertTrue(inside.player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
            assertEquals("s2", inside.player.queue.current()?.id)
        } finally {
            server.stop()
        }
    }

    @Test
    fun aSongWaitingForTheServerIsNotTriedWhileThePersonHasPausedIt() {
        // (M3b fixes 2, B3.) The server goes out of reach part-way through a song: the player
        // waits to try again. The person pauses meanwhile: when the wait is over, no try is
        // made (nothing asked of the server, the player still idle); Play tries.
        val server = StandInServer().also { it.start() }
        try {
            server.signIn(app)
            settle()
            inside.player.play(songs(5), 2, "A list", playNow = false)
            settle()
            inside.player.play()
            settle()
            service.failedNow = { true }
            inside.watcher.onPlayerError(androidx.media3.common.PlaybackException("gone", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
            settle()
            inside.exo.stop()
            inside.player.pause()
            settle()
            assertEquals(Player.STATE_IDLE, inside.exo.playbackState)
            shadowOf(Looper.getMainLooper()).idleFor(16, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("no try while paused", Player.STATE_IDLE, inside.exo.playbackState)
        } finally {
            server.stop()
        }
    }

    // ---- The server's first answer, late ----

    /** The song is being asked for: the player has been made ready again. */
    private fun askedFor() = inside.exo.playbackState != Player.STATE_IDLE

    /** Runs the main thread for up to `seconds` of real time, until `so`. */
    private fun within(seconds: Int, so: () -> Boolean): Boolean {
        val until = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < until) {
            settle()
            if (so()) return true
            Thread.sleep(10)
        }
        return so()
    }

    private fun current() = inside.player.queue.current()?.id

    /** A song asked for on a slow first connection (a car, started where the signal is poor):
     *  the app's first look at the server is still out after the four seconds it is given.
     *  Nothing of the queue is on the phone. What comes of it is `then`'s. */
    private fun playedWhileTheFirstLookIsOut(
        queue: (StandInServer) -> List<Song> = { songs(3) },
        then: (StandInServer, java.util.concurrent.CountDownLatch) -> Unit,
    ) {
        val server = StandInServer()
        val answer = java.util.concurrent.CountDownLatch(1)
        try {
            server.start()
            server.holdStreams = true
            server.holdSecondPing = answer
            server.signIn(app)
            assertTrue("the first look is out", within(60) { server.asked.count { it == "ping" } >= 2 })
            inside.player.play(queue(server), 0, "A list")
            settle()
            assertTrue("asked for", askedFor())
            // (It is given up by this machine's time, not by the clock a test moves on.)
            assertTrue("given up", within(60) { app.graph.watch.state.value.let { it.sure && it.unreachable } })
            settle()
            then(server, answer)
        } finally {
            answer.countDown()
            server.stop()
        }
    }

    /** It was paused and stopped there, with "That isn't downloaded, so it can't play while you're
     *  offline"; the server answered a moment later, and nothing started. */
    @Test
    fun aSongAskedForWhileTheServersFirstAnswerIsLateIsNotStopped() = playedWhileTheFirstLookIsOut { _, answer ->
        assertTrue("stopped: ${noted().takeLast(4)}", inside.exo.playWhenReady && askedFor())
        answer.countDown()
        assertTrue("the late answer is the server there", within(60) { app.graph.watch.state.value == org.medianexus.music.Reach() })
        assertTrue("stopped: ${noted().takeLast(4)}", inside.exo.playWhenReady && askedFor())
        assertEquals("s0", current())
    }

    /** No answer after all: then it does stop, and says why, as with a server known to be gone. */
    @Test
    fun aSongAskedForWhenTheServersFirstAnswerNeverComesIsStoppedAndSaid() = playedWhileTheFirstLookIsOut { server, answer ->
        server.refuses["ping"] = "busy"
        answer.countDown()
        assertTrue("still tried", within(60) { !inside.exo.playWhenReady && !askedFor() })
        assertTrue("${noted().takeLast(4)}", noted().any { it.endsWith("nor is anything after it: stopped") })
        assertEquals("s0", current())
    }

    /** With no network at all there is nothing to wait for: stopped at once, as ever. */
    @Test
    fun aSongAskedForWithNoNetworkIsStoppedAtOnce() = playedWhileTheFirstLookIsOut { _, _ ->
        app.graph.watch.noNetwork()
        assertTrue("still tried", within(60) { !inside.exo.playWhenReady && !askedFor() })
    }

    /** The queue as it was left is laid paused, and then Play is pressed (a car, the app not
     *  running), with no network on the phone. */
    private fun laidPausedAndThenPlayedWithNoNetwork(queue: (StandInServer) -> List<Song>) {
        val server = StandInServer()
        try {
            server.start()
            server.holdStreams = true
            server.signIn(app)
            server.heard(app)
            settle()
            server.refuses["ping"] = "busy"
            val networks = app.getSystemService(ConnectivityManager::class.java)
            val network = networks.activeNetwork!!
            shadowOf(networks).networkCallbacks.toList().forEach { it.onLost(network) }
            val gone = org.medianexus.music.Reach(unreachable = true)
            assertTrue(within(60) { !app.graph.network.state.value.connected && app.graph.watch.state.value == gone })
            val laid = queue(server)
            inside.player.play(laid, 0, "A list", playNow = false)
            settle()
            assertFalse("nothing is said of a paused queue", noted().any { it.endsWith("nor is anything after it: stopped") })
            // (Made ready first, as Media3 does for a Play from a car.)
            inside.exo.prepare()
            inside.player.play()
            settle()
            assertTrue("still tried: ${noted().takeLast(4)}", !inside.exo.playWhenReady && !askedFor())
            assertEquals("and it goes on saying why", app.getString(R.string.cant_play_offline), inside.player.playerError?.message)
            assertTrue("${noted().takeLast(4)}", noted().any { it.endsWith("nor is anything after it: stopped") })
            assertEquals(laid[0].id, current())
        } finally {
            server.stop()
        }
    }

    /** Asked at the press too. (It buffered for the fifteen seconds of the stream's own tries.) */
    @Test
    fun aQueueLaidPausedAndThenPlayedWithNoNetworkIsStoppedAtOnce() = laidPausedAndThenPlayedWithNoNetwork { songs(3) }

    /** A radio station needs a network as a song does. */
    @Test
    fun aStationLaidPausedAndThenPlayedWithNoNetworkIsStoppedAtOnce() = laidPausedAndThenPlayedWithNoNetwork {
        listOf(Song(id = "station", title = "A station", radioUrl = it.address + "stream"))
    }

    /** The words sent to a car are taken back by Media3 in the same millisecond, and Android may never
     *  pass them on (seen in a walk: the car was told nothing). So the stopped player says it for as
     *  long as it stands there, though no stream has failed; until Play is tried again, another song is
     *  come to, or the server is back. */
    @Test
    fun aPlayerStoppedAtOnceForWantOfTheServerGoesOnSayingWhy() {
        val server = StandInServer()
        try {
            server.start()
            server.holdStreams = true
            server.signIn(app)
            server.heard(app)
            settle()
            val words = app.getString(R.string.cant_play_offline)
            fun line() = inside.player.playerError?.message
            val networks = app.getSystemService(ConnectivityManager::class.java)
            val network = networks.activeNetwork!!
            fun pressed() {
                inside.exo.prepare()
                inside.player.play()
                settle()
                assertTrue("still tried: ${noted().takeLast(4)}", !inside.exo.playWhenReady && !askedFor())
                assertEquals("no stream has failed", null, inside.exo.playerError)
            }
            server.refuses["ping"] = "busy"
            shadowOf(networks).networkCallbacks.toList().forEach { it.onLost(network) }
            val gone = org.medianexus.music.Reach(unreachable = true)
            assertTrue(within(60) { !app.graph.network.state.value.connected && app.graph.watch.state.value == gone })
            inside.player.play(songs(3), 0, "A list", playNow = false)
            settle()
            assertEquals("a queue that is only laid there says nothing", null, line())
            pressed()
            assertEquals(words, line())

            inside.player.seekToNext()
            settle()
            assertEquals("s1", current())
            assertEquals("another song: nothing was tried", null, line())
            pressed()
            assertEquals(words, line())

            server.refuses.remove("ping")
            shadowOf(networks).networkCallbacks.toList().forEach { it.onAvailable(network) }
            assertTrue(within(60) { app.graph.network.state.value.connected && !app.graph.watch.state.value.unreachable })
            settle()
            assertEquals("the server is back", null, line())

            // Played and stopped by a person after that: not said again.
            inside.exo.prepare()
            settle()
            inside.player.stop()
            settle()
            assertEquals(null, line())
        } finally {
            server.stop()
        }
    }

    /** Stopped once the stream's own tries have run out: what stays on the screen is why, and not
     *  "Reconnecting…", as nothing is tried any more. */
    @Test
    fun aSongStoppedForWantOfTheServerDoesNotSayThatItReconnects() {
        val server = StandInServer()
        try {
            server.start()
            server.signIn(app)
            server.heard(app)
            settle()
            // (Gone: nothing answers at its address any more. The phone has its network.)
            server.stop()
            app.graph.watch.check()
            assertTrue(within(60) { app.graph.watch.state.value == org.medianexus.music.Reach(unreachable = true) })
            inside.player.play(songs(3), 0, "A list", playNow = false)
            settle()
            inside.exo.prepare()
            inside.player.play()
            settle()
            assertTrue("with a network it is tried", inside.exo.playWhenReady && askedFor())
            val until = System.nanoTime() + 60_000_000_000L
            while (inside.exo.playWhenReady && System.nanoTime() < until) {
                shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(5)
            }
            settle()
            assertTrue("${noted().takeLast(4)}", noted().any { it.endsWith("nor is anything after it: stopped") })
            assertEquals(app.getString(R.string.cant_play_offline), inside.player.playerError?.message)
        } finally {
            server.stop()
        }
    }

    /** An internet radio station, which is somewhere else on the internet, and slow to answer on the
     *  same connection: not stopped for the music server's sake either. */
    @Test
    fun aStationAskedForWhileTheServersFirstAnswerIsLateIsNotStopped() = playedWhileTheFirstLookIsOut(
        { listOf(Song(id = "station", title = "A station", radioUrl = it.address + "stream")) },
    ) { _, answer ->
        assertTrue("stopped: ${noted().takeLast(4)}", inside.exo.playWhenReady && askedFor())
        answer.countDown()
        assertTrue("the late answer is the server there", within(60) { app.graph.watch.state.value == org.medianexus.music.Reach() })
        assertTrue("stopped: ${noted().takeLast(4)}", inside.exo.playWhenReady && askedFor())
    }

    /** The station's own stream fails in that time: it is joined again a little later, as whenever a
     *  station drops, and not left at "Reconnecting…" with nothing tried. */
    @Test
    fun aStationThatFailsWhileTheServersFirstAnswerIsLateIsJoinedAgain() = playedWhileTheFirstLookIsOut(
        { listOf(Song(id = "station", title = "A station", radioUrl = it.address + "stream")) },
    ) { _, _ ->
        inside.exo.stop()
        inside.watcher.onPlayerError(androidx.media3.common.PlaybackException("gone", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        settle()
        assertFalse("not at once", askedFor())
        shadowOf(Looper.getMainLooper()).idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue("not joined again: ${noted().takeLast(4)}", inside.exo.playWhenReady && askedFor())
        assertTrue("the answer is still out", app.graph.watch.state.value.late)
    }

    /** The song's own tries run out before the look's answer: that is its failure, however late the
     *  answer is, and it is not waited for. */
    @Test
    fun aSongThatFailsWhileTheServersFirstAnswerIsLateIsStoppedAndSaid() = playedWhileTheFirstLookIsOut { _, _ ->
        assertTrue("stopped: ${noted().takeLast(4)}", inside.exo.playWhenReady && askedFor())
        inside.exo.stop()
        inside.watcher.onPlayerError(androidx.media3.common.PlaybackException("gone", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        settle()
        assertTrue("still tried: ${noted().takeLast(4)}", !inside.exo.playWhenReady && !askedFor())
        assertTrue("${noted().takeLast(4)}", noted().any { it.endsWith("nor is anything after it: stopped") })
        assertTrue("the answer is still out", app.graph.watch.state.value.late)
    }

    /** Stop (an assistant's, or a media key's) leaves the player meaning to play. When the look fails
     *  after all, up to 45 seconds later, nothing is said to somebody who stopped it. */
    @Test
    fun aSongStoppedWhileTheServersFirstAnswerIsLateIsNotSpokenOfAfterwards() = playedWhileTheFirstLookIsOut { server, answer ->
        inside.player.stop()
        settle()
        assertFalse("stopped", askedFor())
        server.refuses["ping"] = "busy"
        answer.countDown()
        assertTrue("the look has failed", within(60) { app.graph.watch.state.value.let { it.unreachable && !it.late } })
        settle()
        assertFalse("${noted().takeLast(4)}", noted().any { it.endsWith("nor is anything after it: stopped") })
        assertFalse(askedFor())
        assertEquals("s0", current())
    }

    @Test
    fun mediaThreeIsNotTakenToHoldTheForegroundUnlessAndroidSaysTheServiceIsInIt() {
        inside.player.play(songs(3), 0, "A list", playNow = false)
        settle()
        inside.player.play()
        settle()
        assertEquals(1, android.entered)
        // Media3 is asked to bring its notification up to date "in the foreground". With
        // nothing it thinks worth showing, it takes the notification away instead, and the
        // foreground that was being held for the start goes with it; and it reports success.
        val updated = service.onUpdateNotificationAsync(inside.session, true)
        android.inIt = false
        settle()
        assertTrue(updated.isDone)
        // That used to be taken for "Media3's notification holds the foreground from here".
        assertFalse(noted().any { it.startsWith("foreground: playing in it") })
        assertTrue(noted().any { it.startsWith("foreground: Media3 did not take it over") })
    }

    @Test
    fun aRequestFromThePhoneThatComesToNothingDoesNotStartWhatIsThere() {
        // Someone is signed in (with nobody signed in a controller isn't offered Play at
        // all), and something is in the player, paused.
        val server = StandInServer().also { it.start() }
        try {
            server.signIn(app)
            settle()
            inside.player.play(songs(5), 1, "A list", playNow = false)
            settle()
            // "Play X on Nexus Music", said to the phone: the voice activity sends the
            // words, "make ready" and "play" as three commands, through a controller of its
            // own.
            val connecting = androidx.media3.session.MediaController.Builder(app, inside.session.token).buildAsync()
            settle()
            val phone = connecting.get()
            assertTrue(phone.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
            // (An item with nothing to say which song: the request is refused as soon as it
            // is looked at, with no word to the server.)
            phone.setMediaItems(listOf(MediaItem.Builder().setMediaId("a").build(), MediaItem.Builder().setMediaId("b").build()))
            phone.prepare()
            phone.play()
            settle()
            // The request came to nothing. Its "make ready" and "play" arrived all the same,
            // and used to start the paused queue.
            assertFalse("the paused queue was started by a request that failed", inside.exo.playWhenReady)
            assertEquals("s1", inside.player.queue.current()?.id)
            // The same controller's next Play is a Play.
            phone.play()
            settle()
            assertTrue(inside.exo.playWhenReady)
            phone.release()
        } finally {
            server.stop()
        }
    }

    // ---- Who is asking ------------------------------------------------------------------------

    @Test
    fun onAnOlderPhoneACallerIsNotTrustedUnderANameThatIsNotItsOwn() {
        // Android 12, the platform's own transport: the name comes from the caller and
        // nobody has checked it, and Media3's "trusted" includes "an app with notification
        // access", which it looks up by that name alone. So an app that gives the name of
        // one that has it (the system's own, a watch's companion) arrives as trusted.
        val borrowed = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.example.watch", 4_321, 10_555, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, false,
        )
        assertFalse("let in under another app's name", inside.callback.onConnect(inside.session, borrowed).isAccepted)
        assertTrue(noted().any { it.startsWith("connection from com.example.watch") && it.contains("refused") && it.contains("its name is not its own") })
        // The app that really has that name, at its own uid, is let in.
        org.robolectric.Shadows.shadowOf(app.packageManager).setPackagesForUid(10_556, "com.example.watch")
        val real = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.example.watch", 4_322, 10_556, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, false,
        )
        assertTrue(inside.callback.onConnect(inside.session, real).isAccepted)
        // And where the system has checked the name (Android 13 and later), nothing more is asked.
        assertTrue(inside.callback.onConnect(inside.session, car).isAccepted)
    }

    /** Puts an app on the stand-in phone: this package at this uid, signed with this. (A uid above
     *  19999: Robolectric gives this app one by chance from 10000 up to there.) */
    private fun install(name: String, uid: Int, certificate: ByteArray, label: String? = null, withThePhone: Boolean = false) {
        val manager = shadowOf(app.packageManager)
        manager.installPackage(
            PackageInfo().apply {
                packageName = name
                @Suppress("DEPRECATION")
                signatures = arrayOf(Signature(certificate))
                signingInfo = SigningInfo().also {
                    org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(certificate)))
                }
                applicationInfo = ApplicationInfo().apply {
                    packageName = name
                    this.uid = uid
                    nonLocalizedLabel = label
                    if (withThePhone) flags = flags or ApplicationInfo.FLAG_SYSTEM
                }
            },
        )
        manager.setPackagesForUid(uid, name)
        // (The system says so whenever an app is installed or updated.)
        app.sendBroadcast(Intent(Intent.ACTION_PACKAGE_REPLACED, Uri.parse("package:$name")))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun colons(certificate: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(certificate).joinToString(":") { "%02x".format(it) }

    private fun listed() = app.graph.settings.state.value.playbackApps

    @Test
    fun anAppThePersonAllowsIsLetInAsItIsSignedAndForTransportOnly() {
        // A watch's phone-side plug-in: Android doesn't trust it with media, and it isn't a
        // known host. Refused, and remembered: Diagnostics says who the system says it is
        // and what it is signed with, and Settings lists it, not yet looked at.
        val certificate = "a watch plug-in's certificate".toByteArray()
        val name = "com.example.watchplugin"
        install(name, 20_777, certificate, label = "Watch plug-in", withThePhone = true)
        val plugin = MediaSession.ControllerInfo.createTestOnlyControllerInfo(name, 4_777, 20_777, 1_000_000, 0, false, Bundle.EMPTY, true)
        assertFalse(inside.callback.onConnect(inside.session, plugin).isAccepted)
        assertTrue(noted().any { it.startsWith("connection from $name") && it.contains("refused") })
        assertTrue(noted().toString(), noted().any { it.startsWith("refused caller with uid 20777: Android says it is $name (“Watch plug-in”), installed with the phone. It is listed in Settings") })
        assertTrue(noted().toString(), "refused caller $name is signed with SHA-256 ${colons(certificate)}" in noted())
        val entry = listed().single()
        assertEquals(listOf(name, colons(certificate).replace(":", ""), "Watch plug-in"), listOf(entry.packageName, entry.certificate, entry.label))
        assertTrue(entry.withThePhone && !entry.allowed && !entry.seen)
        assertEquals(1, kotlinx.coroutines.runBlocking { app.graph.controlApps.unseen.first() })

        // The person switches it on. It connects, and gets what a headset gets: transport,
        // and what is playing. Nothing of the library, none of the buttons, not the queue.
        app.graph.controlApps.allow(entry, true)
        val let = inside.callback.onConnect(inside.session, plugin)
        assertTrue(let.isAccepted)
        assertEquals(0, let.availableSessionCommands.commands.size)
        val may = (0 until let.availablePlayerCommands.size()).map { let.availablePlayerCommands.get(it) }.toSet()
        assertEquals(Access.ALLOWED_PLAYER, may)
        for (not in listOf(Player.COMMAND_GET_TIMELINE, Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE)) assertFalse("command $not", not in may)
        @Suppress("DEPRECATION")
        fun asked(controller: MediaSession.ControllerInfo, command: Int) = inside.callback.onPlayerCommandRequest(inside.session, controller, command)
        assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, asked(plugin, Player.COMMAND_PLAY_PAUSE))
        assertEquals(androidx.media3.session.SessionError.ERROR_PERMISSION_DENIED, asked(plugin, Player.COMMAND_SET_MEDIA_ITEM))
        assertTrue(noted().any { it.startsWith("connection from $name") && it.contains("let in as an app you allowed in Settings") })
        assertEquals(0, kotlinx.coroutines.runBlocking { app.graph.controlApps.unseen.first() })

        // Another app that calls itself by that name is not it: the uid says who it is.
        install("com.example.other", 20_888, "somebody else's certificate".toByteArray())
        val borrowed = MediaSession.ControllerInfo.createTestOnlyControllerInfo(name, 4_888, 20_888, 1_000_000, 0, false, Bundle.EMPTY, false)
        assertFalse(inside.callback.onConnect(inside.session, borrowed).isAccepted)
        assertTrue(noted().toString(), noted().any { it.startsWith("refused caller with uid 20888: Android says it is com.example.other") })

        // An app Android names nothing for (one this app may not see) cannot be offered at
        // all: refused, said in Diagnostics by its uid, and not listed.
        val hidden = MediaSession.ControllerInfo.createTestOnlyControllerInfo("com.example.hidden", 4_999, 20_999, 1_000_000, 0, false, Bundle.EMPTY, false)
        assertFalse(inside.callback.onConnect(inside.session, hidden).isAccepted)
        assertTrue(noted().toString(), noted().any { it.startsWith("refused caller with uid 20999, calling itself com.example.hidden: Android doesn't say which app that is") })
        assertTrue(listed().none { it.packageName == "com.example.hidden" })
        assertTrue(noted().all { it.length <= org.medianexus.music.Diagnostics.MOST_CHARS })

        // The same name, signed with another certificate (an update that is not the app's
        // maker's): not the app that was allowed. Refused, and listed as another app.
        val forged = "not the plug-in maker's certificate".toByteArray()
        install(name, 20_777, forged, label = "Watch plug-in")
        assertFalse(inside.callback.onConnect(inside.session, plugin).isAccepted)
        assertEquals(androidx.media3.session.SessionError.ERROR_PERMISSION_DENIED, asked(plugin, Player.COMMAND_PLAY_PAUSE))
        assertEquals(setOf(colons(certificate).replace(":", "") to true, colons(forged).replace(":", "") to false), listed().filter { it.packageName == name }.map { it.certificate to it.allowed }.toSet())
        assertTrue(noted().toString(), noted().any { it.contains("signed differently from the app of that name decided on before") })

        // Signed as it was again, it is let in again; and switched off, a connection that is
        // open is refused its very next command.
        install(name, 20_777, certificate, label = "Watch plug-in", withThePhone = true)
        assertTrue(inside.callback.onConnect(inside.session, plugin).isAccepted)
        assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, asked(plugin, Player.COMMAND_PLAY_PAUSE))
        app.graph.controlApps.allow(listed().first { it.packageName == name && it.allowed }, false)
        assertEquals(androidx.media3.session.SessionError.ERROR_PERMISSION_DENIED, asked(plugin, Player.COMMAND_PLAY_PAUSE))
        assertFalse(inside.callback.onConnect(inside.session, plugin).isAccepted)

        // The car is who it always was, and none of this is asked of it.
        assertTrue(inside.callback.onConnect(inside.session, car).isAccepted)
        assertFalse(noted().any { it.startsWith("refused caller") && it.contains("com.example.car") })
    }

    // ---- What a car is told when the server says no ---------------------------------------------

    /** Lets the main thread run until `future` is done: what it waits on is other threads'
     *  work (a request to the stand-in server), which comes back to the main thread. */
    private fun <T> await(future: com.google.common.util.concurrent.ListenableFuture<T>): T {
        val until = System.nanoTime() + 30_000_000_000L
        while (!future.isDone) {
            settle()
            check(System.nanoTime() < until) { "no answer in thirty seconds" }
            Thread.yield()
        }
        return future.get()
    }

    @Test
    fun theServersOwnWordsNeverReachTheSession() {
        val server = StandInServer().also { it.start() }
        try {
            server.signIn(app)
            settle()
            // The server refuses, in words of its own: a path on its disk, as servers do.
            val words = "open /srv/music/Private Sessions/demo.flac: permission denied"
            server.refuses["getPlaylist"] = words
            val answer = await(inside.callback.onGetChildren(inside.session, car, "playlist/p1", 0, Int.MAX_VALUE, null))
            // The car is told something went wrong, in the app's words for that kind of
            // failure. The server's went into the session's error before: where a car's
            // screen, and any other app with a controller, reads it.
            val said = answer.sessionError!!.message
            assertEquals(app.getString(R.string.car_server_refused), said)
            assertFalse(said.contains("Private") || said.contains("permission"))
            // Inside the app they are kept, for the phone's own screens to show the person
            // whose server it is.
            assertTrue(app.graph.refusals.last.value!!.words.contains(words))
            assertFalse(noted().any { it.contains("Private") })
        } finally {
            server.stop()
        }
    }

    // ---- What goes on the session, which every app with a controller reads ------------------

    @Test
    fun aSpokenRequestThatFindsNothingDoesNotPutTheWordsOnTheSession() {
        val server = StandInServer().also { it.start() }
        try {
            server.signIn(app)
            settle()
            // What was said can be anything a person says: a name, an address.
            val said = "Ring Dr Okafor at 14 Mill Lane"
            val words = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(said).build()).build()
            val asked = inside.callback.onSetMediaItems(inside.session, car, listOf(words), C.INDEX_UNSET, C.TIME_UNSET)
            val failure = try {
                await(asked)
                null
            } catch (e: java.util.concurrent.ExecutionException) {
                e.cause
            }
            // Turned down, in a sentence of the app's own: it went into the session's error
            // (what the car shows, and any app with a controller reads) with the words in it.
            val message = failure?.message.orEmpty()
            assertTrue("not turned down: $failure", message.isNotEmpty())
            assertFalse("the words said are on the session: $message", message.contains("Okafor") || message.contains("Mill Lane"))
            assertEquals(app.getString(R.string.couldnt_find_that), message)
        } finally {
            server.stop()
        }
    }

    @Test
    fun aPlaybackFailureDoesNotPutTheSongsNameOnTheSession() {
        val song = Song(id = "s1", title = "Letter to Margaret Hale")
        val said = service.explain(androidx.media3.common.PlaybackException("gone", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND), song)
        // The song's name goes to the car and the notification as what is playing, and
        // nowhere else of those: not into the error every app with a controller can read.
        assertFalse("the song's name is in the session's error: ${said?.message}", said?.message.orEmpty().contains("Margaret"))
        assertEquals(app.getString(R.string.couldnt_play_song), said?.message)
    }
}
