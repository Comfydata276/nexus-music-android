package org.medianexus.music.ui.lists

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.library.ListView
import org.medianexus.music.library.Shown
import org.medianexus.music.net.Song
import org.medianexus.music.ui.ComposeAwake
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * P76 F2: a long sorted list that changes by itself (Liked songs looked at again, a like made on
 * another device) is never drawn empty or half arranged while its new order is worked out: the
 * arrangement before stays drawn, with its selection and place, until the new one, its carried
 * selection and its place are ready, and then all three change together. The page's own pieces
 * (rememberShown, rememberHeld, KeepPlace, rememberCarriedSelection) on a real Compose list, rows
 * keyed as SongListPage keys them; the new order's sort is held until the test lets it go.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
class HeldArrangementTest {
    @get:Rule val composeAwake = ComposeAwake()
    /** Each test's activity ended after it, whatever happened, and what that leaves Compose to do
     *  run (K4). Compose work still queued on the main looper when a test ends is dropped by
     *  Robolectric, and Compose's main dispatcher then waits for ever: nothing recomposes for every
     *  later test class in the same test process (RecapNoticeTest failed 14 of 14 that way). */
    private val made = mutableListOf<ActivityController<ComponentActivity>>()

    @After
    fun endActivities() {
        for (controller in made) runCatching { controller.close() }
        made.clear()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun frames(millis: Long = 50) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)

    private var songs by mutableStateOf<List<Song>?>(null)
    @Volatile private var hold = false
    private val release = CountDownLatch(1)

    /** When each song was added: by its number, the newest the highest. Held, once asked to. */
    private fun dates(list: List<Song>): LongArray {
        if (hold) release.await(60, TimeUnit.SECONDS)
        return LongArray(list.size) { list[it].id.removePrefix("s").toLong() }
    }

    private fun until(what: String, test: () -> Boolean) {
        repeat(600) {
            if (test()) return
            frames()
            Thread.sleep(5)
        }
        throw AssertionError("never: $what")
    }

    @Test
    fun aLongSortedListChangedByItselfIsNeverDrawnEmptyAndKeepsItsPlaceAndSelection() {
        val first = List(3_000) { Song(id = "s$it", title = "Song $it") }
        songs = first
        var drawn: Shown<List<Song>>? = null
        lateinit var list: LazyListState
        lateinit var selection: Selection
        // The song rows each composition draws, from the first that drew any.
        val rowsDrawn = ArrayList<Int>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { made += it }.get()
        activity.setContent {
            val view = ListView(ListView.ADDED, descending = true)
            val arranged = rememberHeld(rememberShown(songs, view) { dates(it) }, songs)
            drawn = arranged
            list = rememberLazyListState()
            KeepPlace(list, arranged)
            selection = rememberCarriedSelection(arranged)
            val shown = arranged?.order
            SideEffect { if (shown != null || rowsDrawn.isNotEmpty()) rowsDrawn += shown?.size ?: 0 }
            LazyColumn(Modifier.fillMaxSize(), state = list) {
                item(key = "hero") { Spacer(Modifier.fillMaxWidth().height(200.dp)) }
                if (arranged != null && shown != null) {
                    items(shown.size, key = { row -> "${shown[row]}/${arranged.list[shown[row]].id}" }) {
                        Box(Modifier.fillMaxWidth().height(ROW.dp))
                    }
                }
            }
        }
        until("the first arrangement") { drawn != null }
        // Scrolled well down, two rows chosen.
        list.requestScrollToItem(1_501)
        frames()
        val before = drawn!!
        selection.toggle(before.order[1_502])
        selection.toggle(before.order[1_503])
        frames()
        fun songRows() = list.layoutInfo.visibleItemsInfo.mapNotNull { (it.key as? String)?.substringAfter('/', "")?.ifEmpty { null } }
        fun chosen() = selection.places.sorted().map { drawn!!.list[it].id }.toSet()
        val top = songRows().first()
        val picked = chosen()
        assertEquals(setOf("s1497", "s1496"), picked)

        // Liked on another device: the list comes again with one more song, and its new order
        // (by date added) takes a while.
        hold = true
        songs = listOf(Song(id = "s3000", title = "Song 3000")) + first
        repeat(10) {
            frames()
            // The arrangement before, still whole: its rows, its place, its selection, and what
            // an action on the selection acts on.
            assertTrue(songRows().isNotEmpty())
            assertEquals(top, songRows().first())
            assertTrue(drawn!!.list === first)
            assertEquals(picked, chosen())
        }
        release.countDown()
        until("the new arrangement") { drawn!!.list !== first }
        frames()
        // All three changed together: the new order drawn, the same song at the top of the view,
        // the same songs chosen.
        assertEquals(top, songRows().first())
        assertEquals(picked, chosen())
        assertFalse(rowsDrawn.drop(1).any { it == 0 })
    }

