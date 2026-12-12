package org.medianexus.music.ui.player

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeFalse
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
import org.robolectric.annotation.GraphicsMode

/**
 * P70 closing round, ruling 3: nothing moves while a press waits. Core's "Waiting for the
 * device…" takes one line, and the line keeps the room the words before it took: in Now
 * Playing, words on two lines stay two lines high under the cue, so the title, Pause and Next
 * keep their places; in the steer mini player (one line always), the title and Play keep theirs. At 360 dp,
 * font scale 1.0 and 1.3, on the real screens driven by a stand-in link (as PressesInARowTest).
 * (The one-host mini player's cue is HostScreensTest's.)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // (real text widths)
@Config(application = App::class, qualifiers = "w360dp-h640dp-xhdpi")
class WaitingCueLayoutTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val long = "Playback stalled on Den while the song was starting, so it is waiting for more of it"
    private val short = "Buffering…"
    private val cue = "Waiting for the device…"

    private class Paint {
        /** The words the player says, and whether they are core's waiting cue. */
        @Volatile var words = ""
        @Volatile var cue = false
        private val line = """{"account_generation":1,"line_generation":2}"""
        val reply: (JsonObject, Any) -> JsonObject = { _, _ ->
            val said = JsonPrimitive(words).toString()
            val shown = """{"playing": true, "waiting": $cue, "words": ${if (cue) said else "\"\""}}"""
            buildJsonObject {
                put("snapshot", Json.parseToJsonElement(if (oneHost) """{
                    "host": {"shown": {"there": {"device": 8}}, "host_name": "Den", "sound_words": $said, "cue": $cue},
                    "controls_remote": true,
                    "remote_preview": {"title": "Bridge Street", "artist": "Fable"},
                    "remote_summary": {"handle": 5, "playing": true}, "shown": $shown
                }""" else """{
                    "routing": {"steering": true}, "route_handle": 3, "route_target": 1,
                    "controls_remote": true, "steering": "Den", "selected_row": 1,
                    "selected": {"device": 8, "place": "den", "line": $line},
                    "remote_preview": {"title": "Bridge Street", "artist": "Fable"},
                    "remote_facts": {"words": $said},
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

    /** Compose lays out again when the window draws, and Robolectric never draws: measure and
     *  lay out here (as Compose's own test rule does) before reading where anything is. */
    private fun laidOut(view: View): View {
        when (view) {
            is ViewRootForTest -> view.measureAndLayoutForTest()
            is ViewGroup -> (0 until view.childCount).forEach { laidOut(view.getChildAt(it)) }
        }
        return view
    }

    private fun bounds(screen: ComponentActivity, label: String): Rect? = nodes(laidOut(screen.window.decorView)).firstOrNull {
        label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() ||
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label }
    }?.boundsInWindow

    private fun texts(screen: ComponentActivity) = nodes(laidOut(screen.window.decorView)).mapNotNull { node ->
        val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            ?: node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
        text?.let { "$it @${node.boundsInWindow}" }
    }.joinToString(" | ")

    /** Paints the words before the cue, then the cue, then the words again; the bounds of
     *  `marks` must not change. With `twoLines`, the words before are first checked to take
     *  more room than one line (something marked moves from where short words put it). */
    private fun nothingMoves(size: String, marks: List<String>, twoLines: Boolean, content: @Composable () -> Unit) {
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
            val screen = window.get()
            fun paintWords(words: String, isCue: Boolean) {
                paint.words = words
                paint.cue = isCue
                link.wake()
                until("$size: '$words' is painted") { frames(); bounds(screen, words) != null }
                frames()
            }
            link.wake()
            until("$size: the summary is painted") { link.state.value?.summaryHandle == 5L }
            screen.setContent {
                CompositionLocalProvider(LocalUi provides ui, LocalHostLink provides link) {
                    NexusTheme(THEMES[0], content = content)
                }
            }
            paintWords(short, false)
            val where = { marks.map { mark -> checkNotNull(bounds(screen, mark)) { "$size: $mark is on screen" } } }
            val withShort = where()
            paintWords(long, false)
            val before = where()
            if (twoLines) assertNotEquals("$size: the long words take two lines (else this test proves nothing): " +
                texts(screen), withShort, before)
            paintWords(cue, true)
            assertEquals("$size: ${marks.joinToString()} with the cue", before, where())
            paintWords(long, false)
            assertEquals("$size: ${marks.joinToString()} after the cue", before, where())
        } finally {
            window.pause().stop().destroy()
            frames()
            graphField.set(app.graph, original)
            scope.cancel()
        }
    }

    private fun nowPlaying(size: String) {
        val app = RuntimeEnvironment.getApplication()
        // (Portrait Now Playing keeps its controls at the foot, so a line more or less moves the
        // title and the cover above them: the title is measured as well as Pause and Next.)
        nothingMoves("Now Playing $size", listOf("Bridge Street", app.getString(R.string.pause), app.getString(R.string.next)), twoLines = true) {
            NowPlaying(onClose = {})
        }
    }

    private fun steerMiniPlayer(size: String) {
        assumeFalse("the one-host mini player's cue is HostScreensTest's", oneHost)
        val app = RuntimeEnvironment.getApplication()
        nothingMoves("steer mini player $size", listOf("Bridge Street", app.getString(R.string.pause)), twoLines = false) {
            MiniPlayer()
        }
    }

    @Test
    fun nowPlayingKeepsItsControlsInPlaceUnderTheCue() = nowPlaying("1.0")

    @Test
    @Config(fontScale = 1.3f)
    fun nowPlayingKeepsItsControlsInPlaceUnderTheCueWithLargeText() = nowPlaying("1.3")

    @Test
    fun theSteerMiniPlayerKeepsItsTitleAndPlayInPlaceUnderTheCue() = steerMiniPlayer("1.0")

    @Test
    @Config(fontScale = 1.3f)
    fun theSteerMiniPlayerKeepsItsTitleAndPlayInPlaceUnderTheCueWithLargeText() = steerMiniPlayer("1.3")
}
