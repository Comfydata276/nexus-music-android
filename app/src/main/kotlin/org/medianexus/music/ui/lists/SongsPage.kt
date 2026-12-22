package org.medianexus.music.ui.lists

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.medianexus.music.R
import org.medianexus.music.library.Arrange
import org.medianexus.music.library.Library
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.library.ListView
import org.medianexus.music.library.columns
import org.medianexus.music.ui.downloads.rememberDownloadMarks
import org.medianexus.music.ui.downloads.rowMark
import org.medianexus.music.ui.parts.ActionBar
import org.medianexus.music.ui.parts.PageState
import org.medianexus.music.ui.parts.PageStatus
import org.medianexus.music.ui.parts.SkeletonRows
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.parts.TrackRow
import org.medianexus.music.ui.parts.TrackRowData
import org.medianexus.music.ui.parts.clock
import org.medianexus.music.ui.parts.FastScroll
import org.medianexus.music.ui.parts.initialOf
import org.medianexus.music.ui.parts.songCount
import org.medianexus.music.ui.player.aimAtFingerDown
import org.medianexus.music.ui.player.paintedListPlayback
import org.medianexus.music.ui.player.rememberPaintedAt
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.SongMenu
import org.medianexus.music.ui.shell.likedSongs
import org.medianexus.music.ui.theme.Theme

/** The Songs page on its own (Library's chip shows the same without a title bar). */
@Composable
fun SongsPage() {
    val ui = LocalUi.current
    Column(Modifier.fillMaxSize()) {
        TitleBar(stringResource(R.string.songs), onBack = ui.navigator::backPressed)
        SongsContent()
    }
}


/**
 * Every song in the library, the newest arrivals first, sortable and findable, as Windows
 * has it (`all_songs`): made from the copy of the library kept on the phone, so it is there
 * at once, with or without the server, and fills as the first copy arrives. A song is made
 * into a row only when its row is shown: 50,000 of them are a list of places, not of songs.
 * Tapping one plays what is shown, in the order shown, from that song; the service reads
 * the songs from the copy itself (the screen never holds them all).
 */
