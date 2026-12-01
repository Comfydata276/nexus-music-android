package org.medianexus.music.playback

import android.app.Notification
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.media.session.MediaSessionManager.RemoteUserInfo
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.view.KeyEvent
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.LinkRouting
import org.medianexus.music.nexus.PhoneLink
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBinder
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** The platform supplies a caller stamp in a legacy callback. Robolectric has no system
 * media-session service to supply that stamp. The commands still run through Media3. */
@Implements(android.media.session.MediaSession::class)
class LegacyMediaCallerShadow {
    @Implementation
    fun getCurrentControllerInfo(): RemoteUserInfo = RemoteUserInfo("com.example.car", 4321, 10123)
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(application = App::class, sdk = [31, 35], shadows = [LegacyMediaCallerShadow::class])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@OptIn(ExperimentalCoroutinesApi::class)
class SystemEntryPointTest(private val case: Case) {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    enum class Case(
        internal val start: LinkRouting.Input? = null,
        internal val origin: LinkRouting.Origin = LinkRouting.Origin.AUTHORIZED_CONTROLLER,
        val cursor: Int = 1,
    ) {
        LEGACY_PLAY(LinkRouting.Input.PLAY),
        MEDIA3_PLAY(LinkRouting.Input.PLAY),
        LEGACY_PAUSE,
        MEDIA3_PAUSE,
        LEGACY_NEXT(cursor = 2),
        MEDIA3_PREVIOUS(cursor = 0),
        SEEK,
        SHUFFLE,
        REPEAT,
        NOTIFICATION_PLAY(LinkRouting.Input.PLAY, LinkRouting.Origin.NOTIFICATION),
        NOTIFICATION_PAUSE,
        NOTIFICATION_DISMISS,
        KEY_PLAY(LinkRouting.Input.PLAY, LinkRouting.Origin.HEADSET),
        KEY_PAUSE,
        KEY_TOGGLE(LinkRouting.Input.PLAY, LinkRouting.Origin.HEADSET),
        KEY_NEXT(cursor = 2),
        KEY_PREVIOUS(cursor = 0),
        HEADSET_HOOK(LinkRouting.Input.PLAY, LinkRouting.Origin.HEADSET),
        SONG(LinkRouting.Input.START, cursor = 0),
        LIST(LinkRouting.Input.START, cursor = 0),
        MEDIA3_LIST(LinkRouting.Input.START, cursor = 0),
        SEARCH(LinkRouting.Input.START),
        RESUME(LinkRouting.Input.START),
        PROBE,
        UNTRUSTED,
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases(): List<Array<Case>> = Case.entries.map { arrayOf(it) }

        private const val UID = 10123
        private const val HOST = "com.example.car"
    }

    private val app = RuntimeEnvironment.getApplication()
    private val scheduler = TestCoroutineScheduler()
    private val events = mutableListOf<JsonElement>()
    private val server = StandInServer()
    private var activeRoute: JsonObject? = null
    private val line = read("""{"account_generation":1,"line_generation":2}""")
    private val link = PhoneLink(
        app.graph.scope, { true }, {}, { emptyMap() },
        clock = { scheduler.currentTime }, dispatcher = StandardTestDispatcher(scheduler),
        nativeTurn = { call, _ ->
            val event = call.getValue("event")
            if (event != JsonPrimitive("ingress")) events += event
            val request = event as? JsonObject
            val takeover = request?.get("takeover")?.jsonObject
            if (takeover != null) activeRoute = null
            buildJsonObject {
                activeRoute?.let { put("snapshot", it) }
                if (takeover?.get("origin")?.toString() == LinkRouting.Origin.LOCAL_MAY_PLAY.ordinal.toString()) {
                    put("effects", Json.parseToJsonElement("""[{"takeover_fallback":true}]"""))
                } else if (request?.containsKey("press") == true) {
                    put("effects", Json.parseToJsonElement("""[{"send":{}}]"""))
                }
            }
        },
    )
    private val originalLink = app.graph.phoneLink
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private var foregroundStarts = 0
    private var peerSends = 0

    @Before
    fun create() {
        server.holdStreams = true
        server.answers["getAlbum"] = """
            "album":{"id":"picked","name":"Picked","songCount":1,"song":[
                {"id":"selected","title":"Selected","albumId":"picked","duration":180}
            ]}
        """.trimIndent()
        server.start()
        server.signIn(app)
        ReflectionHelpers.setField(app.graph, "phoneLink", link)
        app.graph.settings.update { it.copy(linkMyDevices = true) }
        link.open(1, { peerSends++ }, {})
        installHost()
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
        service.addSession(inside.session)
        until("the media notification controller did not connect") { inside.session.mediaNotificationControllerInfo != null }
        inside.player.play((0..2).map { Song(id = "parked-$it", title = "Parked $it", duration = 180) }, 1, "Phone", playNow = false)
        settle()
    }

