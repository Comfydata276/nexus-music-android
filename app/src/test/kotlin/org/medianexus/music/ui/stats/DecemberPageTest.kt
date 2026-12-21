package org.medianexus.music.ui.stats

import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.width
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.downloads.RowMark
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.stats.DecemberFixtures.LONG_TITLE
import org.medianexus.music.ui.stats.DecemberFixtures.WHEN
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.medianexus.music.ui.theme.Theme
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

/** PHONE-7D-CONTENT: the December page at 360 dp and 640 dp landscape at 1.0, 1.3 and 2.0x
 *  text, what TalkBack hears, and where the keyboard goes. The page is reached by no route yet. */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DecemberPageTest {
    @get:Rule val composeAwake = ComposeAwake()

    private val app = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<ActivityController<ComponentActivity>>()
    private val runs = mutableListOf<String>()
    private val menus = mutableListOf<String>()
    /** Glass Lantern (s1) and Ambient are in the library; Hour Two (s3) is too, but offline and
     *  not on the phone, with no menu given; the artist and Night Drive are not in it. */
    private val targets = DecemberTargets { target ->
        when (target.id) {
            "s1" -> DecemberRowAction("", menu = { menus += "s1" }, song = Song(id = "s1", title = "Glass Lantern")) { runs += "s1" }
            "s3" -> DecemberRowAction("", song = Song(id = "s3", title = "Hour Two"), state = DecemberSongState(mark = RowMark(unavailable = true))) { runs += "s3" }
            "Ambient" -> DecemberRowAction("") { runs += "Ambient" }
            else -> null
        }
    }
    /** The shared TrackRow's row node for a song: heard as its title, detail and count. */
    private fun songRow(nodes: List<SemanticsNode>, title: String) =
        nodes.firstOrNull { words(it).startsWith(title) && it.config.getOrNull(SemanticsProperties.ContentDescription) == null }
    private fun actions(node: SemanticsNode) = node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

    // Give the refresh spinner one vsync at a time, as in DecemberRouteTest. Automatic
    // vsync advances the shadow clock again on every frame, so idleFor never returns
    // to the test that must switch refreshing off.
    @Before fun pauseChoreographer() = ShadowChoreographer.setPaused(true)

    @After fun stop() {
        try {
            for (controller in controllers) runCatching { controller.pause().stop().destroy() }
            RuntimeEnvironment.setFontScale(1f)
            RuntimeEnvironment.setQualifiers("w360dp-h640dp-mdpi")
        } finally {
            ShadowChoreographer.setPaused(false)
        }
    }

    private fun frames(millis: Long = 300) {
        val looper = shadowOf(Looper.getMainLooper())
        val end = SystemClock.uptimeMillis() + millis
        val step = ((ShadowChoreographer.getFrameDelay().toNanos() + 999_999L) / 1_000_000L).coerceAtLeast(1L)
        looper.idle()
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (now >= end) break
            looper.idleFor(minOf(step, end - now), TimeUnit.MILLISECONDS)
        }
    }

    private fun composeRoot(view: View): ViewRootForTest? = when (view) {
        is ViewRootForTest -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }
    private fun settle(activity: ComponentActivity) {
        frames()
        composeRoot(activity.window.decorView)?.measureAndLayoutForTest()
        frames(100)
    }
    private fun owner(activity: ComponentActivity): SemanticsOwner = checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner
    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun merged(activity: ComponentActivity) = nodes(owner(activity).rootSemanticsNode)
    private fun unmerged(activity: ComponentActivity) = nodes(owner(activity).unmergedRootSemanticsNode)
    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
    private fun said(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ").ifEmpty { words(node) }
    private fun layout(node: SemanticsNode): TextLayoutResult = mutableListOf<TextLayoutResult>().also { results ->
        checkNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)) { "no text layout on '${words(node)}'" }.action?.invoke(results)
    }.single()
    private fun whole(tag: String, node: SemanticsNode) {
        val text = layout(node)
        for (line in 0 until text.lineCount) assertTrue("$tag: '${words(node)}' line $line cut across", text.getLineRight(line) - text.getLineLeft(line) <= text.size.width + 0.5f)
        assertFalse("$tag: '${words(node)}' cut below", text.didOverflowHeight)
        for (line in 0 until text.lineCount) assertFalse("$tag: '${words(node)}' line $line shortened", text.isLineEllipsized(line))
    }

    private fun show(
        widthDp: Int,
        heightDp: Int,
        scale: Float,
        view: MutableState<DecemberView>,
        announced: MutableList<String> = mutableListOf(),
        refreshing: MutableState<Boolean> = mutableStateOf(false),
        onRefresh: () -> Unit = {},
        focus: (FocusManager) -> Unit = {},
        keyboard: Boolean = false,
    ): ComponentActivity {
        val keys = object : InputModeManager { override val inputMode get() = if (keyboard) InputMode.Keyboard else InputMode.Touch; override fun requestInputMode(inputMode: InputMode) = true }
        RuntimeEnvironment.setQualifiers("w${widthDp}dp-h${heightDp}dp-mdpi")
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        val ui = Ui(app.graph, Navigator.fresh())
        controller.get().setContent {
            CompositionLocalProvider(LocalUi provides ui, LocalInputModeManager provides keys) {
                NexusTheme(THEMES[0]) {
                    val manager = LocalFocusManager.current
                    SideEffect { focus(manager) }
                    Box(Modifier.fillMaxSize().background(Theme.colors.base)) {
                        DecemberPage(view.value, refreshing.value, onRefresh, {}, targets, announce = { announced += it })
                    }
                }
            }
        }
        settle(controller.get())
        return controller.get()
    }

    /** Plan's first layout test. 640 dp cases are landscape widths; the window is tall (4000 dp) so every
     *  block is laid out and measured (what is checked is cutting, wrapping and alignment). */
    @Test fun decemberTimeAndFiguresSurviveSmallWidthAnd2xText() {
        val view = DecemberFixtures.several(LONG_TITLE)
        val overview = view.blocks[0] as DecemberView.Block.Overview
        data class Case(val widthDp: Int, val scale: Float, val columns: Int)
        for (case in listOf(Case(360, 1.0f, 2), Case(360, 1.3f, 2), Case(360, 2.0f, 1), Case(640, 1.0f, 3), Case(640, 1.3f, 3), Case(640, 2.0f, 1))) {
            val tag = "${case.widthDp}dp@${case.scale}x"
            val activity = show(case.widthDp, 4000, case.scale, mutableStateOf(view))
            val texts = unmerged(activity)
            val widthPx = case.widthDp * activity.resources.displayMetrics.density

            val title = texts.firstOrNull { words(it).startsWith("Glass Lantern Glass Lantern") }
            assertNotNull("$tag: the first song's title is drawn", title)
            assertTrue("$tag: title at most two lines", layout(title!!).lineCount <= 2)
            assertTrue("$tag: title shortened with an ellipsis", words(title).endsWith("\u2026") && words(title).length < LONG_TITLE.length)
            val time = texts.single { words(it) == WHEN }
            whole(tag, time)
            assertTrue("$tag: the time inside the width", time.boundsInRoot.right <= widthPx + 0.5f)

            val tiles = merged(activity).filter { node -> overview.figures.any { said(node) == it.spoken } }
            assertEquals("$tag: one tile per figure", overview.figures.size, tiles.size)
            assertEquals("$tag: columns", case.columns, tiles.map { it.boundsInRoot.left.roundToInt() }.distinct().size)
            for (line in tiles.groupBy { it.boundsInRoot.top.roundToInt() }.values) {
                val widths = line.map { it.boundsInRoot.width }
                assertTrue("$tag: tiles in a line are equal: $widths", widths.max() - widths.min() <= 1f)
            }
            whole(tag, texts.single { words(it) == "1,234,567" })

            fun name(text: String) = texts.first { words(it) == text }
            val (live, inert, genre) = listOf(name("Glass Lantern"), name("Night Drive"), name("Ambient"))
            assertEquals("$tag: rows with and without a cover line up", live.boundsInRoot.left, inert.boundsInRoot.left, 0.5f)
            assertTrue("$tag: Genres keep no cover slot", genre.boundsInRoot.left < live.boundsInRoot.left - 30f)
            val count = texts.single { words(it) == "6 plays" }
            whole(tag, count)
            if (case.scale == 1.0f) assertTrue("$tag: count beside the name", count.boundsInRoot.left >= genre.boundsInRoot.right && count.boundsInRoot.top < genre.boundsInRoot.bottom)
            if (case.scale == 2.0f) assertTrue("$tag: count below the name", count.boundsInRoot.top >= genre.boundsInRoot.bottom - 0.5f)
            val note = texts.single { words(it) == "3 plays" }
            whole(tag, note)
            assertTrue("$tag: a song's count is TrackRow's note, under its title", note.boundsInRoot.top >= live.boundsInRoot.bottom - 0.5f)

            val songs = view.blocks[1] as DecemberView.Block.Ranked
            val rows = merged(activity)
            val playable = songRow(rows, "Glass Lantern")
            assertNotNull("$tag: a song in the library is the shared TrackRow", playable)
            assertEquals("$tag: heard as on Your stats, no number", "Glass Lantern Juniper Static 3 plays", words(playable!!))
            val plain = rows.single { said(it) == songs.rows[1].spoken }
            // A song row is heard and chosen as a Your stats song row (TrackRow.kt:130-134): "Play", no role.
            assertEquals("$tag: a song in the library says Play", "Play", playable.config.getOrNull(SemanticsActions.OnClick)?.label)
            assertNull("$tag: as on Your stats, no button role", playable.config.getOrNull(SemanticsProperties.Role))
            assertNotNull("$tag: its menu on a long press", playable.config.getOrNull(SemanticsActions.OnLongClick))
            assertTrue("$tag: Add to queue, as everywhere", "Add to queue" in actions(playable))
            val genreRow = rows.single { said(it) == (view.blocks[3] as DecemberView.Block.Ranked).rows[0].spoken }
            assertEquals("$tag: another row in the library is a button", Role.Button, genreRow.config.getOrNull(SemanticsProperties.Role))
            assertNotNull("$tag: and can be chosen", genreRow.config.getOrNull(SemanticsActions.OnClick))
            assertNull("$tag: a row not in the library is no button", plain.config.getOrNull(SemanticsProperties.Role))
            assertNull("$tag: and cannot be chosen", plain.config.getOrNull(SemanticsActions.OnClick))
        }
    }

    /** Plan's TalkBack test: the title says the title only; the summary is announced, never a
     *  stop, once per status or answer; each line is heard once; only rows in the library act. */
    @Test fun decemberTalkBackSpeaksEachLineOnceAndAnnouncesSummaryPolitely() {
        val loading = DecemberFixtures.view(DecemberView.Status.LOADING, message = DecemberFixtures.LOADING)
        val ready = DecemberFixtures.several()
        val view = mutableStateOf(loading)
        val refreshing = mutableStateOf(false)
        val announced = mutableListOf<String>()
        var refreshed = 0
        val activity = show(360, 2400, 1.0f, view, announced, refreshing, onRefresh = { refreshed++ })
        assertEquals(listOf(loading.accessibleSummary), announced)
        val waiting = merged(activity)
        assertEquals("loading: the status line once", 1, waiting.count { said(it) == DecemberFixtures.LOADING })
        assertTrue("loading: no About", waiting.none { said(it).contains(DecemberFixtures.ABOUT.heading) })
        val refresh = waiting.single { said(it) == "Refresh" }
        refresh.config[SemanticsActions.OnClick].action?.invoke()
        assertEquals("Refresh is there while loading", 1, refreshed)

        view.value = ready
        settle(activity)
        view.value = ready.copy()
        refreshing.value = true
        settle(activity)
        refreshing.value = false
        settle(activity)
        assertEquals("announced once per status or answer", listOf(loading.accessibleSummary, ready.accessibleSummary), announced)

        val all = merged(activity)
        val heading = all.single { it.config.getOrNull(SemanticsProperties.Heading) != null && said(it) == ready.title }
        assertEquals(ready.title, said(heading))
        assertTrue("the summary is no stop", all.none { said(it).contains(ready.accessibleSummary) })
        val overview = ready.blocks[0] as DecemberView.Block.Overview
        // Songs in the library speak as TrackRow does on Your stats (title, detail, count, status);
        // every other row speaks core's line.
        val lines = listOf(overview.firstSong.spoken, DecemberFixtures.UNREADABLE, DecemberFixtures.days.spoken) +
            overview.figures.map { it.spoken } + overview.notes +
            ready.blocks.filterIsInstance<DecemberView.Block.Ranked>().flatMap { block -> block.rows.map { it.spoken } }
                .filterNot { it.startsWith("Glass Lantern,") || it.startsWith("Hour Two,") }
        for (line in lines) assertEquals("heard once: $line", 1, all.count { said(it) == line })
        assertTrue("the first song's time only inside its card", all.none { said(it) == WHEN })
        val about = all.filter { node -> said(node).let { text -> DecemberFixtures.ABOUT.lines.all(text::contains) } }
        assertEquals("About heard once, whole", 1, about.size)
        assertNotNull("About can take the keyboard", about.single().config.getOrNull(SemanticsActions.RequestFocus))

        val songs = ready.blocks[1] as DecemberView.Block.Ranked
        val song = songRow(all, "Glass Lantern")
        assertNotNull("the song row is the shared TrackRow", song)
        assertEquals("heard once", 1, all.count { words(it) == words(song!!) })
        song!!.config[SemanticsActions.OnClick].action?.invoke()
        assertEquals(listOf("s1"), runs)
        song.config[SemanticsActions.OnLongClick].action?.invoke()
        assertEquals("the song's menu on a long press", listOf("s1"), menus)
        val offline = checkNotNull(songRow(all, "Hour Two")) { "the offline song is drawn" }
        assertEquals("offline, not on the phone: said to be unavailable", "Unavailable", offline.config.getOrNull(SemanticsProperties.StateDescription))
        assertNull("and cannot be played", offline.config.getOrNull(SemanticsActions.OnClick))
        assertFalse("nor queued", "Add to queue" in actions(offline))
        assertNull("nor a keyboard stop", offline.config.getOrNull(SemanticsActions.RequestFocus))
        val plain = all.single { said(it) == songs.rows[1].spoken }
        assertNull("not in the library: no action", plain.config.getOrNull(SemanticsActions.OnClick))
        assertNull("not in the library: no keyboard stop", plain.config.getOrNull(SemanticsActions.RequestFocus))

        // A dead recomposer could leave every ready row above readable after refresh.
        view.value = loading
        settle(activity)
        assertEquals("still announces changes after refresh",
            listOf(loading.accessibleSummary, ready.accessibleSummary, loading.accessibleSummary), announced)
    }

    /** The keyboard goes Back, Refresh, into the list at its first line, the rows in the library
     *  to the last, then the closing text, which comes into view on a 640 dp tall phone; rows not
     *  in the library are passed over. Shift+Tab comes back out the same way. (Tab and Shift+Tab
     *  as Compose takes them: a move to the next or previous stop.) */
    @Test fun decemberKeyboardReachesTheClosingTextPassingOverRowsNotInTheLibrary() {
        val ready = DecemberFixtures.several()
        var manager: FocusManager? = null
        val activity = show(360, 640, 1.0f, mutableStateOf(ready), focus = { manager = it }, keyboard = true)
        val genres = ready.blocks[3] as DecemberView.Block.Ranked
        fun press(direction: FocusDirection): SemanticsNode? {
            checkNotNull(manager).moveFocus(direction)
            settle(activity)
            return merged(activity).firstOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true }
        }
        val visited = mutableListOf<String>()
        var closing: SemanticsNode? = null
        repeat(10) {
            if (closing != null) return@repeat
            val focused = press(FocusDirection.Next)
            visited += focused?.let(::said).orEmpty()
            if (focused != null && DecemberFixtures.ABOUT.lines.all(said(focused)::contains)) closing = focused
        }
        val rows = listOf(ready.subtitle, "Glass Lantern Juniper Static 3 plays", "More options for Glass Lantern", genres.rows[0].spoken)
        assertEquals(listOf("Back", "Refresh") + rows, visited.dropLast(1))
        val reached = checkNotNull(closing) { "the closing text was never reached: $visited" }
        assertTrue("the closing text in view: ${reached.boundsInRoot}", reached.boundsInRoot.top >= 0f &&
            reached.boundsInRoot.top < 640 * activity.resources.displayMetrics.density)
        val back = List(rows.size + 2) { press(FocusDirection.Previous)?.let(::said).orEmpty() }
        assertEquals("Shift+Tab comes back out", rows.reversed() + listOf("Refresh", "Back"), back)
    }

    /** The reading `whole` uses still catches text that really is cut: a text given less room
     *  than it needs, on one line, is flagged. */
    @Test fun wholeFlagsATextGivenLessRoomThanItNeeds() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            Box(Modifier.width(40.dp)) { BasicText("Glass Lantern", softWrap = false, maxLines = 1) }
        }
        settle(controller.get())
        val node = unmerged(controller.get()).single { words(it) == "Glass Lantern" }
        val caught = runCatching { whole("40dp", node) }.exceptionOrNull()
        // (Read back, the 40 dp text runs out of height before it runs out of width: either is "cut".)
        assertTrue("a cut text is flagged: $caught", caught is AssertionError && "'Glass Lantern'" in caught.message.orEmpty())
    }
}
