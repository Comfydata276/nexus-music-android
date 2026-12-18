package org.medianexus.music.ui.settings

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * "On mobile data" in Settings -> Sound offers exactly Low, Normal, High, Lossless (no "Same as
 * Wi-Fi") and choosing one passes its bitrate cap cleanly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MobileQualityUiTest {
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

    @Test
    fun mobileDataChoiceShowsFourOptionsWithoutSameAsWifi() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        var chosen = 160
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                MobileDataQualityRow(mobileBitrate = chosen, onChoose = { chosen = it })
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        val decor = controller.get().window.decorView
        roots(decor).forEach { it.measureAndLayoutForTest() }
        val nodes = roots(decor).flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
        val radioOptions = nodes.filter { it.config.getOrNull(SemanticsProperties.Selected) != null }
        val labels = radioOptions.map { it.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { s -> s.text } }

        assertEquals(listOf("Low", "Normal", "High", "Lossless"), labels)
        assertFalse("Same as Wi-Fi must not be shown", labels.any { it.contains("Same as Wi-Fi", ignoreCase = true) })
        assertTrue("Normal is selected for 160 kbps", radioOptions[1].config[SemanticsProperties.Selected])

        radioOptions[0].config[SemanticsActions.OnClick].action!!.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(96, chosen)
    }
}
