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
import androidx.compose.ui.semantics.SemanticsActions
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
import org.junit.Assert.assertTrue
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
 * P70 (C50) items 3 and 4, on the real screens: presses in a row, and the explicit press. Pause
 * is tapped on the other device's song painted from core's summary (playing). While it waits,
 * the bridge's one decision draws it paused (`shown`: core's projection) and waiting. The Play
 * now on the face is pressable at once (before C50 the button was held while a press waited),
 * and it sends the Play the face offers, never a toggle decided from the summary's original
 * sample (which says playing, and would pause again).
 *
 * The touches are real pointer events on the composed view; the link is a stand-in turn that
 * paints what the test says and keeps every press sent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class PressesInARowTest {
    @get:Rule val composeAwake = ComposeAwake()
    private class Paint {
        @Volatile var shown = """{"playing": true, "waiting": false, "words": ""}"""
        val presses = LinkedBlockingQueue<JsonObject>()
        private val line = """{"account_generation":1,"line_generation":2}"""
        val reply: (JsonObject, Any) -> JsonObject = { input, _ ->
            val event = input["event"] as? JsonObject
            if (event != null && ("host_control" in event || "steer_control" in event)) presses.add(event)
            buildJsonObject {
                put("snapshot", Json.parseToJsonElement(if (oneHost) """{
                    "host": {"shown": {"there": {"device": 8}}, "host_name": "Den"}, "controls_remote": true,
                    "remote_preview": {"title": "Bridge Street", "artist": "Fable"},
                    "remote_summary": {"handle": 5, "playing": true}, "shown": $shown
                }""" else """{
                    "routing": {"steering": true}, "route_handle": 3, "route_target": 1,
                    "controls_remote": true, "steering": "Den", "selected_row": 1,
                    "selected": {"device": 8, "place": "den", "line": $line},
                    "remote_preview": {"title": "Bridge Street", "artist": "Fable"},
                    "remote_summary": {"handle": 5, "playing": true}, "shown": $shown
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

    private fun labelled(screen: ComponentActivity, label: String) = nodes(screen.window.decorView).firstOrNull {
        label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }

    private fun tap(screen: ComponentActivity, label: String) {
        val centre = checkNotNull(labelled(screen, label)) { "$label is on screen" }.boundsInWindow.center
        val root = screen.window.decorView
        val down = SystemClock.uptimeMillis()
        root.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, centre.x, centre.y, 0))
        frames(50)
        root.dispatchTouchEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, centre.x, centre.y, 0))
        frames(50)
    }

    private fun pauseThenPlayWhileThePauseWaits(content: @Composable () -> Unit) {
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
            until("the summary is painted") { link.state.value?.summaryHandle == 5L }
            val screen = window.get()
            screen.setContent {
                CompositionLocalProvider(LocalUi provides ui, LocalHostLink provides link) {
                    NexusTheme(THEMES[0], content = content)
                }
            }
            val pause = app.getString(R.string.pause)
            val play = app.getString(R.string.play)
            until("Pause is on the face") { frames(); labelled(screen, pause) != null }
            tap(screen, pause)
            val first = checkNotNull(paint.presses.poll(5, TimeUnit.SECONDS)) { "the Pause reached the link" }
            // While the Pause waits: core's projection draws the face paused, and the press waits.
            paint.shown = """{"playing": false, "waiting": true, "words": ""}"""
            link.wake()
            until("Play is on the face") { frames(); labelled(screen, play) != null }
            assertTrue("Play is pressable while the Pause waits",
                labelled(screen, play)!!.config.contains(SemanticsActions.OnClick) &&
                    labelled(screen, play)!!.config.getOrNull(SemanticsProperties.Disabled) == null)
            tap(screen, play)
            val second = checkNotNull(paint.presses.poll(5, TimeUnit.SECONDS)) { "the Play reached the link while the Pause waits" }
            val transport = { sent: JsonObject -> (sent["host_control"] ?: sent["steer_control"])!!.jsonObject["action"]!!.jsonObject["transport"] }
            assertEquals(buildJsonObject { put("play", false) }, transport(first))
            assertEquals("the Play the face offers", buildJsonObject { put("play", true) }, transport(second))
        } finally {
            window.pause().stop().destroy()
            frames()
            graphField.set(app.graph, original)
            scope.cancel()
        }
    }

    @Test
    fun theMiniPlayersPlayIsPressableWhileItsPauseWaitsAndSendsPlay() {
        pauseThenPlayWhileThePauseWaits { if (oneHost) HostMiniPlayer() else MiniPlayer() }
    }

    @Test
    fun nowPlayingsPlayIsPressableWhileItsPauseWaitsAndSendsPlay() {
        assumeTrue(oneHost)
        pauseThenPlayWhileThePauseWaits { NowPlaying(onClose = {}) }
    }
}
