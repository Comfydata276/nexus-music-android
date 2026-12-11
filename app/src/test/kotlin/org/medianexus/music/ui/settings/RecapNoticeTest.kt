package org.medianexus.music.ui.settings

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.RecapStatus
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * P72 (core C53): the recap notice's dialog on the phone, drawn by Compose in its own window, as
 * Settings draws it ([RecordingSetting] with the state core gives), and what it tells core:
 * - every way it closes tells `recap_later` (Later, back, a tap outside, the account changed,
 *   signed out, the activity destroyed while it shows);
 * - `recap_hidden` / `recap_shown` on the lifecycle's edges (RESUMED) and the dialog window's
 *   focus (something drawn over it);
 * - Later can be pressed while an Accept is out or held;
 * - the line beside the buttons is core's `words`, exactly, and there is no phone wording.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
class RecapNoticeTest {
    private val scope = JournalScope(JsonPrimitive("b0"), JsonPrimitive("7"), JsonPrimitive(1))
    private val other = JournalScope(JsonPrimitive("b0"), JsonPrimitive("8"), JsonPrimitive(1))
    private val notice = "What is recorded\n\nYour plays, likes and playlists.\n\nYou can say Later."
    private fun offered(on: JournalScope = scope, accepting: Boolean = false, words: String? = null) =
        RecapStatus(on, confirmed = false, notice = notice, accepting = accepting, accountFull = false, words = words,
            row = "offered", rowWords = "Row: offered, in core's words", readable = true)

    private class Told : RecapNoticeTold {
        val said = mutableListOf<String>()
        override fun refresh(scope: JournalScope) { said += "refresh" }
        override fun accept(scope: JournalScope) { said += "accept" }
        override fun later() { said += "later" }
        override fun hidden() { said += "hidden" }
        override fun shown() { said += "shown" }
    }

