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
 * long album and artist names:
 * - [PendingRow] ("Asked for") grows with its text and never clips or ellipsizes status text;
 * - [ArrivedRow] ("Arrived") never clips or cuts a long album title or "artist • for song" line;
 * - [MenuEntry] ("Take off the list") grows past 52 dp when wrapped at 2.0x text;
 * - [RequestsQueueBlocks] ("In progress" / "Didn't go through") and [BatchLine] keep every word;
 * - [BatchEntry] in landscape with the keyboard up keeps Cancel and Request visible without scrolling.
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

    private fun renderUnmerged(fontScale: Float, content: @Composable () -> Unit): List<SemanticsNode> {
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
        return roots(activity.window.decorView).flatMap { walk(it.semanticsOwner.unmergedRootSemanticsNode) }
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
        for (i in 0 until layout.lineCount) {
            assertFalse("line $i ellipsized for '$expected'", layout.isLineEllipsized(i))
        }
        assertFalse("visual overflow for '$expected'", layout.hasVisualOverflow || layout.didOverflowHeight)
        assertEquals("all chars laid out for '$expected'", expected.length, layout.getLineEnd(layout.lineCount - 1))
        // Catch fixed-height container clipping the bottom of the text node (L6 fault).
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
    @Config(qualifiers = "w320dp-h900dp-mdpi", fontScale = 2.0f)
    fun pendingRowShortAndLongFitWithoutClippingAt320dpAnd2xFont() {
        val shortAlbum = Pending(id = 1, album = "mb-1", title = "Field Note 161", artist = "Meadow Lark 161")
        val shortLine = "Meadow Lark 161 \u2022 Being looked for"
        val longTitle = "The Longest Quiet Harbour Evening Sessions Volume Four"
        val longArtist = "Rosalind Ferraby-Vanterpool and the Quiet Harbour Orchestra"
        val longAlbum = Pending(id = 2, album = "mb-2", title = longTitle, artist = longArtist)
        val longLine = "$longArtist \u2022 Being looked for"

        val nodes = renderUnmerged(fontScale = 2.0f) {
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

        val nodes = renderUnmerged(fontScale = 1.0f) {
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

        val nodes = renderUnmerged(fontScale = 2.0f) {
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

        val nodes = renderUnmerged(fontScale = 1.0f) {
            ArrivedRow(asked, line, onOpen = {})
        }
        assertTextFitsWhole(nodes, longTitle)
        assertTextFitsWhole(nodes, line)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi", fontScale = 2.0f)
    fun menuEntryFitsWithoutClippingAt320dpAnd2xFont() {
        val label = "Take off the list"
        val nodes = renderUnmerged(fontScale = 2.0f) {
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
        val nodes = renderUnmerged(fontScale = 2.0f) {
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

    private fun checkBatchLandscapeButtonsPinnedAboveKeyboard(fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                NexusTheme(THEMES[0]) {
                    BatchEntry(includeSingles = true, savingPreference = false, setSingles = {}, close = {}, submit = {})
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(1_000, TimeUnit.MILLISECONDS)
        val dialog = (ShadowDialog.getLatestDialog() as? ComponentDialog)?.takeIf { it.isShowing }
        assertNotNull("batch dialog is showing", dialog)
        val decor = dialog!!.window!!.decorView
        val allNodes = { roots(decor).flatMap { walk(it.semanticsOwner.rootSemanticsNode) } }
        val box = allNodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        box.config[SemanticsActions.SetText].action!!.invoke(
            AnnotatedString("Small Finch | | Soft Rain\nHollow Brook | | Bright Sky\nBlue Thread | | Quiet Hill"),
        )
        val kb = 230
        val type = WindowInsetsCompat.Type.ime()
        ViewCompat.dispatchApplyWindowInsets(
            decor,
            WindowInsetsCompat.Builder().setInsets(type, androidx.core.graphics.Insets.of(0, 0, 0, kb)).setVisible(type, true).build(),
        )
        shadowOf(Looper.getMainLooper()).idleFor(1_000, TimeUnit.MILLISECONDS)
        roots(decor).forEach { it.measureAndLayoutForTest() }

        // WITHOUT scrolling, both Cancel and Request must sit whole above the keyboard.
        for (name in listOf("Cancel", "Request")) {
            val btn = allNodes().first {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == name }
            }
            val seen = btn.boundsInRoot
            assertTrue("$name height clipped (seen=${seen.height}, size=${btn.size.height})", seen.height >= btn.size.height - 1)
            assertTrue("$name width clipped (seen=${seen.width}, size=${btn.size.width})", seen.width >= btn.size.width - 1)
            assertTrue("$name above top (${btn.boundsInWindow})", btn.boundsInWindow.top >= 0f)
            assertTrue(
                "$name must stay above keyboard without scrolling (bottom=${btn.boundsInWindow.bottom}, limit=${decor.height - kb})",
                btn.boundsInWindow.bottom <= decor.height - kb + 1f,
            )
        }
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi", fontScale = 1.0f)
    fun batchDialogLandscapeWithKeyboardKeepsButtonsInViewAtOrdinaryText() =
        checkBatchLandscapeButtonsPinnedAboveKeyboard(1.0f)

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi", fontScale = 2.0f)
    fun batchDialogLandscapeWithKeyboardKeepsButtonsInViewAtTwiceTheType() =
        checkBatchLandscapeButtonsPinnedAboveKeyboard(2.0f)
}
