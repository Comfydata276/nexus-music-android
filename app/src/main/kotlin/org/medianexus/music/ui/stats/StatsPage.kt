package org.medianexus.music.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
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
internal fun statsAlbumSubtitle(row: StatsView.Rank): String =
    if (row.detail.isBlank()) row.starts else "${row.starts} • ${row.detail}"

internal fun statsSongSubtitle(row: StatsView.Rank): String =
    listOf(row.detail, row.album).filter(String::isNotBlank).joinToString(" • ")

internal fun statsFigureColumns(availableWidthDp: Float, count: Int): Int = when {
    count <= 0 -> 1
    count <= 4 -> if (availableWidthDp >= 128f * count) count else 2
    availableWidthDp >= 156f * count -> count
    availableWidthDp >= 3 * 136f -> 3
    else -> 2
}

private const val FIRST_SONG_TITLE_MAX_LINES = 2

/** Shortens [title] with a trailing ellipsis only when [fits] is false, returning the longest
 *  prefix (never splitting a UTF-16 surrogate pair) whose ellipsized form fits. */
internal fun fitTitleToLines(title: String, fits: (String) -> Boolean): String {
    if (title.isEmpty() || fits(title)) return title
    var lo = 0
    var hi = title.length
    while (lo < hi) {
        val mid = (lo + hi + 1) / 2
        val cut = if (mid < title.length && Character.isHighSurrogate(title[mid - 1])) mid - 1 else mid
        val candidate = title.substring(0, cut).trimEnd() + "\u2026"
        if (fits(candidate)) lo = mid else hi = mid - 1
    }
    val cut = if (lo > 0 && lo < title.length && Character.isHighSurrogate(title[lo - 1])) lo - 1 else lo
    val trimmed = title.substring(0, cut).trimEnd()
    return if (trimmed.isEmpty()) "\u2026" else "$trimmed\u2026"
}

/** Stable LazyRow key for a stats shelf item: uses the stats view's rank slot, row key, and
 *  recorded title (never the async library-match ID), so covers do not blink when library
 *  matching finishes and duplicate/unmatched rows never collide. */
internal fun statsRankKey(kind: CardKind, index: Int, rowKey: String, rowName: String): String =
    "$kind/#$index/$rowKey/$rowName"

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
internal fun statsNotice(error: String?, view: StatsView?): String? = when {
    view == null -> null
    error != null -> error
    view.starts > 0L -> view.partial
    else -> null
}

/** The standalone centered message shown when there are no figures (loading, error, account state,
 *  or empty period). */
