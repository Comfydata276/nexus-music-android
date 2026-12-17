package org.medianexus.music.ui.requests

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.core.Asked
import org.medianexus.music.core.Pending
import org.medianexus.music.requests.QueueRow
import org.medianexus.music.requests.QueueView
import org.medianexus.music.requests.ServerBatch
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.theme.Dimens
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
 * Requests rows and batch dialog at large text (320 dp wide x 2.0 font) and at ordinary size with
 * short and long album/artist names:
 * - Short [PendingRow] (with and without menu), [ArrivedRow], and [MenuEntry] keep their original
 *   compact heights (56 dp / 56 dp / 52 dp) at ordinary size;
 * - [PendingRow] ("Asked for") grows with its text and never clips or ellipsizes status text;
 * - [ArrivedRow] ("Arrived") never clips or cuts a long album title or "artist • for song" line;
 * - [MenuEntry] ("Take off the list") grows past 52 dp when wrapped at 2.0x text;
 * - [RequestsQueueBlocks] ("In progress" / "Didn't go through") and [BatchLine] keep every word;
 * - [BatchEntry] in landscape (712 x 320 dp with 230 dp keyboard + 24 dp status bar) keeps Cancel
 *   and Request whole and tappable at ordinary size and reachable at 2.0x font scale.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RequestsLargeTextTest {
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

    private fun render(fontScale: Float, merged: Boolean = false, content: @Composable () -> Unit): List<SemanticsNode> {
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
        roots(activity.window.decorView).forEach { it.measureAndLayoutForTest() }
        return roots(activity.window.decorView).flatMap {
            walk(if (merged) it.semanticsOwner.rootSemanticsNode else it.semanticsOwner.unmergedRootSemanticsNode)
        }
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
        assertEquals("all chars laid out for '$expected'", expected.length, layout.getLineEnd(layout.lineCount - 1))
        // Catch fixed-height container clipping the bottom of the text node.
        assertTrue(
            "text height (${layout.size.height}) clipped by node bounds (${node.boundsInRoot.height}) for '$expected'",
            layout.size.height <= node.boundsInRoot.height + 1f,
        )
        assertTrue(
            "text width (${layout.size.width}) clipped by node bounds (${node.boundsInRoot.width}) for '$expected'",
            layout.size.width <= node.boundsInRoot.width + 1f,
        )
        // Also check parent row bounds do not clip the text node vertically.
        var p = node.parent
        while (p != null) {
            if (p.boundsInRoot.height > 0f && p.boundsInRoot.height < 600f) {
                assertTrue(
                    "parent bounds (${p.boundsInRoot}) clip text bottom (${node.boundsInRoot}) for '$expected'",
                    node.boundsInRoot.bottom <= p.boundsInRoot.bottom + 1f &&
                        node.boundsInRoot.top >= p.boundsInRoot.top - 1f,
                )
            }
            p = p.parent
        }
    }

    @Test
    @Config(qualifiers = "w384dp-h832dp-mdpi", fontScale = 1.0f)
    fun shortRowsKeepOriginalHeightsAtOrdinarySize() {
        val removable = Pending(id = 10, album = "mb-10", title = "Bronze Orchard", artist = "Bronze Vane")
        val plain = Pending(id = 11, album = "mb-11", title = "Coral Orchard", artist = "Coral Vane")
        val arrived = Asked(album = "mb-12", title = "Copper Rooms", artist = "Marrow Lane Ensemble", libraryAlbum = "lib-12")
        val nodes = render(fontScale = 1.0f, merged = true) {
            Column(Modifier.fillMaxWidth()) {
                PendingRow(removable, "Bronze Vane \u2022 Being looked for", onMenu = {}, onTakeOff = {})
                PendingRow(plain, "Coral Vane \u2022 Being looked for", onMenu = null, onTakeOff = null)
                ArrivedRow(arrived, "Marrow Lane Ensemble", onOpen = {})
                MenuEntry("Take off the list", onClick = {})
            }
        }
        fun rowHeight(title: String): Float {
            val node = nodes.firstOrNull { n ->
                n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == title } == true
            }
            assertNotNull("merged row for '$title' not found", node)
            return node!!.boundsInRoot.height
        }
        val expectedRow = Dimens.rowHeight.value // 56 dp at mdpi (1 dp == 1 px)
        assertEquals("short removable PendingRow must stay 56 dp", expectedRow, rowHeight("Bronze Orchard"), 0.5f)
        assertEquals("short plain PendingRow must stay 56 dp", expectedRow, rowHeight("Coral Orchard"), 0.5f)
        assertEquals("short ArrivedRow must stay 56 dp", expectedRow, rowHeight("Copper Rooms"), 0.5f)
        assertEquals("short MenuEntry must stay 52 dp", 52f, rowHeight("Take off the list"), 0.5f)
    }

    @Test
    @Config(qualifiers = "w320dp-h900dp-mdpi", fontScale = 2.0f)
    fun pendingRowShortAndLongFitWithoutClippingAt320dpAnd2xFont() {
        val shortAlbum = Pending(id = 1, album = "mb-1", title = "Field Note 161", artist = "Meadow Lark 161")
        val shortLine = "Meadow Lark 161 \u2022 Being looked for"
        val longTitle = "The Longest Quiet Harbour Evening Sessions Volume Four"
        val longArtist = "Rosalind Ferraby-Vanterpool and the Quiet Harbour Orchestra"
        val longAlbum = Pending(id = 2, album = "mb-2", title = longTitle, artist = longArtist)
        val longLine = "$longArtist \u2022 Being looked for"

        val nodes = render(fontScale = 2.0f) {
            Column(Modifier.fillMaxWidth()) {
                PendingRow(shortAlbum, shortLine, onMenu = {}, onTakeOff = {})
                PendingRow(longAlbum, longLine, onMenu = {}, onTakeOff = {})
            }
        }
        assertTextFitsWhole(nodes, shortAlbum.title)
        assertTextFitsWhole(nodes, shortLine)
        assertTextFitsWhole(nodes, longTitle)
        assertTextFitsWhole(nodes, longLine)
    }

    @Test
    @Config(qualifiers = "w384dp-h832dp-mdpi", fontScale = 1.0f)
    fun pendingRowLongArtistKeepsStatusVisibleAtOrdinarySize() {
        val longTitle = "The Longest Quiet Harbour Evening Sessions Volume Four"
        val longArtist = "Rosalind Ferraby-Vanterpool and the Quiet Harbour Orchestra"
        val album = Pending(id = 3, album = "mb-3", title = longTitle, artist = longArtist)
        val line = "$longArtist \u2022 Being looked for"

        val nodes = render(fontScale = 1.0f) {
            PendingRow(album, line, onMenu = {}, onTakeOff = {})
        }
        assertTextFitsWhole(nodes, longTitle)
        assertTextFitsWhole(nodes, line)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi", fontScale = 2.0f)
    fun arrivedRowLongTitleAndSongLineFitAt320dpAnd2xFont() {
        val longTitle = "Midnight Rain Over North Harbour Concert Edition"
        val longArtist = "The North Harbour Philharmonic Chamber Strings Ensemble"
        val line = "$longArtist \u2022 for \u201cLong Harbour Evening Overture\u201d"
        val asked = Asked(album = "mb-4", title = longTitle, artist = longArtist, libraryAlbum = "lib-4")

        val nodes = render(fontScale = 2.0f) {
            ArrivedRow(asked, line, onOpen = {})
        }
        assertTextFitsWhole(nodes, longTitle)
        assertTextFitsWhole(nodes, line)
    }

    @Test
    @Config(qualifiers = "w384dp-h832dp-mdpi", fontScale = 1.0f)
    fun arrivedRowLongTitleAndSongLineFitAtOrdinarySize() {
        val longTitle = "Midnight Rain Over North Harbour Concert Edition"
        val longArtist = "The North Harbour Philharmonic Chamber Strings Ensemble"
        val line = "$longArtist \u2022 for \u201cLong Harbour Evening Overture\u201d"
        val asked = Asked(album = "mb-5", title = longTitle, artist = longArtist, libraryAlbum = "lib-5")

        val nodes = render(fontScale = 1.0f) {
            ArrivedRow(asked, line, onOpen = {})
        }
        assertTextFitsWhole(nodes, longTitle)
        assertTextFitsWhole(nodes, line)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi", fontScale = 2.0f)
    fun menuEntryFitsWithoutClippingAt320dpAnd2xFont() {
        val label = "Take off the list"
        val nodes = render(fontScale = 2.0f) {
            MenuEntry(label, onClick = {})
        }
        assertTextFitsWhole(nodes, label)
    }

    @Test
    @Config(qualifiers = "w320dp-h1200dp-mdpi", fontScale = 2.0f)
    fun queueRowsAndBatchLinesWithLongNamesFitAt320dpAnd2xFont() {
        val longAlbum = "Lantern Tides Extended Nocturne Collection"
        val longDetail = "Rosalind Ferraby-Vanterpool and the Quiet Harbour Orchestra \u00b7 Adding now"
        val failedAlbum = "Evening Rain Over North Jetty Extended Recording"
        val failedDetail = "The North Harbour Philharmonic Chamber Strings Ensemble \u00b7 Requests couldn't be reached in time. Request it again."
        val longSong = "The Quiet Harbour Autumn Evening Song For Strings"
        val songDetail = "Rosalind Ferraby-Vanterpool and the Quiet Harbour Orchestra \u00b7 Couldn't find a release"

        val queue = QueueView(
            inProgress = listOf(QueueRow(1, longAlbum, longDetail)),
            failed = listOf(QueueRow(2, failedAlbum, failedDetail)),
        )
        val nodes = render(fontScale = 2.0f) {
            Column(Modifier.fillMaxWidth()) {
                RequestsQueueBlocks(queue, pageError = null)
                BatchLine(ServerBatch.Row(longSong, songDetail))
            }
        }
        assertTextFitsWhole(nodes, longAlbum)
        assertTextFitsWhole(nodes, longDetail)
        assertTextFitsWhole(nodes, failedAlbum)
        assertTextFitsWhole(nodes, failedDetail)
        assertTextFitsWhole(nodes, longSong)
        assertTextFitsWhole(nodes, songDetail)
    }

    private fun openLandscapeBatchWithInsets(
        fontScale: Float,
        draft: String,
        statusBarDp: Int = 24,
        keyboardDp: Int = 230,
    ): Pair<View, MutableList<String>> {
        RuntimeEnvironment.setFontScale(fontScale)
        val submitted = mutableListOf<String>()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                NexusTheme(THEMES[0]) {
                    BatchEntry(
                        includeSingles = true,
                        savingPreference = false,
                        setSingles = {},
                        close = {},
                        submit = { submitted += it },
                    )
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(1_000, TimeUnit.MILLISECONDS)
        val dialog = (ShadowDialog.getLatestDialog() as? ComponentDialog)?.takeIf { it.isShowing }
        assertNotNull("batch dialog is showing", dialog)
        val decor = dialog!!.window!!.decorView
        val mergedNodes = { roots(decor).flatMap { walk(it.semanticsOwner.rootSemanticsNode) } }
        val box = mergedNodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        box.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()
        box.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(draft))
        val ime = WindowInsetsCompat.Type.ime()
        val status = WindowInsetsCompat.Type.statusBars()
        ViewCompat.dispatchApplyWindowInsets(
            decor,
            WindowInsetsCompat.Builder()
                .setInsets(status, Insets.of(0, statusBarDp, 0, 0))
                .setVisible(status, true)
                .setInsets(ime, Insets.of(0, 0, 0, keyboardDp))
                .setVisible(ime, true)
                .build(),
        )
        shadowOf(Looper.getMainLooper()).idleFor(1_000, TimeUnit.MILLISECONDS)
        roots(decor).forEach { it.measureAndLayoutForTest() }
        return decor to submitted
    }

    private fun assertLabelWhole(decor: View, name: String, safeTop: Float, safeBottom: Float) {
        val unmerged = roots(decor).flatMap { walk(it.semanticsOwner.unmergedRootSemanticsNode) }
        val label = unmerged.firstOrNull { n ->
            n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == name } == true &&
                n.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null
        }
        assertNotNull("label '$name' not found", label)
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(label!!.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
        val layout = layouts.single()
        assertFalse("label '$name' overflowed vertically", layout.didOverflowHeight)
        for (i in 0 until layout.lineCount) {
            assertFalse("label '$name' line $i ellipsized", layout.isLineEllipsized(i))
            assertTrue(
                "label '$name' line $i cut horizontally (${layout.getLineRight(i)} > ${layout.size.width})",
                layout.getLineRight(i) <= layout.size.width + 0.5f,
            )
        }
        assertEquals("label '$name' chars complete", name.length, layout.getLineEnd(layout.lineCount - 1))
        assertTrue(
            "label '$name' height clipped (layout=${layout.size.height}, node=${label.boundsInRoot.height})",
            layout.size.height <= label.boundsInRoot.height + 1f,
        )
        assertTrue(
            "label '$name' outside safe vertical band [$safeTop, $safeBottom]: ${label.boundsInWindow}",
            label.boundsInWindow.top >= safeTop - 1f && label.boundsInWindow.bottom <= safeBottom + 1f,
        )
    }

    @Test
    @Config(qualifiers = "w712dp-h320dp-land-mdpi", fontScale = 1.0f)
    fun batchDialogLandscape320dpWithKeyboardKeepsButtonsWholeAndSubmitsAtOrdinaryText() {
        val draft = "Coral Vane | Coral Orchard | Coral Bridge"
        val statusBar = 24
        val keyboard = 230
        val (decor, submitted) = openLandscapeBatchWithInsets(fontScale = 1.0f, draft = draft, statusBarDp = statusBar, keyboardDp = keyboard)
        val safeTop = statusBar.toFloat()
        val safeBottom = (decor.height - keyboard).toFloat()
        val merged = roots(decor).flatMap { walk(it.semanticsOwner.rootSemanticsNode) }

        // Without scrolling or dismissing the keyboard, both buttons and labels are whole inside the safe band.
        for (name in listOf("Cancel", "Request")) {
            val btn = merged.first {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == name }
            }
            val seen = btn.boundsInRoot
            assertTrue("$name touch target shrunk below 48 dp (seen=${seen.height}, size=${btn.size.height})", seen.height >= 48f - 1f)
            assertTrue("$name height clipped (seen=${seen.height}, size=${btn.size.height})", seen.height >= btn.size.height - 1f)
            assertTrue("$name width clipped (seen=${seen.width}, size=${btn.size.width})", seen.width >= btn.size.width - 1f)
            assertTrue("$name above status bar (${btn.boundsInWindow}, safeTop=$safeTop)", btn.boundsInWindow.top >= safeTop - 1f)
            assertTrue("$name below keyboard (${btn.boundsInWindow}, safeBottom=$safeBottom)", btn.boundsInWindow.bottom <= safeBottom + 1f)
            assertLabelWhole(decor, name, safeTop, safeBottom)
        }

        val request = merged.first {
            it.config.getOrNull(SemanticsActions.OnClick) != null &&
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Request" }
        }
        request.config[SemanticsActions.OnClick].action!!.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals("tapping Request sends the typed draft", listOf(draft), submitted)
    }

    @Test
    @Config(qualifiers = "w712dp-h320dp-land-mdpi", fontScale = 2.0f)
    fun batchDialogLandscape320dpWithKeyboardKeepsButtonsReachableAndSubmitsAtTwiceTheType() {
        val draft = "Coral Vane | Coral Orchard | Coral Bridge"
        val statusBar = 24
        val keyboard = 230
        val (decor, submitted) = openLandscapeBatchWithInsets(fontScale = 2.0f, draft = draft, statusBarDp = statusBar, keyboardDp = keyboard)
        val safeTop = statusBar.toFloat()
        val safeBottom = (decor.height - keyboard).toFloat()

        fun merged() = roots(decor).flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
        fun button(name: String) = merged().first {
            it.config.getOrNull(SemanticsActions.OnClick) != null &&
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == name }
        }
        fun buttonScroller(name: String): SemanticsNode? {
            var p = button(name).parent
            while (p != null) {
                if (p.config.getOrNull(SemanticsActions.ScrollBy) != null) return p
                p = p.parent
            }
            return null
        }

        for (name in listOf("Cancel", "Request")) {
            fun whole(): Boolean {
                roots(decor).forEach { it.measureAndLayoutForTest() }
                val btn = button(name)
                val seen = btn.boundsInRoot
                return seen.height >= btn.size.height - 1f &&
                    seen.width >= btn.size.width - 1f &&
                    seen.height >= 48f - 1f &&
                    btn.boundsInWindow.top >= safeTop - 1f &&
                    btn.boundsInWindow.bottom <= safeBottom + 1f
            }
            var tries = 0
            while (!whole() && tries++ < 10) {
                buttonScroller(name)?.config?.get(SemanticsActions.ScrollBy)?.action?.invoke(0f, 24f)
                shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
            }
            assertTrue("$name must be reachable whole within [$safeTop, $safeBottom]", whole())
            assertLabelWhole(decor, name, safeTop, safeBottom)
        }

        button("Request").config[SemanticsActions.OnClick].action!!.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals("tapping Request sends the typed draft at 2.0x", listOf(draft), submitted)
    }
}
