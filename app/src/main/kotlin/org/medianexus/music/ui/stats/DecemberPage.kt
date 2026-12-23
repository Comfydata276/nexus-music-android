package org.medianexus.music.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.medianexus.music.R
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.ui.downloads.RowMark
import org.medianexus.music.ui.lists.LARGE_TYPE
import org.medianexus.music.ui.parts.Cover
import org.medianexus.music.ui.parts.CoverShape
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.Refreshable
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.parts.TrackRow
import org.medianexus.music.ui.parts.TrackRowData
import org.medianexus.music.ui.parts.clock
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.stats.DecemberView.Block
import org.medianexus.music.ui.stats.DecemberView.Section
import org.medianexus.music.ui.stats.DecemberView.Status
import org.medianexus.music.ui.stats.DecemberView.TargetKind
import org.medianexus.music.ui.theme.Theme

/** What a December row does when chosen and the cover it shows; for a song in the library, the
 *  song, its menu and the phone's own state of it, drawn by the shared TrackRow as on Your stats. */
internal class DecemberRowAction(
    val cover: String,
    val menu: (() -> Unit)? = null,
    val song: Song? = null,
    val state: DecemberSongState = DecemberSongState(),
    val run: () -> Unit,
)

/** What Your stats gives TrackRow beside the song (StatsPage.kt:524): filled by the caller. */
internal class DecemberSongState(
    val liked: Boolean = false,
    /** This very row is what's playing (its list and place, as Your stats' `rowFrom.isRow`). */
    val current: Boolean = false,
    val paused: Boolean = false,
    val mark: RowMark = RowMark.NONE,
    val canQueue: (() -> Boolean)? = null,
)

/** Finds a row's live action by its core target, or null: the row is then plain text. */
internal fun interface DecemberTargets {
    fun resolve(target: DecemberView.Target): DecemberRowAction?
}

/** The library as December rows are matched by ID: what is in it now. A thin seam for the
 *  route unit: "is this still in the library" must become the one rule Your stats uses. */
internal class DecemberLibrary(
    val songs: Map<String, Song> = emptyMap(),
    val artists: Map<String, Artist> = emptyMap(),
    val albums: Map<String, Album> = emptyMap(),
    val playlists: Map<String, Playlist> = emptyMap(),
)

/** Your stats' own actions for December's rows: a song plays its list from that song, as a
 *  Your stats song row does; the others open their page. [library] is read at every tap. */
internal fun decemberTargets(
    view: DecemberView,
    library: () -> DecemberLibrary,
    play: (songs: List<Song>, start: Int, context: String) -> Unit,
    open: (Route) -> Unit,
    menu: (Song) -> Unit = {},
    /** The phone's own state of a song at its place (`start`, as given to [play]) in its list. */
    songState: (song: Song, start: Int) -> DecemberSongState = { _, _ -> DecemberSongState() },
    render: DecemberLibrary? = null,
): DecemberTargets {
    val songLists = view.blocks.filterIsInstance<Block.Ranked>().filter { it.section == Section.SONGS }
    return DecemberTargets { target ->
        val now = render ?: library()
        when (target.kind) {
            TargetKind.SONG -> now.songs[target.id]?.let { song ->
                val list = songLists.firstOrNull { block -> block.rows.any { it.target == target } }
                fun placed(library: DecemberLibrary): Pair<List<Song>, Int> {
                    val songs = list?.rows.orEmpty().mapNotNull { row -> row.target?.takeIf { it.kind == TargetKind.SONG }?.let { library.songs[it.id] } }
                    return songs to songs.indexOfFirst { it.id == target.id }
                }
                DecemberRowAction(song.coverArt, menu = { library().songs[target.id]?.let(menu) }, song = song, state = songState(song, placed(now).second)) {
                    val (songs, start) = placed(library())
                    if (list != null && start >= 0) play(songs, start, list.heading)
                }
            }
            TargetKind.ARTIST -> now.artists[target.id]?.let { artist ->
                DecemberRowAction(artist.coverArt) { library().artists[target.id]?.let { open(Route.Artist(it.id, it.name, it.coverArt)) } }
            }
            TargetKind.ALBUM -> now.albums[target.id]?.let { album ->
                DecemberRowAction(album.coverArt) { library().albums[target.id]?.let { open(Route.Album(it.id, it.name, it.artistLabel, it.coverArt)) } }
            }
            TargetKind.PLAYLIST -> now.playlists[target.id]?.let { playlist ->
                DecemberRowAction(playlist.coverArt) { library().playlists[target.id]?.let { open(Route.Playlist(it.id, it.name, it.coverArt)) } }
            }
            // As Your stats opens a genre: by its name, with no library check.
            TargetKind.GENRE -> target.id.takeIf(String::isNotEmpty)?.let { DecemberRowAction("") { open(Route.Genre(it)) } }
        }
    }
}

