package org.medianexus.music.ui.jam

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import org.medianexus.music.R
import org.medianexus.music.jam.By
import org.medianexus.music.jam.Can
import org.medianexus.music.jam.Controls
import org.medianexus.music.jam.Jam
import org.medianexus.music.jam.JamWord
import org.medianexus.music.jam.JamWords
import org.medianexus.music.jam.Press
import org.medianexus.music.jam.Row as JamRow
import org.medianexus.music.jam.SongId
import org.medianexus.music.ui.menu.Entry
import org.medianexus.music.ui.menu.Rule
import org.medianexus.music.ui.parts.Icon
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.LinkText
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.ToastSheet
import org.medianexus.music.ui.settings.ListeningDialogFrame
import org.medianexus.music.ui.settings.ListeningText
import org.medianexus.music.ui.theme.Theme

/**
 * A row of the Jam's queue being dragged. The rows under the finger are the ones it began with, put
 * in the order the finger gives them; what the Jam says meanwhile is held. Let go, the rows are the
 * Jam's again as it last said them: the row moves when the Jam says it has.
 */
@Stable
internal class JamDrag {
    var rows: List<JamRow> by mutableStateOf(emptyList())
        private set
    var lifted: SongId? by mutableStateOf(null)
        private set
    private var said: List<JamRow> = emptyList()
    private var from = -1

    /** `moves`: whether guests may still move songs. The handle under a finger goes with that, and
     *  no end of the drag is heard of: it is given up here, and nothing is asked for. */
    fun show(queue: List<JamRow>, moves: Boolean = true) {
        said = queue
        if (!moves) lifted = null
        if (lifted == null) rows = queue
    }

    fun start(entry: SongId) {
        if (lifted != null) return
        from = rows.indexOfFirst { it.entry == entry }
        if (from >= 0) lifted = entry
    }

    /** The row lifted has been brought over this one: they change places. */
    fun over(entry: SongId): Boolean {
        val a = rows.indexOfFirst { it.entry == lifted }
        val b = rows.indexOfFirst { it.entry == entry }
        if (a < 0 || b < 0 || a == b) return false
        rows = rows.toMutableList().apply { add(b, removeAt(a)) }
        return true
    }

    /** Let go: the move to ask for, if the row is anywhere else than it was. */
    fun drop(): Press.Move? {
        val entry = lifted ?: return null
        val at = rows.indexOfFirst { it.entry == entry }
        val move = if (at < 0 || at == from) null else Press.Move(entry, rows.getOrNull(at - 1)?.entry)
        cancel()
        return move
    }

    fun cancel() {
        lifted = null
        rows = said
    }
}

/** The menu of a row, and the row as it was when it was opened: its entry is kept for as long as
 *  the menu is, and core answers for one that has gone meanwhile. */
private data class RowMenu(val row: JamRow, val later: Boolean)

/** [row] as the Jam has it now, for a menu that stands open meanwhile; as it was once it has gone. */
internal fun Jam.asItStands(row: JamRow): JamRow = (queue + later).firstOrNull { it.entry == row.entry } ?: row

/** How a row's menu button looks: greyed where all there is in the menu is. */
internal fun JamRow.menuLook(rows: Can): Float = if (rows == Can.YES || takeBack == Can.YES) 1f else Can.GREY.look

/**
 * The Jam's queue, in the sheet the own queue has: what plays, whose request it was, what comes
 * next, how many more after those, and the guests' songs among them.
 */