@Composable
fun SongsContent() {
    val ui = LocalUi.current
    val res = LocalResources.current
    val account = ui.account
    val copy by (account?.copy?.state ?: remember { MutableStateFlow(null) }).collectAsStateWithLifecycle()
    val fetching by (account?.copy?.fetching ?: remember { MutableStateFlow(null) }).collectAsStateWithLifecycle()
    val read by (account?.copy?.read ?: remember { MutableStateFlow(false) }).collectAsStateWithLifecycle()
    val settings by ui.graph.settings.state.collectAsStateWithLifecycle()
    val key = Library.SONGS
    // (The order is the settings' own, as they are now: one chosen on another device shows
    // on the page while it is open.)
    val order = ListView.opening(key, settings.lists[key])
    val box = rememberTextFieldState()
    val view = ListView(order.sort, order.descending, box.text.toString())
    val shown by rememberSongsShown(copy, view)
    val marks = rememberDownloadMarks()
    val likedSet = likedSongs()
    val player = ui.player
    val playback = paintedListPlayback()
    // The header's presses are aimed at what was painted when their finger went down (rule A).
    val pressed = rememberPaintedAt(playback)
    val from = playback.from
    val shuffle = if (from.isList(key)) playback.shuffle else settings.lists[key]?.shuffle ?: false
    val list = rememberLazyListState()
    val now = shown
    val table = now?.list?.songs
    val context = stringResource(R.string.songs)
    val sideways = org.medianexus.music.ui.shell.sidewaysPhone()
    // Dropped when the copy is another (its places mean other songs).
    val selection = rememberSelection(now)

    // The place of a song (by its place in the table) in the newest-first list: what the
    // service is told, and what marks the row playing. Made off the main thread, with the
    // arrangement.
    val ownPlace = now?.list?.newestPlace ?: IntArray(0)
    val rowFrom = remember(from, table) { table?.let { t -> from.placedOnPage(key, t.size, { ownPlace.getOrElse(it) { -1 } }) { t.id(it) } } ?: from }
    fun play(row: Int, any: Boolean = false) {
        // The arrangement on the screen, as drawn (while another is worked out, the one still
        // shown), and the song tapped.
        songsTap(now ?: return, row, any, context)?.let(player::play)
    }

    when {
        account == null -> return
        copy == null && !read -> SkeletonRows()
        copy == null || (copy?.songs?.size == 0 && fetching == null && copy?.complete == true) -> {
            val offline = org.medianexus.music.ui.downloads.reachNow().offline
            PageStatus(PageState.Empty(stringResource(if (offline && fetching == null) R.string.songs_offline_empty else R.string.songs_empty), icon = R.drawable.ic_music))
        }
        else -> Column(Modifier.fillMaxSize()) {
          // Several songs chosen together (a long press starts it): by their places in the copy.
          if (selection.active && table != null) {
              SelectionBar(selection, { selection.places.sortedBy { ownPlace.getOrElse(it) { 0 } }.map { table.song(it) } }, top = false)
          }
          Box(Modifier.fillMaxSize()) {
            // In large type, titles that share a long beginning are told apart by a second line.
            val titleLines = if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= LARGE_TYPE) 2 else 1
            val today = stringResource(R.string.added_today)
            val yesterday = stringResource(R.string.added_yesterday)
            // Sorted by when songs were added (the page's own order is newest first): the date on
            // each row where its length otherwise goes, as Windows' date-added column.
            val byDate = view.sort == ListView.OWN || view.sort == ListView.ADDED
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                val total = copy?.songs?.size ?: 0
                val facts = @Composable { modifier: Modifier ->
                    // (What it is, "Songs", is said just above: by Library's chip, or the page's title.)
                    Column(modifier) {
                        // How many, and in the order shown (its own: newest first).
                        BasicText(res.getString(R.string.songs_in_order, songCount(res, total), res.getString(orderWords(view, ownWords = R.string.order_newest_first))), style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
                        fetching?.takeIf { it.first }?.let {
                            BasicText(res.getString(R.string.songs_arriving, songCount(res, it.songs)), Modifier.padding(top = 2.dp), style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
                        }
                    }
                }
                val actions = @Composable { inline: Boolean ->
                    ActionBar(
                        title = context,
                        canPlay = now?.order?.isNotEmpty() == true,
                        playing = from.isList(key) && !from.paused,
                        onPlay = {
                            val at = pressed.forPress()
                            if (at.from.isList(key)) player.playPause(at.aim, wasPlaying = !at.from.paused) { play(0, any = true) } else play(0, any = true)
                        },
                        shuffle = shuffle,
                        onShuffle = { ui.toggleListShuffle(key, pressed.forPress(), shuffle) },
                        modifier = Modifier.aimAtFingerDown(pressed),
                        inline = inline,
                    )
                }
                val find = @Composable { modifier: Modifier ->
                    FindAndSort(box, view, playlist = false, modifier = modifier, onSort = { choice ->
                        ui.rememberSort(key, view.sortedBy(choice))
                    })
                }
                if (sideways) {
                    // On its side there is height for a few rows: the facts, the play button and the
                    // find box share one line, so the first view has songs in it.
                    item(key = "head", contentType = "head") {
                        Row(Modifier.fillMaxWidth().padding(start = Theme.dimens.pagePad), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            actions(true)
                            facts(Modifier.weight(0.7f))
                            find(Modifier.weight(1f))
                        }
                    }
                } else {
                    item(key = "head", contentType = "head") { facts(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad).padding(top = 8.dp)) }
                    item(key = "actions", contentType = "actions") { actions(false) }
                    item(key = "find", contentType = "find") { find(Modifier) }
                }
                when {
                    now == null || table == null -> item(key = "loading", contentType = "loading") { SkeletonRows() }
                    now.order.isEmpty() -> item(key = "nothing", contentType = "empty") {
                        Box(Modifier.fillMaxWidth().heightIn(min = 160.dp), contentAlignment = Alignment.Center) {
                            PageStatus(PageState.Empty(stringResource(R.string.nothing_matches_here, view.filter.trim())))
                        }
                    }
                    else -> items(now.order.size, key = { row -> table.id(now.order[row]) }, contentType = { "song" }) { row ->
                        val t = now.order[row]
                        // Made when the row is shown, and kept while it is.
                        val song = remember(table, t) { table.song(t) }
                        val base = remember(song, row, byDate) {
                            val detail = if (song.album.isNotEmpty()) "${song.artistLabel} • ${song.album}" else song.artistLabel
                            val end = if (byDate) Arrange.dateLabel(table.createdMillis(t) / 1000, today, yesterday) else clock(song.duration)
                            TrackRowData(song.id, song.title, detail, song.coverArt, (row + 1).toString(), end)
                        }
                        val current = rowFrom.isRow(key, ownPlace.getOrElse(t) { -1 }, song.id)
                        TrackRow(
                            base.copy(liked = song.id in likedSet, current = current, paused = current && from.paused, selected = t in selection.places),
                            onClick = { if (selection.active) selection.toggle(t) else play(row) },
                            queueSong = song.takeUnless { selection.active },
                            onMore = { ui.menu = SongMenu(song) },
                            onLongClick = { selection.toggle(t) },
                            showDuration = true,
                            mark = marks.rowMark(song),
                            titleLines = titleLines,
                        )
                    }
                }
            }
            // The handle for moving through 50,000 songs, its bubble saying where: the letter of
            // what the list is sorted by, or the month songs were added.
            val shownNow = now
            if (shownNow != null && table != null) {
                FastScroll(list, first = if (sideways) 1 else 3, count = shownNow.order.size) { row ->
                    val t = shownNow.order[row]
                    when (shownNow.view.sort) {
                        ListView.TITLE -> initialOf(table.title(t))
                        ListView.ARTIST -> initialOf(table.artistLabel(t))
                        ListView.ALBUM -> initialOf(table.album(t))
                        ListView.DURATION -> clock(table.duration(t))
                        else -> Arrange.monthOf(table.createdMillis(t) / 1000)
                    }
                }
            }
          }
        }
    }
}

