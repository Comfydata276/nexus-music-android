package org.medianexus.music.ui.parts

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StatsPartsTest {
    @get:Rule val composeAwake = ComposeAwake()

    private val controllers = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun tearDown() {
        for (controller in controllers) runCatching { if (!controller.get().isDestroyed) controller.pause().stop().destroy() }
        frames()
    }

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun composeRoot(view: View): ViewRootForTest? = when (view) {
        is ViewRootForTest -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
        else -> null
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun words(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }

    @Test
    fun shelfHandlesMultipleUnmatchedCardsAndKeepsThemInert() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        var opened: CardData? = null
        val cards = listOf(
            CardData(CardKind.ARTIST, "artist-1", "Matched Artist", "9 starts"),
            CardData(CardKind.ARTIST, "", "Missing Artist One", "5 starts"),
            CardData(CardKind.ARTIST, "", "Missing Artist Two", "2 starts"),
        )
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                Shelf("Top artists", cards, onOpen = { opened = it }, cardWidth = 100.dp)
            }
        }
        frames(500)
        val root = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.rootSemanticsNode
        val all = nodes(root)
        val matched = all.first { "Matched Artist" in words(it) }
        val missingOne = all.first { "Missing Artist One" in words(it) }
        val missingTwo = all.first { "Missing Artist Two" in words(it) }

        assertTrue("matched card is clickable", matched.config.getOrNull(SemanticsActions.OnClick) != null)
        assertNull("unmatched card 1 is inert", missingOne.config.getOrNull(SemanticsActions.OnClick))
        assertNull("unmatched card 2 is inert", missingTwo.config.getOrNull(SemanticsActions.OnClick))

        matched.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals("artist-1", opened?.id)
    }

    @Test
    fun genreTileDoesNotOverlapTwoLineTitleAndSubtitleAtLargeType() {
        RuntimeEnvironment.setFontScale(1.3f)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                Box(Modifier.width(156.dp).semantics { testTag = "genre-tile" }) {
                    MediaCard(
                        CardData(CardKind.GENRE, "", "Contemporary Classical", "12,345 starts"),
                        onClick = {},
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        frames(500)
        val root = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.unmergedRootSemanticsNode
        val tile = nodes(root).single { it.config.getOrNull(SemanticsProperties.TestTag) == "genre-tile" }
        val within = nodes(tile)
        val title = within.first { "Contemporary Classical" in words(it) }
        val count = within.first { "12,345 starts" in words(it) }
        assertTrue(
            "title (${title.boundsInRoot}) should sit strictly above starts (${count.boundsInRoot})",
            title.boundsInRoot.bottom <= count.boundsInRoot.top,
        )
        assertTrue(
            "starts (${count.boundsInRoot}) should fit inside tile (${tile.boundsInRoot})",
            count.boundsInRoot.bottom <= tile.boundsInRoot.bottom + 0.5f,
        )
    }

    @Test
    fun trackRowShowsNoteAtLargeTypeAndKeepsUnmatchedRowInert() {
        RuntimeEnvironment.setFontScale(1.3f)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controllers += controller
        var played = false
        var moreOpened = false
        controller.get().setContent {
            NexusTheme(THEMES[0]) {
                Column(Modifier.fillMaxWidth()) {
                    TrackRow(
                        TrackRowData("song-1", "A Long Recorded Song Title", "Sample Artist • Sample Album", number = "1", duration = "3:41", liked = true),
                        onClick = { played = true },
                        onMore = { moreOpened = true },
                        showCover = true,
                        showNumber = true,
                        showDuration = true,
                        note = "42 starts",
                        titleLines = 2,
                    )
                    TrackRow(
                        TrackRowData("", "Removed Song", "Ghost Artist • Old Album", number = "2"),
                        onClick = null,
                        onMore = null,
                        showCover = true,
                        showNumber = true,
                        showDuration = false,
                        note = "7 starts",
                        titleLines = 2,
                    )
                }
            }
        }
        frames(500)
        val root = checkNotNull(composeRoot(controller.get().window.decorView)).semanticsOwner.rootSemanticsNode
        val all = nodes(root)
        val matched = all.first { "A Long Recorded Song Title" in words(it) }
        val unmatched = all.first { "Removed Song" in words(it) }
        val moreButtons = all.filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { desc -> desc.startsWith("More options for ") }
        }

        assertTrue("matched song shows starts note", "42 starts" in words(matched))
        assertTrue("matched song shows duration", "3:41" in words(matched))
        assertTrue("matched song stays within phone width", matched.boundsInRoot.right <= 360.5f)
        assertEquals("only matched song has a More options button", 1, moreButtons.size)
        assertTrue("unmatched song stays visible with rank and starts", "Removed Song" in words(unmatched) && "7 starts" in words(unmatched))
        assertNull("unmatched song has no click action", unmatched.config.getOrNull(SemanticsActions.OnClick))

        matched.config[SemanticsActions.OnClick].action!!.invoke()
        moreButtons.single().config[SemanticsActions.OnClick].action!!.invoke()
        assertTrue(played)
        assertTrue(moreOpened)
    }
}