    private fun frames(millis: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun composeRoots(view: View): List<ViewRootForTest> = when {
        view is ViewRootForTest -> listOf(view)
        view is ViewGroup -> (0 until view.childCount).flatMap { composeRoots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun nodes(view: View) = composeRoots(view).flatMap { nodes(it.semanticsOwner.unmergedRootSemanticsNode) }
    private fun texts(view: View) = nodes(view).flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    private fun dialog(): ComponentDialog? = (ShadowDialog.getLatestDialog() as? ComponentDialog)?.takeIf { it.isShowing }

    private fun button(view: View, words: String): SemanticsNode = composeRoots(view)
        .flatMap { nodes(it.semanticsOwner.rootSemanticsNode) }
        .first { node -> node.config.getOrNull(SemanticsActions.OnClick) != null && node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == words } == true }

    /** The window's focus as Android gives it: through the window's root (ViewRootImpl), as
     *  Robolectric's own ActivityController.windowFocusChanged does for an activity. */
    private fun focus(decor: View, has: Boolean, frame: Boolean = true) {
        val root = View::class.java.getMethod("getViewRootImpl").invoke(decor)!!
        val one = root.javaClass.methods.firstOrNull { it.name == "windowFocusChanged" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) }
        if (one != null) one.invoke(root, has)
        else root.javaClass.getMethod("windowFocusChanged", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(root, has, true)
        if (frame) frames(50) else shadowOf(Looper.getMainLooper()).idle()
    }

    private fun press(node: SemanticsNode) { node.config[SemanticsActions.OnClick].action!!.invoke() }
    private fun enabled(node: SemanticsNode) = !node.config.contains(SemanticsProperties.Disabled)

    /** Each test's activity, ended after it whatever happened (one left running, by a test that
     *  failed half-way, keeps its dialog and frame clock for the next test). */
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    /**
     * K4: safe from how the test class before this one in the same test process ended. One that
     * ended with Compose work still queued on the main looper (StatsPeriodsTest closed its activity
     * and stopped there) has that work dropped by Robolectric, and Compose's main dispatcher then
     * waits for ever for the message it posted: nothing here recomposes, and all 14 tests failed
     * ("the dialog is up"). Found so (both flags set, and nothing on the looper to clear them), the
     * work it holds is run here, as its own frame callback would have run it. Its fields are
     * private: if Compose renames them this says so, rather than the 14 failing for no clear reason.
     */
    @Before
    fun composeMainDispatcherNotLeftWaiting() {
        val main = androidx.compose.ui.platform.AndroidUiDispatcher.Main[kotlin.coroutines.ContinuationInterceptor]!!
        fun field(name: String) = try {
            main.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(main)
        } catch (e: ReflectiveOperationException) {
            throw AssertionError("Compose's AndroidUiDispatcher has changed (no $name): see RecapNoticeTest.composeMainDispatcherNotLeftWaiting", e)
        }
        fun waiting() = field("scheduledTrampolineDispatch") == true || field("scheduledFrameDispatch") == true
        if (!waiting() || !shadowOf(Looper.getMainLooper()).isIdle) return
        (field("dispatchCallback") as android.view.Choreographer.FrameCallback).doFrame(System.nanoTime())
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Compose's main dispatcher is free again", waiting())
    }

    @After
    fun end() {
        for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
        frames()
    }

    private class Screen(val controller: ActivityController<ComponentActivity>, val told: Told, val state: androidx.compose.runtime.MutableState<Pair<RecapStatus?, String?>>)

    /** Settings' recording row with the dialog opened by its button, focused, in front. */
    private fun opened(status: RecapStatus? = offered(), words: String? = null): Screen {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val told = Told()
        val state = mutableStateOf(status to words)
        controller.get().setContent { NexusTheme(THEMES[0]) { RecordingSetting(state.value.first, told) } }
        frames()
        press(button(controller.get().window.decorView, "Read"))
        frames()
        assertNotNull("the dialog is up", dialog())
        focus(dialog()!!.window!!.decorView, true)
        frames()
        assertEquals("opened, then in front", listOf("refresh"), told.said.take(1))
        assertEquals("shown", told.said.last())
        told.said.clear()
        return Screen(controller, told, state)
    }

    private fun assertClosedWithLater(screen: Screen, how: String) {
        frames()
        assertNull("$how closes the dialog", dialog())
        assertEquals("$how tells core Later, then not on screen, once", listOf("later", "hidden"), screen.told.said)
    }

    /** C54 (P74 item 2): `recap_wanted` is told when the row comes into view and each time the app
     *  comes back to the front with it showing, from the lifecycle and the row joining the
     *  composition, never from a recomposition (the P72 lesson): recomposing the row N times, with
     *  new states from core and without, tells it once. The row draws core's `row_words` as they
     *  come. */
    @Test
    fun recomposingTheRowNTimesTellsWantedOnceAndTheFrontAgain() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val wanted = mutableListOf<String>()
        val told = object : RecapNoticeTold by Told() {
            override fun wanted() { wanted += "wanted" }
        }
        val state = mutableStateOf<RecapStatus?>(offered())
        val nudge = mutableStateOf(0)
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                // (Read in the same scope as the row, so each change recomposes it.)
                androidx.compose.foundation.text.BasicText("pass ${nudge.value}")
                RecordingSetting(state.value, told)
            }
        }
        frames()
        assertEquals("told as the row came into view", listOf("wanted"), wanted)
        val decor = controller.get().window.decorView
        assertTrue("the row says core's row_words", "Row: offered, in core's words" in texts(decor))
        val rows = listOf("checking" to "Checking for a recording notice…", "unreached" to "Couldn't reach your Nexus server.",
            "offline" to "Offline mode is on. Turn it off to check for a recording notice.", "offered" to "Row: offered, again")
        repeat(25) { pass ->
            nudge.value = pass + 1
            val (row, words) = rows[pass % rows.size]
            if (pass % 2 == 0) state.value = offered().copy(row = row, rowWords = words)
            frames(50)
            if (pass % 2 == 0) assertTrue("pass $pass: core's words \"$words\" drawn as they come", words in texts(decor))
        }
        assertTrue("it recomposed", "pass 25" in texts(decor))
        assertEquals("25 recompositions tell nothing more", listOf("wanted"), wanted)
        // The app goes behind and comes back to the front with the row showing.
        controller.pause().stop()
        frames()
        assertEquals("behind: nothing told", listOf("wanted"), wanted)
        controller.start().resume()
        frames()
        assertEquals("back in front with the row showing: told again", listOf("wanted", "wanted"), wanted)
        // Paused only (a system dialog over the app): still started, not a new front.
        controller.pause()
        frames()
        controller.resume()
        frames()
        assertEquals("a pause alone is not the app coming to the front", listOf("wanted", "wanted"), wanted)
    }

    /** C54 and P74 R14: a press on Read always asks core again (`recap_refresh`), on every row,
     *  and Read is never disabled; it opens the notice only when core says the row has one to open
     *  (`RecapRow::readable`, from the bridge, not from the row's name): Offered opens it with Later
     *  and Accept, Accepted opens core's accepted text with Done (also with no `notice`), and every
     *  other row shows its words and opens nothing. */
    @Test
    fun readAsksCoreAgainOnEveryRowAndOpensTheNoticeOnlyWhenCoreSaysReadable() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val told = Told()
        val state = mutableStateOf<RecapStatus?>(null)
        controller.get().setContent { NexusTheme(THEMES[0]) { RecordingSetting(state.value, told) } }
        val decor = controller.get().window.decorView
        for ((row, words) in listOf("checking" to "Checking for a recording notice…", "unreached" to "Couldn't reach your Nexus server.",
            "offline" to "Offline mode is on. Turn it off to check for a recording notice.", "stranger" to "Words for a stranger",
            "too_old" to "Words for too old")) {
            state.value = RecapStatus(scope, confirmed = false, notice = null, accepting = false, accountFull = false, row = row, rowWords = words)
            frames()
            assertTrue("$row: core's words shown", words in texts(decor))
            val read = button(decor, "Read")
            assertTrue("$row: Read can be pressed", enabled(read))
            told.said.clear()
            press(read)
            frames()
            assertEquals("$row: the press asks core again", listOf("refresh"), told.said)
            assertNull("$row: nothing opens", dialog())
        }
        // Readable is core's, not the row's name: a row named "offered" that core does not call
        // readable opens nothing (and is asked about again).
        state.value = offered().copy(readable = false)
        frames()
        told.said.clear()
        press(button(decor, "Read"))
        frames()
        assertEquals(listOf("refresh"), told.said)
        assertNull("not readable by core: nothing opens", dialog())
        state.value = offered()
        frames()
        told.said.clear()
        press(button(decor, "Read"))
        frames()
        assertEquals("refresh", told.said.first())
        val up = dialog()!!.window!!.decorView
        assertTrue("offered opens the notice with Later and Accept", "Later" in texts(up) && "Accept" in texts(up))
        assertTrue("the notice below its heading", "Your plays, likes and playlists." in texts(up) && "What is recorded" !in texts(up))
        dialog()!!.onBackPressedDispatcher.onBackPressed()
        frames()
        // Accepted, with no notice from core: the accepted text the bridge gives, so it always opens.
        state.value = RecapStatus(scope, confirmed = true, notice = null, accepting = false, accountFull = false,
            row = "accepted", rowWords = "Yearly recap recording accepted.", readable = true,
            acceptedText = "Core's accepted text.\n\nIts second paragraph.")
        frames()
        told.said.clear()
        press(button(decor, "Read"))
        frames()
        assertEquals("refresh", told.said.first())
        val done = texts(dialog()!!.window!!.decorView)
        assertTrue("accepted opens core's accepted text with Done: $done",
            "Done" in done && "Accept" !in done && "Core's accepted text." in done && "Its second paragraph." in done)
    }

    /** P74 R4: with no recap status from core (started offline or with the server down: no word
     *  from the server this run), there is no row at all, as on Windows: no title without words, and
     *  nothing that opens the sign-in notice. The row appears, with core's words, when core gives
     *  a status, with no further step. */
    @Test
    fun noStatusFromCoreIsNoRowUntilCoreGivesOne() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val wanted = mutableListOf<String>()
        val told = object : RecapNoticeTold by Told() {
            override fun wanted() { wanted += "wanted" }
        }
        val state = mutableStateOf<RecapStatus?>(null)
        controller.get().setContent { NexusTheme(THEMES[0]) { RecordingSetting(state.value, told) } }
        frames()
        val decor = controller.get().window.decorView
        assertFalse("no row title without a status", "What this server records" in texts(decor))
        assertFalse("no Read without a status", "Read" in texts(decor))
        assertEquals("the section showing is still told, as Windows tells it", listOf("wanted"), wanted)
        state.value = offered()
        frames()
        assertTrue("the row appears with core's words", "What this server records" in texts(decor) && "Row: offered, in core's words" in texts(decor))
        assertTrue(enabled(button(decor, "Read")))
        state.value = null
        frames()
        assertFalse("gone again with the status", "What this server records" in texts(decor))
        assertEquals("no extra Wanted from the status coming and going", listOf("wanted"), wanted)
    }

    @Test
    fun laterTellsCoreLater() {
        val screen = opened()
        press(button(dialog()!!.window!!.decorView, "Later"))
        assertClosedWithLater(screen, "Later")
    }

    @Test
    fun backTellsCoreLater() {
        val screen = opened()
        dialog()!!.onBackPressedDispatcher.onBackPressed()
        assertClosedWithLater(screen, "Back")
    }

    @Test
    fun aTapOutsideTellsCoreLater() {
        val screen = opened()
        val up = dialog()!!
        val at = SystemClock.uptimeMillis()
        // Through the dialog as Android hands it a touch: its window first, then the dialog. A
        // point beyond the window's own edge is outside it, wherever the window lies.
        up.dispatchTouchEvent(MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, -200f, -200f, 0))
        up.dispatchTouchEvent(MotionEvent.obtain(at, at + 50, MotionEvent.ACTION_UP, -200f, -200f, 0))
        assertClosedWithLater(screen, "A tap outside")
    }

    @Test
    fun anotherAccountClosesTheDialogAndTellsCoreLater() {
        val screen = opened()
        screen.state.value = offered(on = other) to null
        assertClosedWithLater(screen, "Another account signed in")
    }

    @Test
    fun signingOutClosesTheDialogAndTellsCoreLater() {
        val screen = opened()
        screen.state.value = null to null
        assertClosedWithLater(screen, "Signing out")
    }

    @Test
    fun theActivityDestroyedWhileTheDialogShowsTellsCoreLater() {
        val screen = opened()
        screen.controller.pause()
        frames()
        screen.controller.stop().destroy()
        frames()
        assertEquals("paused: not on screen; destroyed: Later", listOf("hidden", "later", "hidden"), screen.told.said)
    }

    @Test
    fun theLifecycleAndTheWindowsFocusTellCoreHiddenAndShown() {
        val screen = opened()
        val decor = dialog()!!.window!!.decorView
        screen.controller.pause()
        frames()
        assertEquals("paused (another activity, the screen off, the app in the background)", listOf("hidden"), screen.told.said)
        screen.controller.stop()
        frames()
        assertEquals("stopped: still hidden, told once", listOf("hidden"), screen.told.said)
        screen.controller.start().resume()
        frames()
        assertEquals("in front again", listOf("hidden", "shown"), screen.told.said)
        focus(decor, false)
        frames()
        assertEquals("something drawn over the dialog", listOf("hidden", "shown", "hidden"), screen.told.said)
        focus(decor, true)
        frames()
        assertEquals("uncovered", listOf("hidden", "shown", "hidden", "shown"), screen.told.said)
        // Resumed but covered: not in front.
        focus(decor, false)
        screen.controller.pause()
        screen.controller.resume()
        frames()
        assertEquals("resumed under something", "hidden", screen.told.said.last())
        assertTrue("the dialog stays up through all of it", dialog() != null)
    }

    /** An activity in the background draws no frames: what is told on its edges must not wait
     *  for one (walked: the app sent home with an Accept held, P72 W3 A7). Nothing here lets the
     *  frame clock move; only what is due now runs. */
    @Test
    fun theEdgesAreToldWithoutWaitingForAFrame() {
        val screen = opened()
        val decor = dialog()!!.window!!.decorView
        screen.controller.pause().stop()
        assertEquals("sent to the background: told at once, with no frame drawn", listOf("hidden"), screen.told.said)
        screen.controller.start().resume()
        assertEquals("back in front", listOf("hidden", "shown"), screen.told.said)
        focus(decor, false, frame = false)
        assertEquals("covered", listOf("hidden", "shown", "hidden"), screen.told.said)
        focus(decor, true, frame = false)
        assertEquals("uncovered", listOf("hidden", "shown", "hidden", "shown"), screen.told.said)
    }

    /** Split screen: the dialog's window loses the focus while the activity stays resumed, then
     *  gets it back and is clicked in one step (nothing run between). Told in the order it
     *  happened: shown then accept (core takes it: accepting), or a click that lands while it is
     *  still covered, told before shown (core refuses it once: "Not accepted yet", and Accept is
     *  pressable again). Never a stuck state. */
    @Test
    fun focusBackAndAClickInOneStepIsShownThenAcceptOrOneRefusalNeverStuck() {
        val screen = opened()
        val decor = dialog()!!.window!!.decorView
        focus(decor, false, frame = false)
        assertEquals("covered, the activity still resumed", listOf("hidden"), screen.told.said)
        // Focus back, and the click, with nothing run between.
        val accept = button(decor, "Accept")
        val root = View::class.java.getMethod("getViewRootImpl").invoke(decor)!!
        val one = root.javaClass.methods.firstOrNull { it.name == "windowFocusChanged" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) }
        if (one != null) one.invoke(root, true)
        else root.javaClass.getMethod("windowFocusChanged", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(root, true, true)
        press(accept)
        shadowOf(Looper.getMainLooper()).idle()
        // (Android posts the focus change to the window's thread; the click here is run at once,
        // so either order can be told. Both are allowed; neither is stuck.)
        val told = screen.told.said.toList()
        assertTrue("shown then accept, or accept then shown: $told",
            told == listOf("hidden", "shown", "accept") || told == listOf("hidden", "accept", "shown"))
        screen.state.value = offered(accepting = true, words = "Accepting…") to null
        frames()
        assertFalse("accepting: Accept takes no second press", enabled(button(dialog()!!.window!!.decorView, "Accept")))
        assertTrue("and Later can still be pressed", enabled(button(dialog()!!.window!!.decorView, "Later")))

        // The other order: the click lands while still covered, then the focus comes back.
        screen.state.value = offered() to null
        frames()
        screen.told.said.clear()
        focus(decor, false, frame = false)
        press(button(decor, "Accept"))
        focus(decor, true, frame = false)
        assertEquals("the press told while covered, then shown", listOf("hidden", "accept", "shown"), screen.told.said)
        // Core refuses that press once, in its words; Accept is pressable again.
        screen.state.value = offered(words = "Not accepted yet. Press Accept again.") to null
        frames()
        val again = dialog()!!.window!!.decorView
        assertTrue("core's one refusal is shown", "Not accepted yet. Press Accept again." in texts(again))
        assertTrue("Accept is pressable again: not stuck", enabled(button(again, "Accept")))
        press(button(again, "Accept"))
        assertEquals("accept", screen.told.said.last())
    }

    @Test
    fun laterCanBePressedWhileAnAcceptIsOutAndAcceptCannot() {
        val screen = opened(offered(accepting = true, words = "Accepting…"))
        val decor = dialog()!!.window!!.decorView
        assertTrue("Later is enabled while accepting", enabled(button(decor, "Later")))
        assertFalse("Accept takes no second press while accepting", enabled(button(decor, "Accept")))
        press(button(decor, "Later"))
        assertClosedWithLater(screen, "Later while accepting")
    }

    @Test
    fun theWordsShownAreCores() {
        val screen = opened(offered())
        val decor = dialog()!!.window!!.decorView
        val before = texts(decor)
        assertFalse("no phone wording for accepting", "Accepting…" in before)
        press(button(decor, "Accept"))
        assertEquals(listOf("accept"), screen.told.said)
        // Whatever core says is shown as it is, and only that; the Accept button keeps its name.
        for (words in listOf("Accepting…", "Couldn't reach your Nexus server. Try again.", "Not accepted yet. Press Accept again.",
            "Offline mode is on. Turn it off to accept.", "Words only core would say, 17")) {
            screen.state.value = offered(accepting = words == "Accepting…", words = words) to null
            frames()
            val shown = texts(dialog()!!.window!!.decorView)
            assertTrue("core's words \"$words\" are on the dialog: $shown", words in shown)
            assertEquals("one line of words beside the buttons", before.size + 1, shown.size)
            assertTrue("the button is still Accept", "Accept" in shown)
        }
        screen.state.value = offered() to null
        frames()
        assertEquals("no words from core, no line", before, texts(dialog()!!.window!!.decorView))
    }
}