/**
 * What the Songs page shows for one order and one find: places in the copy's song table, for
 * that very copy. Worked out off the main thread (the newest-first order of the copy is a sort
 * of every song, made once a copy; a find or another order on top of it, at each change).
 *
 * **What was shown stays until the next arrangement is ready, of the same copy or a newer
 * one.** While the first copy arrives a newer one is published every second; the rows used to
 * be taken away for each (the arrangement shown belonged to the copy before), so the page
 * cleared and redrew about once a second and lost its place. Kept, the list's rows keep their
 * keys, and the list keeps its place by the key of the first row in sight: rows already shown
 * stay where they are while more arrive around them. Each arrangement holds the copy it was
 * made from, so a row is still drawn, and a tap still plays, from what was drawn.
 */
@Composable
internal fun rememberSongsShown(copy: LibrarySnapshot?, view: ListView): androidx.compose.runtime.State<org.medianexus.music.library.Shown<LibrarySnapshot>?> =
    produceState<org.medianexus.music.library.Shown<LibrarySnapshot>?>(null, copy, view) {
        val snap = copy ?: run {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            val job = coroutineContext[kotlinx.coroutines.Job]
            songsShown(snap, view) { job?.isActive == false }
        }
    }

/**
 * What the Songs page shows of a copy of the library for one order and one find: places in
 * the copy's song table, for that very copy. Worked out off the main thread (the newest-first
 * order of the copy is a sort of every song, made once a copy; a find or another order on top
 * of it, at each change), and stopped part-way once `cancelled` says more typing has
 * replaced it.
 */
internal fun songsShown(snap: LibrarySnapshot, view: ListView, cancelled: () -> Boolean = { false }): org.medianexus.music.library.Shown<LibrarySnapshot> {
    val newest = snap.newestFirst
    // (Made here, once a copy, not on the main thread: what marks the row playing.)
    snap.newestPlace
    val order = if (view.isDefault) newest else {
        val table = snap.songs
        // Places in the newest-first list, then back to places in the table.
        Arrange.arrange(table.columns(newest), view, cancelled = cancelled) { Arrange.dayStart(table.createdMillis(newest[it]) / 1000) }
            .let { at -> IntArray(at.size) { newest[at[it]] } }
    }
    return org.medianexus.music.library.Shown(snap, view, order)
}

/**
 * The PLAY a tap on the Songs page sends (`row` of what is shown; `any`: the play button):
 * the page named, and the rows as drawn left for the player, as places in every song newest
 * first (the list the page is named for), from that very copy. Null for a row not shown.
 */
internal fun songsTap(shown: org.medianexus.music.library.Shown<LibrarySnapshot>, row: Int, any: Boolean, context: String): android.os.Bundle? {
    val t = shown.order.getOrNull(row) ?: return null
    val snap = shown.list
    val own = snap.newestPlace
    val drawn = org.medianexus.music.playback.DrawnList(
        org.medianexus.music.library.PlacedSongs.of(snap.songs, snap.newestFirst),
        if (shown.view.isDefault) null else IntArray(shown.order.size) { own[shown.order[it]] },
    )
    return org.medianexus.music.playback.PlayerConnection.pageArgs(Library.SONGS, own[t], if (any) null else snap.songs.id(t), context, anyStart = any, view = shown.view, drawn = drawn)
}

/** Font scale from which song titles may take two lines (the design's large-type case is 1.3). */
const val LARGE_TYPE = 1.3f

/**
 * Recently played: the last hundred songs played, newest first, each playable again by itself
 * (Windows' side panel tab). The song playing now is left off the top, as Windows leaves it:
 * the player already shows it.
 */
