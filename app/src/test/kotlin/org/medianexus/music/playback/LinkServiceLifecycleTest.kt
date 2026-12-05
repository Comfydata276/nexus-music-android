package org.medianexus.music.playback

import android.os.Looper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.BuildConfig
import org.medianexus.music.DatabasesClosed
import org.medianexus.music.graph
import org.medianexus.music.nexus.LinkRouting.Action
import org.medianexus.music.nexus.LinkRouting.Input
import org.medianexus.music.nexus.LinkRouting.Origin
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
class LinkServiceLifecycleTest {
    @get:org.junit.Rule val databasesClosed = DatabasesClosed()
    private val app = RuntimeEnvironment.getApplication()
    private val originalLink = app.graph.phoneLink
    private var service: PlaybackService? = null

    @Before
    fun readSignIn() {
        runBlocking { app.graph.session.restored() }
        app.graph.settings.update { it.copy(linkMyDevices = true) }
    }

    @After
    fun stop() {
        destroy()
        ReflectionHelpers.setField(app.graph, "phoneLink", originalLink)
        app.graph.settings.update { it.copy(linkMyDevices = false) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun theReplacementServiceUsesTheKeptRouteForAppAndNotificationControls() = runTest {
        val events = mutableListOf<JsonElement>()
        val link = following(events)
        start()
        runCurrent()
        destroy()
        runCurrent()
        val replacement = start()
        runCurrent()

        val route = checkNotNull(replacement.linkRouting)
        assertTrue(route.steering)
        assertEquals(4L, route.target)
        assertEquals(Action.REMOTE, route.decide(Origin.APP, Input.PLAY).action)
        val notificationPlay = route.decide(Origin.NOTIFICATION, Input.PLAY)
        assertEquals(if (BuildConfig.NEXUS_ONE_HOST) Action.EXISTING else Action.TAKE_OVER, notificationPlay.action)
        assertEquals(Action.EXISTING, route.decide(Origin.NOTIFICATION, Input.PAUSE).action)

        if (BuildConfig.NEXUS_ONE_HOST) {
            assertNotNull(link.state.value)
        } else {
            assertTrue(replacement.detachLocalSteering(notificationPlay))
            assertNull(link.state.value)
            runCurrent()
            assertEquals(
                json("""{"takeover":{"routing":3,"stale":false,"origin":1,"input":0}}"""),
                events.last(),
            )
        }
    }

    @Test
    fun swipingAwayReleasesTheSteeredDevice() = runTest {
        assumeFalse(BuildConfig.NEXUS_ONE_HOST)
        val events = mutableListOf<JsonElement>()
        val link = following(events)
        val closing = start()
        runCurrent()
        assertNotNull(closing.linkRouting)

        closing.onTaskRemoved(null)
        assertTrue(shadowOf(closing).isStoppedBySelf)
        destroy()
        runCurrent()
        assertNull(link.state.value?.steering)
        assertEquals(1, events.count { it == JsonPrimitive("leave") })
    }

    private fun start() = Robolectric.buildService(PlaybackService::class.java).create().get()
        .also { service = it }

    private fun destroy() {
        service?.onDestroy()
        service = null
    }

    private fun TestScope.following(events: MutableList<JsonElement>): PhoneLink {
        val oneHost = BuildConfig.NEXUS_ONE_HOST
        // The native adapter's App and Notification rows for a current following route.
        val notification = if (oneHost) "[0,0]" else "[3,0]"
        val remote = json(
            """{"effects":[],"snapshot":{"steering":"Den","routing":{"steering":true},
                "route_handle":3,"route_target":4,"route_actions":[[1,1],$notification],"controls_remote":true}}""",
        )
        val local = json("""{"effects":[],"snapshot":{}}""")
        var selected = true
        val link = PhoneLink(
            backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler), oneHost = oneHost,
            nativeTurn = { input, _ ->
                val event = input.getValue("event")
                if (event != JsonPrimitive("ingress")) events += event
                if (!oneHost && (event == JsonPrimitive("leave") || (event as? JsonObject)?.containsKey("takeover") == true)) {
                    selected = false
                }
                if (selected) remote else local
            },
        )
        ReflectionHelpers.setField(app.graph, "phoneLink", link)
        link.open(1, {}, {})
        link.ingress(json(
            """{"line":{"effects":[{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}]},"link_ready":true}""",
        ))
        runCurrent()
        return link
    }

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
}
