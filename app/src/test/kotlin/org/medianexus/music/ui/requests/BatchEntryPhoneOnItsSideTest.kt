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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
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
 * **B2: the batch box on a phone on its side** with the keyboard up, the navigation bar's side
 * inset taken off the width (on the left, on the right, or none with gesture navigation). A small
 * 16:9 phone at a large display size is about 556x313 dp on its side: under the 560 dp line once
 * the bar is off. The person must see two whole lines of what they type and Cancel and Request,
 * without scrolling the box. Split screen keeps the 560 dp line, side insets and all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w556dp-h313dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatchEntryPhoneOnItsSideTest {
    @get:Rule val composeAwake = ComposeAwake()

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
    private fun box() = nodes(up()).single { it.config.getOrNull(SemanticsActions.SetText) != null }
    private fun layout() { composeRoots(up()).forEach { it.measureAndLayoutForTest() } }

    private fun open(splitScreen: Boolean = false) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        if (splitScreen) shadowOf(controller.get()).setInMultiWindowMode(true)
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                BatchEntry(includeSingles = true, savingPreference = false, setSingles = {}, close = {}, submit = {})
            }
        }
        frames(1_000)
        assertNotNull("the dialog is up", dialog())
    }

    private enum class Bar { LEFT, RIGHT, GESTURE }

    /** The status bar (24 dp) and the navigation bar (48 dp at a side, or a 16 dp gesture strip at
     *  the bottom), and the keyboard, this high from the bottom of the window. */
    private fun insets(bar: Bar, keyboard: Int) {
        val bars = WindowInsetsCompat.Type.systemBars()
        val ime = WindowInsetsCompat.Type.ime()
        val sides = when (bar) {
            Bar.LEFT -> Insets.of(48, 24, 0, 0)
            Bar.RIGHT -> Insets.of(0, 24, 48, 0)
            Bar.GESTURE -> Insets.of(0, 24, 0, 16)
        }
        ViewCompat.dispatchApplyWindowInsets(
            up(),
            WindowInsetsCompat.Builder()
                .setInsets(bars, sides).setVisible(bars, true)
                .setInsets(ime, Insets.of(0, 0, 0, keyboard)).setVisible(ime, keyboard > 0)
                .build(),
        )
        frames(1_000)
        layout()
    }

    /** Cancel beside the field (to its right and level with it), not under it. */
    private fun sideways(): Boolean {
        val cancel = button("Cancel").boundsInWindow
        val field = box().boundsInWindow
        return cancel.left >= field.right - 1f && cancel.top < field.bottom
    }

    /**
     * On its side, the bar on [bar], the keyboard up leaving [left] dp under the status bar: the
     * box is sideways; Cancel and Request are whole, above the keyboard and clear of the bars; the
     * field shows two whole lines of what was typed, above the keyboard; nothing was scrolled.
     */
    private fun phoneOnItsSide(bar: Bar, left: Int = 70) {
        RuntimeEnvironment.setFontScale(1f)
        open()
        val window = up()
        val keyboard = window.height - 24 - left
        box().config[SemanticsActions.RequestFocus].action!!.invoke()
        box().config[SemanticsActions.SetText].action!!.invoke(
            AnnotatedString("Paper Lanterns | First Light\nJuniper Vale | Slow Rivers\nCopper Rooms | Copper One"),
        )
        frames()
        insets(bar, keyboard)
        val leftEdge = if (bar == Bar.LEFT) 48f else 0f
        val rightEdge = window.width - if (bar == Bar.RIGHT) 48f else 0f
        val bottom = (window.height - keyboard).toFloat()
        for (name in listOf("Cancel", "Request")) {
            val node = button(name)
            val seen = node.boundsInRoot
            assertTrue("$bar: $name whole (seen $seen, size ${node.size})", seen.height >= node.size.height - 1 && seen.width >= node.size.width - 1)
            val at = node.boundsInWindow
            assertTrue("$bar: $name clear of the bars and above the keyboard ($at; $leftEdge..$rightEdge, 24..$bottom)",
                at.left >= leftEdge && at.right <= rightEdge && at.top >= 24f && at.bottom <= bottom)
        }
        // The field in the box's own scroll, where the app brings the focused field and its cursor
        // (Compose's bring-into-view; Robolectric does not run it, so the scroll is moved here, the
        // box's other parts staying put): two whole lines of it are in view, above the keyboard,
        // with Cancel and Request still whole beside it.
        val layouts = mutableListOf<TextLayoutResult>()
        box().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val text = layouts.single()
        val twoLines = text.getLineBottom(1) - text.getLineTop(0)
        val scroll = nodes(up()).filter { it.config.getOrNull(SemanticsActions.ScrollBy) != null && it.config.getOrNull(SemanticsActions.SetText) == null }
            .minByOrNull { it.boundsInWindow.left }
        scroll?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, -10_000f)
        frames()
        fun visible(): Float {
            layout()
            val seen = box().boundsInRoot
            return if (seen.height <= 0f) 0f else minOf(seen.bottom, bottom) - maxOf(seen.top, 24f)
        }
        var best = visible()
        var tries = 0
        while (best < twoLines + 8f && tries++ < 40) {
            scroll?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, 5f)
            frames(100)
            best = maxOf(best, visible())
        }
        assertTrue("$bar: two whole lines of the field in view (at best $best px of it seen; two lines take $twoLines + 8 padding)",
            best >= twoLines + 8f)
        for (name in listOf("Cancel", "Request")) {
            val node = button(name)
            val seen = node.boundsInRoot
            assertTrue("$bar: $name still whole beside it", seen.height >= node.size.height - 1 && seen.bottom <= bottom)
        }
        val field = box().boundsInWindow
        assertTrue("$bar: the field clear of the bars ($field)", field.left >= leftEdge && field.right <= rightEdge)
        assertTrue("$bar: sideways (Cancel beside the field: ${button("Cancel").boundsInWindow}, field $field)", sideways())
    }

    @Test fun aSmallPhoneOnItsSideWithTheBarOnTheRight() = phoneOnItsSide(Bar.RIGHT)
    @Test fun aSmallPhoneOnItsSideWithTheBarOnTheLeft() = phoneOnItsSide(Bar.LEFT)
    @Test fun aSmallPhoneOnItsSideWithGestureNavigation() = phoneOnItsSide(Bar.GESTURE)

    /** The 560 dp line in split screen, with the bar's side inset on: 624 dp less 48 less the
     *  8 dp margins is 560, sideways; 623 is 559, upright, as before B2. */
    private fun splitAtTheLine(width: Int, bar: Bar, expected: Boolean) {
        RuntimeEnvironment.setQualifiers("w${width}dp-h360dp-land-mdpi")
        RuntimeEnvironment.setFontScale(1f)
        open(splitScreen = true)
        insets(bar, 0)
        assertEquals("split screen ${width}x360, bar $bar", expected, sideways())
    }

    @Test fun splitScreenAtTheLineBarRight() = splitAtTheLine(624, Bar.RIGHT, true)
    @Test fun splitScreenAtTheLineBarLeft() = splitAtTheLine(624, Bar.LEFT, true)
    @Test fun splitScreenJustUnderTheLineBarRight() = splitAtTheLine(623, Bar.RIGHT, false)
    @Test fun splitScreenJustUnderTheLineBarLeft() = splitAtTheLine(623, Bar.LEFT, false)
    @Test fun splitScreenTheFaultsSizeStaysUpright() = splitAtTheLine(556, Bar.GESTURE, false)

    /**
     * The rule, by the box's room (the window less the bars, cutout and 8 dp margins; height with
     * the keyboard added back), and whether the app has the whole screen. Phones on their side
     * (16:9, display size default 1.0x, Large about 1.15x, Largest about 1.3x; 3-button bar 48 dp
     * at a side, a cutout up to 32 dp, status bar 24 dp):
     */
    @Test
    fun theRuleTable() {
        data class Row(val what: String, val width: Int, val height: Int, val whole: Boolean, val sideways: Boolean)
        val rows = listOf(
            // The fault: small phones on their side, full screen, under 560 dp once the bars are off.
            Row("640x360 at Large (556x313), bar at a side", 556 - 48 - 16, 313 - 24, true, true),
            Row("640x360 at Large, bar and a cutout", 556 - 48 - 32 - 16, 313 - 24, true, true),
            Row("640x360 at Large, gesture navigation", 556 - 16, 313 - 24 - 16, true, true),
            Row("640x360 at Largest (492x277), bar and a cutout", 492 - 48 - 32 - 16, 277 - 24, true, true),
            Row("640x360 at default, bar and a cutout", 640 - 48 - 32 - 16, 360 - 24, true, true),
            // Phones on their side that were sideways already.
            Row("640x360 at default, bar at a side", 640 - 48 - 16, 360 - 24, true, true),
            Row("915x412 (20:9) at default, bar at a side", 915 - 48 - 16, 412 - 24, true, true),
            Row("712x320 with the keyboard added back", 696, 296, true, true),
            // Upright phones: never sideways, also the smallest at Largest (277x492: 420 dp tall).
            Row("360x640 at Largest upright (277x492)", 277 - 16, 492 - 24 - 48, true, false),
            Row("412x915 upright", 412 - 16, 915 - 24 - 48, true, false),
            // Tablets and open foldables: 480 dp or taller without the keyboard.
            Row("tablet on its side 1280x800", 1280 - 16, 800 - 48, true, false),
            Row("open Pixel Fold on its side 841x701", 841 - 16, 701 - 48, true, false),
            Row("open Galaxy Z Fold 690x829", 690 - 16, 829 - 48, true, false),
            Row("tall wide window at the height line", 800, 480, true, false),
            // Split screen: exactly the 560 dp line as before.
            Row("split screen, the fault's own size", 556 - 48 - 16, 313 - 24, false, false),
            Row("split screen, portrait phone third (412x915)", 396, 265, false, false),
            Row("split screen 50/50 on a phone on its side", 444, 380, false, false),
            Row("narrow split screen", 395, 365, false, false),
            Row("split screen just below the line", 559, 360, false, false),
            Row("split screen at the line", 560, 360, false, true),
            Row("wide split screen", 594, 365, false, true),
            Row("tablet split screen (640 wide, tall)", 624, 752, false, false),
        )
        val wrong = rows.filter { useSidewaysBatchLayout(it.width.dp, it.height.dp, it.whole) != it.sideways }
        assertTrue("rows the rule gets wrong:\n" + wrong.joinToString("\n"), wrong.isEmpty())
    }
}
