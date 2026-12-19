package org.medianexus.music.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.medianexus.music.R
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AccountListening
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.HeldWords
import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.StatsCalendar
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.downloads.RowMark
import org.medianexus.music.ui.downloads.rememberDownloadMarks
import org.medianexus.music.ui.downloads.rowMark
import org.medianexus.music.ui.held.openHeld
import org.medianexus.music.ui.lists.LARGE_TYPE
import org.medianexus.music.ui.parts.CardData
import org.medianexus.music.ui.parts.CardKind
import org.medianexus.music.ui.parts.Chip
import org.medianexus.music.ui.parts.ChipRow
import org.medianexus.music.ui.parts.Refreshable
import org.medianexus.music.ui.parts.SectionTitle
import org.medianexus.music.ui.parts.Shelf
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.parts.TrackRow
import org.medianexus.music.ui.parts.TrackRowData
import org.medianexus.music.ui.parts.clock
import org.medianexus.music.ui.player.paintedListPlayback
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.SongMenu
import org.medianexus.music.ui.shell.likedSongs
import org.medianexus.music.ui.shell.rememberPageFeed
import org.medianexus.music.ui.theme.Theme

internal fun statsSourceKey(period: Int): String = "stats-$period"

/** Returns the single element matching [predicate], or null if none or more than one match
 *  (matching Windows' `stats::unique`). */
internal fun <T> uniqueMatch(rows: Iterable<T>, predicate: (T) -> Boolean): T? {
    var found: T? = null
    for (row in rows) {
        if (predicate(row)) {
            if (found != null) return null
            found = row
        }
    }
    return found
}

/** Windows' album card subtitle: `"<starts> • <artist>"`, or `"<starts>"` when artist is blank. */
internal fun statsAlbumSubtitle(row: ListeningOverview.Rank): String =
    if (row.detail.isBlank()) row.starts else "${row.starts} • ${row.detail}"

internal fun statsSongSubtitle(row: ListeningOverview.Rank): String =
    listOf(row.detail, row.album).filter(String::isNotBlank).joinToString(" • ")

/** Earliest recorded play time across any loaded period for [scope], so year filters stay steady
 *  while switching to "All time" (matching Windows' `previous` overview). */
internal fun statsFirstMs(
    pages: Map<Int, AccountListening.Page>,
    scope: AppScope?,
    all: Int,
    overview: ListeningOverview?,
    online: Boolean,
    capable: Boolean,
    held: Boolean,
): Long? {
    if (!online || !capable || held || scope == null) return null
    return pages[all]?.takeIf { it.scope == scope }?.stats?.firstMs
        ?: overview?.firstMs
        ?: pages.values.firstNotNullOfOrNull { it.takeIf { p -> p.scope == scope }?.stats?.firstMs }
}

/** The top notice shown above the figures: a refresh error supersedes the partial-cap note
 *  (matching Windows' `pages::stats_page`). */
internal fun statsNotice(error: String?, overview: ListeningOverview?): String? = when {
    overview == null -> null
    error != null -> error
    overview.starts > 0L -> overview.partial
    else -> null
}

/** The standalone centered message shown when there are no figures (loading, error, account state,
 *  or empty period). */
internal fun statsEmpty(status: String?, overview: ListeningOverview?, period: Int): String? = when {
    overview != null && overview.starts == 0L -> StatsWords.empty(period)
    overview == null -> status
    else -> null
}

internal val LocalStatsMatchDispatcher = staticCompositionLocalOf<CoroutineDispatcher> { Dispatchers.Default }

internal data class StatsMatches(
    val scope: AppScope? = null,
    val period: Int? = null,
    val songsByKey: Map<String, Song> = emptyMap(),
    val playableTracks: List<Song> = emptyList(),
    val playableIndexByKey: Map<String, Int> = emptyMap(),
    val artistsByName: Map<String, Artist> = emptyMap(),
    val albumsById: Map<String, Album> = emptyMap(),
    val albumsByRank: Map<Pair<String, String>, Album> = emptyMap(),
)

/** Decides what matches stay drawn while a background rematch runs: keep for the same account
 *  and period so new plays do not blink, drop immediately on account switch, period switch,
 *  or sign-out. */
internal fun keepStatsMatches(current: StatsMatches, scope: AppScope?, period: Int): StatsMatches = when {
    scope == null -> StatsMatches()
    current.scope == scope && current.period == period -> current
    else -> StatsMatches(scope = scope, period = period)
}

