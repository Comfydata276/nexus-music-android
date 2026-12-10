package org.medianexus.music.ui.requests

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.requests.QueueRow
import org.medianexus.music.requests.QueueView
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, qualifiers = "w320dp-h640dp-mdpi")
class RequestsQueueUiTest {
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun end() {
        for (c in made) runCatching { if (!c.get().isDestroyed) c.pause().stop().destroy() }
        made.clear()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun roots(view: View): List<ViewRootForTest> = when {
        view is ViewRootForTest -> listOf(view)
        view is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)

    private fun renderNodes(fontScale: Float = 1.0f, content: @Composable () -> Unit): List<SemanticsNode> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val activity = controller.get()
        activity.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                NexusTheme(THEMES[0]) { content() }
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        return roots(activity.window.decorView).flatMap { all(it.semanticsOwner.rootSemanticsNode) }
    }

    private fun textsOf(nodes: List<SemanticsNode>): List<String> =
        nodes.flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    @Test
    fun inProgressAndDidntGoThroughRenderExactWordsReadOnly() {
        val queue = QueueView(
            inProgress = listOf(
                QueueRow(1, "List of albums", "3 of 20 added"),
                QueueRow(2, "Glass Orchard", "Quillon Vane · Adding now"),
                QueueRow(3, "Paper Tides", "Quillon Vane · Queued"),
                QueueRow(4, "List of albums", "Waiting for the device that started it. Open Nexus Music there to carry on."),
            ),
            failed = listOf(
                QueueRow(5, "Iron Kite", "Alder Shore · Requests couldn't be reached in time. Request it again."),
            ),
            sidebar = "Requests (4)",
        )
        val texts = textsOf(renderNodes { RequestsQueueBlocks(queue, pageError = null) })
        assertTrue("In progress heading: $texts", "In progress" in texts)
        assertTrue("Didn't go through heading: $texts", "Didn't go through" in texts)
        assertTrue("Batch row: $texts", "List of albums" in texts && "3 of 20 added" in texts)
        assertTrue("Adding now row: $texts", "Glass Orchard" in texts && "Quillon Vane · Adding now" in texts)
        assertTrue("Queued row: $texts", "Paper Tides" in texts && "Quillon Vane · Queued" in texts)
        assertTrue("Waiting row: $texts", "Waiting for the device that started it. Open Nexus Music there to carry on." in texts)
        assertTrue("Failed row: $texts", "Iron Kite" in texts && "Alder Shore · Requests couldn't be reached in time. Request it again." in texts)
        assertFalse("Read-only: no Take off the list on queue rows: $texts", texts.any { it.contains("Take off") })
    }

    @Test
    fun greyBatchButtonExplainsWhyOnlyWhenOwnListIsWorking() {
        val expected = "Wait for this list to finish before starting another."
        val working = renderNodes { BatchActionBlock(enabled = false, showOwnListWait = true, onOpen = {}) }
        val workingTexts = textsOf(working)
        assertTrue("Explains why button is disabled: $workingTexts", expected in workingTexts)
        assertTrue(working.any { it.config.getOrNull(SemanticsProperties.Disabled) != null && it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Request a batch…" } })

        val idleTexts = textsOf(renderNodes { BatchActionBlock(enabled = true, showOwnListWait = false, onOpen = {}) })
        assertFalse("No wait line when enabled: $idleTexts", expected in idleTexts)

        val offlineTexts = textsOf(renderNodes { BatchActionBlock(enabled = false, showOwnListWait = false, onOpen = {}) })
        assertFalse("No wait line when disabled for offline: $offlineTexts", expected in offlineTexts)
    }

    @Test
    fun queueErrorShownUnlessDuplicatedByPageError() {
        val msg = "Requests can't be reached right now. Nexus Music will retry."
        val shown = textsOf(renderNodes { RequestsQueueBlocks(QueueView(error = msg), pageError = null) })
        assertTrue("Queue error shown when unique: $shown", msg in shown)
        val deduped = textsOf(renderNodes { RequestsQueueBlocks(QueueView(error = msg), pageError = msg) })
        assertFalse("Queue error suppressed when matching pageError: $deduped", msg in deduped)
    }

    @Test
    fun smallScreen320dpAt2xFontScaleRendersUnclipped() {
        val queue = QueueView(
            inProgress = listOf(
                QueueRow(1, "List of albums", "3 of 20 added"),
                QueueRow(2, "List of albums", "Waiting for the device that started it. Open Nexus Music there to carry on."),
            ),
            failed = listOf(
                QueueRow(3, "Iron Kite", "Alder Shore · Requests couldn't be reached in time. Request it again."),
            ),
        )
        val nodes = renderNodes(fontScale = 2.0f) {
            Column(Modifier.fillMaxWidth()) {
                BatchActionBlock(enabled = false, showOwnListWait = true, onOpen = {})
                RequestsQueueBlocks(queue, pageError = null)
            }
        }
        val texts = textsOf(nodes)
        assertTrue("Heading present at 320dp 2x: $texts", "In progress" in texts && "Didn't go through" in texts)
        assertTrue("Wait line present at 320dp 2x: $texts", "Wait for this list to finish before starting another." in texts)
        val rootWidth = nodes.first().boundsInRoot.right
        for (node in nodes) {
            if (node.config.getOrNull(SemanticsProperties.Text)?.isNotEmpty() == true) {
                assertTrue("Node width > 0: ${node.boundsInRoot}", node.boundsInRoot.width > 0f)
                assertTrue("Node height > 0: ${node.boundsInRoot}", node.boundsInRoot.height > 0f)
                assertTrue("Node right ${node.boundsInRoot.right} <= root $rootWidth", node.boundsInRoot.right <= rootWidth + 1f)
            }
        }
    }
}