/** Headline figure columns: two at 360 dp, three at 640 dp landscape, one above large type
 *  (2.0x) or at a narrow width; never more than there are figures. */
internal fun decemberFigureColumns(availableWidthDp: Float, fontScale: Float, count: Int): Int = when {
    count <= 1 || fontScale > LARGE_TYPE -> 1
    availableWidthDp >= 560f -> minOf(3, count)
    availableWidthDp >= 280f -> 2
    else -> 1
}

/** "Your December 2026": core's [DecemberView] drawn as it is. */
@Composable
internal fun DecemberPage(
    view: DecemberView,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    targets: DecemberTargets,
    list: LazyListState? = rememberLazyListState(),
    announce: ((String) -> Unit)? = null,
) {
    val screen = LocalView.current
    val say by rememberUpdatedState(announce ?: { words: String -> @Suppress("DEPRECATION") screen.announceForAccessibility(words) })
    // Core's summary is heard once when the page arrives and when its status or answer changes,
    // never as a stop of its own (on the title or anywhere else) and never on a scroll.
    LaunchedEffect(view.status, view.accessibleSummary) { say(view.accessibleSummary) }
    val large = LocalDensity.current.fontScale > LARGE_TYPE
    // Each chart's chosen reading, held above the list so it is there when its chart comes back
    // into view, or the page does. By the chart's name: a refresh that adds a section does not
    // move them.
    val bars = rememberChosenBars()
    val readings = view.blocks.flatMap { it.charts() }.associate { chart ->
        chart.title to key(chart.title) { remember(bars, chart.bars.size) { bars.chosen(chart.title, chart.bars.size) } }
    }
    Column(Modifier.fillMaxSize()) {
        TitleBar(view.title, onBack = onBack) {
            IconButton(R.drawable.ic_refresh_cw, view.refreshLabel, onRefresh, tint = Theme.colors.text)
        }
        Refreshable(refreshing, onRefresh) {
            if (list == null) return@Refreshable
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                // The keyboard's way into the list: Tab from Refresh finds nothing on screen to stop
                // at (the first library row is below the fold), so the first line takes one stop, as
                // About does; from inside the list Tab goes on through rows not yet drawn.
                item(key = "subtitle") { Line(view.subtitle, Modifier.semantics(mergeDescendants = true) {}.focusable()) }
                item(key = "rule") { Line(view.ruleNote) }
                when (view.status) {
                    Status.LOADING, Status.ERROR ->
                        view.statusMessage?.let { item(key = "status") { Line(it, Modifier.padding(vertical = 24.dp)) } }
                    Status.EMPTY, Status.READY -> {
                        lines("notice", view.notices)
                        view.emptyMessage?.let { item(key = "empty") { Line(it, Modifier.padding(vertical = 24.dp)) } }
                        lines("empty-note", view.emptyNotes)
                        view.blocks.forEachIndexed { index, block -> drawBlock(index, block, targets, large, readings) }
                        view.about?.let { item(key = "about") { About(it) } }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.lines(key: String, lines: List<String>) =
    lines.forEachIndexed { index, line -> item(key = "$key/$index") { Line(line) } }

/** A block's charts, as Your stats' chart card takes them: the title, then core's line under it. */
private fun Block.charts(): List<HabitChart> = when (this) {
    is Block.Days -> if (bars.isEmpty()) emptyList() else listOf(HabitChart(title = heading, range = "", scale = "", bars = bars))
    is Block.Habits -> charts.map { HabitChart(title = it.heading, range = it.summary, scale = "", bars = it.bars) }
    else -> emptyList()
}

private fun LazyListScope.drawBlock(index: Int, block: Block, targets: DecemberTargets, large: Boolean, readings: Map<String, MutableIntState>) {
    when (block) {
        is Block.Overview -> {
            item(key = "first-song/$index") { FirstSongCard(block.firstSong) }
            item(key = "figures/$index") { Figures(block.figures) }
            lines("notes/$index", block.notes)
        }
        is Block.Ranked -> {
            item(key = "heading/$index") { Heading(block.heading) }
            block.summary?.let { item(key = "summary/$index") { Line(it) } }
            item(key = "note/$index") { Line(block.note) }
            block.rows.forEachIndexed { row, line ->
                item(key = "row/$index/$row") { RankedRow(block.section, line, targets, large) }
            }
            lines("footnotes/$index", block.footnotes)
        }
        // In the PC's order (`december.slint`): the heading, the chart, its lines, its notes.
        is Block.Days -> item(key = "days/$index") {
            Column(Modifier.fillMaxWidth()) {
                SpokenHeading(block.heading, block.spoken)
                for (chart in block.charts()) HabitChartCard(chart.copy(title = ""), onMonth = {}, readings = readings.getValue(chart.title))
                for (line in block.lines + block.notes) SeenLine(line)
            }
        }
        is Block.Habits -> {
            item(key = "habits/$index") { SpokenHeading(block.heading, block.spoken) }
            block.charts().forEachIndexed { number, chart ->
                item(key = "habits/$index/$number", contentType = "habit") { HabitChartCard(chart, onMonth = {}, readings = readings.getValue(chart.title)) }
            }
            block.notes.forEachIndexed { number, note -> item(key = "habits/$index/note/$number") { SeenLine(note) } }
        }
    }
}

private val muted: TextStyle @Composable get() = Theme.type.rowDetail.copy(color = Theme.colors.muted)

@Composable
private fun Line(text: String, modifier: Modifier = Modifier) {
    BasicText(text, modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 4.dp), style = Theme.type.body.copy(color = Theme.colors.muted))
}

@Composable
private fun Heading(text: String) {
    BasicText(
        text,
        Modifier.fillMaxWidth().padding(start = Theme.dimens.pagePad, end = Theme.dimens.pagePad, top = 16.dp, bottom = 4.dp).semantics { heading() },
        style = Theme.type.section.copy(color = Theme.colors.text),
    )
}

/** Block A's card, heard as core's one sentence. Only the title may shorten (two lines); the
 *  time has a line of its own and wraps, never cut. */
@Composable
private fun FirstSongCard(song: DecemberView.FirstSong) {
    val style = Theme.type.rowTitle.copy(color = Theme.colors.text)
    val measurer = rememberTextMeasurer()
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp)
            .clip(RoundedCornerShape(Theme.dimens.radius))
            .background(Theme.colors.raised)
            .clearAndSetSemantics { contentDescription = song.spoken }
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BasicText(song.heading, Modifier.fillMaxWidth(), style = muted)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val room = constraints.maxWidth
            val bounded = constraints.hasBoundedWidth
            val shown = remember(song.title, style, room, measurer) {
                if (!bounded || room <= 0) song.title else fitTitleToLines(song.title) { candidate ->
                    !measurer.measure(text = candidate, style = style, maxLines = 2, constraints = Constraints(maxWidth = room)).hasVisualOverflow
                }
            }
            BasicText(shown, Modifier.fillMaxWidth(), style = style, maxLines = 2)
        }
        for (line in listOfNotNull(song.artist, song.album, song.playlist, song.time)) BasicText(line, Modifier.fillMaxWidth(), style = muted)
    }
}

/** Headline figures in equal tiles, each heard as core's spoken line; a number shrinks to fit
 *  its tile rather than being cut, as on Your stats. */
@Composable
private fun Figures(figures: List<DecemberView.Figure>) {
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp)) {
        val across = decemberFigureColumns(maxWidth.value, scale, figures.size)
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (line in figures.chunked(across)) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (figure in line) Figure(figure, Modifier.weight(1f).fillMaxHeight())
                    repeat(across - line.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun Figure(figure: DecemberView.Figure, modifier: Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(Theme.dimens.radius))
            .background(Theme.colors.raised)
            .clearAndSetSemantics { contentDescription = figure.spoken }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        figure.value?.let {
            BasicText(
                it,
                style = Theme.type.hero.copy(color = Theme.colors.text, fontSize = 28.sp),
                maxLines = 1,
                softWrap = false,
                autoSize = TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = 28.sp, stepSize = 1.sp),
            )
        }
        BasicText(figure.label, style = muted)
    }
}

