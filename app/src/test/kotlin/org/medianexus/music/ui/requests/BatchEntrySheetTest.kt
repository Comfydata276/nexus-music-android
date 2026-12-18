package org.medianexus.music.ui.requests

import android.app.Application
import android.content.res.Configuration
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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

    private fun resizeAndTurn(controller: ActivityController<ComponentActivity>, w: Int, h: Int) {
        val landscape = w > h
        RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-${if (landscape) "land" else "port"}-mdpi")
        val activity = controller.get()
        val cfg = Configuration(activity.resources.configuration).apply {
            screenWidthDp = w
            screenHeightDp = h
            orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        }
        activity.onConfigurationChanged(cfg)
        for (decor in listOfNotNull(activity.window.decorView, dialog()?.window?.decorView)) {
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            decor.layout(0, 0, w, h)
            composeRoots(decor).forEach { it.measureAndLayoutForTest() }
        }
        frames(600)
        for (decor in listOfNotNull(activity.window.decorView, dialog()?.window?.decorView)) {
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            decor.layout(0, 0, w, h)
            composeRoots(decor).forEach { it.measureAndLayoutForTest() }
        }
    }

    /** Turning portrait <-> landscape keeps the same dialog window, typed text, cursor, and focus state. */
    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun turningPreservesDialogFocusTextAndCursorAndKeepsUnfocusedUnfocused() {
        open()
        val controller = made.last()
        val dialogBefore = dialog()!!
        box().config[SemanticsActions.RequestFocus].action!!.invoke()
        frames(200)
        type("Alpha Beta")
        box().config[SemanticsActions.SetSelection].action!!.invoke(6, 6, false)
        frames(200)
        assertEquals(true, box().config.getOrNull(SemanticsProperties.Focused))
        assertEquals("Alpha Beta", typed())
        assertEquals(TextRange(6), box().config.getOrNull(SemanticsProperties.TextSelectionRange))
        assertTrue(
            "starts upright (Cancel below field)",
            button("Cancel").boundsInWindow.top >= box().boundsInWindow.bottom - 1f,
        )

        // Portrait -> landscape (switches upright -> sideways)
        resizeAndTurn(controller, 640, 360)
        assertSame("same dialog window must stay open across turn", dialogBefore, dialog())
        assertTrue(
            "turned to sideways layout (Cancel beside field)",
            button("Cancel").boundsInWindow.left >= box().boundsInWindow.right - 1f,
        )
        assertEquals("typed text survives turn", "Alpha Beta", typed())
        assertEquals("cursor survives turn", TextRange(6), box().config.getOrNull(SemanticsProperties.TextSelectionRange))
        assertEquals("focus survives portrait -> landscape turn", true, box().config.getOrNull(SemanticsProperties.Focused))

        // Landscape -> portrait (switches sideways -> upright)
        resizeAndTurn(controller, 360, 640)
        assertSame("same dialog window must stay open on return turn", dialogBefore, dialog())
        assertTrue(
            "returned to upright layout (Cancel below field)",
            button("Cancel").boundsInWindow.top >= box().boundsInWindow.bottom - 1f,
        )
        assertEquals("typed text survives return turn", "Alpha Beta", typed())
        assertEquals("cursor survives return turn", TextRange(6), box().config.getOrNull(SemanticsProperties.TextSelectionRange))
        assertEquals("focus survives landscape -> portrait turn", true, box().config.getOrNull(SemanticsProperties.Focused))

        // Turning when unfocused must not steal focus.
        controller.pause().stop().destroy()
        frames()
        open()
        val controller2 = made.last()
        val dialog2 = dialog()!!
        assertFalse("initially unfocused", box().config.getOrNull(SemanticsProperties.Focused) == true)
        assertTrue(
            "unfocused dialog starts upright (Cancel below field)",
            button("Cancel").boundsInWindow.top >= box().boundsInWindow.bottom - 1f,
        )
        resizeAndTurn(controller2, 640, 360)
        assertSame(dialog2, dialog())
        assertTrue(
            "unfocused dialog turned to sideways (Cancel beside field)",
            button("Cancel").boundsInWindow.left >= box().boundsInWindow.right - 1f,
        )
        assertFalse("stays unfocused after turn", box().config.getOrNull(SemanticsProperties.Focused) == true)
    }

    /** Narrow split-screen (width > height, height < 480 dp, width < 560 dp) keeps upright layout. */
    @Test
    @Config(qualifiers = "w411dp-h365dp-land-mdpi")
    fun narrowSplitScreenUsesUprightLayoutSoButtonsDoNotCrushField() {
        for (scale in listOf(1.0f, 2.0f)) {
            RuntimeEnvironment.setFontScale(scale)
            open()
            val fieldBounds = box().boundsInWindow
            assertTrue(
                "at scale=$scale field must keep generous width (was ${fieldBounds.width} dp)",
                fieldBounds.width >= 240f,
            )
            // Bring Cancel into view (at 2.0x in 365 dp height it sits below the fold in the upright scroll).
            check(listOf("Cancel", "Request"))
            val cancelBounds = button("Cancel").boundsInWindow
            assertTrue(
                "at scale=$scale narrow split screen must not place Cancel to the right of the field (cancel=$cancelBounds, field=$fieldBounds)",
                cancelBounds.left < fieldBounds.right - 1f,
            )
            if (scale == 1.0f) {
                assertTrue(
                    "at scale=1.0 Cancel sits directly below field (cancel=$cancelBounds, field=$fieldBounds)",
                    cancelBounds.top >= fieldBounds.bottom - 1f,
                )
            }
            made.last().pause().stop().destroy()
            frames()
        }
    }

    /** Tablet on its side (wide and tall) stays upright when the keyboard brings safe height under 480 dp. */
    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun tabletOnItsSideStaysUprightWhenKeyboardOpens() {
        RuntimeEnvironment.setFontScale(1.0f)
        open()
        val fieldBefore = box().boundsInWindow
        val cancelBefore = button("Cancel").boundsInWindow
        assertTrue(
            "tablet with keyboard down starts upright (Cancel below field: cancel=$cancelBefore, field=$fieldBefore)",
            cancelBefore.top >= fieldBefore.bottom - 1f,
        )

        // Keyboard (360 dp) + system bars (24 dp top, 24 dp bottom) push safeDrawing height to 416 dp (< 480 dp),
        // while height without the keyboard stays 752 dp (>= 480 dp): box must stay upright.
        keyboard = 360
        val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
        val bars = androidx.core.view.WindowInsetsCompat.Type.systemBars()
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(
            up(),
            androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(bars, androidx.core.graphics.Insets.of(0, 24, 0, 24)).setVisible(bars, true)
                .setInsets(ime, androidx.core.graphics.Insets.of(0, 0, 0, 360)).setVisible(ime, true)
                .build(),
        )
        frames(1_000)
        composeRoots(up()).forEach { it.measureAndLayoutForTest() }

        val fieldAfter = box().boundsInWindow
        val cancelAfter = button("Cancel").boundsInWindow
        assertTrue(
            "tablet with keyboard up must stay upright (Cancel below field: cancel=$cancelAfter, field=$fieldAfter)",
            cancelAfter.top >= fieldAfter.bottom - 1f && cancelAfter.left < fieldAfter.right - 1f,
        )
        assertTrue("upright card width stays steady (before=${fieldBefore.width}, after=${fieldAfter.width})", kotlin.math.abs(fieldAfter.width - fieldBefore.width) <= 2f)
    }

    /** Wide short window (width >= 560 dp, height < 480 dp) uses sideways layout with room for field. */
    @Test
    @Config(qualifiers = "w610dp-h365dp-land-mdpi")
    fun wideSplitScreenUsesSidewaysLayoutWithRoomBesideButtons() {
        RuntimeEnvironment.setFontScale(1.0f)
        open()
        val fieldBounds = box().boundsInWindow
        val cancelBounds = button("Cancel").boundsInWindow
        assertTrue(
            "wide short window must use sideways layout (Cancel beside field: cancel=$cancelBounds, field=$fieldBounds)",
            cancelBounds.left >= fieldBounds.right - 1f,
        )
        assertTrue(
            "sideways field must keep generous width beside buttons (was ${fieldBounds.width} dp)",
            fieldBounds.width >= 240f,
        )
    }

    @Test
    fun sidewaysLayoutRuleChecksAvailableWidthAndHeight() {
        assertFalse("portrait phone", useSidewaysBatchLayout(395.dp, 840.dp))
        assertFalse("narrow split screen", useSidewaysBatchLayout(395.dp, 365.dp))
        assertFalse("narrow 360dp split screen", useSidewaysBatchLayout(344.dp, 320.dp))
        assertFalse("landscape 50/50 split screen", useSidewaysBatchLayout(444.dp, 380.dp))
        assertFalse("just below min width", useSidewaysBatchLayout(559.dp, 360.dp))
        assertFalse("tall wide window", useSidewaysBatchLayout(800.dp, 480.dp))
        assertTrue("at min width and short", useSidewaysBatchLayout(560.dp, 360.dp))
        assertTrue("wide split screen", useSidewaysBatchLayout(594.dp, 365.dp))
        assertTrue("landscape 640x360", useSidewaysBatchLayout(624.dp, 360.dp))
        assertTrue("landscape 712x320 with keyboard", useSidewaysBatchLayout(696.dp, 66.dp))
        assertTrue("just below max height", useSidewaysBatchLayout(800.dp, 479.dp))
    }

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
