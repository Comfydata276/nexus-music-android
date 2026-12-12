package org.medianexus.music.ui.player

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.R
import org.medianexus.music.graph
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.link.LocalHostLink
import org.medianexus.music.ui.link.oneHost
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * P64 second closing round, rule A, on the real screens: a finger held on a control while the
 * other device moves on still aims at the song painted when it went down. B is painted from
 * core's summary (handle 5); with the finger down on Next, the other device goes to C and the
 * phone repaints (handle 6); the finger comes up and the press quotes B's summary, so the bridge
 * refuses it in words instead of skipping C. In steer mode the press quotes the summary too, and
 * is never sent as a bare row.
 *
 * The touches are real pointer events on the composed view; the link is a stand-in turn that
 * paints what the test says and keeps every press sent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class FingerDownAimTest {
    @get:Rule val composeAwake = ComposeAwake()
    private class Paint {
        @Volatile var handle = 5
        @Volatile var title = "Bridge Street"
        val presses = LinkedBlockingQueue<JsonObject>()
        private val line = """{"account_generation":1,"line_generation":2}"""
        val reply: (JsonObject, Any) -> JsonObject = { input, _ ->
            val event = input["event"] as? JsonObject
            if (event != null && ("host_control" in event || "steer_control" in event)) presses.add(event)
            buildJsonObject {
                put("snapshot", Json.parseToJsonElement(if (oneHost) """{
                    "host": {"shown": {"there": {"device": 8}}, "host_name": "Den"},
                    "remote_preview": {"title": "$title", "artist": "Fable"},
                    "remote_summary": {"handle": $handle, "playing": true}
                }""" else """{
                    "routing": {"steering": true}, "route_handle": 3, "route_target": 1,
                    "controls_remote": true, "steering": "Den", "selected_row": 1,
                    "selected": {"device": 8, "place": "den", "line": $line},
                    "remote_preview": {"title": "$title", "artist": "Fable"},
                    "remote_summary": {"handle": $handle, "playing": true}
                }""").jsonObject)
            }
        }

        fun opened(scope: CoroutineScope): PhoneLink {
            val link = PhoneLink(scope, { true }, {}, { emptyMap() }, nativeTurn = reply, oneHost = oneHost)
            link.open(1, {}, {})
            link.ingress(Json.parseToJsonElement(
                """{"line":{"effects":[{"ready":{"line":$line,"ready":{"places":[{"device":8,"place":"den"}]}}}]},"link_ready":true,"link_pause_reader":false}""",
            ).jsonObject)
            return link
        }
    }

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun until(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!check()) {
            frames(20)
            if (System.nanoTime() > end) throw AssertionError(what)
            Thread.sleep(10)
        }
    }

    private fun nodes(view: View): List<SemanticsNode> {
        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        return when (view) {
            is ViewRootForTest -> all(view.semanticsOwner.unmergedRootSemanticsNode)
            is ViewGroup -> (0 until view.childCount).flatMap { nodes(view.getChildAt(it)) }
            else -> emptyList()
        }
    }

    private fun hasText(screen: ComponentActivity, text: String) = nodes(screen.window.decorView).any { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text in it.text }
    }

    /** Holds a finger on the control described as [label], runs [meanwhile], and lifts it. */
    private fun holdOn(screen: ComponentActivity, label: String, meanwhile: () -> Unit) {
        val node = nodes(screen.window.decorView).first {
            label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
        val centre = node.boundsInWindow.center
        val root = screen.window.decorView
        val down = SystemClock.uptimeMillis()
        root.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, centre.x, centre.y, 0))
        frames(50)
        meanwhile()
        root.dispatchTouchEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, centre.x, centre.y, 0))
        frames(50)
    }

    private fun aFingerHeldAcrossASongChange(label: Int, content: @Composable () -> Unit) {
        val app = RuntimeEnvironment.getApplication() as App
        val paint = Paint()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val graphField = app.graph.javaClass.getDeclaredField("phoneLink").apply { isAccessible = true }
        val original = graphField.get(app.graph)
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val link = paint.opened(scope)
            graphField.set(app.graph, link)
            val ui = Ui(app.graph, Navigator.fresh())
            ui.player.phoneLink = link
            link.wake()
            until("B is painted from the summary") { link.state.value?.summaryHandle == 5L }
            val screen = window.get()
            screen.setContent {
                CompositionLocalProvider(LocalUi provides ui, LocalHostLink provides link) {
                    NexusTheme(THEMES[0], content = content)
                }
            }
            until("B is on screen") { frames(); hasText(screen, "Bridge Street") }
            holdOn(screen, app.getString(label)) {
                // The other device goes to C and the phone repaints while the finger is down.
                paint.handle = 6
                paint.title = "Cedar Lane"
                link.wake()
                until("C is on screen") { frames(); hasText(screen, "Cedar Lane") }
            }
            val sent = checkNotNull(paint.presses.poll(5, TimeUnit.SECONDS)) { "the press reached the link" }
            val press = (sent["host_control"] ?: sent["steer_control"])!!.jsonObject
            assertEquals("the press carries the song painted when the finger went down", JsonPrimitive(5), press["summary"])
            assertEquals(null, paint.presses.poll(200, TimeUnit.MILLISECONDS))
        } finally {
            window.pause().stop().destroy()
            frames()
            graphField.set(app.graph, original)
            scope.cancel()
        }
    }

    @Test
    fun aNextHeldOnNowPlayingAcrossASongChangeCarriesTheSongItBeganOn() {
        assumeTrue(oneHost)
        aFingerHeldAcrossASongChange(R.string.next) { NowPlaying(onClose = {}) }
    }

    @Test
    fun aPlayPauseHeldOnTheMiniPlayerAcrossASongChangeCarriesTheSongItBeganOn() {
        aFingerHeldAcrossASongChange(R.string.pause) { if (oneHost) HostMiniPlayer() else MiniPlayer() }
    }
}
