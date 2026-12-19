package org.medianexus.music.ui.stats

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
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
    fun monthButtonsPassExactTokenAndKeepPositionWhenOneDisappears() {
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

            // Transition to a first month where Previous disappears: Next must stay at the exact same x position.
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
    fun stackedMonthButtonsKeepBoundsWhenEitherDisappears() {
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
                assertEquals(1, noPrev.count { it.config.getOrNull(SemanticsActions.OnClick) != null && it.config.getOrNull(SemanticsProperties.Role) == Role.Button })
                assertTrue("absent Previous must not leak into semantics", noPrev.none { textOf(it) == "Previous month" })
                assertEquals("Next top unchanged at ${widthDp}dp", nextBoth.top, nextAlone.top, 1f)
                assertEquals("Next left unchanged at ${widthDp}dp", nextBoth.left, nextAlone.left, 1f)
                assertEquals("Next right unchanged at ${widthDp}dp", nextBoth.right, nextAlone.right, 1f)
                assertEquals("Next bottom unchanged at ${widthDp}dp", nextBoth.bottom, nextAlone.bottom, 1f)
                assertEquals("Plot top unchanged when Previous removed at ${widthDp}dp", plotBoth.top, plotNoPrev.top, 1f)

                // Restore both, then remove Next: Previous keeps its bounds and plot keeps its top (empty slot keeps height).
                chart = HabitFixtures.aprilWithBothLinksChart
                shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                chart = HabitFixtures.aprilWithBothLinksChart.copy(next = null)
                shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
                val noNext = nodes(checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode)
                val prevAlone = noNext.first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == "Previous month" }.boundsInRoot
                val plotNoNext = noNext.first { it.config.getOrNull(SemanticsProperties.TestTag) == "habit-plot" }.boundsInRoot
                assertEquals(1, noNext.count { it.config.getOrNull(SemanticsActions.OnClick) != null && it.config.getOrNull(SemanticsProperties.Role) == Role.Button })
                assertTrue("absent Next must not leak into semantics", noNext.none { textOf(it) == "Next month" })
                assertEquals("Previous top unchanged at ${widthDp}dp", prevBoth.top, prevAlone.top, 1f)
                assertEquals("Previous left unchanged at ${widthDp}dp", prevBoth.left, prevAlone.left, 1f)
                assertEquals("Previous right unchanged at ${widthDp}dp", prevBoth.right, prevAlone.right, 1f)
                assertEquals("Previous bottom unchanged at ${widthDp}dp", prevBoth.bottom, prevAlone.bottom, 1f)
                assertEquals("Plot top unchanged when Next removed at ${widthDp}dp", plotBoth.top, plotNoNext.top, 1f)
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
}
