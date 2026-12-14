package org.medianexus.music.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.HeldWords
import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.StatsCalendar
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.held.openHeld
import org.medianexus.music.ui.parts.Chip
import org.medianexus.music.ui.parts.ChipRow
import org.medianexus.music.ui.parts.SectionTitle
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.rememberPageFeed
import org.medianexus.music.ui.theme.Theme

@Composable
fun StatsPage(route: Route.Stats) {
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
    val first = pages[all]?.takeIf { it.scope == scope }?.stats?.firstMs ?: overview?.firstMs
    val filters = remember(first) { StatsCalendar().filters(first) }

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
        overview.starts == 0L -> StatsWords.empty(period)
        else -> null
    }
    val playlists = if (visible && overview?.playlists?.isNotEmpty() == true) {
        rememberPageFeed("playlists") { it.playlists() }.value.orEmpty().associateBy { it.id }
    } else emptyMap()
    val library = ui.account?.copy?.state?.collectAsStateWithLifecycle()?.value
    val rankedSongs = overview?.songs.orEmpty()
    val tracks by produceState(emptyList<Song>(), library, rankedSongs) {
        value = emptyList()
        if (library != null && rankedSongs.isNotEmpty()) value = withContext(Dispatchers.Default) {
            val ids = rankedSongs.mapTo(HashSet()) { it.key }
            val songs = library.songs
            val found = HashMap<String, Song>()
            for (i in 0 until songs.size) {
                val id = songs.id(i)
                if (ids.remove(id)) found[id] = songs.song(i)
                if (ids.isEmpty()) break
            }
            rankedSongs.mapNotNull { found[it.key] }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TitleBar(StatsWords["title"], onBack = ui.navigator::backPressed)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "periods") {
                StatsPeriods(period.coerceAtMost(all), onChoose = { if (it != period.coerceAtMost(all)) { ui.waitingForServer(); period = it } })
            }
            if (period >= all) item(key = "filters") {
                ChipRow(filters.map { it.first }, filters.indexOfFirst { it.second == period }.coerceAtLeast(0),
                    onChoose = { ui.waitingForServer(); period = filters[it].second })
            }
            if (status != null) item(key = "status") { Note(status) }
            if (held) item(key = "answer") {
                TextButton(HeldWords.answer, onClick = { openHeld(ui.graph) }, Modifier.padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp))
            }
            if (overview != null && overview.starts > 0L) {
                item(key = "figures") { Figures(overview.figures) }
                overview.partial?.let { item(key = "partial") { Note(it) } }
                item(key = "about") { Note(StatsWords["about"]) }
                val groups = StatsWords.groups
                ranking("songs", groups[0], overview.songs, open = { row ->
                    val index = tracks.indexOfFirst { it.id == row.key }
                    if (index < 0) null else ({ ui.play(tracks, index, groups[0], route.key) })
                })
                ranking("artists", groups[1], overview.artists, open = { row ->
                    library?.artists?.firstOrNull { it.name == row.name }?.let { artist ->
                        { ui.open(Route.Artist(artist.id, artist.name, artist.coverArt)) }
                    }
                })
                ranking("albums", groups[2], overview.albums, open = { row ->
                    library?.albums?.firstOrNull { it.name == row.name && it.artistLabel == row.detail }?.let { album ->
                        { ui.open(Route.Album(album.id, album.name, album.artistLabel, album.coverArt)) }
                    }
                })
                ranking("playlists", groups[3], overview.playlists,
                    name = { playlists[it.key]?.name ?: StatsWords["unnamed_playlist"] },
                    open = { row -> playlists[row.key]?.let { playlist ->
                        { ui.open(Route.Playlist(playlist.id, playlist.name, playlist.coverArt)) }
                    } },
                )
                ranking("genres", StatsWords["top_genres"], overview.genres, open = { null })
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

private fun LazyListScope.ranking(
    key: String,
    title: String,
    rows: List<ListeningOverview.Rank>,
    name: (ListeningOverview.Rank) -> String = { it.name },
    open: (ListeningOverview.Rank) -> (() -> Unit)?,
) {
    if (rows.isEmpty()) return
    item(key = "$key-heading") { SectionTitle(title) }
    itemsIndexed(rows, key = { index, _ -> "$key/$index" }) { _, row ->
        val action = open(row)
        val click = if (action != null) Modifier.clickable(onClick = action) else Modifier
        Column(Modifier.fillMaxWidth().then(click).padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp)) {
            BasicText(name(row), style = Theme.type.rowTitle.copy(color = Theme.colors.text))
            val subtitle = listOf(row.detail, row.album, row.starts).filter(String::isNotBlank).joinToString(" · ")
            BasicText(subtitle, style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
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
        verticalArrangement = Arrangement.spacedBy(2.dp, androidx.compose.ui.Alignment.CenterVertically),
    ) {
        BasicText(value, style = Theme.type.hero.copy(color = Theme.colors.text, fontSize = 28.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        BasicText(label, style = Theme.type.rowDetail.copy(color = Theme.colors.muted), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Note(text: String) {
    BasicText(text, Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = Theme.type.body.copy(color = Theme.colors.muted))
}
