package org.medianexus.music.ui.held

import android.app.Application
import android.content.res.Configuration
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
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
import org.medianexus.music.nexus.HeldStatus
import org.medianexus.music.nexus.HeldWords
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.parts.Field
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog

/**
 * **The question about a held listening history** (H1) as it is drawn: when it comes up by itself
 * and when it waits, what each button and the phone's Back tell core, and that it can be read and
 * answered on the smallest screen with the largest type.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeldHistoryQuestionTest {
    @get:Rule val composeAwake = ComposeAwake()

    private class Told : HeldTold {
        val said = mutableListOf<String>()
        override fun keep() { said += "keep" }
        override fun deleteAgain(password: String) { said += "delete:$password" }
        override fun later() { said += "later" }
        override fun turned() { said += "turned" }
    }

    private val told = Told()
    private val place = HeldPlace()
    private val status = mutableStateOf<HeldStatus?>(null)
    private val first = mutableStateOf(true)
    private val typing = mutableStateOf(false)
    private val field = FocusRequester()
    private val made = mutableListOf<ActivityController<ComponentActivity>>()
    private fun held(ask: Boolean = true, working: Boolean = false, words: String? = null, account: String = "7") =
        HeldStatus("b0", account, ask, working, words)

    @Before
    fun pauseChoreographer() {
        // Without pausing Choreographer, an endless animation (TextButton's working spinner) makes
        // scheduleVsync() advance SystemClock and post the next frame immediately inside idle(), so
        // idleFor() loops forever until Robolectric's ShadowTrace fills the heap and kills Compose.
        ShadowChoreographer.setPaused(true)
    }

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
    private fun dialog(): ComponentDialog? = (ShadowDialog.getLatestDialog() as? ComponentDialog)?.takeIf { it.isShowing }
    private fun up() = dialog()!!.window!!.decorView
    private fun texts() = nodes(up()).flatMap(::words)
    private fun button(name: String) = nodes(up()).first { it.config.getOrNull(SemanticsActions.OnClick) != null && name in words(it) }
    private fun press(name: String) { button(name).config[SemanticsActions.OnClick].action!!.invoke(); frames() }
    private fun enabled(name: String) = SemanticsProperties.Disabled !in button(name).config
    private fun box() = nodes(up()).single { it.config.getOrNull(SemanticsActions.SetText) != null }
    private fun type(text: String) { box().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text)); frames() }
    private fun typed() = box().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private fun back() { dialog()!!.onBackPressedDispatcher.onBackPressed(); frames() }

    /** The window's focus as Android gives it (see RecapNoticeTest). */
    private fun focus(decor: View, has: Boolean) {
        val root = View::class.java.getMethod("getViewRootImpl").invoke(decor)!!
        val one = root.javaClass.methods.firstOrNull { it.name == "windowFocusChanged" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) }
        if (one != null) one.invoke(root, has)
        else root.javaClass.getMethod("windowFocusChanged", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(root, has, true)
        frames(50)
    }

    private fun show(controller: ActivityController<ComponentActivity>) = controller.get().setContent {
        NexusTheme(THEMES[0]) {
            Box(Modifier.fillMaxSize().heldSeesTouch(place)) {
                if (typing.value) Field(TextFieldState(), "A field", Modifier.focusRequester(field))
            }
            HeldHistoryQuestion(status.value, place, first.value, told)
        }
    }

    private fun app(window: Boolean = true): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        show(controller)
        frames()
        focus(controller.get().window.decorView, window)
        return controller
    }

    /** It is up, over the plain window, having come by itself. */
    private fun asked(now: HeldStatus = held()): ActivityController<ComponentActivity> {
        val controller = app()
        status.value = now
        frames(2_000)
        assertNotNull("the question is up", dialog())
        focus(up(), true)
        return controller
    }

    // ---- when -----------------------------------------------------------------------------------

    @Test
    fun itComesUpByItselfWithCoresWordsInTheOrderTheyAreRead() {
        asked()
        val order = listOf(HeldWords.title, HeldWords.question, HeldWords.meanwhile, HeldWords.later, HeldWords.delete, HeldWords.keep)
        assertEquals("as a screen reader goes through it", order, texts())
        assertEquals(emptyList<String>(), told.said)
    }

    @Test
    fun itWaitsForAnythingElseThatAsks() {
        first.value = false
        app()
        status.value = held()
        frames(5_000)
        assertNull("the sign-in form, its bar or what the server records comes first", dialog())
        first.value = true
        frames(2_000)
        assertNotNull(dialog())
        first.value = false
        frames()
        assertNull("and it gives way to them", dialog())
        first.value = true
        frames()
        assertNotNull("to be there again after them", dialog())
        assertEquals("with nothing answered", emptyList<String>(), told.said)
    }

    @Test
    fun itWaitsWhileAnotherWindowIsOverTheApp() {
        val controller = app(window = false)
        status.value = held()
        frames(5_000)
        assertNull("a dialog, a sheet, a permission question or the shade is over the app", dialog())
        focus(controller.get().window.decorView, true)
        frames(2_000)
        assertNotNull(dialog())
    }

    @Test
    fun itWaitsWhileTheAppIsNotInFront() {
        val controller = app()
        controller.pause()
        status.value = held()
        frames(5_000)
        assertNull(dialog())
        controller.resume()
        focus(controller.get().window.decorView, true)
        frames(2_000)
        assertNotNull(dialog())
    }

    /** (A phone with keys of its own: the field has them, and no keyboard shows on the screen.) */
    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi-keysexposed-qwerty")
    fun itWaitsWhileAFieldHasTheKeys() {
        typing.value = true
        val controller = app()
        assertEquals(Configuration.KEYBOARD_QWERTY, controller.get().resources.configuration.keyboard)
        field.requestFocus()
        frames()
        status.value = held()
        frames(5_000)
        assertNull("typing", dialog())
        typing.value = false
        frames(2_000)
        assertNotNull(dialog())
    }

    /** A phone without keys: a field left focused with its keyboard put away is nobody typing. */
    @Test
    fun aFieldWithItsKeyboardAwayDoesNotHoldItUp() {
        typing.value = true
        app()
        field.requestFocus()
        frames()
        status.value = held()
        frames(2_000)
        assertNotNull(dialog())
    }

    @Test
    fun itWaitsWhileAFingerIsDownAndAMomentAfter() {
        val controller = app()
        val window = controller.get().window.decorView
        val at = SystemClock.uptimeMillis()
        window.dispatchTouchEvent(MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, 100f, 300f, 0))
        status.value = held()
        frames(3_000)
        assertNull("a finger is on the screen", dialog())
        val now = SystemClock.uptimeMillis()
        window.dispatchTouchEvent(MotionEvent.obtain(at, now, MotionEvent.ACTION_UP, 100f, 300f, 0))
        frames(400)
        assertNull("a moment after, the next press may be on its way", dialog())
        frames(2_000)
        assertNotNull(dialog())
    }

    @Test
    fun openedByThePersonItComesOverAnythingAtOnce() {
        app(window = false)
        status.value = held()
        frames(1_000)
        assertNull(dialog())
        place.opened = true
        frames()
        assertNotNull("opened by the person", dialog())
    }

    /** The press that opens it after "Later" comes before core asks again. */
    @Test
    fun openedAfterLaterItWaitsForCoreToAsk() {
        asked()
        press(HeldWords.later)
        status.value = held(ask = false)
        frames(2_000)
        assertNull(dialog())
        place.opened = true
        frames(1_000)
        assertNull("core does not ask yet", dialog())
        focus(made.last().get().window.decorView, false)
        status.value = held()
        frames()
        assertNotNull("the press stands", dialog())
        press(HeldWords.later)
        status.value = held(ask = false)
        frames()
        status.value = held()
        frames(3_000)
        assertNull("and is used up: by itself it waits again for the plain window", dialog())
    }

    @Test
    fun itGoesWhenCoreNoLongerAsks() {
        for (gone in listOf(null, held(ask = false))) {
            asked()
            status.value = gone
            frames()
            assertNull("$gone", dialog())
        }
    }

    // ---- what is told ---------------------------------------------------------------------------

    @Test
    fun keepAndLaterAreOnePress() {
        asked()
        press(HeldWords.keep)
        press(HeldWords.later)
        assertEquals(listOf("keep", "later"), told.said)
    }

    @Test
    fun theBackGestureIsLaterAndATapOutsideIsNothing() {
        asked()
        val at = SystemClock.uptimeMillis()
        dialog()!!.dispatchTouchEvent(MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, -200f, -200f, 0))
        dialog()!!.dispatchTouchEvent(MotionEvent.obtain(at, at + 50, MotionEvent.ACTION_UP, -200f, -200f, 0))
        frames()
        assertNotNull("a tap beside it answers nothing", dialog())
        assertEquals(emptyList<String>(), told.said)
        back()
        assertEquals(listOf("later"), told.said)
    }

    @Test
    fun deletingAsksForThePasswordWhichIsGoneFromTheBoxAtEveryAnswer() {
        asked()
        press(HeldWords.delete)
        assertEquals("what was said before goes, and nothing is answered yet", listOf("turned"), told.said)
        assertTrue(HeldWords.password in texts())
        assertFalse(HeldWords.question in texts())
        assertFalse("no password, no answer", enabled(HeldWords.delete))
        type("made up")
        press(HeldWords.delete)
        assertEquals(listOf("turned", "delete:made up"), told.said)
        assertEquals("the box is cleared", "", typed())
        status.value = held(words = "That password isn't right.")
        frames()
        assertTrue("why it was not taken", "That password isn't right." in texts())
        type("another")
        told.said.clear()
        press("Back")
        assertEquals("back to the three buttons: what was said goes", listOf("turned"), told.said)
        assertTrue(HeldWords.question in texts())
        press(HeldWords.delete)
        assertEquals("what was typed went with it", "", typed())
        told.said.clear()
        back()
        assertEquals("the phone's Back leads to the three buttons, not away", listOf("turned"), told.said)
        assertTrue(HeldWords.keep in texts())
    }

    @Test
    fun whileAnAnswerIsOnItsWayNothingElseCanBePressed() {
        asked(held(working = true))
        assertTrue(HeldWords.working in texts())
        for (name in listOf(HeldWords.later, HeldWords.delete, HeldWords.keep)) assertFalse(name, enabled(name))
        back()
        assertNotNull("the question stays", dialog())
        assertEquals(emptyList<String>(), told.said)
        status.value = held()
        frames()
        press(HeldWords.delete)
        told.said.clear()
        status.value = held(working = true)
        frames()
        assertFalse(enabled("Back"))
        assertFalse(enabled(HeldWords.delete))
        back()
        assertTrue("still at the password", HeldWords.password in texts())
        assertEquals(emptyList<String>(), told.said)
        status.value = held()
        frames()
        assertTrue("recomposition stays alive after the working spinner", enabled("Back"))
        assertFalse(HeldWords.working in texts())
    }

    /** A rotation makes the screen anew: the question is there again at once, where it was, with
     *  an empty box (a password is in no saved state). */
    @Test
    fun madeAnewItIsWhereItWasWithAnEmptyBox() {
        val controller = asked()
        press(HeldWords.delete)
        type("made up")
        val kept = android.os.Bundle()
        controller.saveInstanceState(kept).pause().stop().destroy()
        val parcel = android.os.Parcel.obtain()
        kept.writeToParcel(parcel, 0)
        val bytes = parcel.marshall()
        parcel.recycle()
        assertFalse("in the saved state", "made up" in bytes.toString(Charsets.UTF_16LE) || "made up" in bytes.toString(Charsets.ISO_8859_1))
        val again = Robolectric.buildActivity(ComponentActivity::class.java).setup(kept)
        made += again
        show(again)
        frames()
        assertTrue(HeldWords.password in texts())
        assertEquals("", typed())
        assertEquals("nothing is answered by it", listOf("turned"), told.said)
    }

    /** Another person signed in on this phone: their own question, from its start. */
    @Test
    fun anotherAccountsQuestionStartsAnew() {
        asked()
        press(HeldWords.delete)
        type("made up")
        status.value = held(account = "8")
        frames(2_000)
        focus(made.last().get().window.decorView, true)
        frames(2_000)
        assertTrue(HeldWords.question in texts())
        press(HeldWords.delete)
        assertEquals("", typed())
    }

    // ---- small screens, large type ------------------------------------------------------------

    /** The on-screen keyboard comes up over the question, this high (mdpi: dp). */
    private var keyboard = 0
    private fun keyboardUp(high: Int) {
        keyboard = high
        val type = androidx.core.view.WindowInsetsCompat.Type.ime()
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(up(), androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(type, androidx.core.graphics.Insets.of(0, 0, 0, high)).setVisible(type, true).build())
        frames(1_000)
    }

    /** Every button can be brought into the window by scrolling, whole, with its words whole; the
     *  password's also while the keyboard is up ([keys] high), without putting it away. */
    private fun everyButtonCanBeReached(keys: Int) {
        RuntimeEnvironmentFont.twice()
        asked(held(words = "Too many password attempts. Try again in 12 seconds."))
        fun check(names: List<String>) {
            for (name in names) {
                val scroll = nodes(up()).firstOrNull { it.config.getOrNull(SemanticsActions.ScrollBy) != null }
                scroll?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, -10_000f)
                frames(1_000)
                var tries = 0
                fun whole(): Boolean {
                    composeRoots(up()).forEach { it.measureAndLayoutForTest() }
                    val node = button(name)
                    val seen = node.boundsInRoot
                    return seen.height >= node.size.height - 1 && seen.width >= node.size.width - 1 && seen.height >= 48 &&
                        node.boundsInWindow.bottom <= up().height - keyboard
                }
                while (!whole() && tries++ < 40) {
                    scroll!!.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 60f)
                    frames(500)
                }
                assertTrue("$name can be brought into view", whole())
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                nodes(up()).first { name in words(it) && it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null }
                    .config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                val layout = layouts.single()
                assertFalse("$name is written whole", layout.didOverflowHeight || (0 until layout.lineCount).any(layout::isLineEllipsized))
            }
        }
        check(listOf(HeldWords.later, HeldWords.delete, HeldWords.keep))
        press(HeldWords.delete)
        type("made up")
        check(listOf("Back", HeldWords.delete))
        keyboardUp(keys)
        assertTrue("what was typed stays", typed().isNotEmpty())
        check(listOf("Back", HeldWords.delete))
        press(HeldWords.delete)
        assertEquals("and it is one press", "delete:made up", told.said.last())
    }

    private object RuntimeEnvironmentFont {
        fun twice() = org.robolectric.RuntimeEnvironment.setFontScale(2f)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun everyButtonCanBeReachedAt320dpWideAndTwiceTheType() = everyButtonCanBeReached(keys = 330)

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun everyButtonCanBeReachedOnItsSideAndTwiceTheType() = everyButtonCanBeReached(keys = 230)

    @Test
    @Config(qualifiers = "w411dp-h640dp-mdpi")
    fun everyButtonCanBeReachedAt640dpHighAndTwiceTheType() = everyButtonCanBeReached(keys = 330)

    /** The longest unconfirmed sentence is laid out whole without clipping at 320 dp x 2.0, and
     *  every action button stays reachable whole. */
    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun longUnconfirmedSentenceAndAllButtonsFitAt320dpTwiceTheType() {
        val longWords = "Your Nexus server didn't answer in time, so your choice may or may not have gone through. Try again in a moment."
        RuntimeEnvironmentFont.twice()
        asked(held(words = longWords))
        assertTrue("long sentence present: ${texts()}", longWords in texts())
        val statusLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        nodes(up()).first { longWords in words(it) && it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null }
            .config[SemanticsActions.GetTextLayoutResult].action!!.invoke(statusLayouts)
        val statusLayout = statusLayouts.single()
        assertFalse("long sentence is not cut off",
            statusLayout.didOverflowHeight || (0 until statusLayout.lineCount).any(statusLayout::isLineEllipsized))
        for (name in listOf(HeldWords.later, HeldWords.delete, HeldWords.keep)) {
            val scroll = nodes(up()).firstOrNull { it.config.getOrNull(SemanticsActions.ScrollBy) != null }
            scroll?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, -10_000f)
            frames(1_000)
            var tries = 0
            fun whole(): Boolean {
                composeRoots(up()).forEach { it.measureAndLayoutForTest() }
                val node = button(name)
                val seen = node.boundsInRoot
                return seen.height >= node.size.height - 1 && seen.width >= node.size.width - 1 && seen.height >= 48 &&
                    node.boundsInWindow.bottom <= up().height
            }
            while (!whole() && tries++ < 40) {
                scroll!!.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 60f)
                frames(500)
            }
            assertTrue("$name reachable whole at 320dp x 2.0", whole())
        }
    }

    /** Leaving the app or recreating the activity while working keeps the box working (Back still
     *  ignored, nothing lost); if core settles while away, returning sees no dialog. */
    @Test
    fun leavingAndReturningWhileWorkingKeepsTheBoxWorkingAndNeverDropsTheAnswer() {
        val controller = asked(held(working = true))
        assertTrue(HeldWords.working in texts())
        back()
        assertNotNull("Back ignored while working", dialog())
        assertEquals(emptyList<String>(), told.said)
        val kept = android.os.Bundle()
        controller.saveInstanceState(kept).pause().stop().destroy()
        val again = Robolectric.buildActivity(ComponentActivity::class.java).setup(kept)
        made += again
        show(again)
        frames()
        assertNotNull("still up and working on return", dialog())
        assertTrue(HeldWords.working in texts())
        for (name in listOf(HeldWords.later, HeldWords.delete, HeldWords.keep)) assertFalse(name, enabled(name))
        back()
        assertEquals(emptyList<String>(), told.said)
        // If core settles while the activity is stopped, returning sees the dialog gone.
        again.pause().stop()
        frames()
        status.value = null
        again.start().resume()
        frames()
        assertNull("settled while away", dialog())
    }
}
