package org.medianexus.music.ui.player

import org.medianexus.music.playback.UpNext
import org.medianexus.music.ui.shell.ConfirmWords
import org.medianexus.music.ui.shell.ask
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import org.medianexus.music.ui.menu.saveQueueAsPlaylist
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import org.medianexus.music.ui.parts.ToastSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.abs
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.medianexus.music.R
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.playback.Steered
import org.medianexus.music.ui.link.ConnectSheet
import org.medianexus.music.ui.link.SteeringLine
import org.medianexus.music.ui.link.linkSnapshot
import org.medianexus.music.ui.link.LastPlayedRow
import org.medianexus.music.ui.link.LocalHostLink
import org.medianexus.music.ui.link.another
import org.medianexus.music.ui.link.offersLeftMusic
import org.medianexus.music.ui.link.oneHost
import org.medianexus.music.net.Song
import org.medianexus.music.ui.parts.Cover
import org.medianexus.music.ui.parts.CoverShape
import org.medianexus.music.ui.parts.Icon
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.LinkText
import org.medianexus.music.ui.parts.clock
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.waitingFor
import org.medianexus.music.ui.theme.Theme

/**
 * The queue, as a sheet over Now Playing, laid out as the Windows queue panel: what's
 * playing, then "Next in queue" (the songs queued by hand, with "Clear queue"), then the rest
 * of the list. Tap a song to play it now; drag it by its handle to move it, across the
 * heading into "Next in queue" or out of it; swipe it away, or choose "Remove from queue"
 * from its menu, to take it out. Screen readers get "Move up", "Move down" and "Remove" on
 * each song.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(onClose: () -> Unit) {
    val colors = Theme.colors
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // The sheet comes up to the foot of Now Playing's top bar and no further, so what's
    // behind it ("Playing from …") is either all there or not there at all.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val window = with(density) { androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height.toDp() }
    val statusBar = with(density) { WindowInsets.statusBars.getTop(this).toDp() }
    // The sheet keeps the navigation bar's height clear below what it holds.
    val navigation = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
    // (In a short window on its side this is little: what it holds scrolls, and the heading
    // stays in sight rather than being pushed up under the status bar.)
    val height = (window - statusBar - NOW_PLAYING_BAR - SHEET_HANDLE - navigation).coerceAtLeast(160.dp)
    ToastSheet(
        onDismissRequest = onClose,
        sheetState = state,
        containerColor = colors.panel,
        contentColor = colors.text,
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.faint) },
    ) {
        Box(Modifier.height(height)) { QueueList() }
    }
}

/** Now Playing's top bar, and the sheet's own handle above its content. */
private val NOW_PLAYING_BAR = 56.dp
private val SHEET_HANDLE = 48.dp

private val ROW = 64.dp

