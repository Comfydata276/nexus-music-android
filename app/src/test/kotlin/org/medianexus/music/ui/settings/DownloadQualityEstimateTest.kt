package org.medianexus.music.ui.settings

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.store.QUALITIES
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.medianexus.music.ui.theme.Theme
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Pure estimate formula + table test and Compose layout test for Change 5: each download quality
 * option shows `<bitrate> kbps · about <N> songs per GB` (or `Original files · about <N> songs per GB`),
 * fits cleanly without clipping or ellipsis at ordinary size and at 320 dp x 2.0 font scale, and
 * keeps the exact same underlying bitrate values (`QUALITIES`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DownloadQualityEstimateTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun end() {
        for (c in made) runCatching { if (!c.get().isDestroyed) c.pause().stop().destroy() }
        made.clear()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun roots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)

    private fun render(fontScale: Float, selectedQuality: Int, onChoose: (Int) -> Unit = {}): Pair<List<SemanticsNode>, List<SemanticsNode>> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val activity = controller.get()
        activity.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                NexusTheme(THEMES[0]) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Theme.dimens.pagePad)) {
                        DownloadQualityRow(downloadQuality = selectedQuality, onChoose = onChoose)
                    }
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        roots(activity.window.decorView).forEach { it.measureAndLayoutForTest() }
        val merged = roots(activity.window.decorView).flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
        val unmerged = roots(activity.window.decorView).flatMap { walk(it.semanticsOwner.unmergedRootSemanticsNode) }
        return merged to unmerged
    }

    private fun assertTextFitsWhole(nodes: List<SemanticsNode>, expected: String) {
        val node = nodes.firstOrNull { n ->
            n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == expected } == true &&
                n.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null
        }
        assertNotNull("text node for '$expected' not found", node)
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(node!!.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
        val layout = layouts.single()
        assertEquals("full text laid out", expected, layout.layoutInput.text.text)
        assertFalse("vertical overflow for '$expected'", layout.didOverflowHeight)
        for (i in 0 until layout.lineCount) {
            assertFalse("line $i ellipsized for '$expected'", layout.isLineEllipsized(i))
            assertTrue(
                "line $i right edge (${layout.getLineRight(i)}) exceeds width (${layout.size.width}) for '$expected'",
                layout.getLineRight(i) <= layout.size.width + 0.5f,
            )
        }
    }

    @Test
    fun songsPerGbTableMatchesSharedSpec() {
        val table = listOf(
            96 to (400 to "96 kbps · about 400 songs per GB"),
            128 to (300 to "128 kbps · about 300 songs per GB"),
            160 to (240 to "160 kbps · about 240 songs per GB"),
            192 to (200 to "192 kbps · about 200 songs per GB"),
            320 to (120 to "320 kbps · about 120 songs per GB"),
            0 to (40 to "Original files · about 40 songs per GB"),
        )
        for ((kbps, expected) in table) {
            val (songs, label) = expected
            assertEquals("songsPerGb($kbps)", songs, songsPerGb(kbps))
            assertEquals("downloadQualityEstimate($kbps)", label, downloadQualityEstimate(kbps))
            assertFalse("no dash punctuation in '$label'", label.contains('-') || label.contains('–') || label.contains('—'))
        }
        // App's real QUALITIES order: Low 96, Normal 160, High 320, Lossless 0.
        assertEquals(listOf(96, 160, 320, 0), QUALITIES)
        assertEquals(
            listOf(
                "96 kbps · about 400 songs per GB",
                "160 kbps · about 240 songs per GB",
                "320 kbps · about 120 songs per GB",
                "Original files · about 40 songs per GB",
            ),
            QUALITIES.map(::downloadQualityEstimate),
        )
    }

    @Test
    fun downloadQualityOptionsShowEstimatesAndFitAtOrdinaryAndLargeText() {
        val expectedEstimates = QUALITIES.map(::downloadQualityEstimate)
        val expectedNames = listOf("Low", "Normal", "High", "Lossless")

        for (scale in listOf(1.0f, 2.0f)) {
            val chosen = mutableListOf<Int>()
            val (merged, unmerged) = render(fontScale = scale, selectedQuality = 160, onChoose = { chosen += it })
            for (name in expectedNames) {
                assertTextFitsWhole(unmerged, name)
            }
            for (estimate in expectedEstimates) {
                assertTextFitsWhole(unmerged, estimate)
            }
            val options = merged.filter { it.config.getOrNull(SemanticsProperties.Selected) != null }
            assertEquals("four download quality options at scale=$scale", 4, options.size)
            assertTrue("Normal is selected at scale=$scale", options[1].config[SemanticsProperties.Selected])
            for ((idx, opt) in options.withIndex()) {
                assertTrue("option $idx height >= 48 at scale=$scale (was ${opt.size.height})", opt.size.height >= 48)
                opt.config[SemanticsActions.OnClick].action!!.invoke()
            }
            assertEquals("tapping each option selects QUALITIES in order", QUALITIES, chosen)
        }
    }
}
