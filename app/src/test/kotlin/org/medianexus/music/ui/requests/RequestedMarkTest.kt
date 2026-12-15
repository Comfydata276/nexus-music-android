package org.medianexus.music.ui.requests

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.R
import org.medianexus.music.core.Offer
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.parts.MediaCard
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * **"Requested" is never the part of an album's tile in Search that is cut** (P106; X30's P2: under
 * a long artist name the tile read "Ruby Vane • R…"). Nor is "Asking…". The artist's name gives
 * way instead, or the word goes on a line of its own; either way it is written whole, inside the
 * tile, in the album grid (two to a line at 320 dp wide) and on the "All" shelf, at normal type
 * and twice the size, under a long and a short name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RequestedMarkTest {
    @get:Rule val composeAwake = ComposeAwake()

    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun end() {
        for (controller in made) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
        frames()
    }

    private fun frames(millis: Long = 200) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun composeRoots(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { composeRoots(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString("") { it.text }

    private val long = "Rosalind Ferraby-Vanterpool and the Quiet Harbour Orchestra"
    private val short = "Ruby Vane"

    private fun offer(n: Int, artist: String, requested: Boolean) =
        Offer("album-$n", "artist-$n", "Glass Orchard $n", artist, "2019", requested = requested)

    /** (tile, artist, sending): every way a tile carries a word that must stay whole. */
    private val cases = listOf(long, short).flatMap { artist -> listOf(false, true).map { sending -> artist to sending } }

    private fun check(twice: Boolean) {
        if (twice) RuntimeEnvironment.setFontScale(2f)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        val res = controller.get().resources
        val asking = res.getString(R.string.requests_asking)
        val cards = cases.mapIndexed { n, (artist, sending) -> offer(n, artist, requested = !sending).card(res, sending) }
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                val large = LocalDensity.current.fontScale > 1.3f
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    cards.forEachIndexed { n, card ->
                        // Two to a line at 320 dp wide: (320 - 32 - 12) / 2.
                        Box(Modifier.width(138.dp).semantics { this.testTag = "grid-$n" }) { MediaCard(card, {}, Modifier.fillMaxWidth()) }
                        Box(Modifier.semantics { this.testTag = "shelf-$n" }) { OutsideShelfCard(card, large, false, {}, {}) }
                    }
                }
            }
        }
        frames(1_000)
        val root = composeRoots(controller.get().window.decorView).single().semanticsOwner.unmergedRootSemanticsNode
        cases.forEachIndexed { n, (artist, sending) ->
            val word = if (sending) asking else "Requested"
            for (where in listOf("grid-$n", "shelf-$n")) {
                val tile = nodes(root).single { it.config.getOrNull(SemanticsProperties.TestTag) == where }
                val box = tile.boundsInRoot
                val within = nodes(tile)
                val holder = within.single { word in words(it) && it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null }
                val layouts = mutableListOf<TextLayoutResult>()
                holder.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
                val layout = layouts.single()
                val what = "$where (${if (twice) "twice the type" else "normal type"}, ${if (artist == long) "long" else "short"} name): \"${words(holder)}\""
                val at = words(holder).indexOf(word)
                // The word is on one line, whole: neither cut short by "…" nor broken across lines.
                val line = layout.getLineForOffset(at)
                assertEquals("$what: \"$word\" is on one line", line, layout.getLineForOffset(at + word.length - 1))
                // (The line's own right edge, not `didOverflowWidth`, which measures the box the
                // paragraph was given, not the text in it.)
                assertFalse("$what: \"$word\" is not cut (${within.map { words(it) + "@" + it.boundsInRoot }} in $box; high ${layout.didOverflowHeight}, ellipsized ${layout.isLineEllipsized(line)}, right ${layout.getLineRight(line)} of ${layout.size})",
                    layout.isLineEllipsized(line) || layout.didOverflowHeight || layout.getLineRight(line) > layout.size.width + 0.5f)
                // And it is inside the tile, not drawn beyond it.
                assertTrue("$what: within the tile's width (${holder.boundsInRoot} in $box)", holder.boundsInRoot.right <= box.right + 0.5f)
                assertTrue("$what: within the tile's height (${holder.boundsInRoot} in $box)", holder.boundsInRoot.bottom <= box.bottom + 0.5f)
                // The artist is still named under the title (cut if it must be).
                if (!sending) assertTrue("$what: the artist is still named", within.any { words(it).startsWith(artist.take(3)) })
            }
        }
    }

    @Test
    fun atNormalTypeTheWordIsWhole() = check(twice = false)

    @Test
    fun atTwiceTheTypeTheWordIsWhole() = check(twice = true)
}