    @After
    fun close() {
        service.onDestroy()
        ReflectionHelpers.setField(app.graph, "phoneLink", originalLink)
        app.graph.settings.update { it.copy(linkMyDevices = false) }
        allowMediaControl(false)
        server.stop()
        settle()
    }

    @Test
    fun routesThroughTheNamedEntryPoint() {
        if (case in setOf(Case.LEGACY_PAUSE, Case.MEDIA3_PAUSE, Case.NOTIFICATION_PAUSE, Case.KEY_PAUSE)) {
            inside.exo.play()
            settle()
        }
        if (case == Case.NOTIFICATION_DISMISS) {
            inside.exo.prepare()
            settle()
            assertEquals(Player.STATE_BUFFERING, inside.exo.playbackState)
        }
        val previousShuffle = inside.player.queue.shuffle
        val previousRepeat = inside.player.queue.repeat
        val song = inside.player.queue.current()?.id
        val before = steered()
        val entriesBefore = foregroundStarts
        press()
        if (case.start != null) {
            until("local playback never started") { inside.exo.playWhenReady }
            assertNull("the named start left the selected route active", link.state.value)
        } else {
            settle()
            assertSame("a non-start retired the selected route", before, link.state.value)
            assertFalse(inside.exo.playWhenReady)
            if (case == Case.SHUFFLE) {
                assertEquals(song, inside.player.queue.current()?.id)
                assertNotEquals(previousShuffle, inside.player.queue.shuffle)
            } else {
                assertEquals(case.cursor, inside.player.queue.cursor)
            }
            if (case == Case.NOTIFICATION_DISMISS) assertEquals(Player.STATE_IDLE, inside.exo.playbackState)
            if (case == Case.SEEK) assertEquals(6_000, inside.exo.currentPosition)
            if (case == Case.REPEAT) assertNotEquals(previousRepeat, inside.player.queue.repeat)
            if (case in setOf(Case.PROBE, Case.UNTRUSTED)) assertEquals(entriesBefore, foregroundStarts)
        }

        scheduler.runCurrent()
        assertEquals("a named entry used the final fallback", 0L, link.takeoverFallbacks.value)
        assertEquals(0, peerSends)
        if (case.start == null) {
            assertTrue(events.isEmpty())
        } else {
            assertEquals(read("""{"takeover":{"routing":3,"stale":false,"origin":${case.origin.ordinal},"input":${case.start.ordinal}}}"""), events.single())
            assertEquals(case.cursor, inside.player.queue.cursor)
        }
    }

    private fun press() {
        when (case) {
            Case.LEGACY_PLAY -> legacy("onPlay")
            Case.LEGACY_PAUSE -> legacy("onPause")
            Case.LEGACY_NEXT -> legacy("onSkipToNext")
            Case.MEDIA3_PLAY -> modern { it.play() }
            Case.MEDIA3_PAUSE -> modern { it.pause() }
            Case.MEDIA3_PREVIOUS -> modern { it.seekToPreviousMediaItem() }
            Case.SEEK -> legacy("onSeekTo", ClassParameter.from(Long::class.javaPrimitiveType, 6_000L))
            Case.SHUFFLE -> legacy("onCustomAction", ClassParameter.from(String::class.java, PlaybackService.SHUFFLE.customAction), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))
            Case.REPEAT -> legacy("onCustomAction", ClassParameter.from(String::class.java, PlaybackService.REPEAT.customAction), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))
            Case.NOTIFICATION_PLAY, Case.NOTIFICATION_PAUSE -> notification(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            Case.NOTIFICATION_DISMISS -> notification(KeyEvent.KEYCODE_MEDIA_STOP, dismiss = true)
            Case.KEY_PLAY -> headset(KeyEvent.KEYCODE_MEDIA_PLAY)
            Case.KEY_PAUSE -> headset(KeyEvent.KEYCODE_MEDIA_PAUSE)
            Case.KEY_TOGGLE -> headset(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            Case.KEY_NEXT -> headset(KeyEvent.KEYCODE_MEDIA_NEXT)
            Case.KEY_PREVIOUS -> headset(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            Case.HEADSET_HOOK -> headset(KeyEvent.KEYCODE_HEADSETHOOK)
            Case.SONG -> choose(CarNode.Track("selected", ListRef.Album("picked"), 0))
            Case.LIST -> choose(CarNode.Shuffle(ListRef.Album("picked")))
            Case.MEDIA3_LIST -> modern {
                val id = CarIds.format(CarNode.Shuffle(ListRef.Album("picked")))
                it.setMediaItem(MediaItem.Builder().setMediaId(id).build())
                it.prepare()
                it.play()
            }
            Case.SEARCH -> legacy("onPlayFromSearch", ClassParameter.from(String::class.java, ""), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))
            Case.RESUME, Case.PROBE -> {
                if (case == Case.RESUME) {
                    // Simulate a resumed session whose queue has been restored to the
                    // model but whose Media3 timeline has not yet been populated.
                    inside.exo.clearMediaItems()
                    settle()
                    legacy("onPlay")
                } else {
                    val probe = inside.callback.onPlaybackResumption(inside.session, testCaller(), false)
                    until("resume probe was not answered") { probe.isDone }
                    assertEquals("parked-1", probe.get().mediaItems.single().mediaId)
                }
            }
            Case.UNTRUSTED -> {
                allowMediaControl(false)
                val connecting = connect()
                until("controller was not answered") { connecting.isDone }
                val error = runCatching { connecting.get() }.exceptionOrNull() as? ExecutionException
                assertTrue("untrusted controller was accepted", error?.cause is SecurityException)
            }
        }
    }

