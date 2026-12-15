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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.ui.ComposeAwake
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
 * **The password sheet of Settings' "Delete history"** (P106): its Cancel and "Delete history" can be
 * reached with the on-screen keyboard up, on the smallest screen and on its side with the largest
 * type, as the held history's question's can (H1p); a tap beside it and the phone's Back still do
 * nothing to it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeleteHistorySheetTest {
    @get:Rule val composeAwake = ComposeAwake()

    private val said = mutableListOf<String>()
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun end() {
        for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
        frames()
    }

    private fun frames(millis: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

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
    private fun button(name: String) = nodes(up()).first { it.config.getOrNull(SemanticsActions.OnClick) != null && name in words(it) }
    private fun press(name: String) { button(name).config[SemanticsActions.OnClick].action!!.invoke(); frames() }
    private fun box() = nodes(up()).single { it.config.getOrNull(SemanticsActions.SetText) != null }
    private fun type(text: String) { box().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text)); frames() }
    private fun typed() = box().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun open() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                DeleteHistory(working = false, words = "", wait = 0L, waitUntil = 0L,
                    close = { said += "close" }, delete = { said += "delete:$it" })
            }
        }
        frames(1_000)
        assertNotNull("the sheet is up", dialog())
    }

    /** The on-screen keyboard comes up over the sheet, this high (mdpi: dp). */
    private var keyboard = 0
    private fun keyboardUp(high: Int) {
        keyboard = high
        val type = androidx.core.view.WindowInsetsCompat.Type.ime()
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(up(), androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(type, androidx.core.graphics.Insets.of(0, 0, 0, high)).setVisible(type, true).build())
        frames(1_000)
    }

    /** Each button brought whole into the window by scrolling, above the keyboard, its words whole. */
    private fun check(names: List<String>) {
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
                scroll?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, 60f)
                frames(500)
            }
            assertTrue("$name can be brought into view above the keyboard", whole())
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            nodes(up()).first { name in words(it) && it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null }
                .config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val layout = layouts.single()
            assertFalse("$name is written whole", layout.didOverflowHeight || (0 until layout.lineCount).any(layout::isLineEllipsized))
        }
    }

    private fun everyButtonCanBeReached(keys: Int) {
        RuntimeEnvironment.setFontScale(2f)
        open()
        type("made up")
        check(listOf("Cancel", "Delete history"))
        keyboardUp(keys)
        assertTrue("what was typed stays", typed().isNotEmpty())
        check(listOf("Cancel", "Delete history"))
        press("Delete history")
        assertEquals("and it is one press", listOf("delete:made up"), said)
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

    /** As before the keyboard's change: neither a tap beside the sheet nor the phone's Back closes
     *  it (a password half typed is not thrown away by a slip); Cancel does. */
    @Test
    fun aTapBesideItAndBackDoNothingCancelCloses() {
        open()
        type("made up")
        val at = SystemClock.uptimeMillis()
        for ((x, y) in listOf(-200f to -200f, 2f to 2f)) {
            dialog()!!.dispatchTouchEvent(MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, x, y, 0))
            dialog()!!.dispatchTouchEvent(MotionEvent.obtain(at, at + 50, MotionEvent.ACTION_UP, x, y, 0))
            frames()
        }
        assertNotNull("a tap beside it leaves it up", dialog())
        dialog()!!.onBackPressedDispatcher.onBackPressed()
        frames()
        assertNotNull("Back leaves it up", dialog())
        assertEquals("nothing was said", emptyList<String>(), said)
        assertTrue("what was typed stays", typed().isNotEmpty())
        press("Cancel")
        assertEquals(listOf("close"), said)
    }
}
