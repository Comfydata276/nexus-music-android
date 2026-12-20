package org.medianexus.music.ui.settings

import android.app.Application
import android.os.Looper
import android.os.SystemClock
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
import androidx.compose.ui.state.ToggleableState
import java.util.concurrent.TimeUnit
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
import org.medianexus.music.nexus.FakeRecapBridge
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.RecapChoiceView
import org.medianexus.music.nexus.RecapPress
import org.medianexus.music.nexus.RecapPressGate
import org.medianexus.music.nexus.RecapStatus
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.held.HeldPlace
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog

/**
 * A2 stage 1: the one-time notice and the two switches at a server that takes choices, drawn from
 * core's view (here [FakeRecapBridge], as core's bridge gives it) and telling core every press.
 * The notice opens through the same host as the recap notice opens by itself (after the sign-in's
 * screens, over the plain window, never while a car is connected, kept through a recreation).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
class RecapChoiceTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val scope = FakeRecapBridge.SCOPE
    private val words = FakeRecapBridge.words
    private fun state(recording: String?, putOff: Boolean = false, working: Boolean = false, notSaved: Boolean = false, inComparisons: Boolean = true) =
        FakeRecapBridge.State(scope, recording, putOff, working, notSaved, inComparisons)

    private class Told : RecapNoticeTold {
        val said = mutableListOf<String>()
        override fun wanted() { said += "wanted" }
        override fun unwanted() { said += "unwanted" }
        override fun refresh(scope: JournalScope) { said += "refresh" }
        override fun accept(scope: JournalScope) { said += "accept" }
        override fun later() { said += "later" }
        override fun hidden() { said += "hidden" }
        override fun shown() { said += "shown" }
    }

    private val told = Told()
    private val pressed = mutableListOf<RecapPress>()
    /** As Nexus: a write press is let through by the gate, told in the next core turn, and freed by
     *  a view published from a later turn ([show]) with nothing working. */
    private val gate = RecapPressGate()
    private var turn = 0L
    private val chooser = object : RecapChooser {
        override fun choose(scope: JournalScope, press: RecapPress) {
            if (scope != this@RecapChoiceTest.scope || !gate.take(press)) return
            if (press.writes) gate.told(++turn)
            pressed += press
        }
        override val busy = gate.busy
    }
    private val offer = RecapOffer()
    private val place = HeldPlace()
    private val status = mutableStateOf<RecapStatus?>(null)
    private val choice = mutableStateOf<RecapChoiceView?>(null)
    private val first = mutableStateOf(true)
    private val heldQuiet = mutableStateOf(true)
    private val carConnected = mutableStateOf<Boolean?>(null)
    private val carSettled = mutableStateOf(true)
    private val made = mutableListOf<ActivityController<out ComponentActivity>>()

    private class RecreatingActivity : ComponentActivity() {
        var recreating = false
        override fun isChangingConfigurations(): Boolean = recreating
    }

    @Before
    fun pauseChoreographer() = ShadowChoreographer.setPaused(true)

    @After
    fun end() {
        try {
            for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
            frames()
        } finally {
            ShadowChoreographer.setPaused(false)
        }
    }

    private fun frames(millis: Long = 200) {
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

    private fun composeRoots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { composeRoots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun nodes(view: View) = composeRoots(view).flatMap { nodes(it.semanticsOwner.rootSemanticsNode) }
    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun dialogs() = ShadowDialog.getShownDialogs().filterIsInstance<ComponentDialog>().filter { it.isShowing }
    private fun dialog(): ComponentDialog? = (ShadowDialog.getLatestDialog() as? ComponentDialog)?.takeIf { it.isShowing }
    private fun up() = dialog()!!.window!!.decorView
    private fun texts(view: View = up()) = nodes(view).flatMap(::words)
    /** One of the lines drawn (the lines under a switch are one text, one line each). */
    private fun says(view: View, line: String) = nodes(view).flatMap(::words).any { line in it.lines() }
    private fun button(view: View, name: String) = nodes(view).first { it.config.getOrNull(SemanticsActions.OnClick) != null && name in words(it) }
    private fun enabled(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Disabled) == null
    private fun press(name: String, view: View = up()) {
        button(view, name).config[SemanticsActions.OnClick].action!!.invoke()
        frames()
    }
    private fun switch(view: View, label: String) = nodes(view).firstOrNull {
        it.config.getOrNull(SemanticsProperties.Role) == androidx.compose.ui.semantics.Role.Switch &&
            label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }
    /** The switch named [label], asserted there. */
    private fun shown(view: View, label: String): SemanticsNode {
        val node = switch(view, label)
        assertNotNull("the $label switch is shown", node)
        return node!!
    }
    private fun position(view: View, label: String) = shown(view, label).config[SemanticsProperties.ToggleableState]
    private fun flip(view: View, label: String) {
        shown(view, label).config[SemanticsActions.OnClick].action!!.invoke()
        frames()
    }

    /** The window's focus as Android gives it (see RecapNoticeTest). */
    private fun focus(decor: View, has: Boolean) {
        val root = View::class.java.getMethod("getViewRootImpl").invoke(decor)!!
        val one = root.javaClass.methods.firstOrNull { it.name == "windowFocusChanged" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) }
        if (one != null) one.invoke(root, has)
        else root.javaClass.getMethod("windowFocusChanged", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(root, has, true)
        frames(50)
    }

    private fun <A : ComponentActivity> app(type: Class<A>, settings: Boolean): ActivityController<A> {
        val controller = Robolectric.buildActivity(type).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                if (settings) RecordingSetting(status.value, told, seen = offer::seen, choice = choice.value, choose = chooser,
                    noticeUp = offer.choiceShown == scope)
                RecapNoticeByItself(status.value, offer, first.value, heldQuiet.value, place, told, carConnected.value, carSettled.value, choice.value, chooser)
            }
        }
        frames()
        focus(controller.get().window.decorView, true)
        return controller
    }

    private fun app(settings: Boolean = false) = app(ComponentActivity::class.java, settings)

    private fun show(state: FakeRecapBridge.State) {
        status.value = FakeRecapBridge.status(scope, state.recording)
        choice.value = state.view()
        gate.published(++turn, state.view())
    }

    /** Not told: it came up by itself, over the plain window, in front. */
    private fun cameUp(): ActivityController<ComponentActivity> {
        val controller = app()
        show(state("not_told"))
        frames(2_000)
        assertNotNull("the notice opened by itself", dialog())
        focus(up(), true)
        return controller
    }

    // The one-time notice.

    @Test
    fun notToldOpensByItselfInCoresWordsWithThreeButtons() {
        cameUp()
        val texts = texts()
        assertTrue("its title, core's", words.title in texts)
        assertTrue("its body, core's, every paragraph", words.body.split("\n\n").all { it in texts })
        for (name in listOf(words.ok, words.switchOff, words.read)) assertTrue("button $name", name in texts && enabled(button(up(), name)))
        assertFalse("never the old notice's Accept", "Accept" in texts || "Later" in texts)
        assertEquals("nothing pressed by opening", emptyList<RecapPress>(), pressed)
    }

    @Test
    fun okIsToldAndTheNoticeStaysUntilCoreSaysItIsSettled() {
        cameUp()
        press(words.ok)
        assertEquals(listOf(RecapPress.OK), pressed)
        assertNotNull("up until core's answer", dialog())
        show(state("not_told", working = true))
        frames()
        assertNotNull("still up while the press is out", dialog())
        show(state("on"))
        frames(3_000)
        assertNull("settled: gone, and not again", dialog())
    }

    @Test
    fun switchOffIsToldAndTheNoticeGoesOnCoresAnswer() {
        cameUp()
        press(words.switchOff)
        assertEquals(listOf(RecapPress.SWITCH_OFF), pressed)
        show(state("off"))
        frames(3_000)
        assertNull(dialog())
    }

    @Test
    fun aPressOutTakesNoSecondPressAndSaysSaving() {
        cameUp()
        show(state("not_told", working = true))
        frames()
        assertTrue("core's saving word", words.saving in texts())
        for (name in listOf(words.ok, words.switchOff)) assertFalse("$name takes no press", enabled(button(up(), name)))
        assertEquals(emptyList<RecapPress>(), pressed)
    }

    @Test
    fun aFailureShowsCoresLineAndTheNoticeStays() {
        cameUp()
        press(words.ok)
        show(state("not_told", notSaved = true))
        frames(2_000)
        assertNotNull("the notice stays", dialog())
        assertTrue("core's line", FakeRecapBridge.NOT_SAVED in texts())
        assertTrue("OK can be pressed again", enabled(button(up(), words.ok)))
    }

    @Test
    fun backTellsClosedAndItDoesNotReopenBeforeCoreAnswers() {
        cameUp()
        dialog()!!.onBackPressedDispatcher.onBackPressed()
        frames()
        assertNull("gone", dialog())
        assertEquals(listOf(RecapPress.CLOSED), pressed)
        frames(3_000)
        assertNull("not again while core's view is unchanged", dialog())
        show(state("not_told", putOff = true))
        frames(3_000)
        assertNull("put off for the run by core", dialog())
        assertEquals(listOf(RecapPress.CLOSED), pressed)
    }

    @Test
    fun readOpensWhatIsRecordedAndSettlesNothing() {
        cameUp()
        press(words.read)
        val recorded = dialogs().map { it.window!!.decorView }.firstOrNull { "This server records what you play." in texts(it) }
        assertNotNull("the existing text opens", recorded)
        assertFalse("with no Accept in it", "Accept" in texts(recorded!!))
        assertEquals("nothing told", emptyList<RecapPress>(), pressed)
        press("Done", recorded)
        assertNotNull("the notice is still there", dialogs().map { it.window!!.decorView }.firstOrNull { words.title in texts(it) })
    }

    @Test
    fun nothingButNotToldOpensIt() {
        app()
        for (state in listOf(state(null), state("on"), state("accepted"), state("off"), state("not_told", putOff = true))) {
            show(state)
            frames(2_000)
            assertNull("not for $state", dialog())
        }
        assertEquals(emptyList<RecapPress>(), pressed)
    }

    @Test
    fun neverOpensWhileTheCarIsConnected() {
        carConnected.value = true
        app()
        show(state("not_told"))
        frames(5_000)
        assertNull("not in the car", dialog())
        carConnected.value = false
        frames(2_000)
        assertNotNull("after the car, through the wait", dialog())
        assertEquals(emptyList<RecapPress>(), pressed)
    }

    @Test
    fun hiddenBySignInScreensComesBackThroughTheWaitTellingNothing() {
        cameUp()
        first.value = false
        frames()
        assertNull("hidden", dialog())
        first.value = true
        frames(100)
        assertNull("not at once: through the wait", dialog())
        frames(2_000)
        assertNotNull("back through the wait", dialog())
        assertEquals(emptyList<RecapPress>(), pressed)
    }

    @Test
    fun aRecreationWithOkOutKeepsItAndTellsNothing() {
        val before = app(RecreatingActivity::class.java, settings = false)
        show(state("not_told"))
        frames(2_000)
        assertNotNull("opened by itself", dialog())
        focus(up(), true)
        press(words.ok)
        show(state("not_told", working = true))
        frames()
        pressed.clear()
        before.get().recreating = true
        before.pause().stop().destroy()
        frames()
        assertEquals("a recreation is not a close", emptyList<RecapPress>(), pressed)
        app()
        frames()
        assertNotNull("up again at once in the new screen", dialog())
        assertTrue("still saving", words.saving in texts())
        show(state("on"))
        frames()
        assertNull(dialog())
    }

    @Test
    fun theActivityFinishingTellsClosed() {
        val controller = cameUp()
        controller.get().finish()
        controller.pause().stop().destroy()
        frames()
        assertEquals(listOf(RecapPress.CLOSED), pressed)
    }

    @Test
    fun aServerWithoutChoicesKeepsTodaysNotice() {
        app()
        status.value = RecapStatus(scope, confirmed = false, notice = "What is recorded\n\nYour plays.", accepting = false, accountFull = false,
            row = "offered", rowWords = "Row: offered", readable = true)
        frames(2_000)
        assertNotNull(dialog())
        assertTrue("Later and Accept, as today", "Later" in texts() && "Accept" in texts())
    }

    /** R-A2P round 2, item 3: as below, for a server without choices: the old Later / Accept
     *  notice, opened by itself, is not made again in the car by a recreation; it comes back only
     *  through the wait once the car is gone. */
    @Test
    fun aRecreationWithTheCarConnectedMakesNoWindowForTheOldNotice() {
        val before = app(RecreatingActivity::class.java, settings = false)
        status.value = RecapStatus(scope, confirmed = false, notice = "What is recorded\n\nYour plays.", accepting = false, accountFull = false,
            row = "offered", rowWords = "Row: offered", readable = true)
        frames(2_000)
        assertNotNull("opened by itself", dialog())
        carConnected.value = true
        before.get().recreating = true
        before.pause().stop().destroy()
        frames()
        app()
        frames(3_000)
        assertNull("no window made while the car is connected", dialog())
        assertNull("the ownership is let go", offer.open)
        carConnected.value = false
        frames(100)
        assertNull("not at once: through the wait", dialog())
        frames(2_000)
        assertNotNull("back through the wait", dialog())
        assertTrue("Later and Accept, as before", "Later" in texts() && "Accept" in texts())
    }

    /** R-A2P must fix 1: notice up, Android Auto connects, the text size changes: the new screen
     *  finds the notice still owned in Graph, and must not make its window in the car. It tells
     *  nothing (the press out stays out) and comes back only through the wait. */
    @Test
    fun aRecreationWithTheCarConnectedMakesNoWindow() {
        val before = app(RecreatingActivity::class.java, settings = false)
        show(state("not_told"))
        frames(2_000)
        assertNotNull("opened by itself", dialog())
        focus(up(), true)
        press(words.ok)
        show(state("not_told", working = true))
        frames()
        pressed.clear()
        carConnected.value = true
        before.get().recreating = true
        before.pause().stop().destroy()
        frames()
        app()
        frames(3_000)
        assertNull("no window made while the car is connected", dialog())
        assertNull("the ownership is let go", offer.choiceOpen)
        assertEquals("nothing told: no Closed, the press stays out", emptyList<RecapPress>(), pressed)
        carConnected.value = false
        frames(100)
        assertNull("not at once: through the wait", dialog())
        frames(2_000)
        assertNotNull("back through the wait", dialog())
        assertTrue("the press is still out", words.saving in texts())
    }

    /** As above, the held-history question asking when the screen is made anew. */
    @Test
    fun aRecreationWhileTheHeldQuestionAsksMakesNoWindow() {
        val before = app(RecreatingActivity::class.java, settings = false)
        show(state("not_told"))
        frames(2_000)
        assertNotNull("opened by itself", dialog())
        heldQuiet.value = false
        before.get().recreating = true
        before.pause().stop().destroy()
        frames()
        app()
        frames(3_000)
        assertNull("the held question goes first", dialog())
        heldQuiet.value = true
        frames(2_000)
        assertNotNull("then through the wait", dialog())
        assertEquals(emptyList<RecapPress>(), pressed)
    }

    /** The wait ends and, in the same frame, the car connects: the window is not made. */
    @Test
    fun theFrameThatWouldMakeTheWindowChecksTheCarAgain() {
        app()
        show(state("not_told"))
        frames(100)
        assertNull(dialog())
        carConnected.value = true
        offer.choiceOpens(scope)
        frames()
        assertNull("not made in the car", dialog())
        assertNull("let go", offer.choiceOpen)
        carConnected.value = false
        frames(2_000)
        assertNotNull(dialog())
    }

    /** A car state not yet settled at a restore is not "no car": through the wait (bounded). */
    @Test
    fun aRestoreBeforeTheCarIsKnownGoesThroughTheWait() {
        app()
        carConnected.value = null
        carSettled.value = false
        show(state("not_told"))
        offer.choiceOpens(scope)
        frames()
        assertNull("not made before the car is known", dialog())
        frames(CAR_SETTLE_WAIT_MS + 1_500)
        assertNotNull("after the bound, through the wait", dialog())
    }

    /** The view lost (a server answer without choices, another account): what was open goes, and
     *  the same account's notice comes back only through the wait. */
    @Test
    fun aLostViewLetsGoOfTheNotice() {
        cameUp()
        choice.value = null
        frames()
        assertNull(dialog())
        assertNull("let go", offer.choiceOpen)
        show(state("not_told"))
        frames(100)
        assertNull("not at once", dialog())
        frames(2_000)
        assertNotNull("through the wait", dialog())
    }

    /** R-A2P must fix 2: two quick taps with the first answer held: told once. A failed answer
     *  frees it, even when it comes back equal to the view before. */
    @Test
    fun twoQuickTapsAreToldOnce() {
        cameUp()
        val ok = button(up(), words.ok).config[SemanticsActions.OnClick].action!!
        ok.invoke()
        ok.invoke()
        frames()
        assertEquals("one write press", listOf(RecapPress.OK), pressed)
        assertFalse("OK takes no press until the answer", enabled(button(up(), words.ok)))
        assertTrue("Read still opens", enabled(button(up(), words.read)))
        show(state("not_told", notSaved = true))
        frames()
        assertTrue("answered (failed): OK again", enabled(button(up(), words.ok)))
        press(words.ok)
        show(state("not_told", notSaved = true))
        frames()
        press(words.ok)
        assertEquals("freed by an answer equal to the view before", listOf(RecapPress.OK, RecapPress.OK, RecapPress.OK), pressed)
        dialog()!!.onBackPressedDispatcher.onBackPressed()
        frames()
        assertEquals("Closed is never held back", RecapPress.CLOSED, pressed.last())
    }

    /** The failure line is said on the notice while it is up, and under the switch only when not. */
    @Test
    fun theFailureLineIsOnTheNoticeWhileItIsUp() {
        val decor = app(settings = true).get().window.decorView
        show(state("not_told"))
        frames(2_000)
        assertNotNull(dialog())
        focus(up(), true)
        press(words.ok)
        show(state("not_told", notSaved = true))
        frames()
        assertTrue("on the notice", FakeRecapBridge.NOT_SAVED in texts())
        assertFalse("not under the switch while the notice is up", says(decor, FakeRecapBridge.NOT_SAVED))
        dialog()!!.onBackPressedDispatcher.onBackPressed()
        show(state("not_told", putOff = true, notSaved = true))
        frames()
        assertNull(dialog())
        assertTrue("under the switch once the notice is gone", says(decor, FakeRecapBridge.NOT_SAVED))
    }

    // Settings, About.

    @Test
    fun notKnownShowsTheRowWithoutAPositionAndCoresLine() {
        val decor = app(settings = true).get().window.decorView
        show(state(null))
        frames()
        val texts = texts(decor)
        assertTrue(words.recordingRow in texts)
        assertTrue("core's why", says(decor, FakeRecapBridge.CHECKING))
        assertNull("no position", switch(decor, words.recordingRow))
        assertNull("no comparisons", switch(decor, words.comparisonsRow))
        assertFalse("never the old row's words", "Couldn't reach your Nexus server." in texts)
    }

    @Test
    fun onTellsSwitchOffAndKeepsItsPlaceUntilCoreAnswers() {
        val decor = app(settings = true).get().window.decorView
        show(state("on"))
        frames()
        assertTrue(says(decor, words.recordingLine))
        assertEquals(ToggleableState.On, position(decor, words.recordingRow))
        flip(decor, words.recordingRow)
        assertEquals(listOf(RecapPress.SWITCH_OFF), pressed)
        assertEquals("the server's answer, never the press", ToggleableState.On, position(decor, words.recordingRow))
        show(state("off"))
        frames()
        assertEquals(ToggleableState.Off, position(decor, words.recordingRow))
    }

    @Test
    fun offTellsSwitchOnAndShowsNoComparisons() {
        val decor = app(settings = true).get().window.decorView
        show(state("off"))
        frames()
        assertEquals(ToggleableState.Off, position(decor, words.recordingRow))
        assertNull("comparisons only while recording", switch(decor, words.comparisonsRow))
        flip(decor, words.recordingRow)
        assertEquals(listOf(RecapPress.SWITCH_ON), pressed)
    }

    @Test
    fun notToldShowsOffAndAcceptedShowsOn() {
        val decor = app(settings = true).get().window.decorView
        show(state("not_told", putOff = true))
        frames()
        assertEquals(ToggleableState.Off, position(decor, words.recordingRow))
        show(state("accepted"))
        frames()
        assertEquals(ToggleableState.On, position(decor, words.recordingRow))
    }

    @Test
    fun comparisonsInAndOut() {
        val decor = app(settings = true).get().window.decorView
        show(state("accepted"))
        frames()
        assertEquals(ToggleableState.On, position(decor, words.comparisonsRow))
        flip(decor, words.comparisonsRow)
        show(state("accepted", inComparisons = false))
        frames()
        assertEquals(ToggleableState.Off, position(decor, words.comparisonsRow))
        flip(decor, words.comparisonsRow)
        assertEquals(listOf(RecapPress.LEAVE_COMPARISONS, RecapPress.REJOIN_COMPARISONS), pressed)
    }

    @Test
    fun aPressOutTakesNoPressOnEitherSwitch() {
        val decor = app(settings = true).get().window.decorView
        show(state("on", working = true))
        frames()
        assertTrue(says(decor, words.saving))
        assertFalse(enabled(shown(decor, words.recordingRow)))
        assertFalse(enabled(shown(decor, words.comparisonsRow)))
    }

    @Test
    fun aFailureShowsCoresLineUnderTheSwitch() {
        val decor = app(settings = true).get().window.decorView
        show(state("on", notSaved = true))
        frames()
        assertTrue(says(decor, FakeRecapBridge.NOT_SAVED))
        assertEquals(ToggleableState.On, position(decor, words.recordingRow))
    }

    @Test
    fun readInSettingsOpensWhatIsRecordedWithNoAccept() {
        val decor = app(settings = true).get().window.decorView
        show(state("on"))
        frames()
        assertTrue("the row is titled with the first line of core's words.recorded",
            "What this server records" in texts(decor))
        press(words.read, decor)   // the button beside it: core's words.read
        assertNotNull(dialog())
        assertTrue("the page keeps its own heading", "What this server records" in texts())
        assertTrue("This server records what you play." in texts())
        assertFalse("Accept" in texts())
        assertEquals(emptyList<RecapPress>(), pressed)
    }

    @Test
    fun theSectionStillTellsCoreItIsInView() {
        app(settings = true)
        show(state("on"))
        frames()
        assertTrue("wanted, as the recap row tells it", "wanted" in told.said)
    }

    @Test
    fun aServerWithoutChoicesKeepsTodaysRow() {
        val decor = app(settings = true).get().window.decorView
        status.value = RecapStatus(scope, confirmed = false, notice = "What is recorded\n\nYour plays.", accepting = false, accountFull = false,
            row = "offered", rowWords = "Row: offered", readable = true)
        frames()
        assertTrue("today's row", "Row: offered" in texts(decor))
        assertNull(switch(decor, words.recordingRow))
    }
}
