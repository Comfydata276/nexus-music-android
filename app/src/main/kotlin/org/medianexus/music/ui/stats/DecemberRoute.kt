package org.medianexus.music.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.medianexus.music.R
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.net.*
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.StatsCandidates
import org.medianexus.music.ui.downloads.rememberDownloadMarks
import org.medianexus.music.ui.parts.Icon
import org.medianexus.music.ui.player.paintedListPlayback
import org.medianexus.music.ui.shell.*
import org.medianexus.music.ui.theme.Theme

internal const val DECEMBER_SOURCE_KEY = "december-2026"

/** Shared ID-only library matcher used by both Your stats and December 2026. */
internal fun matchStatsLibrary(
    library: LibrarySnapshot, playlists: Map<String, Playlist>,
    songIds: Set<String>, artistIds: Set<String>, albumIds: Set<String>,
): DecemberLibrary {
    val songs = HashMap<String, Song>(songIds.size)
    if (songIds.isNotEmpty()) {
        val left = HashSet(songIds)
        for (i in 0 until library.songs.size) {
            if (left.remove(library.songs.id(i))) songs[library.songs.id(i)] = library.songs.song(i)
            if (left.isEmpty()) break
        }
    }
    val artists = if (artistIds.isEmpty()) emptyMap() else library.artists.filter { it.id in artistIds }.associateBy { it.id }
    val albums = if (albumIds.isEmpty()) emptyMap() else library.albums.filter { it.id in albumIds }.associateBy { it.id }
    return DecemberLibrary(songs, artists, albums, playlists)
}

/** Quiet tappable row on Your stats when core's `december_entry` returns `shown`. */
@Composable
internal fun DecemberEntryRow(label: String, note: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 6.dp)
            .clip(RoundedCornerShape(Theme.dimens.radius)).background(Theme.colors.raised)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = Theme.dimens.touch).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(label, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
            if (!note.isNullOrBlank()) BasicText(note, style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
        }
        Icon(R.drawable.ic_chevron_right, size = 18.dp, tint = Theme.colors.muted)
    }
}