    /** P76 S2: an own playlist sorted, long, one song chosen; an earlier entry removed on another
     *  device. While the arrangement of the older copy is still drawn, nothing that changes the
     *  playlist by row positions is offered (the selection menu has no Remove from playlist: the
     *  page gives it no playlist); once the new one is drawn, the positions chosen are the chosen
     *  song's in the new copy, so Remove from playlist removes that song. */
    @Test
    fun whileAnOlderCopyIsDrawnNoRowPositionsGoOutWithTheNewPlaylist() {
        val first = org.medianexus.music.net.Playlist(id = "p1", name = "Long Walk", songs = List(3_000) { Song(id = "s$it", title = "Song $it") })
        var playlist by mutableStateOf(first)
        var drawn: Shown<List<Song>>? = null
        var positional: org.medianexus.music.net.Playlist? = null
        lateinit var selection: Selection
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { made += it }.get()
        activity.setContent {
            val view = ListView(ListView.ADDED, descending = true)
            val songs = playlist.songs
            val arranged = rememberHeld(rememberShown(songs, view) { dates(it) }, songs)
            drawn = arranged
            selection = rememberCarriedSelection(arranged)
            // As SongListPage gives the selection bar, its menu and the row menus their playlist.
            positional = positionalPlaylist(playlist, arranged?.list)
        }
        until("the first arrangement") { drawn != null }
        selection.toggle(1_500)
        frames()
        assertTrue(positional === first)
        assertEquals(listOf("s1500"), selection.places.map { positional!!.songs[it].id })
        hold = true
        playlist = first.copy(songs = first.songs.filter { it.id != "s10" })
        repeat(10) {
            frames()
            assertTrue(drawn!!.list === first.songs)
            assertEquals(null, positional)
        }
        release.countDown()
        until("the new arrangement") { drawn!!.list !== first.songs }
        frames()
        assertTrue(positional === playlist)
        assertEquals(listOf("s1500"), selection.places.map { positional!!.songs[it].id })
    }

    @Test
    fun equalSongsNewListInstanceKeepsPositionalPlaylistOffered() {
        val initial = org.medianexus.music.net.Playlist(id = "p1", name = "Ten", songs = List(11) { Song(id = "s$it", title = "Song $it") })
        var playlist by mutableStateOf(initial)
        var positional: org.medianexus.music.net.Playlist? = null
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { made += it }.get()
        activity.setContent {
            val songs = playlist.songs
            val arranged = rememberHeld(rememberShown(songs, ListView()) { dates(it) }, songs)
            positional = positionalPlaylist(playlist, arranged?.list)
        }
        frames()
        assertTrue(positional === initial)
        // As when Playlists.remove settles from optimistic applied() to PageCache.keep(after): equal songs, new List instance.
        val settled = initial.copy(songs = initial.songs.toList(), held = 11)
        assertTrue(settled.songs !== initial.songs && settled.songs == initial.songs)
        playlist = settled
        frames()
        assertTrue("positional playlist must stay offered after edit settles", positional === settled)
    }

    private companion object {
        const val ROW = 60
    }
}