@Composable
fun RecentlyPlayedPage() {
    val ui = LocalUi.current
    val account = ui.account
    val played by (account?.recent ?: remember { MutableStateFlow(emptyList()) }).collectAsStateWithLifecycle()
    // (In a Jam the player shows the Jam's song, not this phone's own.)
    val playing = ui.player.song.collectAsStateWithLifecycle().value.takeIf { org.medianexus.music.ui.jam.joinedJam() == null }
    val marks = rememberDownloadMarks()
    val likedSet = likedSongs()
    val songs = remember(played, playing?.id) {
        val hidden = if (playing != null && played.firstOrNull()?.song?.id == playing?.id) 1 else 0
        played.drop(hidden)
    }
    val selection = rememberSelection(songs)
    Column(Modifier.fillMaxSize()) {
        if (selection.active) SelectionBar(selection, { selection.places.sorted().mapNotNull { songs.getOrNull(it)?.song } })
        else TitleBar(stringResource(R.string.recently_played), onBack = ui.navigator::backPressed)
        if (songs.isEmpty()) {
            PageStatus(PageState.Empty(stringResource(R.string.recently_played_empty), icon = R.drawable.ic_history))
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(songs.size, key = { "${songs[it].at}/${songs[it].song.id}/$it" }, contentType = { "song" }) { row ->
                val song = songs[row].song
                val base = remember(song) {
                    val detail = if (song.album.isNotEmpty()) "${song.artistLabel} • ${song.album}" else song.artistLabel
                    TrackRowData(song.id, song.title, detail, song.coverArt, duration = clock(song.duration))
                }
                TrackRow(
                    base.copy(liked = song.id in likedSet, selected = row in selection.places),
                    // By itself, as if it had been picked on its own (Windows' `play_history`).
                    onClick = { if (selection.active) selection.toggle(row) else ui.play(listOf(song), 0, "") },
                    queueSong = song.takeUnless { selection.active },
                    onMore = { ui.menu = SongMenu(song) },
                    onLongClick = { selection.toggle(row) },
                    showDuration = true,
                    mark = marks.rowMark(song),
                )
            }
        }
    }
}

/**
 * Radio: the internet radio stations set up on the server (Windows' Radio page, its words),
 * each played through the same player, its announced title shown where the artist goes. They
 * stream live from the internet, so offline there is nothing to play, and that is said.
 */
@Composable
fun RadioPage() {
    val ui = LocalUi.current
    val res = LocalResources.current
    val feed = org.medianexus.music.ui.shell.rememberPageFeed("radio") { it.stations() }
    val offline = org.medianexus.music.ui.downloads.reachNow().offline
    // (In a Jam the player shows the Jam's song, not this phone's own.)
    val playing = ui.player.song.collectAsStateWithLifecycle().value.takeIf { org.medianexus.music.ui.jam.joinedJam() == null }
    Column(Modifier.fillMaxSize()) {
        TitleBar(stringResource(R.string.radio), onBack = ui.navigator::backPressed)
        val stations = feed.value
        when {
            offline -> PageStatus(PageState.Empty(stringResource(R.string.radio_offline), icon = R.drawable.ic_radio))
            stations == null && feed.page.error != null -> PageStatus(PageState.Error(feed.page.error?.message.orEmpty()), onRetry = feed::refresh)
            stations == null -> SkeletonRows()
            stations.isEmpty() -> PageStatus(PageState.Empty(stringResource(R.string.radio_empty), icon = R.drawable.ic_radio))
            else -> org.medianexus.music.ui.parts.Refreshable(feed.refreshing, feed::refresh) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    item(key = "head", contentType = "head") {
                        BasicText(
                            if (stations.size == 1) res.getString(R.string.stations_count_one) else res.getString(R.string.stations_count, stations.size),
                            Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp),
                            style = Theme.type.rowDetail.copy(color = Theme.colors.muted),
                        )
                    }
                    items(stations.size, key = { stations[it].id }, contentType = { "station" }) { row ->
                        val station = stations[row]
                        val current = playing?.id == station.id
                        TrackRow(
                            TrackRowData(station.id, station.title, station.artistLabel, number = (row + 1).toString(), current = current),
                            // The stations as a list, from this one (Windows plays its page).
                            onClick = { ui.play(stations, row, res.getString(R.string.radio), org.medianexus.music.playback.RADIO_STATIONS) },
                            onMore = { ui.menu = SongMenu(station) },
                            showCover = false,
                            showNumber = true,
                        )
                    }
                }
            }
        }
    }
}