@Composable
internal fun DecemberRoute(
    route: Route.December,
    viewOverride: DecemberView? = null,
    playlistsOverride: Map<String, Playlist>? = null,
    onPlay: ((songs: List<Song>, start: Int, context: String, source: String) -> Unit)? = null,
    placeId: Long = -1L,
) {
    val ui = LocalUi.current
    val nexus = ui.graph.nexus
    val visit = remember(nexus, placeId) { nexus?.listening?.newVisit() ?: 0L }
    val session = nexus?.let {
        val whole = it.appSession.collectAsStateWithLifecycle()
        remember(whole) { derivedStateOf { whole.value?.copy(checking = false) } }.value
    }
    val front by ui.graph.resumed.collectAsStateWithLifecycle()
    val resumeCount by ui.graph.resumeCount.collectAsStateWithLifecycle()
    val isTop = ui.navigator.visible.lastOrNull()?.let { if (placeId >= 0L) it.id == placeId else it.route == route } == true
    val visible = front && isTop && !ui.nowPlaying
    val held = nexus?.held?.collectAsStateWithLifecycle()?.value != null && session?.verified == true && !session.offline
    val screen = if (viewOverride == null) nexus?.listening?.decemberState?.collectAsStateWithLifecycle()?.value else null

    val playlistsFeed = if (playlistsOverride == null && visible) rememberPageFeed("playlists") { it.playlists() } else null
    val playlists = remember(playlistsOverride, playlistsFeed?.value) {
        playlistsOverride ?: playlistsFeed?.value.orEmpty().associateBy { it.id }
    }
    val latestPlaylists by rememberUpdatedState(playlists)
    val librarySnap = ui.account?.copy?.state?.collectAsStateWithLifecycle()?.value
    val candidates = remember(librarySnap, playlists) {
        StatsCandidates(
            artists = librarySnap?.artists.orEmpty().map { it.id to it.name },
            albums = librarySnap?.albums.orEmpty().map { Triple(it.id, it.name, it.artistLabel) },
            playlists = playlists.values.map { it.id to it.name },
        )
    }
    var openedOnce by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val work = rememberCoroutineScope()

    if (viewOverride == null) {
        LaunchedEffect(visible, candidates) { if (visible) nexus?.listening?.updateCandidates(candidates, visit) }
        DisposableEffect(nexus, visible) {
            if (nexus != null && visible) { nexus.recapWanted(Nexus.RecapDemand.DECEMBER); onDispose { nexus.recapUnwanted(Nexus.RecapDemand.DECEMBER) } }
            else onDispose {}
        }
        DisposableEffect(nexus, route) { onDispose { nexus?.listening?.leave("december", visit) } }
        LaunchedEffect(nexus, visible, session, held) {
            if (nexus == null) return@LaunchedEffect
            if (!visible) { if (openedOnce) nexus.listening.hide(visit); return@LaunchedEffect }
            if (session == null || held) { nexus.listening.boundary(); return@LaunchedEffect }
            if (!openedOnce) { openedOnce = true; nexus.listening.openDecember(candidates, visit, placeId) }
            else nexus.listening.restoreDecember(candidates, visit, placeId)
            val timer = flow { while (true) { delay(20_000); emit(Unit) } }
            var first = true
            merge(nexus.listening.uploads.map { Unit }, timer).conflate().collect {
                if (first) { first = false; return@collect }
                if (ui.graph.interactive()) nexus.listening.refresh(force = false)
            }
        }
        LaunchedEffect(resumeCount, visible) {
            if (nexus == null || resumeCount == 0L) return@LaunchedEffect
            if (!visible) { if (openedOnce) nexus.listening.hide(visit) }
            else if (openedOnce && !held) nexus.listening.restoreDecember(candidates, visit, placeId)
        }
        LaunchedEffect(openedOnce, screen?.withdrawn) { if (openedOnce && screen?.withdrawn == true) ui.navigator.removeDecember() }
    }

    val view = remember(viewOverride, screen?.viewJson) { viewOverride ?: screen?.viewJson?.let(DecemberView::fromCoreJson) }
    val list = rememberStatsList(
        session?.scope, period = null,
        hasResult = view?.status == DecemberView.Status.READY || view?.status == DecemberView.Status.EMPTY,
    )
    if (view == null) { Box(Modifier.fillMaxSize()); return }

    val targetIds = remember(view) {
        val rows = view.blocks.filterIsInstance<DecemberView.Block.Ranked>().flatMap { it.rows }.mapNotNull { it.target }.filter { it.id.isNotEmpty() }
        Triple(
            rows.filter { it.kind == DecemberView.TargetKind.SONG }.mapTo(HashSet()) { it.id },
            rows.filter { it.kind == DecemberView.TargetKind.ARTIST }.mapTo(HashSet()) { it.id },
            rows.filter { it.kind == DecemberView.TargetKind.ALBUM }.mapTo(HashSet()) { it.id },
        )
    }
    val matchDispatcher = LocalStatsMatchDispatcher.current
    // A loading view has no targets. Its empty match must not count as the first result.
    val source = librarySnap?.takeIf { view.status == DecemberView.Status.READY }
    val matchedCopy by produceState(null as LibrarySnapshot? to DecemberLibrary(), source, targetIds, matchDispatcher) {
        val lib = if (source == null) DecemberLibrary()
        else withContext(matchDispatcher) { matchStatsLibrary(source, emptyMap(), targetIds.first, targetIds.second, targetIds.third) }
        value = source to lib
    }
    // A plain song row can be shorter than TrackRow. Measuring it with a restored
    // offset past its end would advance to the next key before matching finishes.
    val restoringOffset = remember(list) { list.firstVisibleItemScrollOffset != 0 }
    val awaitingSongs = restoringOffset && source != null && targetIds.first.isNotEmpty() && matchedCopy.first == null
    val renderLib = remember(matchedCopy, librarySnap, playlists) {
        if (librarySnap == null) DecemberLibrary(playlists = playlists)
        else DecemberLibrary(matchedCopy.second.songs, matchedCopy.second.artists, matchedCopy.second.albums, playlists)
    }
    val liveLibrary: () -> DecemberLibrary = {
        val snap = ui.account?.copy?.state?.value
        val livePlaylists = playlistsFeed?.value?.associateBy { it.id } ?: latestPlaylists
        when {
            snap == null -> DecemberLibrary(playlists = livePlaylists)
            snap === matchedCopy.first -> DecemberLibrary(matchedCopy.second.songs, matchedCopy.second.artists, matchedCopy.second.albums, livePlaylists)
            else -> matchStatsLibrary(snap, livePlaylists, targetIds.first, targetIds.second, targetIds.third)
        }
    }
    val likedSet = likedSongs()
    val marks = rememberDownloadMarks()
    val playback = paintedListPlayback()
    val playableSongs = remember(view, renderLib) {
        view.blocks.filterIsInstance<DecemberView.Block.Ranked>().filter { it.section == DecemberView.Section.SONGS }
            .flatMap { it.rows }.mapNotNull { row -> row.target?.takeIf { it.kind == DecemberView.TargetKind.SONG }?.let { renderLib.songs[it.id] } }
    }
    val rowFrom = remember(playback.from, playableSongs) {
        playback.from.placedOnPage(DECEMBER_SOURCE_KEY, playableSongs.size) { playableSongs[it].id }
    }
    val targets = decemberTargets(
        view = view, render = renderLib, library = liveLibrary,
        play = { songs, start, ctx -> if (onPlay != null) onPlay(songs, start, ctx, DECEMBER_SOURCE_KEY) else ui.play(songs, start, ctx, DECEMBER_SOURCE_KEY) },
        open = { ui.open(it) }, menu = { ui.menu = SongMenu(it) },
        songState = { song, start ->
            val current = start >= 0 && rowFrom.isRow(DECEMBER_SOURCE_KEY, start, song.id)
            DecemberSongState(
                liked = song.id in likedSet, current = current, paused = current && playback.from.paused,
                mark = marks.markOf(song),
                canQueue = { liveLibrary().songs[song.id] != null && !marks.markOf(song).unavailable },
            )
        },
    )
    val onRefresh: () -> Unit = {
        if (nexus != null && viewOverride == null && !refreshing) {
            refreshing = true
            work.launch { try { nexus.listening.refresh(force = true); delay(300) } finally { refreshing = false } }
        }
    }
    DecemberPage(
        view = view, refreshing = refreshing, onRefresh = onRefresh, onBack = ui.navigator::backPressed,
        targets = targets, list = if (awaitingSongs) null else list,
    )
}
