package org.medianexus.music.ui.stats

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.concurrent.TimeUnit
import kotlin.math.abs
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
import org.medianexus.music.ui.theme.themeNamed
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w640dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HabitChartsTest {
    @get:Rule val composeAwake = ComposeAwake()

    @After
    fun drain() {
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun composeRoot(view: View): ViewRootForTest? = when {
        view is ViewRootForTest -> view
        view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)

    private fun textOf(node: SemanticsNode): String =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString("") { it.text }

    @Test
    fun headersAndButtonsSitAbovePlotWithSeparateStops() {
        Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    NexusTheme(themeNamed("")) {
                        Box(Modifier.width(360.dp)) {
                            HabitChartCard(HabitFixtures.aprilWithBothLinksChart, onMonth = {})
                        }
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val all = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
            val title = all.firstOrNull { textOf(it) == "Song starts by day" }
            val range = all.firstOrNull { textOf(it) == "1–30 Apr 2024" }
            val scale = all.firstOrNull { textOf(it) == "Full height · 4 starts" }
            val prev = all.firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Previous month" }
            val next = all.firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Next month" }
            val plot = all.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" }
            val tick1 = all.firstOrNull { textOf(it) == "1" }

            assertNotNull(title)
            assertNotNull(range)
            assertNotNull(scale)
            assertNotNull(prev)
            assertNotNull(next)
            assertNotNull(plot)
            assertNotNull(tick1)

            // Title, range, scale and buttons sit strictly above the plot (never over bars); ticks sit below.
            assertTrue(title!!.boundsInRoot.bottom <= range!!.boundsInRoot.top)
            assertTrue(range.boundsInRoot.bottom <= scale!!.boundsInRoot.top)
            assertTrue(scale.boundsInRoot.bottom <= prev!!.boundsInRoot.top)
            assertTrue(prev.boundsInRoot.bottom <= plot!!.boundsInRoot.top)
            assertTrue(next!!.boundsInRoot.bottom <= plot.boundsInRoot.top)
            assertTrue(plot.boundsInRoot.bottom <= tick1!!.boundsInRoot.top)
            // 360 dp minus 16 dp each side = 328 dp plot width.
            assertEquals(328f, plot.boundsInRoot.width, 1f)
        }
    }

    @Test
    fun quietMonthAndWarningNotesRenderVerbatim() {
        Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            var shown by mutableStateOf(
                HabitsView(habits = listOf(HabitFixtures.quietMonthChart), habitsNote = HabitFixtures.BOTH_NOTES),
            )
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    NexusTheme(themeNamed("")) {
                        Box(Modifier.width(360.dp).semantics { testTag = "host" }) {
                            HabitChartsSection(shown, onMonth = {})
                        }
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val root1 = checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode
            val texts1 = nodes(root1).map(::textOf).filter(String::isNotEmpty)
            assertTrue("quiet month scale shown verbatim", "No starts this month." in texts1)
            assertTrue("combined warning shown after last chart", HabitFixtures.BOTH_NOTES in texts1)

            // Empty habits with warning still shows the warning note.
            shown = HabitFixtures.emptyWithWarningView
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val root2 = checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode
            val texts2 = nodes(root2).map(::textOf).filter(String::isNotEmpty)
            assertTrue(HabitFixtures.UNREADABLE_NOTE in texts2)

            // Legacy overview empty view adds zero height.
            shown = HabitFixtures.legacyOverviewEmptyView
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val root3 = checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode
            val host = nodes(root3).first { it.config.getOrNull(SemanticsProperties.TestTag) == "host" }
            assertEquals(0f, host.boundsInRoot.height, 0.5f)
        }
    }

    @Test
    fun monthButtonsPassExactTokenAndKeepPositionWhenOneIsDisabled() {
        Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            var chart by mutableStateOf(HabitFixtures.aprilWithBothLinksChart)
            val tapped = mutableListOf<String>()
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    NexusTheme(themeNamed("")) {
                        Box(Modifier.width(360.dp)) {
                            HabitChartCard(chart, onMonth = { tapped += it })
                        }
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val before = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
            val prevBtn = before.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Previous month" }
            val nextBtnBefore = before.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Next month" }
            val prevBoundsBefore = prevBtn.boundsInRoot
            val nextBoundsBefore = nextBtnBefore.boundsInRoot
            assertTrue(prevBoundsBefore.width >= 48f && prevBoundsBefore.height >= 48f)
            assertTrue(nextBoundsBefore.width >= 48f && nextBoundsBefore.height >= 48f)
            assertTrue(nextBoundsBefore.left - prevBoundsBefore.right >= 8f)

            prevBtn.config[SemanticsActions.OnClick].action!!.invoke()
            nextBtnBefore.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(listOf("2024-03", "2024-05"), tapped)

            // Transition to a first month where Previous is disabled: Next must stay at the exact same x position.
            chart = HabitFixtures.leapDayChart
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val after = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
            val nextBtnAfter = after.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Next month" }
            val nextBoundsAfter = nextBtnAfter.boundsInRoot
            assertEquals(nextBoundsBefore.left, nextBoundsAfter.left, 1f)
            assertEquals(nextBoundsBefore.right, nextBoundsAfter.right, 1f)
            nextBtnAfter.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(listOf("2024-03", "2024-05", "2024-03"), tapped)
        }
    }

    @Test
    fun largeTextWrapsWithoutClippingAndRespectsBottomSurface() {
        for (fontScale in listOf(1.3f, 2.0f)) {
            Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
                val activity = controller.setup().get()
                val view = HabitsView(
                    habits = listOf(HabitFixtures.aprilWithBothLinksChart, HabitFixtures.weekdayChart()),
                    habitsNote = HabitFixtures.BOTH_NOTES,
                )
                activity.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                        NexusTheme(themeNamed("")) {
                            // Simulates Shell's bounded viewport sitting above a 64 dp mini player.
                            Column(Modifier.size(360.dp, 640.dp)) {
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState())
                                        .semantics { testTag = "viewport" },
                                ) {
                                    HabitChartsSection(view, onMonth = {})
                                }
                                Box(Modifier.fillMaxWidth().height(64.dp).semantics { testTag = "mini-player" })
                            }
                        }
                    }
                }
                shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                val all = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
                val viewport = all.first { it.config.getOrNull(SemanticsProperties.TestTag) == "viewport" }
                val miniPlayer = all.first { it.config.getOrNull(SemanticsProperties.TestTag) == "mini-player" }
                assertTrue("viewport stays above mini player at ${fontScale}x", viewport.boundsInRoot.bottom <= miniPlayer.boundsInRoot.top)

                val buttons = all.filter { it.config.getOrNull(SemanticsActions.OnClick) != null && it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
                assertEquals(2, buttons.size)
                for (btn in buttons) {
                    assertTrue("width >= 48 at ${fontScale}x", btn.boundsInRoot.width >= 48f)
                    assertTrue("height >= 48 at ${fontScale}x", btn.boundsInRoot.height >= 48f)
                    assertTrue("button inside 360 dp at ${fontScale}x", btn.boundsInRoot.right <= 360f)
                }
                val prevBtn = buttons.first { textOf(it) == "Previous month" }
                val nextBtn = buttons.first { textOf(it) == "Next month" }
                val separatedHorizontally = nextBtn.boundsInRoot.left >= prevBtn.boundsInRoot.right + 7.5f
                val separatedVertically = nextBtn.boundsInRoot.top >= prevBtn.boundsInRoot.bottom + 7.5f
                assertTrue("buttons separated at ${fontScale}x", separatedHorizontally || separatedVertically)

                // Every visible text node fits inside the 360 dp viewport width.
                for (node in all.filter { textOf(it).isNotEmpty() }) {
                    assertTrue("text '${textOf(node)}' stays within 360 dp at ${fontScale}x", node.boundsInRoot.right <= 360.5f)
                }
            }
        }
    }

    @Test
    fun stackedMonthButtonsKeepBoundsWhenEitherIsDisabled() {
        Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            var chart by mutableStateOf(HabitFixtures.aprilWithBothLinksChart)
            var containerWidth by mutableStateOf(640.dp)
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2.0f)) {
                    NexusTheme(themeNamed("")) {
                        Box(Modifier.width(containerWidth)) {
                            HabitChartCard(chart, onMonth = {})
                        }
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val wide = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
            val prevWide = wide.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Previous month" }
            val nextWide = wide.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Next month" }
            // Container width whose inner plot width (container - 32 dp pagePad) is narrower than prev + 8 dp + next.
            val measuredStackDp = (prevWide.boundsInRoot.width + nextWide.boundsInRoot.width).toInt() + 32
            val widths = listOf(measuredStackDp.coerceAtMost(360), minOf(320, measuredStackDp - 40).coerceAtLeast(160)).distinct()

            for (widthDp in widths) {
                chart = HabitFixtures.aprilWithBothLinksChart
                containerWidth = widthDp.dp
                shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                val both = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
                val prevBoth = both.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Previous month" }.boundsInRoot
                val nextBoth = both.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Next month" }.boundsInRoot
                val plotBoth = both.first { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" }.boundsInRoot
                assertTrue("buttons must stack at ${widthDp}dp@2.0x", nextBoth.top >= prevBoth.bottom + 7.5f)

                // Remove Previous: Next must stay at the exact same bounds (row 2, same x) and plot stays put.
                chart = HabitFixtures.aprilWithBothLinksChart.copy(previous = null)
                shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                val noPrev = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
                val nextAlone = noPrev.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Next month" }.boundsInRoot
                val plotNoPrev = noPrev.first { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" }.boundsInRoot
                val noPrevButtons = noPrev.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
                assertEquals(2, noPrevButtons.size)
                assertTrue(noPrevButtons.single { textOf(it) == "Previous month" }.config.contains(SemanticsProperties.Disabled))
                assertFalse(noPrevButtons.single { textOf(it) == "Next month" }.config.contains(SemanticsProperties.Disabled))
                assertEquals("Next top unchanged at ${widthDp}dp", nextBoth.top, nextAlone.top, 1f)
                assertEquals("Next left unchanged at ${widthDp}dp", nextBoth.left, nextAlone.left, 1f)
                assertEquals("Next right unchanged at ${widthDp}dp", nextBoth.right, nextAlone.right, 1f)
                assertEquals("Next bottom unchanged at ${widthDp}dp", nextBoth.bottom, nextAlone.bottom, 1f)
                assertEquals("Plot top unchanged when Previous disabled at ${widthDp}dp", plotBoth.top, plotNoPrev.top, 1f)

                // Restore both, then remove Next: Previous keeps its bounds and plot keeps its top (empty slot keeps height).
                chart = HabitFixtures.aprilWithBothLinksChart
                shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                chart = HabitFixtures.aprilWithBothLinksChart.copy(next = null)
                shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                val noNext = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
                val prevAlone = noNext.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Previous month" }.boundsInRoot
                val plotNoNext = noNext.first { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" }.boundsInRoot
                val noNextButtons = noNext.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
                assertEquals(2, noNextButtons.size)
                assertTrue(noNextButtons.single { textOf(it) == "Next month" }.config.contains(SemanticsProperties.Disabled))
                assertFalse(noNextButtons.single { textOf(it) == "Previous month" }.config.contains(SemanticsProperties.Disabled))
                assertEquals("Previous top unchanged at ${widthDp}dp", prevBoth.top, prevAlone.top, 1f)
                assertEquals("Previous left unchanged at ${widthDp}dp", prevBoth.left, prevAlone.left, 1f)
                assertEquals("Previous right unchanged at ${widthDp}dp", prevBoth.right, prevAlone.right, 1f)
                assertEquals("Previous bottom unchanged at ${widthDp}dp", prevBoth.bottom, prevAlone.bottom, 1f)
                assertEquals("Plot top unchanged when Next disabled at ${widthDp}dp", plotBoth.top, plotNoNext.top, 1f)
            }
        }
    }

    @Test
    fun chartTimeAxisStaysLeftToRightInRtl() {
        Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            activity.setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, 1f),
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    NexusTheme(themeNamed("")) {
                        Box(Modifier.width(360.dp)) {
                            HabitChartCard(HabitFixtures.thirtyOneDayMonthChart, onMonth = {})
                        }
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val all = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
            val plot = all.first { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" }
            val tick1 = all.first { textOf(it) == "1" }
            val tick31 = all.first { textOf(it) == "31" }
            assertTrue("tick '1' must sit on left under first bar in RTL", tick1.boundsInRoot.center.x < plot.boundsInRoot.center.x)
            assertTrue("tick '1' aligned near left edge of plot in RTL", abs(tick1.boundsInRoot.left - plot.boundsInRoot.left) < 16f)
            assertTrue("tick '31' must sit on right under last bar in RTL", tick31.boundsInRoot.center.x > plot.boundsInRoot.center.x)
            assertTrue("tick '31' aligned near right edge of plot in RTL", abs(tick31.boundsInRoot.right - plot.boundsInRoot.right) < 16f)
        }
    }

    /** The same scrollable page can repaint, turn a month or resize without recreating the activity. */
    private inner class ReadingPage(activity: ComponentActivity, initial: HabitChart, tail: Boolean) {
        var chart by mutableStateOf(initial)
        var wide by mutableStateOf(false)
        var scale by mutableStateOf(1f)
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var inputOverride by mutableStateOf<InputModeManager?>(null)
        val tokens = mutableListOf<String>()
        val scroll = ScrollState(0)
        private val owner: ViewRootForTest
        private val view: View

        init {
            activity.setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, scale),
                    LocalLayoutDirection provides direction,
                    LocalInputModeManager provides (inputOverride ?: LocalInputModeManager.current),
                ) {
                    NexusTheme(themeNamed("")) {
                        Column(Modifier.size(if (wide) 640.dp else 360.dp, if (wide) 360.dp else 640.dp).verticalScroll(scroll)) {
                            HabitChartCard(chart, onMonth = { tokens += it })
                            if (tail) Spacer(Modifier.height(800.dp))
                        }
                    }
                }
            }
            settle()
            owner = checkNotNull(composeRoot(activity.window.decorView))
            view = owner as View
        }

        fun settle(ms: Long = 100) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
        fun all() = nodes(owner.semanticsOwner.rootSemanticsNode)
        fun plot() = all().single { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" }
        fun row() = all().single { it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) }
        fun named(text: String) = all().single { textOf(it) == text }
        fun selected() = all().singleOrNull { it.config.getOrNull(SemanticsProperties.Selected) == true }
        fun exposed(node: SemanticsNode) = view.accessibilityNodeProvider?.createAccessibilityNodeInfo(node.id)?.isVisibleToUser == true

        fun gesture(start: Offset, delta: Offset = Offset.Zero) {
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, at: Offset) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at.x, at.y, 0)
                view.dispatchTouchEvent(event)
                event.recycle()
                settle(16)
            }
            send(MotionEvent.ACTION_DOWN, start)
            if (delta != Offset.Zero) {
                for (step in 1..10) send(MotionEvent.ACTION_MOVE, start + delta * (step / 10f))
                settle(90)
                send(MotionEvent.ACTION_MOVE, start + delta)
            }
            send(MotionEvent.ACTION_UP, start + delta)
            settle(700)
        }

        fun tapSlot(index: Int) {
            val bounds = plot().boundsInRoot
            val x = when (index) {
                0 -> bounds.left
                chart.bars.lastIndex -> bounds.right - 1f
                else -> bounds.left + bounds.width * (index + 0.5f) / chart.bars.size
            }
            gesture(Offset(x, bounds.center.y))
        }

        fun assertHighlight(index: Int) {
            val area = plot().boundsInRoot
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(image))
            val outline = themeNamed("").text.toArgb()
            // The top edge and sides surround even an empty slot. Its interior stays empty.
            for (i in chart.bars.indices) {
                val x = (area.left + (i + 0.5f) * area.width / chart.bars.size).toInt()
                val top = area.top.toInt()
                assertEquals("outline over slot $i", i == index, (0..3).any { image.getPixel(x, top + it) == outline })
            }
            val y = area.center.y.toInt()
            val width = area.width / chart.bars.size
            val left = area.left + index * width
            val middle = (left + width / 2f).toInt()
            assertTrue("left side", (left.toInt() until middle).any { image.getPixel(it, y) == outline })
            assertTrue("right side", (middle..(left + width).toInt()).any { image.getPixel(it, y) == outline })
            if (chart.bars[index].height == 0) assertFalse(image.getPixel(middle, y) == outline)
            if (chart.bars[index].height == 64) assertEquals(themeNamed("").accentBright.toArgb(), image.getPixel(middle, y))
            image.recycle()
        }

        fun assertWhole(index: Int): TextLayoutResult {
            val label = chart.bars[index].text
            val chosen = checkNotNull(selected())
            assertEquals(label, textOf(chosen))
            assertTrue(chosen.config.contains(SemanticsActions.OnClick))
            assertFalse(chosen.config.contains(SemanticsProperties.Role))
            assertTrue(exposed(chosen))
            val target = chosen.boundsInRoot
            assertTrue("$target for $label", target.width >= 48 && target.height >= 48)
            assertEquals(chosen.size.width.toFloat(), target.width, 1f)
            assertEquals(chosen.size.height.toFloat(), target.height, 1f)
            val text = nodes(owner.semanticsOwner.unmergedRootSemanticsNode).single { textOf(it) == label }
            val out = mutableListOf<TextLayoutResult>()
            assertTrue(text.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(out))
            val layout = out.single()
            assertEquals(label, layout.layoutInput.text.text)
            assertFalse(layout.hasVisualOverflow)
            assertEquals(label.length, layout.getLineEnd(layout.lineCount - 1))
            assertTrue(layout.size.width <= text.boundsInRoot.width + 1f)
            assertTrue(layout.size.height <= text.boundsInRoot.height + 1f)
            return layout
        }
    }

    private fun withPage(
        chart: HabitChart = HabitFixtures.thirtyOneDayMonthChart,
        tail: Boolean = false,
        check: ReadingPage.() -> Unit,
    ) {
        Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
            ReadingPage(controller.setup().get(), chart, tail).check()
        }
    }

    @Test
    fun tapAndSwipeSelectZeroAndPeaks() = withPage(tail = true) {
        tapSlot(30)
        assertTrue("last pixel selects zero today", selected()?.let(::textOf) == chart.bars.last().text)
        assertWhole(30)
        assertHighlight(30)
        for (i in listOf(0, 2, 16, 1)) {
            tapSlot(i)
            assertWhole(i)
            assertHighlight(i)
        }
        val bounds = row().boundsInRoot
        gesture(Offset(bounds.right - 40f, bounds.center.y), Offset(-220f, 0f))
        assertWhole(2)
        assertHighlight(2)
        gesture(Offset(bounds.left + 40f, bounds.center.y), Offset(220f, 0f))
        assertWhole(1)
        val peek = named(chart.bars[2].text).boundsInRoot
        assertTrue("glimpse of next reading", peek.width > 0f && peek.width < bounds.width / 2)
        gesture(peek.center)
        assertWhole(2)
        gesture(plot().boundsInRoot.center, Offset(0f, -64f))
        assertTrue("vertical drag on plot scrolls page", scroll.value > 0)
        val before = scroll.value
        gesture(row().boundsInRoot.center, Offset(0f, -64f))
        assertTrue("vertical drag on row scrolls page", scroll.value > before)
        assertWhole(2)
    }

    @Test
    fun slowDragSettlesOnTheNearestReadingAtRelease() = withPage() {
        val bounds = row().boundsInRoot
        val axis = row().config[SemanticsProperties.HorizontalScrollAxisRange]
        val step = axis.maxValue() / chart.bars.lastIndex
        gesture(Offset(bounds.right - 40f, bounds.center.y), Offset(-3f * step, 0f))
        assertWhole(3)
        assertHighlight(3)
        gesture(Offset(bounds.left + 40f, bounds.center.y), Offset(3f * step, 0f))
        assertWhole(0)
        assertHighlight(0)
    }

    @Test
    fun allReadingsReachableAtLargeType() = withPage() {
        val charts = listOf(chart, HabitFixtures.hourChart(), HabitFixtures.weekdayChart())
        for (landscape in listOf(false, true)) for (font in listOf(1f, 1.3f, 2f)) for (model in charts) {
            wide = landscape
            scale = font
            chart = model
            settle()
            assertTrue("chart title is a heading", named(model.title).config.contains(SemanticsProperties.Heading))
            val group = all().last {
                it.config.getOrNull(SemanticsProperties.IsTraversalGroup) == true &&
                    nodes(it).any { n -> textOf(n) == model.title } && it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) == null
            }
            val header = listOfNotNull(model.title, model.range.takeIf(String::isNotBlank), model.scale) +
                if (model.previous != null || model.next != null) listOf("Previous month", "Next month") else emptyList()
            val stops = nodes(group).filter { textOf(it).isNotBlank() && !it.config.contains(SemanticsProperties.HideFromAccessibility) }
            assertEquals(header + model.bars.first().text, stops.take(header.size + 1).map(::textOf))
            assertTrue(stops.all { it.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty() })
            assertTrue(stops.drop(header.size).all { it.config.contains(SemanticsProperties.Selected) })
            assertTrue(row().config.contains(SemanticsActions.ScrollBy))
            assertTrue(row().config.contains(SemanticsProperties.CollectionInfo))
            scroll.dispatchRawDelta(scroll.maxValue.toFloat())
            settle()
            val height = row().boundsInRoot.height
            for (index in model.bars.indices) {
                if (index != 0) {
                    val next = named(model.bars[index].text)
                    assertTrue(exposed(next))
                    assertEquals(false, next.config[SemanticsProperties.Selected])
                    assertTrue(next.config[SemanticsActions.OnClick].action!!.invoke())
                    settle()
                }
                assertWhole(index)
                assertEquals(height, row().boundsInRoot.height, 0.5f)
            }
            for (index in model.bars.lastIndex - 1 downTo 0) {
                assertTrue(row().config[SemanticsActions.ScrollToIndex].action!!.invoke(index))
                settle()
                assertWhole(index)
            }
        }
    }

    @Test
    fun decorativePlotAndTicksNeverBecomeStops() = withPage(HabitFixtures.aprilWithBothLinksChart) {
        assertTrue("plot shortcut hidden from TalkBack", plot().config.contains(SemanticsProperties.HideFromAccessibility))
        assertTrue(exposed(named(chart.title)))
        assertFalse(exposed(plot()))
        assertFalse(plot().config.contains(SemanticsActions.OnClick))
        chart.bars.filter { it.tick.isNotBlank() }.forEach {
            val tick = named(it.tick)
            assertTrue(tick.config.contains(SemanticsProperties.HideFromAccessibility))
            assertFalse(exposed(tick))
        }
        val buttons = all().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
        assertEquals(listOf(chart.previous!!.label, chart.next!!.label), buttons.map(::textOf))
        assertTrue(buttons.all { exposed(it) && it.config.contains(SemanticsActions.OnClick) })
        assertTrue(all().none { textOf(it) in listOf(chart.previous!!.token, chart.next!!.token) })
        assertWhole(0)
        assertFalse("reading list must not offer page actions", row().config.contains(SemanticsActions.PageRight))
        assertFalse(row().config.contains(SemanticsActions.PageLeft))
        assertTrue(row().config[SemanticsActions.ScrollBy].action!!.invoke(row().boundsInRoot.width, 0f))
        settle(800)
        assertWhole(1)
        assertTrue(row().config[SemanticsActions.ScrollBy].action!!.invoke(-row().boundsInRoot.width, 0f))
        settle(800)
        assertWhole(0)
    }

    @Test
    fun longestWrappedReadingSetsHeightBeforeItIsSelected() = withPage() {
        scale = 2f
        val long = "Today, Tue 31 Aug 2027 · 123,456,789,012,345,678 starts"
        chart = chart.copy(bars = chart.bars.mapIndexed { i, bar -> bar.copy(text = if (i == 20) long else "Short $i") })
        settle()
        assertTrue("first reading selected before any tap", selected()?.let(::textOf) == "Short 0")
        val first = assertWhole(0)
        val height = row().boundsInRoot.height
        val plotBefore = plot().boundsInRoot
        val buttonBefore = named(chart.previous!!.label).boundsInRoot
        tapSlot(20)
        val wrapped = assertWhole(20)
        assertTrue(wrapped.lineCount > first.lineCount)
        assertEquals(wrapped.size.height + 16f, height, 1f)
        assertEquals(height, row().boundsInRoot.height, 0.5f)
        assertEquals(plotBefore, plot().boundsInRoot)
        assertEquals(buttonBefore, named(chart.previous!!.label).boundsInRoot)
    }

    @Test
    fun pagingUsesOfferedTokenOnceAndEqualRepaintKeepsPosition() = withPage(HabitFixtures.aprilWithBothLinksChart) {
        tapSlot(14)
        assertTrue("tap selects April 15", selected()?.let(::textOf) == chart.bars[14].text)
        val position = row().config[SemanticsProperties.HorizontalScrollAxisRange].value()
        val before = selected()!!.boundsInRoot
        assertTrue(position > 0f)
        chart = chart.copy(scale = "Repaint", bars = chart.bars.map { it.copy() }, previous = MonthLink("Earlier", "opaque/+1"))
        settle()
        assertWhole(14)
        assertEquals(position, row().config[SemanticsProperties.HorizontalScrollAxisRange].value(), 0f)
        assertEquals(before, selected()!!.boundsInRoot)
        gesture(named("Earlier").boundsInRoot.center)
        assertEquals(listOf("opaque/+1"), tokens)
        assertWhole(14)
        chart = HabitFixtures.quietMonthChart
        settle()
        assertWhole(0)
        assertEquals(0f, row().config[SemanticsProperties.HorizontalScrollAxisRange].value(), 0f)
        assertEquals(LiveRegionMode.Polite, named(chart.range).config[SemanticsProperties.LiveRegion])
        tapSlot(8)
        gesture(named(chart.next!!.label).boundsInRoot.center)
        assertEquals(listOf("opaque/+1", "2024-04"), tokens)
        chart = HabitFixtures.aprilWithBothLinksChart
        settle()
        assertWhole(0)
        tapSlot(3)
        chart = HabitFixtures.twoOutOfThreeChart // Same slot count, different month.
        settle()
        assertWhole(0)
    }

    @Test
    fun rtlReadingsAdvanceToTheRightLikeTheTimeAxis() = withPage() {
        direction = LayoutDirection.Rtl
        settle()
        assertTrue("RTL shows the first reading", selected()?.let(::textOf) == chart.bars.first().text)
        val first = selected()!!.boundsInRoot
        assertTrue(named(chart.bars[1].text).boundsInRoot.left >= first.right)
        gesture(Offset(first.right - 12, first.center.y), Offset(-220f, 0f))
        assertWhole(1)
        tapSlot(chart.bars.lastIndex)
        assertWhole(chart.bars.lastIndex)
        assertHighlight(chart.bars.lastIndex)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun rtlMonthOrderFocusAndWholeReadingsAt320dpDoubleType() = withPage(HabitFixtures.aprilWithBothLinksChart) {
        direction = LayoutDirection.Rtl
        inputOverride = object : InputModeManager {
            override val inputMode = InputMode.Keyboard
            override fun requestInputMode(inputMode: InputMode) = inputMode == InputMode.Keyboard
        }
        val both = chart
        // Short labels ensure the first check exercises the two-column layout even at 320 dp.
        chart = both.copy(previous = both.previous!!.copy(label = "Back"), next = both.next!!.copy(label = "Next"))
        settle()
        // RED checkpoint line 659 Previous left of Next
        assertTrue("Previous left of Next", named("Back").boundsInRoot.right <= named("Next").boundsInRoot.left)
        chart = both
        scale = 2f
        settle()
        val previous = both.previous!!.label
        val next = both.next!!.label
        assertTrue(named(previous).boundsInRoot.bottom <= named(next).boundsInRoot.top)
        assertTrue(named(previous).config[SemanticsActions.RequestFocus].action!!.invoke())
        settle()
        chart = HabitFixtures.twoOutOfThreeChart
        settle()
        assertTrue(named(next).config[SemanticsProperties.Focused])
        chart = both
        settle()
        assertTrue(named(next).config[SemanticsProperties.Focused])
        chart = HabitFixtures.lastMonthChart
        settle()
        assertTrue(named(previous).config[SemanticsProperties.Focused])
        for (model in listOf(HabitFixtures.quietMonthChart, HabitFixtures.hourChart(), HabitFixtures.weekdayChart())) {
            chart = model
            settle()
            scroll.dispatchRawDelta(scroll.maxValue.toFloat())
            settle()
            assertTrue(row().size.width <= 320)
            for (i in model.bars.indices) {
                if (i > 0) {
                    assertTrue(row().config[SemanticsActions.ScrollToIndex].action!!.invoke(i))
                    settle()
                }
                assertWhole(i)
            }
        }
    }

    @Test
    fun readingStopsInOrderWithoutSelectingOrScrolling() = withPage() {
        // Inspect the merged tree without OnClick, ScrollToIndex or PageRight.
        // Only a device walk can check which clipped nodes TalkBack visits.
        for (model in listOf(chart, HabitFixtures.hourChart(), HabitFixtures.weekdayChart())) {
            chart = model
            settle()
            val stops = nodes(row()).filter { it.config.contains(SemanticsProperties.Selected) }
            val expected = model.bars.map { it.text }
            assertEquals("all readings before any action", expected, stops.map(::textOf))
            assertEquals(expected.asReversed(), stops.asReversed().map(::textOf))
            assertEquals(expected.size, stops.map { it.id }.distinct().size)
            assertTrue(stops.none { it.config.contains(SemanticsProperties.HideFromAccessibility) })
            assertEquals(listOf(stops.first()), stops.filter { it.config[SemanticsProperties.Selected] })
        }
    }

    @Test
    fun monthStopSurvivesActivationAtEitherEndInTouchMode() = withPage(HabitFixtures.aprilWithBothLinksChart) {
        // An accessibility click does not set keyboard focus. Keep its virtual node alive.
        val middle = chart
        for (link in listOf(middle.next!!, middle.previous!!)) {
            val before = named(link.label)
            val id = before.id
            val position = before.boundsInRoot
            assertTrue(before.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(listOf(link.token), tokens)
            chart = if (link == middle.next) HabitFixtures.lastMonthChart else HabitFixtures.quietMonthChart.copy(previous = null)
            settle()
            val end = all().singleOrNull { it.id == id }
            assertNotNull("month action retains its node at the boundary", end)
            assertEquals(link.label, textOf(end!!))
            assertTrue(exposed(end))
            assertTrue(end.config.contains(SemanticsProperties.Disabled))
            assertEquals(Role.Button, end.config[SemanticsProperties.Role])
            assertEquals(position, end.boundsInRoot)
            gesture(position.center)
            assertEquals(listOf(link.token), tokens)
            chart = middle
            settle()
            assertEquals(id, named(link.label).id)
            assertFalse(named(link.label).config.contains(SemanticsProperties.Disabled))
            tokens.clear()
        }
    }
}
