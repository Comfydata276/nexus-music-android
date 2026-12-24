package org.medianexus.music.ui.downloads

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.R
import org.medianexus.music.downloads.Active
import org.medianexus.music.downloads.Downloaded
import org.medianexus.music.downloads.DownloadsState
import org.medianexus.music.downloads.Failed
import org.medianexus.music.downloads.SongState
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.theme.NexusTheme
import org.medianexus.music.ui.theme.THEMES
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** How the Downloads page is laid out, for downloads as they stand (no account's: only what is drawn). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = App::class, qualifiers = "w360dp-h640dp-mdpi")
class DownloadsPageTest {
    @get:Rule val composeAwake = ComposeAwake()

    private val app = RuntimeEnvironment.getApplication()
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun stop() {
        for (controller in made) runCatching { controller.pause().stop().destroy() }
        frames()
    }

    private fun frames(millis: Long = 300) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private fun draw(state: DownloadsState, titled: Boolean) {
        val ui = Ui(app.graph, Navigator.fresh())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        made += controller
        controller.get().setContent {
            NexusTheme(THEMES[0]) { CompositionLocalProvider(LocalUi provides ui) { DownloadsRows(titled, state) } }
        }
        frames()
    }

    private fun nodes(): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        fun roots(view: View): List<ViewRootForTest> = when (view) {
            is ViewRootForTest -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
            else -> emptyList()
        }
        return roots(made.last().get().window.decorView).onEach { it.measureAndLayoutForTest() }.flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    }

    private val SemanticsNode.says: List<String>
        get() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun saying(text: String): SemanticsNode =
        nodes().firstOrNull { text in it.says } ?: throw AssertionError("no \"$text\"; there is ${nodes().flatMap { it.says }}")

    private fun song(id: String) = Song(id = id, title = "Song $id", album = "Album", albumId = "al1", artist = "Artist", artistId = "ar1")
    private val failed = listOf(Failed(song("a"), "The server couldn't send it."), Failed(song("b"), "The server couldn't send it."))
    private val have = song("c").let { mapOf(it.id to Downloaded(it, "c.flac", 1_000_000, 1, "flac")) }

    /** How far it is from the page's count of songs down to the first thing under it. */
    private fun gap(state: DownloadsState, below: String): Float =
        saying(below).boundsInRoot.top - saying(summary(app.resources, state)).boundsInRoot.bottom

    @Test
    fun withNothingDownloadedAndSongsThatFailedNoRoomIsKeptForButtonsThatAreNotThere() {
        val state = DownloadsState(failed = failed, settled = true, hasRemovableFiles = true)
        for (titled in listOf(true, false)) {
            draw(state, titled)
            val gap = gap(state, app.getString(R.string.couldnt_download_heading))
            assertTrue("$gap dp of nothing (titled $titled)", gap in 0f..40f)
        }
    }

    @Test
    fun thePlayButtonAndTheRingAreThereWheneverThereIsSomethingForThem() {
        val play = app.getString(R.string.play_named, app.getString(R.string.downloads))
        val some = DownloadsState(downloaded = have, failed = failed, settled = true)
        draw(some, titled = true)
        val button = saying(play).boundsInRoot
        assertTrue(button.top >= saying(summary(app.resources, some)).boundsInRoot.bottom)
        assertTrue(button.bottom <= saying(app.getString(R.string.couldnt_download_heading)).boundsInRoot.top)
        // Nothing downloaded yet and one on its way: no play button, but the ring that cancels.
        val coming = DownloadsState(active = listOf(Active(song("d"), SongState.Fetching(0.5f))), batchTotal = 1, settled = true)
        draw(coming, titled = true)
        assertEquals(emptyList<SemanticsNode>(), nodes().filter { play in it.says })
        assertTrue("the ring's row", gap(coming, app.getString(R.string.downloading_now)) >= 80f)
    }
}
