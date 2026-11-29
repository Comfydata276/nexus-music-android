package org.medianexus.music.playback

import android.app.Notification
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.PhoneLink
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
@OptIn(ExperimentalCoroutinesApi::class)
class SystemTakeoverTest {
    private val app = RuntimeEnvironment.getApplication()
    private val scheduler = TestCoroutineScheduler()
    private val events = mutableListOf<JsonObject>()
    private var diagnosticCount = 0
    private var foregroundStarts = 0
    private val link = PhoneLink(
        app.graph.scope, { true }, {}, { emptyMap() },
        clock = { scheduler.currentTime }, dispatcher = StandardTestDispatcher(scheduler),
        nativeTurn = { call, _ ->
            val event = call.getValue("event").jsonObject
            events += event
            val fallback = event["takeover"]?.jsonObject?.get("origin")?.toString() == "9"
            if (fallback) read("""{"effects":[{"takeover_fallback":true}]}""") else JsonObject(emptyMap())
        },
        noteFallback = { diagnosticCount++ },
    )
    private val car = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
        "com.example.car", 4321, 10123, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
    )
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private var originalLink: PhoneLink? = null

    @Before
    fun create() {
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
        originalLink = app.graph.phoneLink
        ReflectionHelpers.setField(app.graph, "phoneLink", link)
        app.graph.settings.update { it.copy(linkMyDevices = true) }
        link.open(1, { error("A local press reached the peer") }, {})
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = object : PlaybackService.Foreground {
            private var holding = false
            override fun isIn() = holding
            override fun enter(notification: Notification) {
                holding = true
                foregroundStarts++
            }
            override fun leave() { holding = false }
        }
        inside = service.inside()
    }

    @After
    fun close() {
        service.onDestroy()
        ReflectionHelpers.setField(app.graph, "phoneLink", originalLink)
        app.graph.settings.update { it.copy(linkMyDevices = false) }
        settle()
    }

    @Test
    fun onlyThePressedResumeCardDetaches() {
        val view = steered()
        inside.callback.onPlaybackResumption(inside.session, car, false)
        assertSame(view, link.state.value)
        assertFalse(inside.exo.playWhenReady)
        assertEquals(0, foregroundStarts)
        assertEquals(0L, link.takeoverFallbacks.value)
        assertTrue(events.isEmpty())

        inside.callback.onPlaybackResumption(inside.session, car, true)
        assertNull(link.state.value)
        assertEquals(1, foregroundStarts)
        assertTrue(events.isEmpty())
        scheduler.runCurrent()
        assertEquals(read("""{"takeover":{"routing":3,"stale":false,"origin":4,"input":5}}"""), events.single())
        assertEquals(0L, link.takeoverFallbacks.value)
    }

    @Test
    fun aPlayThatMissedItsNamedHandlerUsesTheFinalLocalCheckExactlyOnce() {
        val server = StandInServer().also { it.start() }
        try {
            server.signIn(app)
            settle()
            inside.player.play(listOf(Song(id = "parked", title = "Parked")), 0, "Phone", playNow = false)
            settle()
            val connecting = MediaController.Builder(app, inside.session.token).buildAsync()
            settle()
            val controller = connecting.get()
            try {
                assertTrue(controller.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
                steered()
                inside.player.routePlayPause = { true }
                controller.play()
                settle()
                assertTrue(inside.exo.playWhenReady)
                assertNull(link.state.value)
                assertEquals(0, diagnosticCount)
                scheduler.runCurrent()
                assertEquals(1, diagnosticCount)
                assertEquals(1L, link.takeoverFallbacks.value)
                controller.play()
                settle()
                scheduler.runCurrent()
                assertEquals(1, diagnosticCount)
            } finally {
                controller.release()
            }
        } finally {
            server.stop()
        }
    }

    @Test
    @Config(sdk = [31])
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.LEGACY)
    @org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.LEGACY)
    fun deferredPlayUsesTheCheckedPressOnce() {
        val server = StandInServer().also { it.start() }
        try {
            server.signIn(app)
            settle()
            inside.player.play(listOf(Song(id = "parked", title = "Parked")), 0, "Phone", playNow = false)
            settle()
            steered()
            @Suppress("DEPRECATION")
            val admitted = inside.callback.onPlayerCommandRequest(inside.session, car, Player.COMMAND_PLAY_PAUSE)
            assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, admitted)

            // Playback after Media3 has returned from the checked controller's request.
            assertNull(inside.session.controllerForCurrentRequest)
            inside.player.play()
            assertTrue(inside.exo.playWhenReady)
            assertNull(link.state.value)
            scheduler.runCurrent()
            assertEquals(read("""{"takeover":{"routing":3,"stale":false,"origin":4,"input":0}}"""), events.single())
            assertEquals(0, diagnosticCount)

            inside.exo.pause()
            val nextRoute = steered()
            inside.player.play()
            assertFalse(inside.exo.playWhenReady)
            assertSame(nextRoute, link.state.value)
        } finally {
            server.stop()
        }
    }

    @Test
    fun startsUseTheReleasedCallbackWhenLinkingIsOff() {
        val caller = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.example.legacy", 4321, 10124, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, false, Bundle.EMPTY, true,
        )
        // These callbacks sit behind Media3 admission. A direct call isolates the
        // routing-only guard from that unchanged admission boundary.
        ReflectionHelpers.setField(app.graph, "phoneLink", null)
        val item = androidx.media3.common.MediaItem.Builder().setMediaId("track/example").build()
        inside.callback.onSetMediaItems(inside.session, caller, listOf(item), 0, 0)
        assertEquals(1, foregroundStarts)
        val resumed = inside.callback.onPlaybackResumption(inside.session, caller, true)
        assertFalse(resumed.isDone)
        assertTrue(events.isEmpty())
    }

    private fun steered(): PhoneLink.Snapshot {
        val route = listOf(
            listOf(1), listOf(3), listOf(3), listOf(3),
            listOf(3, 6, 6, 6, 6, 3, 4), emptyList(), emptyList(), emptyList(), emptyList(), listOf(5),
        )
        val snapshot = PhoneLink.Snapshot(read("""{
            "steering":"Desk", "route_handle":3, "route_target":2,
            "routing":{"steering":true, "displayed_playing":true},
            "route_actions":$route, "stale_route_actions":$route
        }"""), null)
        ReflectionHelpers.getField<MutableStateFlow<PhoneLink.Snapshot?>>(link, "shown").value = snapshot
        return snapshot
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun read(text: String) = Json.parseToJsonElement(text).jsonObject
}
