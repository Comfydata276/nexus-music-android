package org.medianexus.music.ui.settings

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.store.PlaybackApp
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Destructive buttons in Settings and the pages Settings opens use the app's danger red style
 * (`TextButton(..., danger = true)`), while non-destructive buttons such as Sign out do not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsDangerButtonsTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun end() {
        for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
        made.clear()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun roots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)

    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun dangerPixelCount(view: View, node: SemanticsNode, dangerArgb: Int): Int {
        val width = view.width.coerceAtLeast(1)
        val height = view.height.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val bounds = node.boundsInWindow
        val left = bounds.left.toInt().coerceIn(0, width - 1)
        val top = bounds.top.toInt().coerceIn(0, height - 1)
        val right = bounds.right.toInt().coerceIn(left + 1, width)
        val bottom = bounds.bottom.toInt().coerceIn(top + 1, height)
        val targetR = (dangerArgb shr 16) and 0xFF
        val targetG = (dangerArgb shr 8) and 0xFF
        val targetB = dangerArgb and 0xFF
        var hits = 0
        for (y in top until bottom) {
            for (x in left until right) {
                val p = bitmap.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (abs(r - targetR) <= 4 && abs(g - targetG) <= 4 && abs(b - targetB) <= 4) hits++
            }
        }
        bitmap.recycle()
        return hits
    }

    @Test
    fun controlAppForgetButtonUsesDangerRedAndTriggersCallback() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        var forgot = 0
        val app = PlaybackApp(
            packageName = "com.example.remote",
            certificate = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
            allowed = true,
            seen = true,
            label = "Car Remote",
        )
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                ControlApp(app = app, onAllow = {}, onForget = { forgot++ })
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        val decor = controller.get().window.decorView
        roots(decor).forEach { it.measureAndLayoutForTest() }
        val forgetNode = roots(decor)
            .flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null && "Forget" in words(it) }

        val dangerPixels = dangerPixelCount(decor, forgetNode, THEMES[0].danger.toArgb())
        assertTrue("Forget button must be drawn in danger red, saw $dangerPixels danger pixels", dangerPixels > 100)

        forgetNode.config[SemanticsActions.OnClick].action!!.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertEquals(1, forgot)
    }

    @Test
    fun dangerButtonIsRedAndSignOutStyleIsNotRed() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                Column {
                    TextButton("Remove all", onClick = {}, danger = true)
                    TextButton("Sign out", onClick = {})
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        val decor = controller.get().window.decorView
        roots(decor).forEach { it.measureAndLayoutForTest() }
        val all = roots(decor).flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
        val removeAll = all.first { it.config.getOrNull(SemanticsActions.OnClick) != null && "Remove all" in words(it) }
        val signOut = all.first { it.config.getOrNull(SemanticsActions.OnClick) != null && "Sign out" in words(it) }

        val dangerArgb = THEMES[0].danger.toArgb()
        assertTrue("Remove all must render in danger red", dangerPixelCount(decor, removeAll, dangerArgb) > 100)
        assertEquals("Sign out must not render in danger red", 0, dangerPixelCount(decor, signOut, dangerArgb))
    }
}
