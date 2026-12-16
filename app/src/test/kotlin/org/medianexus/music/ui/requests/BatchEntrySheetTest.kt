package org.medianexus.music.ui.requests

import android.app.Application
import android.os.Looper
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
 * **The manual batch-request dialog** (N2): its Cancel and "Request" buttons can be reached
 * without being clipped or hidden behind the on-screen keyboard, at 320 dp wide, 640 dp high,
 * and on its side with twice the type, matching the delete-history sheets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatchEntrySheetTest {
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

    private fun open(includeSingles: Boolean = true, savingPreference: Boolean = false) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                BatchEntry(
                    includeSingles = includeSingles,
                    savingPreference = savingPreference,
                    setSingles = { said += "singles:$it" },
                    close = { said += "close" },
                    submit = { said += "submit:$it" },
                )
            }
        }
        frames(1_000)
        assertNotNull("the dialog is up", dialog())
    }

    /** The on-screen keyboard comes up over the dialog, this high (mdpi: dp). */
    private var keyboard = 0
    private fun keyboardUp(high: Int) {
        keyboard = high
        val type = androidx.core.view.WindowInsetsCompat.Type.ime()
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(
            up(),
            androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(type, androidx.core.graphics.Insets.of(0, 0, 0, high)).setVisible(type, true).build(),
        )
        frames(1_000)
    }

    /** Each button brought whole into the window by scrolling, above the keyboard, its words whole. */
    private fun check(names: List<String>) {
        for (name in names) {
            val scroll = nodes(up()).firstOrNull {
                it.config.getOrNull(SemanticsActions.ScrollBy) != null &&
                    it.config.getOrNull(SemanticsActions.SetText) == null
            }
            scroll?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, -10_000f)
            frames(1_000)
            var tries = 0
            fun whole(): Boolean {
                composeRoots(up()).forEach { it.measureAndLayoutForTest() }
                val node = button(name)
                val seen = node.boundsInRoot
                return seen.height >= node.size.height - 1 && seen.width >= node.size.width - 1 && seen.height >= 48 &&
                    node.boundsInWindow.top >= 0f &&
                    node.boundsInWindow.bottom <= up().height - keyboard &&
                    node.boundsInWindow.left >= 0f &&
                    node.boundsInWindow.right <= up().width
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
        val lines = "Paper Lanterns | First Light | Lantern Season\nJuniper Vale | Slow Rivers | Lullaby"
        type(lines)
        check(listOf("Cancel", "Request"))
        keyboardUp(keys)
        assertEquals("what was typed stays", lines, typed())
        check(listOf("Cancel", "Request"))
        press("Request")
        assertEquals("and it is one press", listOf("submit:$lines"), said)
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

    /** Cancel and Back close the dialog; Request stays disabled while the box is blank. */
    @Test
    fun backAndCancelCloseAndRequestNeedsText() {
        open()
        assertNotNull("Request is disabled while blank", button("Request").config.getOrNull(SemanticsProperties.Disabled))
        dialog()!!.onBackPressedDispatcher.onBackPressed()
        frames()
        assertEquals(listOf("close"), said)
        said.clear()
        press("Cancel")
        assertEquals(listOf("close"), said)
    }
}
