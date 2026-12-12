package org.medianexus.music.ui.requests

import android.os.Looper
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.requests.QueueRow
import org.medianexus.music.requests.QueueTarget
import org.medianexus.music.requests.QueueView
import org.medianexus.music.requests.ServerBatch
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

    /** Compose passes a change on from the main thread, and asks for that again only once it has been done.
     *  Robolectric throws the main thread's waiting work away after each test: an earlier test of this process
     *  (of any class) that ended just after a change left Compose waiting for good, and nothing changed here
     *  was ever drawn (P99). What was left is done first. */
    @Before
    fun nothingLeftWaitingInCompose() {
        val main = AndroidUiDispatcher.Main[ContinuationInterceptor]!!
        val left = AndroidUiDispatcher::class.java.getDeclaredField("dispatchCallback").apply { isAccessible = true }.get(main)
        (left as Runnable).run()
        (left as Choreographer.FrameCallback).doFrame(System.nanoTime())
    }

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
    fun batchButtonStaysUsableWithoutWaitForCurrentLine() {
        val gone = "Wait for this list to finish before starting another."
        val enabled = renderNodes { BatchActionBlock(enabled = true, onOpen = {}) }
        val enabledTexts = textsOf(enabled)
        assertFalse("Old wait line must be gone: $enabledTexts", gone in enabledTexts)
        assertTrue(enabled.any { it.config.getOrNull(SemanticsProperties.Disabled) == null && it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Request a batch…" } })

        val offline = renderNodes { BatchActionBlock(enabled = false, onOpen = {}) }
        val offlineTexts = textsOf(offline)
        assertFalse("No wait line when disabled for offline: $offlineTexts", gone in offlineTexts)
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
                QueueRow(1, "List of albums", "Queued · 3 to add"),
                QueueRow(2, "List of albums", "Queued · 2 to add"),
                QueueRow(3, "List of albums", "Waiting for the device that started it. Open Nexus Music there to carry on."),
            ),
            failed = listOf(
                QueueRow(4, "Iron Kite", "Alder Shore · Requests couldn't be reached in time. Request it again."),
            ),
        )
        val nodes = renderNodes(fontScale = 2.0f) {
            Column(Modifier.fillMaxWidth()) {
                BatchActionBlock(enabled = true, onOpen = {})
                RequestsQueueBlocks(queue, pageError = null)
            }
        }
        val texts = textsOf(nodes)
        assertTrue("Heading present at 320dp 2x: $texts", "In progress" in texts && "Didn't go through" in texts)
        assertTrue("Queued rows present at 320dp 2x: $texts", "Queued · 3 to add" in texts && "Queued · 2 to add" in texts)
        assertFalse("Old wait line gone at 320dp 2x: $texts", "Wait for this list to finish before starting another." in texts)
        val rootWidth = nodes.first().boundsInRoot.right
        for (node in nodes) {
            if (node.config.getOrNull(SemanticsProperties.Text)?.isNotEmpty() == true) {
                assertTrue("Node width > 0: ${node.boundsInRoot}", node.boundsInRoot.width > 0f)
                assertTrue("Node height > 0: ${node.boundsInRoot}", node.boundsInRoot.height > 0f)
                assertTrue("Node right ${node.boundsInRoot.right} <= root $rootWidth", node.boundsInRoot.right <= rootWidth + 1f)
            }
        }
    }

    @Test
    fun p96Fix1AndFix2RefusedListShowsOnPageWithoutBeingWipedAndClearsOnViewChange() {
        // Verify RequestsPage wires pages.followBatches into batchWords.
        val pageSource = File("src/main/kotlin/org/medianexus/music/ui/requests/RequestsPage.kt").readText()
        assertTrue("RequestsPage must pass refusal words from followBatches into batchWords", pageSource.contains("pages.followBatches {"))

        val scope = AppScope(buildJsonObject {
            put("backend", "b"); put("generation", 1); put("account", 1); put("session", 10); put("restore", 1); put("life", 1)
        })
        val target = object : QueueTarget { override val scope = scope; override fun active() = true }
        val dir = Files.createTempDirectory("nexus-p96-ui-fix1").toFile()
        try {
            val working = mutableStateOf(true)
            var begins = 0
            val batch = ServerBatch(
                dir, activeWaitMs = 20, finishPauseMs = 30, errorWaitMs = 40, maxErrorWaitMs = 200,
                call = { _, step, _ ->
                    when (step) {
                        "batch_begin" -> if (++begins == 1) buildJsonObject { put("job", 1) } else buildJsonObject {
                            put("error", "Requests are busy. Try again in a moment."); put("busy", true)
                        }
                        "batch_queue" -> buildJsonObject {
                            put("states", buildJsonObject { if (working.value) put("1", "working") })
                        }
                        "batch_progress" -> buildJsonObject {
                            put("working", working.value)
                            put("notice", if (working.value) "Your Nexus server is working through this batch." else "The request batch has finished.")
                            put("rows", buildJsonArray {})
                        }
                        else -> error("unexpected $step")
                    }
                },
            )
            batch.submit(target, "Artist 1 | Alb 1 | Song 1", false)
            batch.submit(target, "Artist 2 | Alb 2 | Song 2", false)

            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            made += controller
            val activity = controller.get()
            activity.setContent {
                NexusTheme(THEMES[0]) {
                    val view by batch.state.collectAsStateWithLifecycle()
                    val ownBatch = view.takeIf { it.scope != null }
                    var batchWords by rememberBatchWords(1L, ownBatch)
                    val work = rememberCoroutineScope()
                    LaunchedEffect(Unit) {
                        batch.follow(target, onError = { words ->
                            val at = batch.state.value.takeIf { it.scope != null }?.let { it.job to it.notice } ?: (null to null)
                            work.launch { batchWords = words to at }
                        })
                    }
                    val notice = batchNotice(connected = true, words = batchWords, own = ownBatch)
                    if (!notice.isNullOrEmpty()) androidx.compose.foundation.text.BasicText(notice)
                }
            }
            fun rendered(): List<String> {
                shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                return textsOf(roots(activity.window.decorView).flatMap { all(it.semanticsOwner.rootSemanticsNode) })
            }
            val deadline = System.currentTimeMillis() + 3_000L
            var texts = rendered()
            while ("Requests are busy. Try again in a moment." !in texts && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
                texts = rendered()
            }
            assertTrue("Refusal sentence must appear on page even with list 1 working and same-pass transition: $texts", "Requests are busy. Try again in a moment." in texts)
            // Stay readable while list 1 keeps working (not wiped on recomposition).
            Thread.sleep(60)
            texts = rendered()
            assertTrue("Refusal sentence must stay readable until block view changes: $texts", "Requests are busy. Try again in a moment." in texts)
            // Once list 1 finishes, block view changes -> refusal clears and finished words show.
            working.value = false
            val doneDeadline = System.currentTimeMillis() + 3_000L
            while ("The request batch has finished." !in texts && System.currentTimeMillis() < doneDeadline) {
                Thread.sleep(20)
                texts = rendered()
            }
            assertTrue("Finished notice must show once list 1 finishes: $texts", "The request batch has finished." in texts)
            assertFalse("Refusal sentence must clear when block view changes: $texts", "Requests are busy. Try again in a moment." in texts)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96Fix2StaleBadInputClearsForFinishedMissedAndGoneNotices() {
        val scope = AppScope(buildJsonObject { put("generation", 1); put("account", 1); put("session", 10); put("restore", 1); put("life", 1) })
        val ownState = mutableStateOf<ServerBatch.View?>(
            ServerBatch.View(scope, "Your Nexus server is working through this batch.", working = true, job = JsonPrimitive(1)),
        )
        val bad = "Enter each song on its own line as Artist | Album | Song."
        var triggerBadPaste: (() -> Unit)? = null
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val activity = controller.get()
        activity.setContent {
            NexusTheme(THEMES[0]) {
                val own = ownState.value
                var batchWords by rememberBatchWords(1L, own)
                triggerBadPaste = { batchWords = bad to (own?.job to own?.notice) }
                val notice = batchNotice(connected = true, words = batchWords, own = own)
                if (!notice.isNullOrEmpty()) androidx.compose.foundation.text.BasicText(notice)
            }
        }
        /** What is on screen once `words` are, or after 5 s without them. */
        fun rendered(words: String): List<String> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
                shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
                val texts = textsOf(roots(activity.window.decorView).flatMap { all(it.semanticsOwner.rootSemanticsNode) })
                if (words in texts || System.nanoTime() > deadline) return texts
                Thread.sleep(5)
            }
        }
        fun assertShown(what: String, words: String) = rendered(words).let { assertTrue("$what: $it", words in it) }
        assertShown("Working notice shown first", "Your Nexus server is working through this batch.")
        // Bad paste shows bad-input words while list 1 is still working.
        triggerBadPaste!!.invoke()
        assertShown("Bad paste words shown while working", bad)
        // List 1 finishes with missed hint -> bad-input words must clear and NOT cover finished + missed hint!
        val finishedMissed = "The request batch has finished.\nRequest the batch again to finish the songs that were missed."
        ownState.value = ServerBatch.View(scope, finishedMissed, working = false, job = JsonPrimitive(1))
        val afterFinish = rendered(finishedMissed)
        assertTrue("Finished + missed hint must show: $afterFinish", finishedMissed in afterFinish)
        assertFalse("Stale bad-input words must not cover finished notice: $afterFinish", bad in afterFinish)
        // Bad paste again, then server says job is gone -> must clear and show gone notice!
        triggerBadPaste.invoke()
        assertShown("Bad paste shown again", bad)
        val gone = "The Nexus server no longer has that request."
        ownState.value = ServerBatch.View(scope, gone, working = false, job = null)
        val afterGone = rendered(gone)
        assertTrue("Job-gone notice must show: $afterGone", gone in afterGone)
        assertFalse("Stale bad-input words must not cover job-gone notice: $afterGone", bad in afterGone)
    }

    /** P100: a wrong paste while a list that ended stands in the block: its words come beside what the list
     *  ended with, never in its place (the row under "Didn't go through" is hidden meanwhile, P99). While a
     *  list is worked through, they stand in for the working line, as before. */
    @Test
    fun p100AWrongPasteLeavesTheReasonAListFailedOnTheScreen() {
        val scope = AppScope(buildJsonObject { put("generation", 1); put("account", 1); put("session", 10); put("restore", 1); put("life", 1) })
        val bad = "Enter each song on its own line as Artist | Album | Song."
        val why = "The server couldn\u2019t process this request. Ask the Nexus server admin to check Requests."
        fun shown(own: ServerBatch.View) = textsOf(renderNodes(fontScale = 2f) { BatchNotices(connected = true, words = bad to (own.job to own.notice), own = own) })
        assertEquals(listOf(bad, why), shown(ServerBatch.View(scope, why, working = false, job = JsonPrimitive(1))))
        assertEquals(listOf(bad), shown(ServerBatch.View(scope, "Your Nexus server is working through this batch.", working = true, job = JsonPrimitive(1))))
        assertEquals("nothing of a list", listOf(bad), shown(ServerBatch.View(scope, "The Nexus server no longer has that request.", job = null)))
    }
}