@Composable
internal fun QueueList() {
    // In a Jam the queue is the Jam's.
    org.medianexus.music.ui.jam.joinedJam()?.let { return org.medianexus.music.ui.jam.JamQueue(it) }
    val ui = LocalUi.current
    val player = ui.player
    val colors = Theme.colors
    val liveSnapshot = linkSnapshot()
    // One-host mode: the host's queue while another device is the host.
    val liveHost = if (oneHost) LocalHostLink.current?.host?.collectAsStateWithLifecycle()?.value else null
    val localSong by player.song.collectAsStateWithLifecycle()
    // As Now Playing under it: what was shown as it was left, until the link says who plays.
    val left = ui.waitingFor(localSong, liveHost)
    val snapshot = if (left != null) left.snapshot else liveSnapshot
    val host = if (left != null) left.host else liveHost
    val steering = if (oneHost) host?.another == true else snapshot?.steering != null
    val remote = snapshot?.remote?.takeIf { !oneHost || steering }
    val localQueue by player.queue.collectAsStateWithLifecycle()
    val localPlaying by player.playing.collectAsStateWithLifecycle()
    val upNext = if (steering) remote?.queue ?: org.medianexus.music.playback.UpNext() else localQueue
    val song = if (steering) remote?.song ?: left?.snapshot?.previewSong else localSong
    val playing = if (steering) left == null && remote?.playing == true else localPlaying
    var connectOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (connectOpen) ConnectSheet { connectOpen = false }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val edge = with(androidx.compose.ui.platform.LocalDensity.current) { 72.dp.toPx() }

    // The rows as shown, and every edit made on them (see QueueDrag): worked out against what
    // is on screen, named by entry, and put right by whatever the player reports next.
    // Remote row keys are offsets in a captured Full, so only a new report
    // can change their order after the drop. Local entries have stable IDs.
    val drag = remember(steering) { QueueDrag(optimistic = !steering && !oneHost) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(upNext, remote?.handle) {
        drag.show(upNext, remote)
    }
    val rows = drag.rows.toList()
    val shownRemote = drag.shownRemote
    val shownQueue = drag.shownQueue
    // P74 R9: in the window before the followed player's next Full, the rows keep their place
    // and look and take no press: a jump, a removal, a move or a clear made on that view is one
    // core refuses ("That control was for an older player view…"). The playing row's Play and
    // Pause stay pressable. (While it waits for the link that row takes no press either: there is
    // nobody to steer.)
    val window = left != null || steering && shownRemote?.window == true
    val aim = paintedPlayer(shownQueue, host, snapshot, shownRemote)
    val nowAim = paintedPlayer(localQueue, host, snapshot, remote)
    // The playing row's press is aimed at what was painted when its finger went down (rule A).
    val pressedNow = rememberPaintedAt(nowAim)
    // The rows' presses likewise: the aim and the view their places were read from (rule A).
    val pressedRows = rememberPaintedAt(aim to shownRemote)

    fun send(move: EntryMove?, view: Steered? = shownRemote, local: UpNext = shownQueue) {
        if (move == null) return
        if (steering && (left != null || view?.window == true)) return
        if (!steering) {
            player.move(move.uid, move.after, move.queued, local)
            return
        }
        val places = view?.let { QueueRows.remoteMove(it.queue, move) }
        if (view == null || places == null) {
            if (oneHost) ui.graph.phoneLink?.appTransportChanged()
            else ui.graph.phoneLink?.queueViewChanged()
            return
        }
        val press = PhoneLink.press("move", JsonArray(listOf(
            JsonPrimitive(places.from), JsonPrimitive(places.to), JsonPrimitive(places.queued),
        )))
        player.linkedControl(press, paintedPlayer(local, host, snapshot, view))
    }

    // A row's press names the aim and the view its place was read from, as its caller took
    // them: a tap at its finger down (`forPress`), a swipe at its finger down (SwipeAway keeps
    // the removal it saw then), a menu when it opened, an accessibility action at its moment.
    fun remoteRowControl(action: String, row: QueueRow.Entry, painted: Pair<PlayerAim, Steered?>) {
        val (at, view) = painted
        if (left != null || view?.window == true) return
        val index = view?.queue?.uids?.indexOf(row.uid) ?: -1
        if (view != null && index >= 0) player.linkedControl(PhoneLink.press(action, JsonPrimitive(index)), at)
        else if (oneHost) ui.graph.phoneLink?.appTransportChanged()
    }

    fun removeRow(row: QueueRow.Entry, painted: Pair<PlayerAim, Steered?> = aim to shownRemote) {
        if (steering) remoteRowControl("remove", row, painted) else {
            drag.removeNow(row.key)
            player.remove(row.uid, shownQueue)
        }
    }

    fun clear(queued: Boolean) {
        val (at, shown) = pressedRows.forPress()
        val captured = if (steering) shown ?: return else null
        if (left != null || captured?.window == true) return
        val expected = captured?.queue ?: if (oneHost) shownQueue else upNext
        val manual = expected.totalQueuedAhead
        val count = manual?.let { if (queued) it else expected.total - it }
        if (count != null && count <= 0) return
        val link = ui.graph.phoneLink
        val device = snapshot?.steering ?: host?.hostName.orEmpty()
        ui.ask(ConfirmWords.queue(queued, count)) {
            val latest = link?.state?.value
            if (captured == null) {
                if (!oneHost && (latest?.steering != null || player.queue.value != expected)) {
                    ui.toast(ConfirmWords.queueChanged())
                } else {
                    player.clear(queued, expected) { ui.toast(ConfirmWords.queueChanged()) }
                }
            } else {
                val view = if (oneHost) captured else latest?.takeIf { it.steering != null }?.remote?.takeUnless { it.stale }
                when {
                    view == null -> ui.toast(ConfirmWords.deviceUnavailable(device))
                    !oneHost && !captured.sameQueueAs(view) -> ui.toast(ConfirmWords.queueChanged())
                    else -> player.linkedControl(PhoneLink.press("clear", JsonPrimitive(queued)), at)
                }
            }
        }
    }

    fun playNext(row: QueueRow.Entry) {
        ui.queueSongs(listOf(row.song), next = true, aim)
    }

    fun dragBy(amount: Float) {
        val key = drag.dragging ?: return
        dragOffset += amount
        val items = list.layoutInfo.visibleItemsInfo
        val info = items.firstOrNull { it.key == key } ?: return
        val middle = info.offset + dragOffset + info.size / 2f
        // Only the queue's own rows (keys "u…" and the heading between them) change places.
        val over = items.firstOrNull { it.key != key && isRowKey(it.key) && middle >= it.offset && middle <= it.offset + it.size }
        if (over != null && drag.over(over.key as String)) dragOffset += info.offset - over.offset
        // Near an end of the list, it scrolls to bring more into reach.
        val viewport = list.layoutInfo.viewportEndOffset
        val step = when {
            middle < edge -> -edge / 6
            middle > viewport - edge -> edge / 6
            else -> 0f
        }
        if (step != 0f) scope.launch { dragOffset += list.scrollBy(step) }
    }

    val elsewhere by (ui.account?.queueStep?.elsewhere ?: remember { kotlinx.coroutines.flow.MutableStateFlow(null) }).collectAsStateWithLifecycle()
    val sharedElsewhere by (ui.account?.sharingQueue?.elsewhere ?: remember { kotlinx.coroutines.flow.MutableStateFlow(null) }).collectAsStateWithLifecycle()
    val nextInQueue = stringResource(R.string.next_in_queue)
    val nextFrom = if (upNext.context.isEmpty()) stringResource(R.string.next_up) else stringResource(R.string.next_from, upNext.context)
    val moveUp = stringResource(R.string.move_up)
    val moveDown = stringResource(R.string.move_down)
    val removeWord = stringResource(R.string.remove_from_queue)
    val playNextWord = stringResource(R.string.play_next)
    LazyColumn(Modifier.fillMaxSize().aimAtFingerDown(pressedRows), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "title", contentType = "title") {
            androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    stringResource(R.string.queue),
                    Modifier.weight(1f).padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp).semantics { heading() },
                    style = Theme.type.heading.copy(color = colors.text),
                )
                // Windows' "Save queue as playlist": what is playing and everything after it.
                if (song != null && !steering) org.medianexus.music.ui.parts.IconButton(R.drawable.ic_list_plus, stringResource(R.string.save_queue_as_playlist), {
                    ui.saveQueueAsPlaylist(org.medianexus.music.playback.QueueNow.fromNowOn())
                })
            }
        }
        // Another device has been playing since this one did anything: offer to pick it up
        // where it had got to (Windows' queue panel has the same card, in the same words).
        if (steering && !oneHost) item(key = "steering") {
            SteeringLine(snapshot) { ui.waitingForServer(); connectOpen = true }
        }
        (sharedElsewhere ?: elsewhere)?.takeIf { offersLeftMusic(oneHost, host, steering) }?.let { there ->
            item(key = "elsewhere", contentType = "elsewhere") {
                val take = { if (sharedElsewhere != null) ui.account?.sharingQueue?.continueHere(there) else ui.account?.queueStep?.continueHere() }
                // One-host mode: one quiet row, today's offer reworded (design D2 3.1).
                if (oneHost) LastPlayedRow(there.by, there.title, there.artist, { take() })
                else ElsewhereCard(there, shared = sharedElsewhere != null) { take() }
            }
        }
        val now = song
        if (now == null) {
            item(key = "nothing", contentType = "note") {
                BasicText(stringResource(R.string.queue_nothing), Modifier.padding(Theme.dimens.pagePad), style = Theme.type.body.copy(color = colors.muted))
            }
            return@LazyColumn
        }
        item(key = "now-heading", contentType = "heading") { Heading(stringResource(R.string.now_playing)) }
        item(key = "now", contentType = "song") {
            Box(Modifier.aimAtFingerDown(pressedNow)) {
                SongLine(now, current = true, playing = playing, takesPress = left == null, onClick = { player.playPause(pressedNow.forPress(), wasPlaying = playing) }, onMenu = { ui.menu = ui.playerSongMenu(now, nowAim) })
            }
        }
        item(key = "next-heading", contentType = "heading") {
            // As the rows show it, edits not yet answered included.
            when {
                rows.isEmpty() -> Heading(stringResource(R.string.nothing_queued))
                (rows.first() as? QueueRow.Entry)?.queued == true -> Heading(nextInQueue, stringResource(R.string.clear_queue), takesPress = left == null) { clear(queued = true) }
                else -> Heading(nextFrom, stringResource(R.string.clear), takesPress = left == null) { clear(queued = false) }
            }
        }
        itemsIndexed(rows, key = { _, row -> row.key }, contentType = { _, row -> if (row is QueueRow.Gap) "gap" else "song" }) { index, row ->
            val lifted = row.key == drag.dragging
            // A row the player has removed goes straight out, without fading.
            val place = Modifier
                .then(if (lifted) Modifier.zIndex(1f).graphicsLayer { translationY = dragOffset } else Modifier.animateItem(fadeOutSpec = null))
            when (row) {
                QueueRow.Gap -> Box(place.height(ROW), contentAlignment = Alignment.BottomStart) {
                    Heading(nextFrom, stringResource(R.string.clear), takesPress = left == null) { clear(queued = false) }
                }
                is QueueRow.Entry -> {
                    // For screen readers: a step up or down, against the rows as shown. Only
                    // offered where it does something.
                    val actions = if (window) emptyList() else buildList {
                        if (index > 0) add(CustomAccessibilityAction(moveUp) { send(drag.step(row.key, -1)); true })
                        if (index < rows.lastIndex) add(CustomAccessibilityAction(moveDown) { send(drag.step(row.key, 1)); true })
                        add(CustomAccessibilityAction(removeWord) { removeRow(row); true })
                        add(CustomAccessibilityAction(playNextWord) { playNext(row); true })
                    }
                    SwipeAway(row.key, onGone = { removeRow(row) }, modifier = place, onNext = { playNext(row) }, swipes = !window) {
                        SongLine(
                            row.song,
                            current = false,
                            playing = false,
                            lifted = lifted,
                            onClick = {
                                if (steering) remoteRowControl("jump", row, pressedRows.forPress()) else player.jump(row.uid, shownQueue)
                            },
                            takesPress = !window,
                            onMenu = { ui.menu = if (left != null) ui.playerSongMenu(row.song, aim) else ui.playerSongMenu(row.song, aim) { removeRow(row) } },
                            handle = if (window) Modifier else Modifier.pointerInput(row.key, drag, shownRemote?.handle) {
                                detectDragGestures(
                                    onDragStart = {
                                        drag.start(row.key)
                                        dragOffset = 0f
                                    },
                                    onDragEnd = {
                                        dragOffset = 0f
                                        val fromRemote = drag.shownRemote
                                        val fromQueue = drag.shownQueue
                                        send(drag.drop(), fromRemote, fromQueue)
                                    },
                                    onDragCancel = {
                                        dragOffset = 0f
                                        drag.cancel()
                                    },
                                ) { change, amount ->
                                    change.consume()
                                    dragBy(amount.y)
                                }
                            },
                            actions = actions,
                            queued = row.queued,
                        )
                    }
                }
            }
        }
    }
}