@Composable
internal fun JamQueue(now: JamNow) {
    val jam = now.shown.jam ?: return
    val link = now.link
    val words = link.words
    val colors = Theme.colors
    val controls = jam.controls
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val edge = with(LocalDensity.current) { 72.dp.toPx() }
    val held = remember(link) { JamDrag() }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    // (An entry is a row once: a list's rows are told apart by them.)
    val drag = remember(held, jam.queue, controls.rows) { held.also { it.show(jam.queue.distinctBy { row -> row.entry }, moves = controls.rows != Can.HIDDEN) } }
    var menu by remember { mutableStateOf<RowMenu?>(null) }
    var clearing by remember { mutableStateOf(false) }

    fun dragBy(amount: Float) {
        val key = drag.lifted?.hex ?: return
        dragOffset += amount
        val items = list.layoutInfo.visibleItemsInfo
        val info = items.firstOrNull { it.key == key } ?: return
        val middle = info.offset + dragOffset + info.size / 2f
        // Only the queue's own rows change places: not the later ones, which have no place here.
        val over = items.firstOrNull { item ->
            item.key != key && middle >= item.offset && middle <= item.offset + item.size && drag.rows.any { it.entry.hex == item.key }
        }
        if (over != null && drag.over(SongId(over.key as String))) dragOffset += info.offset - over.offset
        // Near an end of the list, it scrolls to bring more into reach.
        val viewport = list.layoutInfo.viewportEndOffset
        val step = if (middle < edge) -edge / 6 else if (middle > viewport - edge) edge / 6 else 0f
        if (step != 0f) scope.launch { dragOffset += list.scrollBy(step) }
    }

    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "title") {
            Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicText(stringResource(R.string.queue), Modifier.semantics { heading() }, style = Theme.type.heading.copy(color = colors.text))
                // How many of one's own wait; what was pressed takes the line until it is answered.
                WorkingLine(jam.working, otherwise = jam.room)
            }
        }
        item(key = "now") {
            Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp).alpha(jam.faded), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(stringResource(R.string.now_playing), Modifier.semantics { heading() }, style = Theme.type.label.copy(color = colors.muted))
                val song = jam.song
                if (song == null) BasicText(jam.instead, style = Theme.type.body.copy(color = colors.text))
                else RowWords(song.title, song.artist, song.by, words, current = true)
            }
        }
        val empty = drag.rows.isEmpty() && jam.later.isEmpty() && jam.more == 0L
        item(key = "next") {
            Row(Modifier.fillMaxWidth().heightIn(min = Theme.dimens.touch).padding(start = Theme.dimens.pagePad, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    if (empty) words[JamWord.QUEUE_EMPTY] else stringResource(R.string.next_up),
                    Modifier.weight(1f).semantics { heading() }, style = Theme.type.label.copy(color = colors.muted),
                )
                if (controls.clear != Can.HIDDEN) {
                    LinkText(words[JamWord.CLEAR_QUEUE], { clearing = true }, Modifier.alpha(controls.clear.look))
                }
            }
        }
        items(drag.rows, key = { it.entry.hex }) { row ->
            val lifted = row.entry == drag.lifted
            val place = if (lifted) Modifier.zIndex(1f).graphicsLayer { translationY = dragOffset } else Modifier.animateItem(fadeOutSpec = null)
            QueueLine(
                row, words, controls, jam.faded, lifted, place,
                onPlay = { link.press(Press.Jump(row.entry)) },
                onMenu = { menu = RowMenu(row, later = false) },
                handle = if (controls.rows == Can.HIDDEN) null else Modifier.pointerInput(row.entry, drag) {
                    try {
                        detectDragGestures(
                            onDragStart = {
                                drag.start(row.entry)
                                dragOffset = 0f
                            },
                            onDragEnd = {
                                dragOffset = 0f
                                drag.drop()?.let(link::press)
                            },
                            onDragCancel = {
                                dragOffset = 0f
                                drag.cancel()
                            },
                        ) { change, amount ->
                            change.consume()
                            dragBy(amount.y)
                        }
                    } finally {
                        // (The row left the screen under the finger, and no end of the drag is told.)
                        if (drag.lifted == row.entry) {
                            dragOffset = 0f
                            drag.cancel()
                        }
                    }
                },
            )
        }
        if (jam.more > 0) item(key = "more") {
            BasicText(
                words.moreAfter(jam.more),
                Modifier.padding(horizontal = Theme.dimens.pagePad, vertical = 12.dp).alpha(jam.faded), style = Theme.type.rowDetail.copy(color = colors.muted),
            )
        }
        // Guests' songs further down: which place they have is not known, so there is no handle.
        items(jam.later.distinctBy { it.entry }, key = { "later-${it.entry.hex}" }) { row ->
            QueueLine(
                row, words, controls, jam.faded, lifted = false, Modifier,
                onPlay = { link.press(Press.Jump(row.entry)) },
                onMenu = { menu = RowMenu(row, later = true) },
                handle = null,
            )
        }
    }

    menu?.let { open ->
        val grey = controls.rows == Can.GREY
        val takeBack = jam.asItStands(open.row).takeBack
        // (The host can take the choosing back while it is open: another's row has nothing left then.)
        if (controls.rows == Can.HIDDEN && takeBack == Can.HIDDEN) LaunchedEffect(Unit) { menu = null }
        else JamMenu(open.row.title, open.row.artist, onClose = { menu = null }) { choose ->
            val entry = open.row.entry
            if (controls.rows != Can.HIDDEN) {
                Entry(R.drawable.ic_play_fill, words[JamWord.PLAY_NOW], dimmed = grey) { choose { link.press(Press.Jump(entry)) } }
                if (open.later) Entry(R.drawable.ic_list_start, words[JamWord.PLAY_NEXT], dimmed = grey) { choose { link.press(Press.Move(entry, null)) } }
            }
            // One's own is taken back, never removed.
            if (takeBack != Can.HIDDEN) Entry(R.drawable.ic_x, words[JamWord.TAKE_BACK], dimmed = takeBack == Can.GREY) { choose { link.press(Press.TakeBack(entry)) } }
            else if (controls.rows != Can.HIDDEN) Entry(R.drawable.ic_x, words[JamWord.REMOVE], dimmed = grey) { choose { link.press(Press.Remove(entry)) } }
        }
    }
    if (clearing) {
        // (The host can take the choosing back while the question stands: then there is none.)
        if (controls.clear == Can.HIDDEN) LaunchedEffect(Unit) { clearing = false }
        else ListeningDialogFrame(words[JamWord.CLEAR_QUEUE], close = { clearing = false }, scrollAll = true, actions = {
            TextButton(words[JamWord.CANCEL], { clearing = false })
            TextButton(words[JamWord.CLEAR], { clearing = false; link.press(Press.Clear) }, danger = true)
        }) { ListeningText(words[JamWord.CLEAR_QUESTION]) }
    }
}

