package org.medianexus.music.jam

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.playback.Repeat
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.parts.LocalToasts
import org.medianexus.music.ui.shell.Shell
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * The whole app signed in, with one of the Jam paper's stand-ins shown (JAM-P1): what a person sees
 * and what their presses send. Every sentence looked for is the stand-in's own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JamShellTest {
    @get:Rule val composeAwake = ComposeAwake()
    @get:Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val made = mutableListOf<ActivityController<ComponentActivity>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val said = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val words = StandInWords

    @Before
    fun start() {
        CoreHttp.dress = { it.addInterceptor { throw java.io.IOException("no public services in this test") } }
        standIn.start()
        runBlocking { app.graph.session.restored() }
        scope.launch { app.graph.toasts.shown.collect { said += it } }
        // No player service here: these are about the screens (JamRoutesTest has the routes).
        shadowOf(app).declareComponentUnbindable(
            android.content.ComponentName(app, org.medianexus.music.playback.PlaybackService::class.java),
        )
    }

    @After
    fun stop() {
        InTheApp.set(app, "off")
        scope.cancel()
        app.graph.resumed.value = false
        app.graph.front.value = false
        for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
        made.clear()
        frames(100)
        CoreHttp.dress = {}
        runCatching { app.graph.nexus?.stop() }
        standIn.stop()
    }

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private val activity get() = made.last().get()

    private fun roots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)

    /** Everything on the screen: the page, and any sheet or question over it. */
    private fun nodes(): List<SemanticsNode> {
        val views = listOf(activity.window.decorView) + ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return views.flatMap(::roots).onEach { it.measureAndLayoutForTest() }.flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    }

    private val SemanticsNode.says: List<String>
        get() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun labels(): List<String> = nodes().flatMap { it.says }
    private fun sees(text: String) = labels().any { it == text }

    private fun <T : Any> waitFor(what: String, find: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (System.nanoTime() < deadline) {
            frames(50)
            find()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("not on the screen: $what; there is ${labels().distinct().take(70)}")
    }

    private fun waitToSee(text: String) = waitFor(text) { true.takeIf { sees(text) } }

    /** The last thing on the screen saying this that can be pressed (what is on top is last). */
    private fun button(text: String): SemanticsNode? =
        nodes().lastOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && !it.config.contains(SemanticsProperties.Disabled) && text in it.says }

    private fun tap(text: String) {
        waitFor("a button \"$text\"") { button(text) }.config[SemanticsActions.OnClick].action!!.invoke()
        frames()
    }

    private fun field(name: String) = nodes().lastOrNull { it.config.getOrNull(SemanticsActions.SetText) != null && name in it.says }
    private fun type(name: String, text: String) {
        waitFor("the box $name") { field(name) }.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        frames()
    }
    private fun holds(name: String) = field(name)?.config?.getOrNull(SemanticsProperties.EditableText)?.text

    private fun open(wide: Int = 360, tall: Int = 640, text: Float = 1f): ActivityController<ComponentActivity> {
        if (made.isEmpty()) standIn.signIn(app)
        app.graph.front.value = true
        app.graph.resumed.value = true
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            val base = LocalDensity.current
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(LocalDensity provides Density(base.density, text), LocalToasts provides app.graph.toasts) { Shell(app.graph) }
            }
        }
        frames()
        val decor = controller.get().window.decorView
        decor.measure(View.MeasureSpec.makeMeasureSpec(wide, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(tall, View.MeasureSpec.EXACTLY))
        decor.layout(0, 0, wide, tall)
        waitToSee("Search")
        return controller
    }

    private fun jam(name: String): StandInJam {
        InTheApp.set(app, name)
        frames()
        return app.graph.jams.link.value as StandInJam
    }

    private fun show(jam: Jam) {
        (app.graph.jams.link.value as StandInJam).show(JamStandIns.inJam(jam))
        frames()
    }

    private val openPlayer = app.getString(org.medianexus.music.R.string.open_now_playing)
    private val closePlayer = app.getString(org.medianexus.music.R.string.close_now_playing)
    private val queueWord = app.getString(org.medianexus.music.R.string.queue)

    /** The mini player's own press, whose label is for a screen reader. */
    private fun openNowPlaying() {
        waitFor("the mini player") { nodes().firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == openPlayer } }
            .config[SemanticsActions.OnClick].action!!.invoke()
        frames(600)
        waitToSee(closePlayer)
    }

    private fun openJoinPage() {
        tap("Library")
        tap("Playlists")
        waitToSee(app.getString(org.medianexus.music.R.string.recently_played))
        // (On its side the row is further down the list.)
        repeat(6) {
            if (button("Join a Jam") == null) {
                nodes().last { it.config.getOrNull(SemanticsActions.ScrollBy) != null }.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 150f)
                frames()
            }
        }
        tap("Join a Jam")
        waitToSee("Jam link")
    }

    // ---- Nothing of a Jam without a machine ----------------------------------------------------

    @Test
    fun withNoMachineThereIsNothingOfAJamAnywhere() {
        assertNull(app.graph.jams.link.value)
        open()
        tap("Library")
        tap("Playlists")
        waitToSee(app.getString(org.medianexus.music.R.string.recently_played))
        assertEquals(emptyList<String>(), labels().filter { "Jam" in it })
        assertNull(app.graph.jams.joined)
    }

    // ---- The player ----------------------------------------------------------------------------

    @Test
    fun theMiniPlayerIsTheJamsInEveryStandIn() {
        open()
        for (name in listOf("steering", "watching", "waiting", "station", "reconnecting", "long", "empty")) {
            val link = jam(name)
            val jam = link.shown.value.jam!!
            waitToSee(jam.strip)
            val title = jam.song?.title ?: jam.instead
            assertTrue("$name: $title", labels().any { it.startsWith(title) })
            tap(app.getString(if (jam.controls.sounding) org.medianexus.music.R.string.pause else org.medianexus.music.R.string.play))
            assertEquals(name, if (jam.controls.sounding) Press.Pause else Press.Play, link.presses.single())
            link.presses.clear()
        }
    }

    @Test
    fun nowPlayingStaysOpenForTheJamAndItsButtonsAreTheJams() {
        open()
        val link = jam("steering")
        openNowPlaying()
        for (name in listOf("steering", "watching", "reconnecting")) {
            jam(name)
            link.presses.clear()
            frames(1_000)
            assertTrue("open with nothing in this phone's own player ($name)", sees(closePlayer))
            val jam = link.shown.value.jam!!
            waitToSee("Paper Lanterns")
            waitToSee("Picked by")
            for (press in listOf("Shuffle", "Previous", "Pause", "Next", "Repeat one")) tap(press)
            assertEquals("a greyed one is pressed too ($name)", listOf(
                Press.Shuffle(true), Press.Back, Press.Pause, Press.Skip, Press.Repeat(Repeat.ONE),
            ), link.presses.toList())
            // Nothing moved at the press: what is shown is what the Jam last said.
            assertTrue(sees("Shuffle") && sees("Pause") && sees("Repeat one"))
            // What a Jam has none of.
            for (never in listOf("Lyrics", "Sleep timer", "Add to Liked songs")) assertFalse("$never ($name)", sees(never))
            val bar = nodes().any { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null && app.getString(org.medianexus.music.R.string.seek) in it.says }
            assertTrue("the bar shows the place ($name)", bar)
            assertEquals("the bar can be moved ($name)", jam.controls.seek == Can.YES,
                nodes().any { it.config.getOrNull(SemanticsActions.SetProgress) != null })
        }
        // No bar without a song, during a station, or where the length is not known.
        for (name in listOf("waiting", "station", "long")) {
            jam(name)
            waitToSee(link.shown.value.jam!!.let { it.song?.title ?: it.instead })
            assertFalse(name, nodes().any { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null })
        }
        // Over: this phone's own player is back; with nothing in it, Now Playing closes.
        jam("ended")
        waitFor("Now Playing closed") { true.takeIf { !sees(closePlayer) || sees(app.getString(org.medianexus.music.R.string.nothing_playing)) } }
        assertFalse(sees("Picked by") || sees("Harbour Lights"))
    }

    @Test
    fun aSeekIsOfTheSongShown() {
        open()
        val link = jam("steering")
        openNowPlaying()
        val bar = waitFor("the bar") { nodes().firstOrNull { it.config.getOrNull(SemanticsActions.SetProgress) != null } }
        bar.config[SemanticsActions.SetProgress].action!!.invoke(0.5f)
        frames()
        assertEquals(listOf<Press>(Press.Seek(JamStandIns.id(1), 107_000)), link.presses.toList())
        // The bar stands where the Jam last said the song is.
        assertTrue(sees("1:01"))
    }

    // ---- The queue -----------------------------------------------------------------------------

    private fun openQueue() {
        openNowPlaying()
        tap(queueWord)
        waitToSee(app.getString(org.medianexus.music.R.string.now_playing))
    }

    private fun menuOf(title: String) = app.getString(org.medianexus.music.R.string.more_options_for, title)

    @Test
    fun theQueueWithSteeringOn() {
        open()
        val link = jam("steering")
        openQueue()
        for (row in listOf("Slow Signal", "North Arcade", "Glasshouse")) waitToSee(row)
        waitToSee("1 of your 5 songs waiting.")
        waitToSee("and 40 more after these")
        waitToSee("Tin Roof")
        // A tap plays it now.
        tap("North Arcade")
        // One's own row is taken back, never removed; another's is removed.
        tap(menuOf("Slow Signal"))
        waitToSee("Take back")
        assertFalse(sees("Remove"))
        tap("Take back")
        frames(1_000)
        tap(menuOf("Glasshouse"))
        waitToSee("Remove")
        assertFalse(sees("Take back"))
        tap("Remove")
        frames(1_000)
        // A later one has no place here: it can be played now or next.
        tap(menuOf("Tin Roof"))
        tap("Play next")
        frames(1_000)
        // Clear asks first.
        tap("Clear queue")
        waitToSee("Clear the whole queue? Songs from everyone go.")
        assertFalse(Press.Clear in link.presses)
        tap("Clear")
        assertEquals(listOf(
            Press.Jump(JamStandIns.id(3)), Press.TakeBack(JamStandIns.id(2)), Press.Remove(JamStandIns.id(4)),
            Press.Move(JamStandIns.id(44), null), Press.Clear,
        ), link.presses.toList())
        // (Nothing went by itself: the rows are as the Jam last said.)
        for (row in listOf("Slow Signal", "North Arcade", "Glasshouse")) assertTrue(sees(row))
    }

    @Test
    fun theQueueWithSteeringOff() {
        open()
        val link = jam("watching")
        openQueue()
        waitToSee("North Arcade")
        assertNull("a tap does nothing", button("North Arcade"))
        assertFalse(sees("Clear queue"))
        assertFalse(sees(app.getString(org.medianexus.music.R.string.drag_to_move, "North Arcade")))
        assertFalse(sees(menuOf("North Arcade")))
        tap(menuOf("Slow Signal"))
        waitToSee("Take back")
        assertFalse(sees("Play now"))
        tap("Take back")
        assertEquals(listOf<Press>(Press.TakeBack(JamStandIns.id(2))), link.presses.toList())
    }

    /** The host takes the choosing back with a menu open: another's row has nothing left in it. */
    @Test
    fun aRowsMenuClosesWhenNothingIsLeftInIt() {
        open()
        jam("steering")
        openQueue()
        // (The queue is a sheet itself.)
        fun sheets() = ShadowDialog.getShownDialogs().count { it.isShowing }
        val queueAlone = sheets()
        tap(menuOf("Glasshouse"))
        waitToSee("Remove")
        assertEquals("the menu is a sheet over it", queueAlone + 1, sheets())
        jam("watching")
        frames(1_000)
        assertFalse(sees("Remove"))
        assertEquals("no empty menu is left standing", queueAlone, sheets())
        // One's own still has "Take back": it stays.
        jam("steering")
        tap(menuOf("Slow Signal"))
        waitToSee("Take back")
        jam("watching")
        frames(1_000)
        assertTrue(sees("Take back"))
        assertFalse(sees("Play now"))
    }

    /** The row under a finger is scrolled off the screen, and its handle with it: no end of the drag
     *  is heard of, and the queue is not left standing as it was. */
    @Test
    fun aLiftedRowThatLeavesTheScreenIsLetGo() {
        open()
        val link = jam("steering")
        val on = JamStandIns.on
        val many = (100 until 160).map { Row(JamStandIns.id(it), "Song $it", "Fable", null) }
        show(on.copy(queue = many, later = emptyList()))
        openQueue()
        val label = app.getString(org.medianexus.music.R.string.drag_to_move, "Song 101")
        val handle = waitFor("the handle") { nodes().lastOrNull { label in it.says } }
        val root = (handle.root as ViewRootForTest).view
        // (The handle's words are the row's to a screen reader: the handle itself is at its end.)
        val at = handle.boundsInRoot.let { androidx.compose.ui.geometry.Offset(it.right - 28f, it.center.y) }
        val began = android.os.SystemClock.uptimeMillis()
        fun finger(action: Int, dy: Float) {
            val event = android.view.MotionEvent.obtain(began, android.os.SystemClock.uptimeMillis(), action, at.x, at.y + dy, 0)
            root.dispatchTouchEvent(event)
            event.recycle()
            frames(50)
        }
        finger(android.view.MotionEvent.ACTION_DOWN, 0f)
        for (dy in listOf(10f, 30f, 60f, 80f)) finger(android.view.MotionEvent.ACTION_MOVE, dy)
        // It is lifted: what the Jam says is held.
        show(on.copy(queue = many.drop(5), later = emptyList()))
        assertTrue("the drag is on", sees("Song 101"))
        nodes().last { it.config.getOrNull(SemanticsActions.ScrollBy) != null }.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 2_500f)
        frames(1_000)
        assertFalse("scrolled away", sees("Song 101"))
        show(on.copy(queue = listOf(Row(JamStandIns.id(200), "Tin Roof", "Ada Quill", null)), later = emptyList(), more = 0))
        frames(500)
        assertTrue(sees("Tin Roof"))
        assertEquals(emptyList<String>(), labels().filter { it.startsWith("Song 1") })
        assertEquals("nothing was asked for", emptyList<Press>(), link.presses.toList())
    }

    @Test
    fun theQueueOfAStationAndWithNothingWaiting() {
        open()
        jam("empty")
        openQueue()
        waitToSee("The queue is empty.")
        assertFalse(sees("Clear queue"))
        jam("station")
        waitToSee("A station is playing: there is no queue to change.")
        jam("waiting")
        waitToSee("Waiting for the first song")
        waitToSee("First Light")
        jam("long")
        waitToSee("Taking back…")
    }

    // ---- The Jam's page ------------------------------------------------------------------------

    @Test
    fun joiningFromTheLibrary() {
        open()
        val link = jam("door")
        openJoinPage()
        waitToSee("Up to 24 characters. Any name will do.")
        waitToSee("The music plays on the host's computer. Yours pauses.")
        waitToSee("The host's server may keep a history of the Jam: your name, and what you add or change.")
        assertEquals("Wren", holds("Your name"))
        type("Jam link", "https://jam.example.org/jam/made-up")
        type("Your name", "Finch")
        tap("Join")
        val join = link.presses.single() as Press.Join
        assertEquals("https://jam.example.org/jam/made-up" to "Finch", join.link to join.name)
        waitToSee("Joining…")
        // Cancel: the door again, with nothing said and the boxes as they were.
        tap("Cancel")
        assertEquals(Press.Leave, link.presses.last())
        waitFor("Join again") { button("Join") }
        assertEquals("Finch", holds("Your name"))
        assertEquals(emptyList<String>(), said.toList())
        // What was wrong, where it was wrong.
        jam("refused")
        for (wrong in listOf("That isn't a Jam link.", "That name can't be used here. Pick another.", "This Jam can't be joined from the app.")) waitToSee(wrong)
        assertTrue(button("Open in browser") != null)
    }

    /** The devices list of a build without one-host linking (with it: HostScreensTest). */
    @Test
    fun theDevicesListHasAWayToJoinOnlyWhereThereIsAJamMachine() {
        val ui = org.medianexus.music.ui.shell.Ui(app.graph, org.medianexus.music.ui.shell.Navigator.fresh())
        var open by androidx.compose.runtime.mutableStateOf(true)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                CompositionLocalProvider(org.medianexus.music.ui.shell.LocalUi provides ui, LocalToasts provides app.graph.toasts) {
                    if (open) org.medianexus.music.ui.link.ConnectSheet(org.medianexus.music.nexus.ConnectShows("unavailable", "fixture", "")) { open = false }
                }
            }
        }
        frames(1_000)
        waitToSee("Connect")
        assertFalse(sees("Join a Jam"))
        jam("door")
        tap("Join a Jam")
        assertFalse("the list closes", open)
        assertEquals(org.medianexus.music.ui.shell.Route.Jam, ui.navigator.visible.last().route)
    }

    /** The arrow and the phone's own Back are Cancel while joining: nobody walks away from a join
     *  that then goes on without them. With nothing on its way they leave the page. */
    @Test
    fun bothWaysBackCancelAJoinAndStayOnThePage() {
        val controller = open()
        val link = jam("door")
        openJoinPage()
        val back = app.getString(org.medianexus.music.R.string.back)
        for ((what, press) in listOf<Pair<String, () -> Unit>>(
            "the arrow" to { tap(back) },
            "the phone's Back" to { controller.get().onBackPressedDispatcher.onBackPressed(); frames() },
        )) {
            jam("joining")
            waitToSee("Joining…")
            link.presses.clear()
            press()
            assertEquals(what, listOf<Press>(Press.Leave), link.presses.toList())
            waitFor("$what: the page, ready to join") { button("Join") }
        }
        link.presses.clear()
        tap(back)
        assertFalse("the page is left", sees("Jam link"))
        assertEquals(emptyList<Press>(), link.presses.toList())
    }

    /** A link copied as text, or as an address (a browser's Share, some chats). */
    @Test
    fun pasteTakesALinkCopiedEitherWay() {
        open()
        jam("door")
        openJoinPage()
        val clipboard = app.getSystemService(android.content.ClipboardManager::class.java)
        val address = "https://jam.example.org/jam/made-up"
        for ((n, clip) in listOf(
            android.content.ClipData.newPlainText("", " $address-1 "),
            android.content.ClipData.newRawUri("", android.net.Uri.parse("$address-2")),
        ).withIndex()) {
            clipboard.setPrimaryClip(clip)
            tap("Paste")
            assertEquals("$address-${n + 1}", holds("Jam link"))
        }
        // A copied picture is an address as well, and no link: the box stays as it was.
        clipboard.setPrimaryClip(android.content.ClipData.newRawUri("", android.net.Uri.parse("content://media/picker/7")))
        tap("Paste")
        assertEquals("$address-2", holds("Jam link"))
    }

    @Test
    fun offlineModeRefusesBesideTheJoinButtonAndNothingIsPressed() {
        open()
        val link = jam("door")
        openJoinPage()
        type("Jam link", "https://jam.example.org/jam/made-up")
        app.graph.settings.update { it.copy(offline = true) }
        frames()
        try {
            tap("Join")
            waitToSee("Offline mode is on. Turn it off to join a Jam.")
            assertEquals(emptyList<Press>(), link.presses.toList())
        } finally {
            app.graph.settings.update { it.copy(offline = false) }
            frames()
        }
        assertFalse(sees("Offline mode is on. Turn it off to join a Jam."))
    }

    // ---- A link from another app ---------------------------------------------------------------

    @Test
    fun aLinkFromAnotherAppOpensTheJoinPageWithItInTheBoxAndNothingIsPressed() {
        val given = "https://jam.example.org/jam/given"
        // Before there is anybody signed in, or a machine: it waits.
        app.graph.jams.offer(given)
        open()
        assertFalse(sees("Jam link"))
        val link = jam("door")
        waitToSee("Jam link")
        assertEquals(given, holds("Jam link"))
        assertNull("taken once", app.graph.jams.offered.value)
        // Over what was typed, on the page or not, and once more the same one after it was changed.
        type("Jam link", "something typed")
        app.graph.jams.offer("$given-2")
        waitFor("the newer link") { true.takeIf { holds("Jam link") == "$given-2" } }
        type("Jam link", "")
        tap("Back")
        app.graph.jams.offer("$given-2")
        waitToSee("Jam link")
        assertEquals("$given-2", holds("Jam link"))
        assertEquals(emptyList<Press>(), link.presses.toList())
    }

    @Test
    fun aLinkFromAnotherAppCostsNobodyTheirPlace() {
        open()
        val link = jam("door")
        openJoinPage()
        type("Jam link", "typed before")
        tap("Back")
        for (stage in listOf("steering", "joining")) {
            jam(stage)
            app.graph.jams.offer("https://jam.example.org/jam/given")
            waitToSee(if (stage == "joining") "Joining…" else "You can choose what plays.")
            assertNull(app.graph.jams.offered.value)
            tap("Back")
        }
        // (Back while joining was Cancel, and that is all that was pressed.)
        assertEquals(listOf<Press>(Press.Leave), link.presses.toList())
        jam("door")
        assertEquals("typed before", holds("Jam link"))
    }

    @Test
    fun aBoxSomebodyEmptiedStaysEmpty() {
        open()
        jam("door")
        openJoinPage()
        assertEquals("Wren", holds("Your name"))
        type("Your name", "")
        type("Jam link", "")
        tap("Back")
        tap("Join a Jam")
        waitToSee("Jam link")
        assertEquals("", holds("Your name"))
        assertEquals("", holds("Jam link"))
    }

    /** On its side Join is at the top and there is room for two boxes: the page goes to what is said. */
    @Test
    fun aRefusalIsBroughtIntoSightWithThePhoneOnItsSide() {
        open(640, 360)
        jam("door")
        openJoinPage()
        fun inSight(text: String) = waitFor("in sight: $text") {
            nodes().firstOrNull { text in it.says && it.size.height > 0 && it.boundsInRoot.height >= it.size.height - 1 }
        }
        fun refuses(door: Door) {
            (app.graph.jams.link.value as StandInJam).show(JamStandIns.joining)
            frames()
            (app.graph.jams.link.value as StandInJam).show(JamStandIns.left.copy(door = door))
        }
        val offline = "Offline mode is on. Turn it off to join a Jam."
        app.graph.settings.update { it.copy(offline = true) }
        frames()
        try {
            tap("Join")
            inSight(offline)
        } finally {
            app.graph.settings.update { it.copy(offline = false) }
            frames()
        }
        refuses(Door(linkWrong = "That isn't a Jam link."))
        inSight("That isn't a Jam link.")
        refuses(Door(nameWrong = "That name can't be used here. Pick another."))
        inSight("That name can't be used here. Pick another.")
        refuses(Door(wrong = "This Jam can't be joined from the app."))
        inSight("This Jam can't be joined from the app.")
    }

    @Test
    fun inTheJamItsPageHasLeavePeopleAndFindASong() {
        open()
        val link = jam("door")
        openJoinPage()
        jam("steering")
        for (words in listOf("In a Jam", "You're in as Wren.", "You can choose what plays.", "Find a song", "Harbour Song", "Adding…", "Added")) waitToSee(words)
        tap("Harbour Song")
        tap(menuOf("Harbour Song"))
        waitToSee("Play now")
        tap("Play next")
        frames(1_000)
        jam("watching")
        waitToSee("The host is choosing what plays. You can still add songs.")
        tap(menuOf("Harbour Song"))
        waitToSee("Add to queue")
        assertFalse(sees("Play now"))
        tap("Add to queue")
        frames(1_000)
        assertEquals(listOf<Press>(
            Press.Choose(JamStandIns.handle(1)), Press.Add(JamStandIns.handle(1), When.NEXT), Press.Add(JamStandIns.handle(1), When.LATER),
        ), link.presses.toList())
        // Leaving the page never leaves the Jam.
        tap(app.getString(org.medianexus.music.R.string.back))
        assertEquals(3, link.presses.size)
        waitToSee("In a Jam · 4 people here")
        // Leave does, and says so once.
        openNowPlaying()
        tap("In a Jam · 4 people here")
        waitToSee("You're in as Wren.")
        tap("Leave")
        assertEquals(Press.Leave, link.presses.last())
        waitToSee("Jam link")
        assertEquals(1, said.count { it == "You left the Jam." })
    }

    @Test
    fun howItEndedStandsOnThePageUntilItIsPressedAway() {
        open()
        val link = jam("door")
        openJoinPage()
        jam("steering")
        waitToSee("You're in as Wren.")
        jam("ended")
        waitToSee("The Jam has ended.")
        frames(30_000)
        assertTrue(sees("The Jam has ended."))
        tap(app.getString(org.medianexus.music.R.string.dismiss))
        assertEquals(Press.Dismiss, link.presses.last())
        assertFalse(sees("The Jam has ended."))
        jam("gone")
        tap("Join again")
        val join = link.presses.last() as Press.Join
        assertEquals("https://jam.example.org/jam/made-up" to "Wren", join.link to join.name)
        jam("unreadable")
        waitToSee("This Jam needs a newer Nexus Music. You can still join in a browser.")
        assertTrue(button("Open in browser") != null)
    }

    @Test
    fun theSearchBoxIsWrittenWhenItIsMadeAndWhenTheMachineSaysAndNeverOtherwise() {
        open()
        val link = jam("door")
        openJoinPage()
        val on = JamStandIns.on
        jam("steering")
        show(on.copy(find = Find(text = "harbour", set = 4)))
        waitFor("the box holds the machine's words") { true.takeIf { holds("Find a song") == "harbour" } }
        assertEquals("nobody typed it", emptyList<Press>(), link.presses.toList())
        type("Find a song", "harbour s")
        assertEquals(listOf("harbour s"), link.presses.filterIsInstance<Press.Type>().map { it.text })
        // The machine's text is an older one, `set` as it was: the box is the person's.
        show(on.copy(find = Find(text = "harbour", set = 4, note = "Searching…")))
        waitToSee("Searching…")
        assertEquals("harbour s", holds("Find a song"))
        // `set` rises: written, and not told back as if typed.
        show(on.copy(find = Find(text = "tin roof", set = 5, note = "No song like that here.", again = true)))
        waitFor("written again") { true.takeIf { holds("Find a song") == "tin roof" } }
        assertEquals(1, link.presses.size)
        tap("Try again")
        assertEquals(Press.SearchAgain, link.presses.last())
        // Made anew, with the same `set`: the box holds what the machine has.
        tap(app.getString(org.medianexus.music.R.string.back))
        show(on.copy(find = Find(text = "tin roofs", set = 5)))
        openNowPlaying()
        tap("In a Jam · 4 people here")
        waitFor("made with the machine's words") { true.takeIf { holds("Find a song") == "tin roofs" } }
    }

    @Test
    fun anOwnSongWithNoMatchOpensFindOnceForEachNumber() {
        open()
        jam("steering")
        val on = JamStandIns.on
        show(on.copy(own = Own(3, Looked.LOOKING), working = "Searching…"))
        assertFalse(sees("You're in as Wren."))
        show(on.copy(own = Own(3, Looked.SETTLED)))
        assertFalse(sees("You're in as Wren."))
        show(on.copy(own = Own(3, Looked.OPEN_FIND), find = Find(text = "tin roof", set = 1)))
        waitToSee("You're in as Wren.")
        tap(app.getString(org.medianexus.music.R.string.back))
        show(on.copy(own = Own(3, Looked.OPEN_FIND), find = Find(text = "tin roof", set = 1, note = "No song like that here.")))
        assertFalse("not a second time for the same press", sees("You're in as Wren."))
        show(on.copy(own = Own(4, Looked.OPEN_FIND), find = Find(text = "tin roof", set = 1)))
        waitToSee("You're in as Wren.")
    }

    @Test
    fun aMessageIsSaidOnceForEachNumber() {
        open()
        val link = jam("steering")
        val shown = JamStandIns.inJam(JamStandIns.on)
        for (n in listOf(1L, 1L, 2L)) {
            link.show(shown.copy(message = Message(n, "The queue changed. Have another look.")))
            frames()
            link.show(shown)
            frames()
        }
        assertEquals(2, said.count { it == "The queue changed. Have another look." })
    }

    // ---- The own pages -------------------------------------------------------------------------

    @Test
    fun aListAsksBeforeItLeavesTheJam() {
        open()
        val link = jam("steering")
        app.graph.player.play(listOf(Song(id = "a", title = "Listed")), 0, "An album", "album:al-1", anyStart = true)
        frames()
        waitToSee("Leave the Jam and play here?")
        tap("Stay")
        assertFalse(sees("Leave the Jam and play here?"))
        assertEquals(emptyList<Press>(), link.presses.toList())
        app.graph.player.play(listOf(Song(id = "a", title = "Listed")), 0, "An album", "album:al-1", anyStart = true)
        frames()
        tap("Leave and play")
        assertEquals(listOf<Press>(Press.Leave), link.presses.toList())
        // A question the Jam's end has answered goes with it.
        jam("steering")
        app.graph.player.play(listOf(Song(id = "a", title = "Listed")), 0, "An album", "album:al-1", anyStart = true)
        frames()
        waitToSee("Leave the Jam and play here?")
        jam("ended")
        assertFalse(sees("Leave the Jam and play here?"))
    }

    // ---- Kept nowhere, and in reach ------------------------------------------------------------

    @Test
    fun neitherTheLinkNorANameIsHandedToAndroidToKeep() {
        val controller = open()
        jam("door")
        openJoinPage()
        type("Jam link", "https://jam.example.org/jam/secret-made-up")
        type("Your name", "Finch")
        // (As Android has it: put away, kept, and brought back.)
        fun saved(): Bundle = Bundle().also { controller.pause().stop().saveInstanceState(it).restart().start().resume(); frames() }
        fun said(bundle: Bundle): String {
            val parcel = android.os.Parcel.obtain()
            try {
                bundle.writeToParcel(parcel, 0)
                val bytes = parcel.marshall()
                return String(bytes, Charsets.UTF_16LE) + String(bytes, 1, bytes.size - 1, Charsets.UTF_16LE) + String(bytes, Charsets.UTF_8)
            } finally {
                parcel.recycle()
            }
        }
        val kept = said(saved())
        assertTrue("the history is in what is kept (the check can see text)", "LIBRARY" in kept)
        assertFalse("secret-made-up" in kept)
        assertFalse("Finch" in kept)
        jam("steering")
        type("Find a song", "zebra crossing")
        assertFalse("zebra crossing" in said(saved()))
        for (shown in listOf(JamStandIns.joining, JamStandIns.inJam(JamStandIns.long), JamStandIns.inJam(JamStandIns.on))) {
            val text = shown.toString() + shown.jam?.people + shown.jam?.queue + shown.jam?.song + shown.jam?.find?.results + shown.door
            for (word in listOf("example.org", "Wren", "Sam", "Bartholomew", "Harbour", "Lantern", "Lighthouse")) assertFalse(word, word in text)
        }
    }

    @Test
    fun joinAndLeaveAreInReachWithLargeTextAndOnItsSide() {
        for ((wide, tall) in listOf(360 to 640, 640 to 360, 360 to 340)) {
            RuntimeEnvironment.setQualifiers("w${wide}dp-h${tall}dp-${if (wide > tall) "land" else "port"}-mdpi")
            open(wide = wide, tall = tall, text = 1.3f)
            jam("door")
            openJoinPage()
            fun inSight(text: String) {
                val at = waitFor(text) { button(text) }.boundsInRoot
                assertTrue("$text at $wide x $tall: $at", at.height >= 36 && at.width >= 36 && at.top >= 0 && at.bottom <= tall && at.right <= wide)
            }
            inSight("Join")
            jam("steering")
            waitToSee("You're in as Wren.")
            inSight("Leave")
            InTheApp.set(app, "off")
            frames()
        }
    }
}
