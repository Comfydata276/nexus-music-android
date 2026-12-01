package org.medianexus.music.playback

import android.app.Notification
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.media3.session.MediaController
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.core.Core
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.PhoneLink
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * P34 round 3, MUST 1: a start asked for here and looked up first is timed from the tap that
 * asked for it, through the service's own entrances (a menu's Play, the car's request, a page's
 * PLAY), the app reporting what happened and the real bridge deciding which press the start
 * belongs to. Each is read from the bridge's own view of its activation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, shadows = [LegacyMediaCallerShadow::class])
class StartCreditTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private val server = StandInServer()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** What the bridge said after each turn: its view holds core's activation and its start. */
    private val views = mutableListOf<JsonObject>()
    private val link = PhoneLink(
        app.graph.scope, { true }, {}, { emptyMap() },
        clock = SystemClock::elapsedRealtime, dispatcher = StandardTestDispatcher(scheduler),
        nativeTurn = { input, port -> Core.nexusLink(input, port).also { synchronized(views) { views += it } } },
        oneHost = true,
    )
    private var originalLink: PhoneLink? = null
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private lateinit var controller: MediaController

    private fun songs(prefix: String) = (0 until 4).joinToString(",") { """{"id":"$prefix$it","title":"Song $prefix$it","duration":180}""" }

    @Before
    fun start() {
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
        server.holdStreams = true
        server.answersById["getPlaylist p1"] = """"playlist":{"id":"p1","name":"First","songCount":4,"entry":[${songs("a")}]}"""
        server.start()
        server.signIn(app)
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.example.car"
            applicationInfo = ApplicationInfo().apply { packageName = "com.example.car"; uid = 10123 }
        })
        shadowOf(app.packageManager).setPackagesForUid(10123, "com.example.car")
        android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "com.example.car/.Listener")
        Core.warm()
        originalLink = app.graph.phoneLink
        ReflectionHelpers.setField(app.graph, "phoneLink", link)
        link.open(Core.nexusMachine(link = true, oneHost = true), {}, {})
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = object : PlaybackService.Foreground {
            var inIt = false
            override fun isIn() = inIt
            override fun enter(notification: Notification) { inIt = true }
            override fun leave() { inIt = false }
        }
        inside = service.inside()
        service.addSession(inside.session)
        shadowOf(app).setComponentNameAndServiceForBindService(
            android.content.ComponentName(app, PlaybackService::class.java),
            service.onBind(android.content.Intent(androidx.media3.session.MediaLibraryService.SERVICE_INTERFACE)),
        )
        val connecting = MediaController.Builder(app, inside.session.token).buildAsync()
        settle()
        controller = connecting.get()
        app.graph.player.connect()
        settle()
    }

    @After
    fun stop() {
        scope.cancel()
        controller.release()
        app.graph.player.release()
        service.onDestroy()
        ReflectionHelpers.setField(app.graph, "phoneLink", originalLink)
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

    /** The link's turns, run now. */
    private fun turns() {
        repeat(3) {
            link.wake()
            settle()
            scheduler.runCurrent()
            settle()
        }
    }

    private fun host() = synchronized(views) { (views.last()["snapshot"] as JsonObject)["host"] as JsonObject }
    private fun started() = (host()["started_at_ms"] as? JsonPrimitive)?.longOrNull

    /** The car chooses an id, as Android Auto does (the platform session's playFromMediaId). */
    private fun car(id: String) {
        val implementation = ReflectionHelpers.getField<Any>(inside.session, "impl")
        val stub = ReflectionHelpers.getField<Any>(implementation, "sessionLegacyStub")
        ReflectionHelpers.callInstanceMethod<Any?>(stub, "onPlayFromMediaId", ClassParameter.from(String::class.java, id), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))
        settle()
    }

    @Test
    fun aMenusPlayIsTimedFromItsTapNotFromWhenItsSongsCameBack() {
        // A menu's Play on an album: its songs take three seconds to come. The music is the tap's.
        val gate = CompletableDeferred<Unit>()
        val album = List(3) { Song(id = "m$it", title = "M $it") }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        val tapped = SystemClock.elapsedRealtime()
        app.graph.player.afterLookup(scope, {
            gate.await()
            album
        }) { app.graph.player.play(it, 0, "An album") }
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        gate.complete(Unit)
        until("the album played") { inside.player.queue.current()?.id == "m0" && inside.exo.playWhenReady }
        turns()
        assertEquals(tapped, started())
    }

    @Test
    fun aCarListOvertakenByAPageTappedOnThePhoneLeavesNothingForThePage() {
        // In the car, list A is chosen and is slow; a long list B is tapped on the phone, read
        // off the main thread; A's request ends, dropped; B plays: B is B's tap, not A's.
        val carGate = CountDownLatch(1)
        server.holdOnce["getPlaylist p1"] = carGate
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        car("play/playlist/p1")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        val pageGate = CompletableDeferred<Unit>()
        service.beforeNamedStart = { pageGate.await() }
        val listB = List(4) { Song(id = "b$it", title = "B $it") }
        val tapped = SystemClock.elapsedRealtime()
        app.graph.player.play(PlayerConnection.pageArgs("playlist:p2", 0, null, "Second", drawn = DrawnList(listB, null)))
        settle()
        carGate.countDown()
        Thread.sleep(500)
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        pageGate.complete(Unit)
        until("B played") { inside.player.queue.current()?.id == "b0" && inside.exo.playWhenReady }
        turns()
        assertEquals(tapped, started())
    }

    @Test
    fun playWithNothingLoadedIsTimedFromItsPress() {
        // Play with nothing loaded: the saved queue is waited for (here three seconds), then plays.
        val list = List(3) { Song(id = "r$it", title = "R $it") }
        app.graph.player.play(list, 0, "A list")
        until("the list played") { inside.player.queue.current()?.id == "r0" && inside.exo.playWhenReady }
        controller.pause()
        settle()
        turns()
        val gate = CompletableDeferred<Unit>()
        service.resumptionWaited = { gate.await() }
        val headset = androidx.media3.session.MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.example.car", 4_321, 10_123, androidx.media3.session.MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
        )
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        // (Media3 asks the command first, then resumes.)
        inside.callback.onPlayerCommandRequest(inside.session, headset, androidx.media3.common.Player.COMMAND_PLAY_PAUSE)
        val pressed = SystemClock.elapsedRealtime()
        @Suppress("DEPRECATION")
        val resuming = inside.callback.onPlaybackResumption(inside.session, headset, true)
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        gate.complete(Unit)
        until("the resumption answered") { resuming.isDone }
        val answer = resuming.get()
        // (What Media3 does with the answer: the session's player is given it, and plays.)
        inside.player.setMediaItems(answer.mediaItems, answer.startIndex, answer.startPositionMs)
        inside.player.prepare()
        inside.player.play()
        until("it plays again") { inside.exo.playWhenReady }
        turns()
        assertEquals(pressed, started())
    }
}
