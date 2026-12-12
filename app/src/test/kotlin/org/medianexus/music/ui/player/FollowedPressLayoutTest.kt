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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
 * P74 (acceptance walk X17, fault 1): a Pause or a Play pressed on the player the phone follows
 * (one-host) or steers moves nothing on Now Playing. While it waits, with core's cue, once the
 * player has carried it out (core's summary of that song ahead of the Full that follows) and once
 * that Full is here, the title, the artist, the album line, "Playing from" and its list, the seek
 * bar and both times, previous, next, shuffle, repeat and like all keep their places, are all
 * there, and none is switched off. Only the play button and the words line may change.
 *
 * P74 R9: in the window between a press carried out and the player's next Full (core's summary
 * painted over the Full, which core still holds as out of date), the seek bar, shuffle, repeat
 * and the queue's rows keep their place and look but take no press: core would refuse a press on
 * that view ("That control was for an older player view…"), so none can be made there.
 * Previous, Play/Pause, Next and like (core does not refuse it) stay pressable. Once the Full is
 * in, everything takes a press.
 *
 * The states are the bridge's own, not written by hand: `link_steer_tests.rs`
 * (`a_pause_or_play_on_the_followed_player_keeps_its_full_painted`) drives the real bridge through
 * the press and checks that the file read here is what it gives today.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // (real text widths)