    private fun choose(node: CarNode) =
        legacy("onPlayFromMediaId", ClassParameter.from(String::class.java, CarIds.format(node)), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))

    // Robolectric supplies the framework caller above. From the stub down these
    // calls run the same queues, permission checks and callbacks as a legacy car.
    private fun legacy(method: String, vararg args: ClassParameter<*>) {
        val implementation = ReflectionHelpers.getField<Any>(inside.session, "impl")
        val stub = ReflectionHelpers.getField<Any>(implementation, "sessionLegacyStub")
        ReflectionHelpers.callInstanceMethod<Any?>(stub, method, *args)
        settle()
    }

    private fun connect(): com.google.common.util.concurrent.ListenableFuture<MediaController> {
        val context = object : ContextWrapper(app) { override fun getPackageName() = HOST }
        ShadowBinder.setCallingUid(UID)
        try {
            return MediaController.Builder(context, inside.session.token).buildAsync().also { settle() }
        } finally {
            ShadowBinder.setCallingUid(Process.myUid())
        }
    }

    private fun modern(accept: (MediaController) -> Unit) {
        val connecting = connect()
        until("authorised controller did not connect") { connecting.isDone }
        val controller = connecting.get()
        try {
            accept(controller)
            settle()
            if (case.start != null) until("Media3 playback never started") { inside.exo.playWhenReady }
        } finally {
            controller.release()
        }
    }

    private fun notification(code: Int, dismiss: Boolean = false) {
        val intent = mediaKey(code, -1)
        intent.putExtra(MediaNotification.NOTIFICATION_DISMISSED_EVENT_KEY, dismiss)
        service.onStartCommand(intent, 0, 1)
        settle()
    }

    private fun headset(code: Int) {
        legacy("onMediaButtonEvent", ClassParameter.from(Intent::class.java, mediaKey(code, 5)))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(310))
        settle()
    }

    private fun mediaKey(code: Int, device: Int) = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
        Intent.EXTRA_KEY_EVENT, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, 0, device, 0),
    )

    private fun installHost() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = HOST
            applicationInfo = ApplicationInfo().apply {
                packageName = HOST
                uid = UID
            }
        })
        shadowOf(app.packageManager).setPackagesForUid(UID, HOST)
        allowMediaControl(true)
    }

    private fun allowMediaControl(allowed: Boolean) {
        android.provider.Settings.Secure.putString(
            app.contentResolver, "enabled_notification_listeners", if (allowed) "$HOST/.Listener" else "",
        )
    }

    private fun steered(): PhoneLink.Snapshot {
        val external = listOf(3, 0, 3, 0, 0, 3, 4, 0, 0, 0, 0, 0, 0, 0, 0)
        val route = listOf(listOf(1), external, external, external, external, emptyList(), emptyList(), emptyList(), emptyList(), listOf(5))
        link.ingress(read("""{
            "line":{"effects":[{"ready":{"line":$line,"ready":{"places":[{"place":"desk","device":2}]}}}]}
        }"""))
        val wire = read("""{
            "steering":"Desk", "route_handle":3, "route_target":2, "controls_remote":true, "selected_row":2,
            "selected":{"line":$line,"place":"desk","device":2},
            "routing":{"steering":true, "displayed_playing":true},
            "route_actions":$route, "stale_route_actions":$route
        }""")
        activeRoute = wire
        val snapshot = PhoneLink.Snapshot(wire, null)
        ReflectionHelpers.getField<MutableStateFlow<PhoneLink.Snapshot?>>(link, "shown").value = snapshot
        return snapshot
    }

    private fun testCaller(): MediaSession.ControllerInfo = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
        HOST, 4321, UID, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
    )

    private fun until(message: String, ready: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!ready() && System.nanoTime() < deadline) {
            settle()
            Thread.sleep(5)
        }
        assertTrue(
            message + "\n" + org.robolectric.shadows.ShadowLog.getLogs().filter {
                it.type >= android.util.Log.WARN && it.tag in setOf("MediaSessionLegacyStub", "MediaSessionImpl", "MediaSessionStub", "NexusPlayback")
            }.takeLast(8).joinToString("\n") { "${it.tag}: ${it.msg}" },
            ready(),
        )
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun read(text: String) = Json.parseToJsonElement(text).jsonObject
}
