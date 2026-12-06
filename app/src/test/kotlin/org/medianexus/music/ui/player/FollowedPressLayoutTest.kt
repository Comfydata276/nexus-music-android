package org.medianexus.music.ui.player

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.R
import org.medianexus.music.graph
import org.medianexus.music.nexus.PhoneLink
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
 * P74 (acceptance walk X17, fault 1): a Pause or a Play pressed on the player the phone follows
 * (one-host) or steers moves nothing on Now Playing. While it waits, with core's cue, once the
 * player has carried it out (core's summary of that song ahead of the Full that follows) and once
 * that Full is here, the title, the artist, the album line, "Playing from" and its list, the seek
 * bar and both times, previous, next, shuffle, repeat and like all keep their places, are all
 * there, and none is switched off. Only the play button and the words line may change.
 *
 * The states are the bridge's own, not written by hand: `link_steer_tests.rs`
 * (`a_pause_or_play_on_the_followed_player_keeps_its_full_painted`) drives the real bridge through
 * the press and checks that the file read here is what it gives today.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // (real text widths)
@Config(application = App::class, qualifiers = "w360dp-h640dp-xhdpi")
class FollowedPressLayoutTest {
    private class State(val name: String, val snapshot: JsonObject)

    private fun states(): List<State> {
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-pause-play.json")).readText()
        val modes = Json.parseToJsonElement(text).jsonObject
        return (modes.getValue(if (oneHost) "one_host" else "steer") as JsonArray).map {
            val state = it.jsonObject
            State(state.getValue("state").jsonPrimitive.content, state.getValue("snapshot").jsonObject)
        }
    }

    private class Paint {
        @Volatile var snapshot = JsonObject(emptyMap())
        // The bridge's line and Den's place, as the states name them.
        private val line = """{"account_generation":1,"line_generation":1}"""
        val reply: (JsonObject, Any) -> JsonObject = { _, _ -> buildJsonObject { put("snapshot", snapshot) } }

        fun opened(scope: CoroutineScope): PhoneLink {
            val link = PhoneLink(scope, { true }, {}, { emptyMap() }, nativeTurn = reply, oneHost = oneHost)
            link.open(1, {}, {})
            link.ingress(Json.parseToJsonElement(
                """{"line":{"effects":[{"ready":{"line":$line,"ready":{"places":[{"device":2,"place":"02020202020202020202020202020202"}]}}}]},"link_ready":true,"link_pause_reader":false}""",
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

    /** Robolectric never draws: measure and lay out here before reading where anything is. */
    private fun laidOut(view: View): View {
        when (view) {
            is ViewRootForTest -> view.measureAndLayoutForTest()
            is ViewGroup -> (0 until view.childCount).forEach { laidOut(view.getChildAt(it)) }
        }
        return view
    }

    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
    private fun SemanticsNode.label() = config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()

    /** Where each mark is, and whether it can be used: one line per mark (every place a text is). */
    private fun marks(screen: ComponentActivity): List<String> {
        val app = RuntimeEnvironment.getApplication()
        val all = nodes(laidOut(screen.window.decorView))
        fun where(node: SemanticsNode): Rect = node.boundsInWindow
        val out = mutableListOf<String>()
        for (text in listOf("North Arcade", "Fable", "Long Hours", app.getString(R.string.playing_from), "10:00")) {
            val found = all.filter { it.text() == text }
            out += "$text: ${found.map(::where)}"
        }
        // The clock left of the seek bar: where it is (its figures run on while Den plays).
        out += "clock: ${all.filter { it.text()?.matches(Regex("\\d+:\\d\\d")) == true && it.text() != "10:00" }.map(::where)}"
        val seek = all.filter { it.label() == app.getString(R.string.seek) }
        out += "seek: ${seek.map { "${where(it)} usable=${it.config.getOrNull(SemanticsActions.SetProgress) != null}" }}"
        for (label in listOf(R.string.previous, R.string.next, R.string.shuffle, R.string.repeat, R.string.add_to_liked).map(app::getString)) {
            val found = all.filter { it.label() == label }
            out += "$label: ${found.map { "${where(it)} on=${it.config.getOrNull(SemanticsProperties.Disabled) == null}" }}"
        }
        return out
    }

    private fun nothingMoves(size: String) {
        val app = RuntimeEnvironment.getApplication() as App
        val paint = Paint()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val graphField = app.graph.javaClass.getDeclaredField("phoneLink").apply { isAccessible = true }
        val original = graphField.get(app.graph)
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val states = states()
            assertTrue("$size: the states include the press carried out before its Full",
                states.any { it.name.contains("before its Full") && it.snapshot["remote_summary"] is JsonObject })
            val link = paint.opened(scope)
            graphField.set(app.graph, link)
            val ui = Ui(app.graph, Navigator.fresh())
            ui.player.phoneLink = link
            val screen = window.get()
            fun show(state: State) {
                paint.snapshot = state.snapshot
                link.wake()
                until("$size, ${state.name}: given to the screens") { link.state.value?.wire == state.snapshot }
                frames()
                frames()
            }
            show(states.first())
            screen.setContent {
                CompositionLocalProvider(LocalUi provides ui, LocalHostLink provides link) {
                    NexusTheme(THEMES[0]) { NowPlaying(onClose = {}) }
                }
            }
            frames()
            val before = marks(screen)
            assertTrue("$size: everything is on screen to begin with: $before",
                before.none { it.endsWith("[]") } && before.first { it.startsWith("Long Hours") }.count { it == '(' } >= 2)
            for (state in states.drop(1)) {
                show(state)
                assertEquals("$size, ${state.name}", before.joinToString("\n"), marks(screen).joinToString("\n"))
            }
        } finally {
            window.pause().stop().destroy()
            frames()
            graphField.set(app.graph, original)
            scope.cancel()
        }
    }

    @Test
    fun aPauseThenPlayOnTheFollowedPlayerMovesNothingOnNowPlaying() = nothingMoves("1.0")

    @Test
    @Config(fontScale = 1.3f)
    fun aPauseThenPlayOnTheFollowedPlayerMovesNothingOnNowPlayingWithLargeText() = nothingMoves("1.3")
}
