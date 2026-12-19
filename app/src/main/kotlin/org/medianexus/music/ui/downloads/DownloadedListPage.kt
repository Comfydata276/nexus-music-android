package org.medianexus.music.ui.downloads

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.medianexus.music.R
import org.medianexus.music.downloads.DownloadedViews
import org.medianexus.music.downloads.Downloads
import org.medianexus.music.net.Song
import org.medianexus.music.ui.parts.ActionBar
import org.medianexus.music.ui.parts.DownloadButton
import org.medianexus.music.ui.parts.Hero
import org.medianexus.music.ui.parts.HeroData
import org.medianexus.music.ui.parts.PageState
import org.medianexus.music.ui.parts.PageStatus
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.parts.TrackRow
import org.medianexus.music.ui.parts.TrackRowData
import org.medianexus.music.ui.parts.clock
import org.medianexus.music.ui.parts.songCount
import org.medianexus.music.ui.player.aimAtFingerDown
import org.medianexus.music.ui.player.paintedListPlayback
import org.medianexus.music.ui.player.rememberPaintedAt
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.SongMenu
import org.medianexus.music.ui.shell.likedSongs
import org.medianexus.music.ui.shell.sidewaysPhone

/**
 * An album, playlist or Liked songs as the downloads have it (`DownloadedViews`): its
 * downloaded songs in its own order, under its name and cover as they were kept. Opened from
 * the Downloads page, it needs neither the server nor the kept pages, so it opens in a dead
 * spot as the car's Downloads tab does. Playing it plays what is downloaded of it, under a
 * name of its own (as the car does), and its download button offers to remove it.
 */