internal fun statsEmpty(status: String?, view: StatsView?, period: Int): String? = when {
    view != null && view.starts == 0L -> StatsWords.empty(period)
    view == null -> status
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
    val artistsById: Map<String, Artist> = emptyMap(),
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
    viewOverride: ((period: Int) -> StatsView?)? = null,
    playlistsOverride: Map<String, org.medianexus.music.net.Playlist>? = null,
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
    val view = remember(overview, viewOverride, period) {
        viewOverride?.invoke(period) ?: overview?.let { StatsView.fromOverview(it) }
    }
    val all = StatsWords.all
    val first = if (viewOverride != null) {
        viewOverride.invoke(all)?.firstMs ?: view?.firstMs
    } else {
        statsFirstMs(pages, scope, all, overview, online, capable, held)
    }
    val filters = remember(first) { StatsCalendar().filters(first) }
    var refreshing by remember { mutableStateOf(false) }
    val work = rememberCoroutineScope()

    // (Keyed on the session without `checking`: a flip of it redraws the words, and does not
    // start the timed read again. M3.)
    if (viewOverride == null) {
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
    }

    val status = when {
        viewOverride != null -> null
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
    val notice = if (held && viewOverride == null) null else statsNotice(if (viewOverride != null) null else page?.words, view)
    val empty = if (held && viewOverride == null) null else statsEmpty(status, view, period)

    val playlists = playlistsOverride ?: if (visible && view?.hasPlaylists == true) {
        rememberPageFeed("playlists") { it.playlists() }.value.orEmpty().associateBy { it.id }
    } else emptyMap()
    val library = ui.account?.copy?.state?.collectAsStateWithLifecycle()?.value
    val matchDispatcher = LocalStatsMatchDispatcher.current
    val matches by produceState(StatsMatches(), scope, period, library, view, matchDispatcher) {
        if (scope == null || library == null || view == null || view.starts <= 0L) {
            value = StatsMatches()
            return@produceState
        }
        // Keep the current account's matches for this period while rematching a refreshed
        // view so covers, hearts, durations and the playing highlight do not blink on each
        // new play; drop immediately when switching account or period.
        value = keepStatsMatches(value, scope, period)
        value = withContext(matchDispatcher) {
            val songsByKey = HashMap<String, Song>()
            if (view.songs.isNotEmpty()) {
                val ids = view.songs.mapTo(HashSet()) { it.key }
                val table = library.songs
                for (i in 0 until table.size) {
                    val id = table.id(i)
                    if (ids.remove(id)) songsByKey[id] = table.song(i)
                    if (ids.isEmpty()) break
                }
            }
            val playableTracks = ArrayList<Song>(songsByKey.size)
            val playableIndexByKey = HashMap<String, Int>(songsByKey.size)
            for (row in view.songs) {
                val song = songsByKey[row.key] ?: continue
                playableIndexByKey[row.key] = playableTracks.size
                playableTracks += song
            }
            val artistsByName = HashMap<String, Artist>()
            val artistsById = HashMap<String, Artist>()
            val albumsByRank = HashMap<Pair<String, String>, Album>()
            val albumsById = HashMap<String, Album>()
            val artistRows = view.sections.filterIsInstance<StatsSection.Shelf>()
                .filter { it.kind == CardKind.ARTIST }.flatMap { it.rows }
            val albumRows = view.sections.filterIsInstance<StatsSection.Shelf>()
                .filter { it.kind == CardKind.ALBUM }.flatMap { it.rows }
            if (view.legacyOverview) {
                // Legacy /events/overview carries blank artist/album IDs: keep today's unique name matching untouched.
                for (row in artistRows) {
                    uniqueMatch(library.artists) { it.name == row.name }?.let {
                        artistsByName[row.name] = it
                        artistsById[it.id] = it
                    }
                }
                for (row in albumRows) {
                    uniqueMatch(library.albums) { it.name == row.name && it.artistLabel == row.detail }?.let { album ->
                        albumsByRank[row.name to row.detail] = album
                        albumsById[album.id] = album
                    }
                }
            } else {
                // Look-back view: Kotlin matches to the library by ID only; core owns every matching rule.
                val artistIndex = library.artists.associateBy { it.id }
                for (row in artistRows) {
                    if (row.key.isNotEmpty()) artistIndex[row.key]?.let { artistsById[it.id] = it }
                }
                val albumIndex = library.albums.associateBy { it.id }
                for (row in albumRows) {
                    if (row.key.isNotEmpty()) albumIndex[row.key]?.let { albumsById[it.id] = it }
                }
            }
            StatsMatches(scope, period, songsByKey, playableTracks, playableIndexByKey, artistsByName, albumsById, albumsByRank, artistsById)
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

    val shelfCards = remember(view?.sections, view?.legacyOverview, matches.artistsById, matches.artistsByName, matches.albumsById, matches.albumsByRank, playlists) {
        val legacy = view?.legacyOverview == true
        view?.sections.orEmpty().filterIsInstance<StatsSection.Shelf>().associate { section ->
            section.id to section.rows.map { row ->
                when (section.kind) {
                    CardKind.ARTIST -> {
                        val known = if (legacy) matches.artistsByName[row.name] else matches.artistsById[row.key]
                        CardData(CardKind.ARTIST, known?.id.orEmpty(), row.name, row.subtitle, known?.coverArt.orEmpty())
                    }
                    CardKind.ALBUM -> {
                        val known = if (legacy) matches.albumsByRank[row.name to row.detail] else matches.albumsById[row.key]
                        CardData(CardKind.ALBUM, known?.id.orEmpty(), row.name, row.subtitle, known?.coverArt.orEmpty())
                    }
                    CardKind.PLAYLIST -> {
                        val known = playlists[row.key]
                        val title = if (legacy) known?.name ?: StatsWords["unnamed_playlist"] else row.name
                        CardData(CardKind.PLAYLIST, known?.id.orEmpty(), title, row.subtitle, known?.coverArt.orEmpty())
                    }
                    CardKind.GENRE -> CardData(CardKind.GENRE, row.name, row.name, row.subtitle)
                    CardKind.MIX -> CardData(CardKind.MIX, row.key, row.name, row.subtitle)
                }
            }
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
                if (held && viewOverride == null) {
                    item(key = "held") { Note(HeldWords.stats) }
                    item(key = "answer") {
                        TextButton(HeldWords.answer, onClick = { openHeld(ui.graph) }, Modifier.padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp))
                    }
                }
                if (empty != null) item(key = "empty") { EmptyNote(empty) }
                if (view != null && view.starts > 0L) {
                    if (view.figures.isNotEmpty()) {
                        item(key = "figures") { Figures(view.figures, legacy = view.legacyOverview) }
                    }
                    if (view.firstSong != null) {
                        item(key = "first-song") { FirstSongLine(view.firstSong) }
                    }
                    for (section in view.sections) {
                        when (section) {
                            is StatsSection.Shelf -> {
                                val cards = shelfCards[section.id].orEmpty()
                                if (cards.isNotEmpty()) item(key = section.id, contentType = "shelf") {
                                    val width = when (section.kind) {
                                        CardKind.ARTIST -> 128.dp
                                        CardKind.GENRE -> 160.dp
                                        else -> 148.dp
                                    }
                                    Shelf(
                                        section.title,
                                        cards,
                                        onOpen = { card ->
                                            when (section.kind) {
                                                CardKind.ARTIST -> matches.artistsById[card.id]?.let { artist ->
                                                    ui.open(Route.Artist(artist.id, artist.name, artist.coverArt))
                                                }
                                                CardKind.ALBUM -> matches.albumsById[card.id]?.let { album ->
                                                    ui.open(Route.Album(album.id, album.name, album.artistLabel, album.coverArt))
                                                }
                                                CardKind.PLAYLIST -> playlists[card.id]?.let { playlist ->
                                                    ui.open(Route.Playlist(playlist.id, playlist.name, playlist.coverArt))
                                                }
                                                CardKind.GENRE -> ui.open(Route.Genre(card.id))
                                                CardKind.MIX -> Unit
                                            }
                                        },
                                        cardWidth = width,
                                        key = { index, card ->
                                            val row = section.rows.getOrNull(index)
                                            statsRankKey(card.kind, index, row?.key.orEmpty(), row?.name ?: card.title)
                                        },
                                    )
                                }
                            }
                            is StatsSection.Songs -> if (section.rows.isNotEmpty()) {
                                item(key = "${section.id}-heading", contentType = "title") { SectionTitle(section.title) }
                                itemsIndexed(section.rows, key = { index, row -> "song/$index/${row.key}" }, contentType = { _, _ -> "song" }) { index, row ->
                                    val playableTracks = matches.playableTracks
                                    val matched = matches.songsByKey[row.key]
                                    val playIndex = matches.playableIndexByKey[row.key]
                                    val current = matched != null && playIndex != null && rowFrom.isRow(sourceKey, playIndex, matched.id)
                                    val track = TrackRowData(
                                        id = matched?.id.orEmpty(),
                                        title = row.name,
                                        artist = row.subtitle,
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
                                            if (onPlay != null) onPlay(playableTracks, playIndex, section.title, sourceKey)
                                            else ui.play(playableTracks, playIndex, section.title, sourceKey)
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
                        }
                    }
                    if (view.about.isNotBlank()) {
                        item(key = "about-heading", contentType = "title") {
                            SectionTitle(stringResource(R.string.about), Modifier.padding(top = 8.dp))
                        }
                        item(key = "about") { Note(view.about) }
                    }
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

/** The figures: for the six-figure look-back page, 2x3 at phone width and 3x2 in landscape
 *  (matching Windows) with equalised row heights and auto-sized numbers so large counts never
 *  cut off or overlap at large text. For legacy four-figure servers ([legacy] = true), measures
 *  and draws identically to 6e9fc982 (fixed 28 sp with ellipsis, no equalised row heights). */
@Composable
internal fun Figures(figures: List<Pair<String, String>>, legacy: Boolean = false) {
    if (figures.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp)) {
        val across = statsFigureColumns(maxWidth.value, figures.size)
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (line in figures.chunked(across)) {
                if (legacy) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for ((value, label) in line) LegacyFigure(value, label, Modifier.weight(1f))
                        repeat(across - line.size) { Spacer(Modifier.weight(1f)) }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for ((value, label) in line) LookbackFigure(value, label, Modifier.weight(1f).fillMaxHeight())
                        repeat(across - line.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LegacyFigure(value: String, label: String, modifier: Modifier) {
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
private fun LookbackFigure(value: String, label: String, modifier: Modifier) {
    Column(
        modifier
            .heightIn(min = 92.dp)
            .clip(RoundedCornerShape(Theme.dimens.radius))
            .background(Theme.colors.raised)
            .semantics(mergeDescendants = true) {}
            .padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        BasicText(
            value,
            style = Theme.type.hero.copy(color = Theme.colors.text, fontSize = 28.sp),
            maxLines = 1,
            softWrap = false,
            autoSize = TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = 28.sp, stepSize = 1.sp),
        )
        BasicText(
            label,
            style = Theme.type.rowDetail.copy(color = Theme.colors.muted),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Places core's ready-to-place first-song runs directly with zero Kotlin punctuation or joining:
 *  only [FirstSongRuns.title] may shorten (at most two lines' worth with an ellipsis), while
 *  [FirstSongRuns.artist] and [FirstSongRuns.time] wrap freely downward with no overall line cap.
 *  TalkBack reads [FirstSongRuns.sentence]. */
@Composable
internal fun FirstSongLine(runs: FirstSongRuns) {
    val style = Theme.type.body.copy(color = Theme.colors.muted)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Theme.dimens.pagePad, vertical = 4.dp)
            .clearAndSetSemantics { contentDescription = runs.sentence },
    ) {
        val room = constraints.maxWidth
        val displayText = remember(runs, style, room, measurer) {
            val shownTitle = if (!constraints.hasBoundedWidth || room <= 0) {
                runs.title
            } else {
                fitTitleToLines(runs.title) { candidate ->
                    !measurer.measure(
                        text = candidate,
                        style = style,
                        maxLines = FIRST_SONG_TITLE_MAX_LINES,
                        constraints = Constraints(maxWidth = room),
                    ).hasVisualOverflow
                }
            }
            buildAnnotatedString {
                append(runs.leadIn)
                append(shownTitle)
                if (!runs.artist.isNullOrEmpty()) append(runs.artist)
                append(runs.time)
            }
        }
        BasicText(
            text = displayText,
            modifier = Modifier.fillMaxWidth(),
            style = style,
        )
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