/** One song waiting. A tap plays it now, where guests may; its menu and handle are there only for
 *  what there is to do with it. */
@Composable
private fun QueueLine(
    row: JamRow, words: JamWords, controls: Controls, faded: Float, lifted: Boolean, modifier: Modifier,
    onPlay: () -> Unit, onMenu: () -> Unit, handle: Modifier?,
) {
    val colors = Theme.colors
    val plays = controls.rows != Can.HIDDEN
    // (What can be done with it stands greyer than its words, unless all of it is faded already.)
    val own = if (faded < 1f) 1f else controls.rows.look
    val menu = if (faded < 1f) 1f else row.menuLook(controls.rows)
    Row(
        modifier.alpha(faded).fillMaxWidth().heightIn(min = 64.dp).background(if (lifted) colors.overlay else colors.panel)
            .then(if (plays) Modifier.clickable(role = Role.Button, onClickLabel = words[JamWord.PLAY_NOW], onClick = onPlay) else Modifier)
            .semantics(mergeDescendants = true) {}
            .padding(start = Theme.dimens.pagePad, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) { RowWords(row.title, row.artist, row.by, words, going = row.going) }
        if (plays || row.takeBack != Can.HIDDEN) {
            IconButton(R.drawable.ic_ellipsis, stringResource(R.string.more_options_for, row.title), onMenu, Modifier.alpha(menu), iconSize = 20.dp)
        }
        if (handle != null) {
            val label = stringResource(R.string.drag_to_move, row.title)
            Box(handle.alpha(own).size(Theme.dimens.touch).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                Icon(R.drawable.ic_grip_vertical, size = 20.dp, tint = colors.muted)
            }
        }
    }
}

/** Title, artist, and whose request it was (or that it is on its way out). */
@Composable
private fun RowWords(title: String, artist: String, by: By?, words: JamWords, current: Boolean = false, going: Boolean = false) {
    val colors = Theme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(title, style = Theme.type.rowTitle.copy(color = if (current) colors.accentBright else colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (artist.isNotEmpty()) BasicText(artist, style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (going) BasicText(words[JamWord.TAKING_BACK], style = Theme.type.rowDetail.copy(color = colors.accentBright), maxLines = 1)
        else if (by != null) PickedBy(by, words)
    }
}

/** A menu for a song of the Jam's (a row, or a search result): only what the Jam can do with it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun JamMenu(title: String, artist: String, onClose: () -> Unit, entries: @Composable (choose: (() -> Unit) -> Unit) -> Unit) {
    val colors = Theme.colors
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    ToastSheet(onDismissRequest = onClose, sheetState = state, containerColor = colors.overlay, contentColor = colors.text) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 8.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp)) {
                BasicText(title, Modifier.semantics { heading() }, style = Theme.type.rowTitle.copy(color = colors.text), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (artist.isNotEmpty()) BasicText(artist, style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Rule()
            // Does what was chosen, then closes.
            entries { act ->
                act()
                scope.launch { state.hide() }.invokeOnCompletion { onClose() }
            }
        }
    }
}
