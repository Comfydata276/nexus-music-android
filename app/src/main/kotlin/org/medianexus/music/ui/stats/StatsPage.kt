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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.launch
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.ListeningResult
import org.medianexus.music.nexus.StatsCalendar
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.parts.ChipRow
import org.medianexus.music.ui.parts.SectionTitle
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.parts.retryCountdown
import org.medianexus.music.ui.settings.DeleteHistory
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.rememberPageFeed
import org.medianexus.music.ui.theme.Theme

private data class HistoryMessage(val scope: AppScope, val words: String, val until: Long = 0)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatsPage(route: Route.Stats) {
    val ui = LocalUi.current
    val nexus = ui.graph.nexus
    val session = nexus?.appSession?.collectAsStateWithLifecycle()?.value
    val scope = session?.scope
    val work = rememberCoroutineScope()
    val front by ui.graph.resumed.collectAsStateWithLifecycle()
    val visible = front && ui.navigator.visible.lastOrNull()?.route === route && !ui.nowPlaying
    var period by rememberSaveable { mutableIntStateOf(route.period) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<HistoryMessage?>(null) }
    var deleteOpen by remember { mutableStateOf<AppScope?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val pages = nexus?.listening?.pages?.collectAsStateWithLifecycle()?.value.orEmpty()
    val page = pages[period]?.takeIf { it.scope == scope }
    val online = session?.verified == true && !session.offline
    val overview = page?.stats?.takeIf { online && session?.statsOverview == true }
    val all = StatsWords.all
    val first = pages[all]?.takeIf { it.scope == scope }?.stats?.firstMs ?: overview?.firstMs
    val filters = remember(first) { StatsCalendar().filters(first) }

    LaunchedEffect(session, visible, period, refresh, deleteOpen, deleting) {
        if (!deleting && deleteOpen != scope) deleteOpen = null
        if (nexus == null || scope == null || session?.statsOverview != true || !online || !visible || deleteOpen != null || deleting) return@LaunchedEffect
        if (page == null || refresh != 0) {
            busy = true
            try { nexus.listening.read(scope, period) } finally { busy = false }
        }
        while (true) {
            delay(20_000)
            nexus.listening.read(scope, period)
        }
    }

    val currentMessage = message?.takeIf { it.scope == scope }
    val waitUntil = currentMessage?.until ?: 0L
    val waiting = retryCountdown(waitUntil)
    val deletion = deleteOpen
    if (nexus != null && deletion != null && (deleting || deletion == scope)) {
        DeleteHistory(deleting, currentMessage?.words.orEmpty(), waiting, waitUntil,
            close = { if (!deleting) { deleteOpen = null; if (waiting == 0L) message = null } },
            delete = { password ->
                if (!deleting && nexus.appSession.value?.scope == deletion) {
                    deleting = true
                    message = null
                    work.launch {
                        val outcome = nexus.listening.delete(deletion, password)
                        val now = nexus.appSession.value?.scope
                        when {
                            outcome is ListeningResult.Done && now == outcome.value -> {
                                message = HistoryMessage(outcome.value, StatsWords["deleted"])
                                deleteOpen = null
                            }
                            outcome is ListeningResult.Error && now != null && now == outcome.owner -> {
                                message = HistoryMessage(now, outcome.words)
                                deleteOpen = null
                            }
                            outcome is ListeningResult.Error && now == deletion -> {
                                val until = outcome.waitS?.let { android.os.SystemClock.elapsedRealtime() + it * 1_000 } ?: 0L
                                message = HistoryMessage(deletion, outcome.words, until)
                            }
                            else -> deleteOpen = null
                        }
                        deleting = false
                    }
                }
            },
        )
    }
    val status = when {
        session == null -> StatsWords["sign_in"]
        session.offline -> StatsWords["offline"]
        !session.verified -> StatsWords["unreachable"]
        !session.statsOverview -> StatsWords["update_server"]
        page?.words != null -> page.words
        overview == null -> StatsWords["checking"]
        overview.starts == 0L -> StatsWords.empty(period)
        else -> null
    }
    val playlists = if (visible && overview?.playlists?.isNotEmpty() == true) {
        rememberPageFeed("playlists") { it.playlists() }.value.orEmpty().associate { it.id to it.name }
    } else emptyMap()

    Column(Modifier.fillMaxSize()) {
        TitleBar(StatsWords["title"], onBack = ui.navigator::back)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "periods") {
                ChipRow(StatsWords.periods, period.coerceAtMost(all), onChoose = {
                    if (it != period.coerceAtMost(all)) period = it
                })
            }
            if (period >= all) item(key = "filters") {
                ChipRow(filters.map { it.first }, filters.indexOfFirst { it.second == period }.coerceAtLeast(0),
                    onChoose = { period = filters[it].second })
            }
            item(key = "actions") {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(StatsWords["refresh"], onClick = { refresh++ }, enabled = online && session?.statsOverview == true && !busy)
                    TextButton(StatsWords["delete_history"], onClick = { message = null; deleteOpen = scope },
                        enabled = online && !deleting && waiting == 0L)
                }
            }
            if (deleteOpen == null) currentMessage?.let { item(key = "history") { Note(it.words) } }
            if (status != null) item(key = "status") { Note(status) }
            if (overview != null && overview.starts > 0L) {
                item(key = "figures") { Figures(overview.figures) }
                overview.partial?.let { item(key = "partial") { Note(it) } }
                item(key = "about") { Note(StatsWords["about"]) }
                val groups = StatsWords.groups
                ranking("songs", groups[0], overview.songs)
                ranking("artists", groups[1], overview.artists)
                ranking("albums", groups[2], overview.albums)
                ranking("playlists", groups[3], overview.playlists) { playlists[it.key] ?: StatsWords["unnamed_playlist"] }
            }
        }
    }
}

private fun LazyListScope.ranking(
    key: String, title: String, rows: List<ListeningOverview.Rank>, name: (ListeningOverview.Rank) -> String = { it.name },
) {
    if (rows.isEmpty()) return
    item(key = "$key-heading") { SectionTitle(title) }
    itemsIndexed(rows, key = { index, _ -> "$key/$index" }) { _, row ->
        Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp)) {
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