/** A row of Blocks B–D. A song in the library is the shared TrackRow fed as Your stats feeds it
 *  (StatsPage.kt:524): it plays, dims offline when not on the phone, has its menu and Add to
 *  queue, and is heard as TrackRow is. Another row in the library is a button opening its page.
 *  Not in the library: core's words as plain text, no keyboard stop. A cover slot but on Genres. */
@Composable
private fun RankedRow(section: Section, row: DecemberView.Row, targets: DecemberTargets, large: Boolean) {
    val action = row.target?.let(targets::resolve)
    val chosen = { action?.run?.invoke(); Unit }
    val song = action?.song
    if (section == Section.SONGS && song != null) {
        val state = action!!.state
        TrackRow(
            TrackRowData(
                id = song.id, title = row.name, artist = row.detail, cover = song.coverArt,
                duration = song.duration.takeIf { it > 0 }?.let(::clock).orEmpty(),
                liked = state.liked, current = state.current, paused = state.current && state.paused,
            ),
            onClick = chosen,
            onMore = action.menu,
            showCover = true,
            showNumber = false,
            showDuration = song.duration > 0,
            mark = state.mark,
            note = row.count,
            titleLines = if (LocalDensity.current.fontScale >= LARGE_TYPE) 2 else 1,
            queueSong = song,
            canQueue = state.canQueue,
        )
        return
    }
    val press = if (action == null) Modifier else Modifier.clickable(role = Role.Button, onClick = chosen)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = Theme.dimens.touch)
            .then(press)
            .clearAndSetSemantics { contentDescription = row.spoken }
            .padding(horizontal = Theme.dimens.pagePad, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (section != Section.GENRES) Box(Modifier.size(Theme.dimens.rowCover)) {
            if (!action?.cover.isNullOrEmpty()) Cover(action!!.cover, Modifier.fillMaxSize(), CoverShape.ROW)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(row.name, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
            if (row.detail.isNotEmpty()) BasicText(row.detail, style = muted)
            if (large) BasicText(row.count, style = muted)
        }
        if (!large) BasicText(row.count, style = muted)
    }
}

/** A chart block's heading, heard as core's whole sentence for the block (as on the PC), so
 *  its lines and notes ([SeenLine]) are not heard again. */
@Composable
private fun SpokenHeading(text: String, spoken: String) =
    Box(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken; heading() }) { Heading(text) }

@Composable
private fun SeenLine(text: String) = Line(text, Modifier.semantics { hideFromAccessibility() })

/** The closing text: heard once, whole, and a keyboard stop so the keyboard can reach the end. */
@Composable
private fun About(about: DecemberView.About) {
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp).semantics(mergeDescendants = true) {}.focusable(),
    ) {
        Heading(about.heading)
        for (line in about.lines) Line(line)
    }
}
