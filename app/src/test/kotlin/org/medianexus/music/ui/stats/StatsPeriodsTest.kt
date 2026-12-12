package org.medianexus.music.ui.stats

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.themeNamed
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
class StatsPeriodsTest {
    @get:Rule val composeAwake = ComposeAwake()
    /** What closing the activity leaves Compose to do, run before the test ends (K4): left queued
     *  on the main looper it is dropped by Robolectric, and Compose's main dispatcher then waits
     *  for ever. This test did that: every later test class in its test process that needs Compose
     *  to draw again failed (RecapNoticeTest, 14 of 14). */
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

    @Test
    fun allFourPeriodsAreVisibleAndSelectableAtPhoneWidthWithLargeText() {
        Robolectric.buildActivity(ComponentActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            var chosen = -1
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.3f)) {
                    NexusTheme(themeNamed("")) { StatsPeriods(0) { chosen = it } }
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            val root = checkNotNull(composeRoot(activity.window.decorView)).semanticsOwner.rootSemanticsNode
            val choices = nodes(root).filter { it.config.getOrNull(SemanticsActions.OnClick) != null }
            assertEquals(StatsWords.periods, choices.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } })
            choices.forEach { choice ->
                assertTrue(choice.boundsInRoot.width > 0f && choice.boundsInRoot.right <= 360f)
            }
            choices.last().config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(3, chosen)
        }
    }
}