/** Whether a list key is one of the queue's own rows. */
private fun isRowKey(key: Any): Boolean = key is String && (key == "gap" || (key.length > 1 && key[0] == 'u'))

/** What another device has been playing, and "Continue here" (Windows' card in its queue
 *  panel: `Player.elsewhere`). */
@Composable
private fun ElsewhereCard(there: org.medianexus.music.sync.Elsewhere, shared: Boolean, onContinue: () -> Unit) {
    val colors = Theme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
            .background(colors.raised, androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .padding(start = 12.dp, end = 4.dp).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            BasicText(stringResource(if (shared) R.string.continue_from_another else R.string.playing_elsewhere), style = Theme.type.caption.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(
                if (there.artist.isEmpty()) there.title else stringResource(R.string.elsewhere_song, there.title, there.artist),
                style = Theme.type.rowDetail.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        LinkText(stringResource(R.string.continue_here), onContinue, color = colors.accentBright)
    }
}

@Composable
private fun Heading(text: String, action: String? = null, takesPress: Boolean = true, onAction: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = Theme.dimens.touch).padding(start = Theme.dimens.pagePad, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text,
            Modifier.weight(1f).semantics { heading() },
            style = Theme.type.label.copy(color = Theme.colors.muted),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (action != null && takesPress) LinkText(action, onAction)
        // (In the same place, greyed.)
        else if (action != null) BasicText(action, Modifier.padding(horizontal = 8.dp), style = Theme.type.label.copy(color = Theme.colors.faint), maxLines = 1)
    }
}

/** One song in the queue: cover, title (in the accent if it's playing), artist, length, its
 *  menu, and for songs to come a handle to drag it by (`handle` is what makes it one). */
@Suppress("ModifierParameter")
@Composable
private fun SongLine(
    song: Song,
    current: Boolean,
    playing: Boolean,
    onClick: () -> Unit,
    onMenu: () -> Unit,
    lifted: Boolean = false,
    queued: Boolean = false,
    handle: Modifier? = null,
    actions: List<CustomAccessibilityAction> = emptyList(),
    /** Its menu is offered. */
    menu: Boolean = true,
    /** False: drawn the same, but a tap does nothing (P74 R9). */
    takesPress: Boolean = true,
) {
    val colors = Theme.colors
    val queuedWord = stringResource(R.string.in_next_in_queue)
    val playingWord = stringResource(if (playing) R.string.track_playing else R.string.track_paused)
    val label = stringResource(if (current) (if (playing) R.string.pause else R.string.play) else R.string.play)
    Row(
        Modifier
            .fillMaxWidth()
            .height(ROW)
            .background(if (lifted) colors.overlay else colors.panel)
            .then(if (takesPress) Modifier.clickable(role = Role.Button, onClickLabel = label, onClick = onClick) else Modifier)
            .semantics(mergeDescendants = true) {
                if (current) stateDescription = playingWord else if (queued) stateDescription = queuedWord
                if (actions.isNotEmpty()) customActions = actions
            }
            .padding(start = Theme.dimens.pagePad, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Cover(song.coverArt, Modifier.size(Theme.dimens.rowCover), CoverShape.ROW)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(song.title, style = Theme.type.rowTitle.copy(color = if (current) colors.accentBright else colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(
                song.artistLabel,
                style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        // On a narrow screen the length gives way to the name, as Windows' gives way to the
        // menu button.
        if (song.duration > 0 && with(androidx.compose.ui.platform.LocalDensity.current) { androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.toDp() } >= 400.dp) {
            BasicText(clock(song.duration), style = Theme.type.rowDetail.copy(color = colors.muted))
        }
        if (menu) IconButton(R.drawable.ic_ellipsis, stringResource(R.string.more_options_for, song.title), onMenu, iconSize = 20.dp)
        if (handle != null) {
            val label = stringResource(R.string.drag_to_move, song.title)
            Box(handle.size(Theme.dimens.touch).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                Icon(R.drawable.ic_grip_vertical, size = 20.dp, tint = colors.muted)
            }
        }
    }
}

/** A song that can be swiped sideways in the queue: right to left out of it, left to right
 *  played next as a copy, the row springing back where it was (see [QueueRowSwipe]). */
@Composable
internal fun SwipeAway(key: String, onGone: () -> Unit, modifier: Modifier = Modifier, onNext: (() -> Unit)? = null, swipes: Boolean = true, content: @Composable () -> Unit) {
    val colors = Theme.colors
    val scope = rememberCoroutineScope()
    val shift = remember(key) { Animatable(0f) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val edge = maxOf(androidx.compose.foundation.layout.WindowInsets.systemGestures.getLeft(density, direction).toFloat(), with(density) { 24.dp.toPx() })
    val trigger = with(density) { 112.dp.toPx() }
    val next by androidx.compose.runtime.rememberUpdatedState(onNext)
    val gone by androidx.compose.runtime.rememberUpdatedState(onGone)
    val swiping by androidx.compose.runtime.rememberUpdatedState(swipes)
    var left by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    Box(modifier.fillMaxWidth().background(if (shift.value > 0) colors.accentBright else colors.danger.copy(alpha = 0.85f))
        .onGloballyPositioned { left = it.positionInWindow().x }
        .pointerInput(key, edge, trigger) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // (P74 R9: a row that takes no press does not start a swipe.)
                if (!swiping) return@awaitEachGesture
                val aimedNext = next
                val aimedRemoval = gone
                val swipe = QueueRowSwipe(left + down.position.x, edge, viewConfiguration.touchSlop,
                    minOf(trigger, size.width * .4f), size.width * .4f)
                var buzzed = false
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    // (The lift comes first: its place is where the row was let go. A gesture
                    // taken away arrives as a lift too, with no finger lifted: it does nothing.)
                    if (change.changedToUpIgnoreConsumed()) {
                        val action = event.motionEvent?.actionMasked
                        if (action != android.view.MotionEvent.ACTION_UP && action != android.view.MotionEvent.ACTION_POINTER_UP) {
                            swipe.cancel()
                        } else if (swipe.way == QueueRowSwipe.Way.NEXT || swipe.way == QueueRowSwipe.Way.REMOVE) {
                            val moved = change.position - down.position
                            swipe.move(moved.x, moved.y)
                            change.consume()
                        }
                        break
                    }
                    if (change.isConsumed || event.changes.any { it.id != down.id && it.pressed }) break
                    val moved = change.position - down.position
                    val way = swipe.move(moved.x, moved.y)
                    if (way == QueueRowSwipe.Way.IGNORED) break
                    if (way == QueueRowSwipe.Way.NEXT && aimedNext == null) break
                    if (way == QueueRowSwipe.Way.WAITING) continue
                    change.consume()
                    val to = if (way == QueueRowSwipe.Way.NEXT) swipe.distance.coerceAtMost(size.width.toFloat()) else swipe.distance
                    scope.launch { shift.snapTo(to) }
                    if (swipe.ready && !buzzed) {
                        buzzed = true
                        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                    }
                }
                when (swipe.finish()) {
                    QueueRowSwipe.Outcome.REMOVE -> scope.launch {
                        try {
                            shift.animateTo(-size.width.toFloat(), tween(160))
                            aimedRemoval()
                        } finally {
                            // Gone from the list now (or, interrupted, never sent):
                            // either way, if this row is shown again it is whole.
                            withContext(NonCancellable) { shift.snapTo(0f) }
                        }
                    }
                    QueueRowSwipe.Outcome.PLAY_NEXT -> {
                        aimedNext?.invoke()
                        scope.launch { shift.animateTo(0f, androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow)) }
                    }
                    QueueRowSwipe.Outcome.NONE -> if (shift.value != 0f) scope.launch { shift.animateTo(0f, tween(180)) }
                }
            }
        },
    ) {
        Row(Modifier.matchParentSize().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
            if (shift.value > 0) Icon(R.drawable.ic_list_start, size = 22.dp, tint = colors.base)
            Box(Modifier.weight(1f))
            if (shift.value < 0) Icon(R.drawable.ic_trash_2, size = 22.dp, tint = colors.base)
        }
        Box(
            Modifier
                .graphicsLayer { translationX = shift.value }
                .alpha(1f - (abs(shift.value) / 1200f).coerceIn(0f, 0.5f))
        ) { content() }
    }
}