@Config(application = App::class, qualifiers = "w360dp-h640dp-xhdpi")
class FollowedPressLayoutTest {
    @get:Rule val composeAwake = ComposeAwake()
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
        out += "seek: ${seek.map(::where)}"
        for (label in listOf(R.string.previous, R.string.next, R.string.shuffle, R.string.repeat, R.string.add_to_liked).map(app::getString)) {
            val found = all.filter { it.label() == label }
            out += "$label: ${found.map { "${where(it)} on=${it.config.getOrNull(SemanticsProperties.Disabled) == null}" }}"
        }
        return out
    }

    /** Which marks take a press now: the seek bar's progress action, each button's click. */
    private fun presses(screen: ComponentActivity): Map<String, Boolean> {
        val app = RuntimeEnvironment.getApplication()
        val all = nodes(laidOut(screen.window.decorView))
        val out = linkedMapOf<String, Boolean>()
        out["seek"] = all.filter { it.label() == app.getString(R.string.seek) }.any { it.config.getOrNull(SemanticsActions.SetProgress) != null }
        for (label in listOf(R.string.previous, R.string.next, R.string.shuffle, R.string.repeat).map(app::getString)) {
            out[label] = all.filter { it.label() == label }.any { it.config.getOrNull(SemanticsActions.OnClick) != null }
        }
        // (Like, by either of its names: liked or not.)
        val like = listOf(R.string.add_to_liked, R.string.remove_from_liked).map(app::getString)
        out["like"] = all.filter { it.label() in like }.any { it.config.getOrNull(SemanticsActions.OnClick) != null }
        val play = listOf(R.string.play, R.string.pause).map(app::getString)
        out["play"] = all.filter { it.label() in play }.any { it.config.getOrNull(SemanticsActions.OnClick) != null }
        return out
    }

    /** The window (R9): core holds the painted Full as out of date, and the bridge keeps its lines. */
    private fun inWindow(state: State): Boolean {
        val remote = state.snapshot["remote"] as? JsonObject ?: return false
        val view = remote["view"] as? JsonObject ?: return false
        return view["stale"]?.jsonPrimitive?.content == "true" && remote["lines_current"]?.jsonPrimitive?.content == "true"
    }

    private fun pressRule(state: State, now: Map<String, Boolean>, size: String) {
        val app = RuntimeEnvironment.getApplication()
        // (Like is not held: core does not refuse it in the window, so it takes a press there.)
        val held = setOf("seek", app.getString(R.string.shuffle), app.getString(R.string.repeat))
        for ((mark, takes) in now) {
            val wanted = !(inWindow(state) && mark in held)
            assertEquals("$size, ${state.name}: $mark takes a press", wanted, takes)
        }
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
            assertTrue("$size: the states include the window (R9)", states.any(::inWindow))
            pressRule(states.first(), presses(screen), size)
            for (state in states.drop(1)) {
                show(state)
                assertEquals("$size, ${state.name}", before.joinToString("\n"), marks(screen).joinToString("\n"))
                pressRule(state, presses(screen), size)
            }
        } finally {
            window.pause().stop().destroy()
            frames()
            graphField.set(app.graph, original)
            scope.cancel()
        }
    }

    /** P74 R10: where each control is, by its label (the title and album change on Next). */
    private fun places(screen: ComponentActivity): List<String> {
        val app = RuntimeEnvironment.getApplication()
        val all = nodes(laidOut(screen.window.decorView))
        val out = mutableListOf<String>()
        out += "seek: ${all.filter { it.label() == app.getString(R.string.seek) }.map { it.boundsInWindow }}"
        for (label in listOf(R.string.previous, R.string.next, R.string.shuffle, R.string.repeat).map(app::getString)) {
            out += "$label: ${all.filter { it.label() == label }.map { "${it.boundsInWindow} on=${it.config.getOrNull(SemanticsProperties.Disabled) == null}" }}"
        }
        val like = listOf(R.string.add_to_liked, R.string.remove_from_liked).map(app::getString)
        out += "like: ${all.filter { it.label() in like }.map { "${it.boundsInWindow} on=${it.config.getOrNull(SemanticsProperties.Disabled) == null}" }}"
        return out
    }

    private fun nextMovesNothing(size: String) {
        val app = RuntimeEnvironment.getApplication() as App
        val paint = Paint()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val graphField = app.graph.javaClass.getDeclaredField("phoneLink").apply { isAccessible = true }
        val original = graphField.get(app.graph)
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val text = checkNotNull(javaClass.getResource("/link/p74-followed-next.json")).readText()
            val states = (Json.parseToJsonElement(text).jsonObject.getValue(if (oneHost) "one_host" else "steer") as JsonArray).map {
                State(it.jsonObject.getValue("state").jsonPrimitive.content, it.jsonObject.getValue("snapshot").jsonObject)
            }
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
            val before = places(screen)
            assertTrue("$size: everything is on screen to begin with: $before", before.none { it.endsWith("[]") })
            val texts = { nodes(laidOut(screen.window.decorView)).mapNotNull { it.text() } }
            val held = states.filter { it.name.contains("held back") }
            assertTrue("$size: the states include B's Full held back", held.isNotEmpty())
            for (state in states.drop(1)) {
                show(state)
                assertEquals("$size, ${state.name}: nothing moves or vanishes", before.joinToString("\n"), places(screen).joinToString("\n"))
                val takes = presses(screen)
                if (state in held) {
                    assertTrue("$size, ${state.name}: B's title: ${texts()}", "Harbour Road" in texts())
                    assertTrue("$size, ${state.name}: the bar at 0:00: ${texts()}", "0:00" in texts())
                    // ("Long Hours" stays once, in "Playing from" at the top; the album line under the
                    // title is blank in its place until B's Full says B's album.)
                    assertEquals("$size, ${state.name}: A's album line is not drawn for B: ${texts()}", 1, texts().count { it == "Long Hours" })
                    for (mark in listOf("seek", app.getString(R.string.shuffle), app.getString(R.string.repeat))) {
                        assertFalse("$size, ${state.name}: $mark takes no press", takes.getValue(mark))
                    }
                    // (P79-2, X18 B4: and the heart, for the song shown: LikeTargetTest.)
                    for (mark in listOf("play", app.getString(R.string.previous), app.getString(R.string.next), "like")) {
                        assertTrue("$size, ${state.name}: $mark takes a press", takes.getValue(mark))
                    }
                }
            }
            val last = presses(screen)
            assertTrue("$size: B's Full in, everything takes a press: $last", last.values.all { it })
        } finally {
            window.pause().stop().destroy()
            frames()
            graphField.set(app.graph, original)
            scope.cancel()
        }
    }

    /** P74 second closing round (S-A): a seek pressed here on the followed player, and what may
     *  happen inside its hold, as the bridge gives them (`p74-followed-seek.json`, written and
     *  checked by `a_seek_on_the_followed_player_shows_the_bridges_hold_on_every_path`): Now
     *  Playing's time is the bridge's in every state, never the place from before the seek (the
     *  stray frame), and a refused seek is never shown where it was let go. Third closing round
     *  (T2): one host, in the window while a seek let go here still holds, the bar takes a newer
     *  seek (the bridge keeps it until the player's Full, then sends it); R9 keeps the bar from
     *  every other window (`nothingMoves`). */
    @Test
    fun aSeekOnTheFollowedPlayerShowsTheBridgesBarOnNowPlaying() {
        val app = RuntimeEnvironment.getApplication() as App
        val paint = Paint()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val graphField = app.graph.javaClass.getDeclaredField("phoneLink").apply { isAccessible = true }
        val original = graphField.get(app.graph)
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-seek.json")).readText()
        val cases = Json.parseToJsonElement(text).jsonObject.getValue(if (oneHost) "one_host" else "steer").jsonObject
        val link = paint.opened(scope)
        graphField.set(app.graph, link)
        var waits = 0
        try {
            for ((case, states) in cases) {
                val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
                val ui = Ui(app.graph, Navigator.fresh())
                ui.player.phoneLink = link
                var shown = false
                for (state in (states as JsonArray).map { it.jsonObject }) {
                    val name = "$case, ${state.getValue("state").jsonPrimitive.content}"
                    val snapshot = state.getValue("snapshot").jsonObject
                    paint.snapshot = snapshot
                    link.wake()
                    until("$name: given to the screens") { link.state.value?.wire == snapshot }
                    if (!shown) {
                        window.get().setContent {
                            CompositionLocalProvider(LocalUi provides ui, LocalHostLink provides link) {
                                NexusTheme(THEMES[0]) { NowPlaying(onClose = {}) }
                            }
                        }
                        shown = true
                    }
                    frames()
                    val texts = nodes(laidOut(window.get().window.decorView)).mapNotNull { it.text() }
                    val expect = state.getValue("expect")
                    when {
                        expect is kotlinx.serialization.json.JsonPrimitive && expect.content == "new_song" ->
                            assertTrue("$name: the new song at 0:00: $texts", "0:00" in texts)
                        expect is kotlinx.serialization.json.JsonPrimitive && expect.content == "not_held" ->
                            assertFalse("$name: a refused seek is not shown where it was let go: $texts", "3:00" in texts)
                        else -> {
                            val at = expect.jsonObject.getValue("at_ms").jsonPrimitive.content.toLong()
                            val time = "${at / 60_000}:${"%02d".format(at / 1000 % 60)}"
                            assertTrue("$name: the time is the bridge's, $time: $texts", time in texts)
                        }
                    }
                    val remote = snapshot["remote"] as? JsonObject
                    if (remote?.get("seek_waits")?.jsonPrimitive?.content == "true" && remote["lines_current"]?.jsonPrimitive?.content == "true") {
                        waits++
                        assertEquals("$name: in the window with a seek here holding, the bar takes a newer seek (T2)",
                            true, presses(window.get())["seek"])
                    }
                }
                window.pause().stop().destroy()
                frames()
            }
            if (oneHost) assertTrue("the states include the window with a seek here holding: $waits", waits >= 4)
        } finally {
            graphField.set(app.graph, original)
            scope.cancel()
        }
    }

    @Test
    fun aNextWithASlowFullMovesNothingOnNowPlaying() = nextMovesNothing("1.0")

    @Test
    @Config(fontScale = 1.3f)
    fun aNextWithASlowFullMovesNothingOnNowPlayingWithLargeText() = nextMovesNothing("1.3")

    @Test
    fun aPauseThenPlayOnTheFollowedPlayerMovesNothingOnNowPlaying() = nothingMoves("1.0")

    @Test
    @Config(fontScale = 1.3f)
    fun aPauseThenPlayOnTheFollowedPlayerMovesNothingOnNowPlayingWithLargeText() = nothingMoves("1.3")
}
