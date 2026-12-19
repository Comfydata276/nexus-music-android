package org.medianexus.music.ui.settings

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.FakeRecapBridge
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
 * A2 stage 1: the one-time notice and the Settings rows at 360 dp, at 1.3x text, and on a phone on
 * its side. The notice's text scrolls and its three buttons are always whole on screen. Pictures
 * go to `app/build/a2-pictures/` for the report.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecapChoicePicturesTest {
    @get:Rule val composeAwake = ComposeAwake()
    private val scope = FakeRecapBridge.SCOPE
    private val words = FakeRecapBridge.words
    // (The report's own words, at their real length: the fake's are short.)
    private val real = words.copy(
        body = "Nexus Music keeps a detailed record of what you play (which songs, when, for how long and on which device) so it can make you a yearly recap. It starts when you press OK. Press Switch off to leave it off. Later, recaps will be able to show how your listening compares with other people on this server, by name; you can leave comparisons in Settings, About. You can switch this off at any time in Settings, About. Switching off keeps what was already recorded until you use Delete my listening data.",
        recordingLine = "Off stops the detailed record for your yearly recap. Your plays still count in Your stats, and what was already recorded is kept until you use Delete my listening data.",
    )
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun end() {
        for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
        frames()
        RuntimeEnvironment.setFontScale(1f)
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

    private fun picture(name: String, activity: ComponentActivity, dialog: ComponentDialog?) {
        val decor = activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        decor.draw(canvas)
        dialog?.window?.decorView?.let { box ->
            canvas.drawARGB(150, 0, 0, 0)
            canvas.save()
            canvas.translate((decor.width - box.width) / 2f, (decor.height - box.height) / 2f)
            box.draw(canvas)
            canvas.restore()
        }
        val out = File("build/a2-pictures").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun notice(name: String, scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val view = FakeRecapBridge.State(scope, "not_told", notSaved = true).view().copy(words = real)
        controller.get().setContent { NexusTheme(THEMES[0]) { RecapChoiceNotice(view, RecapChooser.NONE, close = {}) } }
        frames(500)
        val box = dialog()!!.window!!.decorView
        val screen = controller.get().window.decorView
        assertTrue("$name: the box fits the screen (${box.height} <= ${screen.height})", box.height <= screen.height)
        for (label in listOf(real.ok, real.switchOff, real.read)) {
            val button = nodes(box).first { it.config.getOrNull(SemanticsActions.OnClick) != null && label in words(it) }
            val bounds = button.boundsInWindow
            assertTrue("$name: $label whole on screen ($bounds in ${box.width}x${box.height})",
                bounds.top >= 0f && bounds.bottom <= box.height && bounds.left >= 0f && bounds.right <= box.width)
        }
        assertTrue("$name: the line is shown", FakeRecapBridge.NOT_SAVED in nodes(box).flatMap(::words))
        picture(name, controller.get(), dialog())
    }

    private fun settings(name: String, scale: Float, state: FakeRecapBridge.State) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val view = state.view().copy(words = real)
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                Column(Modifier.verticalScroll(rememberScrollState())) { RecapChoiceSetting(view, RecapChooser.NONE) }
            }
        }
        frames(500)
        picture(name, controller.get(), null)
    }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun noticeAt360() = notice("notice-360dp", 1f)

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun noticeAt360LargeText() = notice("notice-360dp-1.3x", 1.3f)

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun noticeOnItsSideLargeText() = notice("notice-landscape-1.3x", 1.3f)

    @Test @Config(qualifiers = "w556dp-h313dp-land-xhdpi")
    fun noticeOnASmallPhoneOnItsSideLargeText() = notice("notice-small-landscape-1.3x", 1.3f)

    /** R-A2P must fix 4: the largest text on a small phone on its side, with the failure line: the
     *  title, text and line scroll together; the three buttons stay whole, full size and pressable;
     *  the text's last sentence and the whole line can be scrolled to. */
    @Test @Config(qualifiers = "w480dp-h270dp-land-xhdpi")
    fun noticeAtTheLargestTextOnASmallPhoneOnItsSide() {
        RuntimeEnvironment.setFontScale(2f)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val view = FakeRecapBridge.State(scope, "not_told", notSaved = true).view().copy(words = real)
        controller.get().setContent { NexusTheme(THEMES[0]) { RecapChoiceNotice(view, RecapChooser.NONE, close = {}) } }
        frames(500)
        val box = dialog()!!.window!!.decorView
        val screen = controller.get().window.decorView
        assertTrue("the box fits the screen (${box.height} <= ${screen.height})", box.height <= screen.height)
        val touch = 48f * box.resources.displayMetrics.density
        for (label in listOf(real.ok, real.switchOff, real.read)) {
            val button = nodes(box).firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && label in words(it) }
            assertTrue("$label is there to press", button != null)
            val bounds = button!!.boundsInWindow
            assertTrue("$label whole on screen ($bounds in ${box.width}x${box.height})",
                bounds.top >= 0f && bounds.bottom <= box.height && bounds.left >= 0f && bounds.right <= box.width)
            assertTrue("$label full size (${bounds.height} >= $touch)", bounds.height >= touch - 1f)
        }
        val scroller = nodes(box).firstOrNull { it.config.getOrNull(SemanticsActions.ScrollBy) != null }
        assertTrue("the text scrolls", scroller != null)
        val port = scroller!!.boundsInWindow
        fun scroll(by: Float) {
            nodes(box).first { it.config.getOrNull(SemanticsActions.ScrollBy) != null }.config[SemanticsActions.ScrollBy].action!!.invoke(0f, by)
            frames(2_000)
            composeRoots(box).forEach { it.measureAndLayoutForTest() }
        }
        fun offset() = nodes(box).first { it.config.getOrNull(SemanticsActions.ScrollBy) != null }
            .config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange)
            ?.let { "${it.value()} of ${it.maxValue()}" }
        fun top(node: SemanticsNode) = node.positionInWindow.y
        fun bottom(node: SemanticsNode) = node.positionInWindow.y + node.size.height
        fun lastSentence() = nodes(box).first { words(it).any { text -> text.endsWith("Delete my listening data.") } }
        fun line() = nodes(box).first { FakeRecapBridge.NOT_SAVED in words(it) }
        fun seen(node: SemanticsNode, what: String, edge: Float) =
            assertTrue("$what can be scrolled into view ($edge in ${port.top}..${port.bottom}, scrolled ${offset()})", edge >= port.top - 1f && edge <= port.bottom + 1f)
        // To the end: the failure line's end is reached, and its start can be scrolled back to.
        scroll(100_000f)
        seen(line(), "the failure line's end", bottom(line()))
        scroll(top(line()) - port.top)
        seen(line(), "the failure line's start", top(line()))
        picture("notice-small-landscape-2x-line", controller.get(), dialog())
        // Up to the end of the text (its last sentence, at the end of the one paragraph).
        scroll(bottom(lastSentence()) - port.bottom)
        seen(lastSentence(), "the text's last sentence", bottom(lastSentence()))
        picture("notice-small-landscape-2x-scrolled", controller.get(), dialog())
    }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun settingsOnWithComparisons() = settings("settings-on-360dp", 1f, FakeRecapBridge.State(scope, "on"))

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun settingsNotKnownLargeText() = settings("settings-not-known-360dp-1.3x", 1.3f, FakeRecapBridge.State(scope, null))

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun settingsOffFailedOnItsSide() = settings("settings-off-failed-landscape-1.3x", 1.3f, FakeRecapBridge.State(scope, "off", notSaved = true))
}