@Composable
fun StatsPage(route: Route.Stats) = StatsPage(route, onPlay = null)

@Composable
internal fun StatsPage(
    route: Route.Stats,
    onPlay: ((songs: List<Song>, start: Int, context: String, source: String) -> Unit)? = null,
) {
    val ui = LocalUi.current
    val nexus = ui.graph.nexus
    val session = nexus?.appSession?.collectAsStateWithLifecycle()?.value
    val scope = session?.scope
    val front by ui.graph.resumed.collectAsStateWithLifecycle()
    val visible = front && ui.navigator.visible.lastOrNull()?.route === route && !ui.nowPlaying
    var period by rememberSaveable { mutableIntStateOf(route.period) }
    val pages = nexus?.listening?.pages?.collectAsStateWithLifecycle()?.value.orEmpty()
    val page = pages[period]?.takeIf { it.scope == scope }
    val online = session?.verified == true && !session.offline
    val capable = session?.statsOverview == true
    // H1: the server holds a history it had back, and shows it to nobody until that is answered.
    val held = nexus?.held?.collectAsStateWithLifecycle()?.value != null && online
    val overview = page?.stats?.takeIf { online && capable && !held }
    val all = StatsWords.all
    val first = statsFirstMs(pages, scope, all, overview, online, capable, held)
    val filters = remember(first) { StatsCalendar().filters(first) }
    var refreshing by remember { mutableStateOf(false) }
    val work = rememberCoroutineScope()

    // (Keyed on the session without `checking`: a flip of it redraws the words, and does not
    // start the timed read again. M3.)
    LaunchedEffect(session?.copy(checking = false), visible, period, held) {
        if (nexus == null || scope == null || !capable || !online || !visible || held) return@LaunchedEffect
        val timer = flow {
            while (true) {
                delay(20_000)
                emit(Unit)
            }
        }
        // The upload flow also gives the initial read when the page is opened.
        merge(nexus.listening.uploads.map { Unit }, timer).conflate().collect {
            if (ui.graph.interactive()) nexus.listening.read(scope, period, checkRevision = true)
        }
    }

    val status = when {
        session == null -> StatsWords["sign_in"]
        session.offline -> StatsWords["offline"]
        // (Core C34: "checking" exactly while the session's check is out or near.)
        !session.verified -> if (session.checking) StatsWords["checking"] else StatsWords["unreachable"]
        held -> HeldWords.stats
        !session.statsOverview -> StatsWords["update_server"]
        page?.words != null -> page.words
        overview == null -> StatsWords["checking"]
        else -> null
    }
    val notice = if (held) null else statsNotice(page?.words, overview)
    val empty = if (held) null else statsEmpty(status, overview, period)

    val playlists = if (visible && overview?.playlists?.isNotEmpty() == true) {
        rememberPageFeed("playlists") { it.playlists() }.value.orEmpty().associateBy { it.id }
    } else emptyMap()
    val library = ui.account?.copy?.state?.collectAsStateWithLifecycle()?.value
    val matchDispatcher = LocalStatsMatchDispatcher.current
    val matches by produceState(StatsMatches(), scope, period, library, overview, matchDispatcher) {
        if (scope == null || library == null || overview == null || overview.starts <= 0L) {
            value = StatsMatches()
            return@produceState
        }
        // Keep the current account's matches for this period while rematching a refreshed
        // overview so covers, hearts, durations and the playing highlight do not blink on each
        // new play; drop immediately when switching account or period.
        value = keepStatsMatches(value, scope, period)
        value = withContext(matchDispatcher) {
            val songsByKey = HashMap<String, Song>()
            if (overview.songs.isNotEmpty()) {
                val ids = overview.songs.mapTo(HashSet()) { it.key }
                val table = library.songs
                for (i in 0 until table.size) {
                    val id = table.id(i)
                    if (ids.remove(id)) songsByKey[id] = table.song(i)
                    if (ids.isEmpty()) break
                }
            }
            val playableTracks = ArrayList<Song>(songsByKey.size)
            val playableIndexByKey = HashMap<String, Int>(songsByKey.size)
            for (row in overview.songs) {
                val song = songsByKey[row.key] ?: continue
                playableIndexByKey[row.key] = playableTracks.size
                playableTracks += song
            }
            val artistsByName = HashMap<String, Artist>()
            for (row in overview.artists) {
                uniqueMatch(library.artists) { it.name == row.name }?.let { artistsByName[row.name] = it }
            }
            val albumsByRank = HashMap<Pair<String, String>, Album>()
            val albumsById = HashMap<String, Album>()
            for (row in overview.albums) {
                uniqueMatch(library.albums) { it.name == row.name && it.artistLabel == row.detail }?.let { album ->
                    albumsByRank[row.name to row.detail] = album
                    albumsById[album.id] = album
                }
            }
            StatsMatches(scope, period, songsByKey, playableTracks, playableIndexByKey, artistsByName, albumsById, albumsByRank)
        }
    }

    val likedSet = likedSongs()
    val marks = rememberDownloadMarks()
    val playback = paintedListPlayback()
    val sourceKey = statsSourceKey(period)
    val rowFrom = remember(playback.from, matches.playableTracks, sourceKey) {
        playback.from.placedOnPage(sourceKey, matches.playableTracks.size) { matches.playableTracks[it].id }
    }
    val large = LocalDensity.current.fontScale >= LARGE_TYPE
    val groups = StatsWords.groups

    val artistCards = remember(overview?.artists, matches.artistsByName) {
        overview?.artists.orEmpty().map { row ->
            val known = matches.artistsByName[row.name]
            CardData(CardKind.ARTIST, known?.id.orEmpty(), row.name, row.starts, known?.coverArt.orEmpty())
        }
    }
    val albumCards = remember(overview?.albums, matches.albumsByRank) {
        overview?.albums.orEmpty().map { row ->
            val known = matches.albumsByRank[row.name to row.detail]
            CardData(CardKind.ALBUM, known?.id.orEmpty(), row.name, statsAlbumSubtitle(row), known?.coverArt.orEmpty())
        }
    }
    val playlistCards = remember(overview?.playlists, playlists) {
        overview?.playlists.orEmpty().map { row ->
            val known = playlists[row.key]
            CardData(
                CardKind.PLAYLIST,
                known?.id.orEmpty(),
                known?.name ?: StatsWords["unnamed_playlist"],
                row.starts,
                known?.coverArt.orEmpty(),
            )
        }
    }
    val genreCards = remember(overview?.genres) {
        overview?.genres.orEmpty().map { row ->
            CardData(CardKind.GENRE, row.name, row.name, row.starts)
        }
    }

    val onRefresh: () -> Unit = {
        if (nexus != null && scope != null && online && capable && !held && !refreshing) {
            refreshing = true
            work.launch {
                try {
                    nexus.listening.read(scope, period, checkRevision = false)
                } finally {
                    refreshing = false
                }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TitleBar(StatsWords["title"], onBack = ui.navigator::backPressed)
        Refreshable(refreshing, onRefresh) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item(key = "periods") {
                    StatsPeriods(period.coerceAtMost(all), onChoose = { if (it != period.coerceAtMost(all)) { ui.waitingForServer(); period = it } })
                }
                if (period >= all) item(key = "filters") {
                    ChipRow(
                        filters.map { it.first },
                        filters.indexOfFirst { it.second == period }.coerceAtLeast(0),
                        onChoose = { ui.waitingForServer(); period = filters[it].second },
                    )
                }
                if (notice != null) item(key = "notice") { Note(notice) }
                if (held) {
                    item(key = "held") { Note(HeldWords.stats) }
                    item(key = "answer") {
                        TextButton(HeldWords.answer, onClick = { openHeld(ui.graph) }, Modifier.padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp))
                    }
                }
                if (empty != null) item(key = "empty") { EmptyNote(empty) }
                if (overview != null && overview.starts > 0L) {
                    item(key = "figures") { Figures(overview.figures) }
                    if (artistCards.isNotEmpty()) item(key = "artists", contentType = "shelf") {
                        Shelf(
                            groups[1],
                            artistCards,
                            onOpen = { card ->
                                matches.artistsByName[card.title]?.let { artist ->
                                    ui.open(Route.Artist(artist.id, artist.name, artist.coverArt))
                                }
                            },
                            cardWidth = 128.dp,
                            key = { index, card -> "${card.kind}/#$index/${card.title}" },
                        )
                    }
                    if (overview.songs.isNotEmpty()) {
                        item(key = "songs-heading", contentType = "title") { SectionTitle(groups[0]) }
                        itemsIndexed(overview.songs, key = { index, row -> "song/$index/${row.key}" }, contentType = { _, _ -> "song" }) { index, row ->
                            val playableTracks = matches.playableTracks
                            val matched = matches.songsByKey[row.key]
                            val playIndex = matches.playableIndexByKey[row.key]
                            val current = matched != null && playIndex != null && rowFrom.isRow(sourceKey, playIndex, matched.id)
                            val track = TrackRowData(
                                id = matched?.id.orEmpty(),
                                title = row.name,
                                artist = statsSongSubtitle(row),
                                cover = matched?.coverArt.orEmpty(),
                                number = (index + 1).toString(),
                                duration = matched?.duration?.takeIf { it > 0 }?.let(::clock).orEmpty(),
                                liked = matched != null && matched.id in likedSet,
                                current = current,
                                paused = current && playback.from.paused,
                            )
                            TrackRow(
                                track,
                                onClick = if (matched != null && playIndex != null) ({
                                    if (onPlay != null) onPlay(playableTracks, playIndex, groups[0], sourceKey)
                                    else ui.play(playableTracks, playIndex, groups[0], sourceKey)
                                }) else null,
                                onMore = matched?.let { song -> { ui.menu = SongMenu(song) } },
                                showCover = true,
                                showNumber = true,
                                showDuration = matched != null && matched.duration > 0,
                                mark = if (matched != null) marks.rowMark(matched) else RowMark.NONE,
                                note = row.starts,
                                titleLines = if (large) 2 else 1,
                                queueSong = matched,
                            )
                        }
                    }
                    if (albumCards.isNotEmpty()) item(key = "albums", contentType = "shelf") {
                        Shelf(
                            groups[2],
                            albumCards,
                            onOpen = { card ->
                                matches.albumsById[card.id]?.let { album ->
                                    ui.open(Route.Album(album.id, album.name, album.artistLabel, album.coverArt))
                                }
                            },
                            key = { index, card -> "${card.kind}/#$index/${card.title}" },
                        )
                    }
                    if (playlistCards.isNotEmpty()) item(key = "playlists", contentType = "shelf") {
                        Shelf(
                            groups[3],
                            playlistCards,
                            onOpen = { card ->
                                playlists[card.id]?.let { playlist ->
                                    ui.open(Route.Playlist(playlist.id, playlist.name, playlist.coverArt))
                                }
                            },
                            key = { index, card -> "${card.kind}/#$index/${card.title}" },
                        )
                    }
                    if (genreCards.isNotEmpty()) item(key = "genres", contentType = "shelf") {
                        Shelf(
                            StatsWords["top_genres"],
                            genreCards,
                            onOpen = { card -> ui.open(Route.Genre(card.id)) },
                            cardWidth = 160.dp,
                            key = { index, card -> "${card.kind}/#$index/${card.title}" },
                        )
                    }
                    item(key = "about-heading", contentType = "title") {
                        SectionTitle(stringResource(R.string.about), Modifier.padding(top = 8.dp))
                    }
                    item(key = "about") { Note(StatsWords["about"]) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StatsPeriods(selected: Int, onChoose: (Int) -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatsWords.periods.forEachIndexed { index, name ->
            Chip(name, selected = index == selected, onClick = { onChoose(index) })
        }
    }
}

/** The figures: all on one line where there's room, otherwise two to a line (Windows'). */
@Composable
private fun Figures(figures: List<Pair<String, String>>) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp)) {
        val across = if (maxWidth >= 128.dp * figures.size) figures.size else 2
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (line in figures.chunked(across)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for ((value, label) in line) Figure(value, label, Modifier.weight(1f))
                    repeat(across - line.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun Figure(value: String, label: String, modifier: Modifier) {
    Column(
        modifier
            .heightIn(min = 92.dp)
            .clip(RoundedCornerShape(Theme.dimens.radius))
            .background(Theme.colors.raised)
            .semantics(mergeDescendants = true) {}
            .padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        BasicText(value, style = Theme.type.hero.copy(color = Theme.colors.text, fontSize = 28.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        BasicText(label, style = Theme.type.rowDetail.copy(color = Theme.colors.muted), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Note(text: String) {
    BasicText(
        text,
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        style = Theme.type.body.copy(color = Theme.colors.muted),
    )
}

@Composable
private fun EmptyNote(text: String) {
    BasicText(
        text,
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Theme.dimens.pagePad, vertical = 32.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        style = Theme.type.body.copy(color = Theme.colors.muted, textAlign = TextAlign.Center),
    )
}