@Composable
fun DownloadedListPage(route: Route.Downloaded) {
    val ui = LocalUi.current
    val res = LocalResources.current
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val marks = rememberDownloadMarks()
    val liked = likedSongs()
    val likedName = stringResource(R.string.liked_songs)
    val isAlbum = route.list.startsWith("album:")
    // Only this list, and what it takes up, out of all the downloads: the page is drawn again
    // when they change, not when another list's song arrives or one gets further (P42).
    val albumNow by remember(marks, route.list) {
        androidx.compose.runtime.derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) { if (isAlbum) DownloadedViews.album(marks.now, route.list.removePrefix("album:")) else null }
    }
    val playlistNow by remember(marks, route.list) {
        androidx.compose.runtime.derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) { if (!isAlbum) DownloadedViews.playlist(marks.now, route.list) else null }
    }
    val album = albumNow
    val playlist = playlistNow
    val songs: List<Song> = album?.songs ?: playlist?.songs.orEmpty()
    val name = when {
        route.list == "liked" -> likedName
        album != null -> album.name
        playlist != null -> playlist.list.name
        else -> route.title
    }
    val bytes by remember(marks, songs) {
        androidx.compose.runtime.derivedStateOf { songs.sumOf { marks.now.downloaded[it.id]?.bytes ?: 0L } }
    }
    val hero = HeroData(
        label = stringResource(if (isAlbum) R.string.kind_album else R.string.kind_playlist),
        title = name,
        subtitle = album?.artist ?: playlist?.list?.by.orEmpty(),
        meta = res.getString(R.string.list_facts_size, songCount(res, songs.size), Downloads.sizeLabel(bytes)),
        cover = album?.coverArt ?: playlist?.list?.coverArt.orEmpty(),
        liked = route.list == "liked",
        playlist = !isAlbum,
    )
    val key = "${DownloadedViews.SOURCE}:${route.list}"
    val player = ui.player
    val playback = paintedListPlayback()
    // The header's presses are aimed at what was painted when their finger went down (rule A).
    val pressed = rememberPaintedAt(playback)
    val from = playback.from
    val settings by ui.graph.settings.state.collectAsStateWithLifecycle()
    val shuffle = if (from.isList(key)) playback.shuffle else settings.lists[key]?.shuffle ?: false
    // A playlist or Liked songs: in the order chosen for it, as its page online and the car
    // show it (ListOrder; P37 round 2). Every field an order needs is kept with the download.
    // An album: as it comes, disc and track.
    val account = ui.account
    val dated by (account?.added?.version ?: org.medianexus.music.ui.lists.NO_DATES).collectAsStateWithLifecycle()
    val view = remember(settings.lists[route.list], route.list, isAlbum) {
        if (isAlbum) org.medianexus.music.library.ListView() else org.medianexus.music.library.ListView.following(route.list, settings.lists[route.list], "")
    }
    // Arranged as the online page arranges it (rememberShown: a long list off the main thread,
    // kept until what it rests on changes). The same list while its songs are the same: a
    // download of another song finishing does not arrange it again (review of P37 round 2, 3).
    // (The same list while its songs are the same: `songs` is derived with structural equality,
    // so it changes only when the list does; no hashing ten thousand songs at each redraw, P42.)
    val listed = songs
    val fresh = org.medianexus.music.ui.lists.rememberShown(listed, view, org.medianexus.music.library.ListView.datesKey(view, dated)) { account?.addedDates(route.list, it) ?: LongArray(it.size) }
    // While a long list is arranged again (one of its own songs finished downloading), the
    // arrangement before stays on screen, rows and place scrolled to with it, until the new one
    // is ready. Rows, taps and Play all read that arrangement's own list, never `listed`.
    val held = remember { arrayOfNulls<org.medianexus.music.library.Shown<List<Song>>>(1) }
    val arranged = fresh?.also { held[0] = it } ?: held[0]
    val shownList = arranged?.list.orEmpty()
    val order = arranged?.takeIf { !it.view.isDefault }?.order
    val rows = remember(arranged) { arranged?.order?.asList().orEmpty() }
    // Each row keyed by its song (and, for a song the list has twice, which time), not by its
    // place in the list: a song arriving above it moves its place, and a key that moved with it
    // built every row in sight again at each arrangement (P42).
    val keys = remember(shownList) { downloadedRowKeys(shownList) }
    val rowFrom = remember(from, shownList) { from.placedOnPage(key, shownList.size) { shownList[it].id } }
    val list = rememberLazyListState()
    val scrolled by remember { derivedStateOf { list.firstVisibleItemIndex > 0 } }
    val ids = remember(songs) { songs.mapTo(HashSet()) { it.id } }
    val listDownload by remember(marks, ids) { derivedStateOf { ListDownload.of(marks.now, ids) } }
    val removing by remember(marks, route.list) { derivedStateOf { marks.now.removingGroup == route.list } }
    Column(Modifier.fillMaxSize()) {
        TitleBar(if (scrolled) name else "", onBack = ui.navigator::back)
        if (removing) GroupRemovalNotice()
        if (songs.isEmpty()) {
            // All of it removed (here, or from another page) since it was opened.
            PageStatus(PageState.Empty(stringResource(R.string.nothing_downloaded), stringResource(R.string.downloads_empty), R.drawable.ic_download))
            return@Column
        }
        val sideways = sidewaysPhone()
        val actions = @Composable { inline: Boolean ->
            val now = listDownload
            ActionBar(
                title = name,
                canPlay = true,
                playing = from.isList(key) && !from.paused,
                onPlay = {
                    val start = { arranged?.let { a -> ui.play(a.list, rows.firstOrNull() ?: 0, name, key, anyStart = true, view = a.view, shown = order) } }
                    val at = pressed.forPress()
                    if (at.from.isList(key)) player.playPause(at.aim, wasPlaying = !at.from.paused) { start() } else start()
                },
                shuffle = shuffle,
                onShuffle = { ui.toggleListShuffle(key, pressed.forPress(), shuffle) },
                modifier = Modifier.aimAtFingerDown(pressed),
                inline = inline,
                // Everything here is downloaded (or on its way back after a retry): the
                // button offers to remove it, as on a list's own page, and by the same path
                // (`Downloads.removeGroup`): a song another downloaded list still needs
                // stays, and that list stays downloaded whole.
                download = if (removing) null else DownloadButton(if (now.state == 1) 1 else 2, now.done, now.total, now.progress) {
                    ui.changeGroupDownloads(context, route.list, songs.map { it.id }, cancelOnly = now.state == 1)
                },
            )
        }
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "hero", contentType = "hero") { Hero(hero, actions = if (sideways) ({ actions(true) }) else null) }
            if (!sideways) item(key = "actions", contentType = "actions") { actions(false) }
            itemsIndexed(rows, key = { _, place -> keys[place] }, contentType = { _, _ -> "song" }) { row, index ->
                val song = shownList[index]
                // (A number only on an album, where it shows: a playlist's row is the same row
                // wherever it has moved to.)
                val number = if (!isAlbum) "" else if (song.track > 0) song.track.toString() else (row + 1).toString()
                val base = remember(song, number, isAlbum) {
                    val detail = if (!isAlbum && song.album.isNotEmpty()) "${song.artistLabel} • ${song.album}" else song.artistLabel
                    TrackRowData(song.id, song.title, detail, song.coverArt, number, clock(song.duration))
                }
                val current = rowFrom.isRow(key, index, song.id)
                TrackRow(
                    base.copy(liked = song.id in liked, current = current, paused = current && from.paused),
                    onClick = { ui.play(shownList, index, name, key, view = arranged?.view ?: view, shown = order) },
                    queueSong = song,
                    onMore = { ui.menu = SongMenu(song) },
                    showCover = !isAlbum,
                    showNumber = isAlbum,
                    showDuration = true,
                    mark = marks.rowMark(song),
                )
            }
            item(key = "end", contentType = "end") { Box(Modifier.fillMaxWidth().heightIn(min = 8.dp)) }
        }
    }
}

/** The occurrence comes before the ID, which may itself contain separators. */
internal fun downloadedRowKeys(songs: List<Song>): Array<String> {
    val seen = HashMap<String, Int>()
    return Array(songs.size) { place ->
        val id = songs[place].id
        val occurrence = (seen[id] ?: 0) + 1
        seen[id] = occurrence
        "song/$occurrence/$id"
    }
}
