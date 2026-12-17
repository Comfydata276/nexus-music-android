package org.medianexus.music.ui.requests

import org.medianexus.music.ui.shell.ConfirmWords
import org.medianexus.music.ui.shell.ask
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import org.medianexus.music.requests.QueueRow
import org.medianexus.music.requests.QueueView
import org.medianexus.music.core.Waiting
import org.medianexus.music.R
import org.medianexus.music.requests.RequestsWords
import org.medianexus.music.requests.ServerBatch
import org.medianexus.music.core.Pending
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.Refreshable
import org.medianexus.music.ui.parts.SectionTitle
import org.medianexus.music.ui.parts.SkeletonRows
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.TitleBar
import org.medianexus.music.ui.player.SwipeAway
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Sheet
import org.medianexus.music.ui.theme.Theme

/** Only the server's live album for the same release supersedes the temporary row.
 * Titles can repeat, and a failed earlier attempt is no answer to this one. */
internal fun QueueView.unlisted(sending: Collection<SendingAlbum>, under: Long): List<SendingAlbum> {
    if (sending.isEmpty()) return emptyList()
    val listed = liveAlbums(under)
    return sending.filter { it.connection == under && it.album !in listed }
}

@Composable
fun RequestsPage() {
    val ui = LocalUi.current
    val router = ui.graph.requestsRouter
    val access by router.access.collectAsStateWithLifecycle()
    val here = requestsHere()
    if (here == null) {
        RequestsNotHere(stringResource(R.string.requests))
        return
    }

    val pages = here.pages
    val visible = ui.navigator.visible.lastOrNull()?.route == Route.Requests && !ui.nowPlaying
    val resumed by ui.graph.resumed.collectAsStateWithLifecycle()
    // A seen notice can retire its file immediately. Its rows belong to this visit
    // until the person leaves Requests, even when a new submission takes the top spot.
    val seenHere = remember(here.key, visible, resumed) { mutableStateMapOf<JsonPrimitive, ServerBatch.View>() }
    val batch by pages.serverBatch.state.collectAsStateWithLifecycle()
    val queueRaw by pages.queue.state.collectAsStateWithLifecycle()
    // What this phone's own batch block shows is not also a row below (C79, P99).
    val ownBatch = batch.takeIf { pages.batchVisible(it.scope) }?.let { current ->
        val listed = current.ended.mapTo(hashSetOf(current.job)) { it.job }
        val retired = seenHere.values.filter { it.scope == current.scope && it.job !in listed }
        if (retired.isEmpty()) current else current.copy(
            ended = (current.ended + retired).sortedByDescending { it.job?.content?.toULongOrNull() },
        )
    }
    val queue = remember(queueRaw, access.scope, ownBatch?.job, ownBatch?.ended) { queueRaw.forScope(access.scope).beside(ownBatch) }
    val underWay = UnderWay.of(here.account)
    val sending by underWay.sending.collectAsStateWithLifecycle()
    val unlisted = remember(queue, sending, here.key) { queue.unlisted(sending.values, here.key) }
    val liveChanges by pages.queue.liveChanges.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    val upgrade = ui.graph.requestsUpgrade
    val preferences by upgrade.batchSingles.collectAsStateWithLifecycle()
    val owner = here.account.account.key
    val includeSingles = preferences?.get(owner) ?: true
    val work = rememberCoroutineScope()
    var savingPreference by remember(owner) { mutableStateOf(false) }
    var batchEntry by rememberSaveable(here.key) { mutableStateOf(false) }
    var batchWords by rememberBatchWords(here.key, ownBatch)
    LaunchedEffect(here.key, here.connected, visible) {
        if (visible && here.connected) pages.followBatches { words ->
            val at = pages.serverBatch.state.value.takeIf { pages.batchVisible(it.scope) }?.let { it.job to it.notice } ?: (null to null)
            work.launch { batchWords = words to at }
        }
    }
    if (batchEntry) {
        BatchEntry(
            includeSingles = includeSingles, savingPreference = savingPreference,
            setSingles = { include ->
                savingPreference = true
                work.launch {
                    try {
                        if (!upgrade.setBatchSingles(owner, include)) {
                            ui.graph.toasts.show(resources.getString(R.string.nexus_batch_preference_failed))
                        }
                    } finally {
                        savingPreference = false
                    }
                }
            },
            close = { batchEntry = false },
            submit = { songs ->
                batchEntry = false
                batchWords = pages.submitBatch(songs, includeSingles)?.let { it to (ownBatch?.job to ownBatch?.notice) }
            },
        )
    }
    // Entry can win the race with Begin. Check once more, then leave the usual cadence alone.
    LaunchedEffect(here.key, visible, here.connected, unlisted) {
        if (visible && here.connected && unlisted.isNotEmpty()) {
            delay(750)
            pages.queue.pageRefreshed()
        }
    }
    val model = remember(here.key) { PageLoad<Waiting>(Waiting::withNewHistory) { pages.onTheirWay(it) } }
    Running(here, model, model::run, model::again)
    val initialChanges = remember(model) { liveChanges }
    LaunchedEffect(model, liveChanges) {
        if (liveChanges != initialChanges && here.connected) model.again()
    }
    // A library copy came (the first after a sign-in, or a newer one): read again at once, so
    // what has arrived moves to "Arrived" now, not at the next half minute (P107b).
    val placed by pages.libraryPlaced.collectAsStateWithLifecycle()
    val placedBefore = remember(model) { placed }
    LaunchedEffect(model, placed) {
        if (placed != placedBefore && here.connected) model.again()
    }
    LaunchedEffect(model, here.connected, visible) {
        if (!here.connected || !visible) return@LaunchedEffect
        while (true) {
            delay(30_000)
            model.again()
            // The server's queue with it: a list started on the PC appears here (P97).
            pages.queue.pageRefreshed()
        }
    }
    val state by model.state.collectAsStateWithLifecycle()
    val waiting = state.value
    val asker = rememberAsker(here)
    // Being taken off the list (from this page or before it was left): not shown meanwhile.
    // Once Lidarr has taken it off, not shown either, until the page has asked again.
    // The same release can also appear here before its Lidarr number arrives.
    val going by underWay.going.collectAsStateWithLifecycle()
    val taken = remember(here.key) { mutableStateListOf<String>() }
    DisposableEffect(underWay, model) {
        // Running refreshes after a successful change. Hide the old receipt
        // here even if a different visit to Requests started the removal.
        onDispose(underWay.onRemoved { taken += it })
    }
    // The history preview can still contain old download rows. Only the completed
    // read replaces them and rechecks which ones may be removed.
    LaunchedEffect(waiting, state.asking) {
        if (!state.asking && state.why == null) taken.clear()
    }

    // A take-off acts on the row as it was shown: its own entry, and the number of the
    // connection the list was found under then, fixed as the row is drawn, so a menu opened
    // before a reconnect or a new key can't carry the new connection's number when chosen.
    fun takeOff(album: Pending, under: Long) = ui.ask(ConfirmWords.request(album.title)) {
        asker.takeOff(album, under = under)
    }

    val list = rememberLazyListState()
    val expanded = remember(here.key, visible, resumed) { mutableStateMapOf<JsonPrimitive, Boolean>() }
    // Keep the song under the reader when the summary arrives. A background result
    // or a finished list restored on another visit has no working rows in this viewport.
    if (visible && here.connected && ownBatch?.working == true && ownBatch.job != null && ownBatch.rows.size > 30) {
        LaunchedEffect(ownBatch.job) {
            val prefix = "batch/${ownBatch.job}/"
            snapshotFlow { list.layoutInfo.visibleItemsInfo.any { it.key.toString().startsWith(prefix) } }.first { it }
            expanded[ownBatch.job] = true
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    LaunchedEffect(lifecycle, visible, here.connected, batchEntry, ownBatch, window, seenHere) {
        if (!visible || !here.connected || batchEntry || ownBatch == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                // A menu or confirmation can cover the list while the activity stays resumed.
                if (!window.isWindowFocused) return@snapshotFlow emptyList()
                with(list.layoutInfo) {
                    visibleItemsInfo.filter { item ->
                        item.offset + item.size in (viewportStartOffset + 1)..viewportEndOffset &&
                            (item.offset >= viewportStartOffset || item.size > viewportEndOffset - viewportStartOffset)
                    }.map { it.key }.filter { it == "batch-notice/${ownBatch.job}" || it.toString().startsWith("ended/") }
                }
            }.collect { keys ->
                suspend fun seen(view: ServerBatch.View) {
                    pages.serverBatch.seen(view) { result -> result.job?.let { seenHere[it] = result } }
                }
                if ("batch-notice/${ownBatch.job}" in keys && !ownBatch.working) seen(ownBatch)
                for (ended in ownBatch.ended) if ("ended/${ended.job}" in keys) seen(ended)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        TitleBar(stringResource(R.string.requests), onBack = ui.navigator::backPressed)
        Refreshable(state.asking && waiting != null, { router.refresh(); pages.queue.refresh(); if (here.connected) model.again() }) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                if (!here.connected) {
                    val words = RequestsWords[if (here.offline) "offline" else "unavailable"]
                    item(key = "availability") { Said(words, onRetry = if (here.offline) null else router::refresh) }
                }
                run {
                    item(key = "batch-action") { BatchActionBlock(enabled = preferences != null && here.connected) { batchEntry = true } }
                    if (here.connected && waiting != null && org.medianexus.music.requests.showEmptyRequestsNotice(
                        waiting.empty, waiting.failed, waiting.pending.isEmpty(), waiting.arrived.isEmpty(), queue,
                        ownLines = unlisted.isNotEmpty() || !ownBatch?.rows.isNullOrEmpty() || !ownBatch?.ended.isNullOrEmpty(),
                    )) {
                        // A failed download check belongs above even a long list of known receipts.
                        item(key = "empty", contentType = "said") { Said(waiting.empty, onRetry = if (waiting.failed) model::again else null) }
                    }
                    if (here.connected && (unlisted.isNotEmpty() || queue.inProgress.isNotEmpty() || queue.failed.isNotEmpty() || queue.error != null)) {
                        val pageError = state.why ?: waiting?.empty?.takeIf { it.isNotEmpty() }
                        item(key = "queue-sections") {
                            val asking = stringResource(R.string.requests_asking)
                            val sendingRows = unlisted.map { album ->
                                QueueRow(0, album.title, if (album.artist.isBlank()) asking else "${album.artist} · $asking")
                            }
                            RequestsQueueBlocks(queue.copy(inProgress = sendingRows + queue.inProgress), pageError = pageError)
                        }
                    }
                    item(key = "batch-notice/${ownBatch?.job}") { BatchNotices(here.connected, batchWords, ownBatch) }
                    if (ownBatch != null) batchSongs(ownBatch, expanded)
                    for (list in ownBatch?.ended.orEmpty()) {
                        item(key = "ended/${list.job}") { Warning(list.notice) }
                        batchSongs(list, expanded)
                    }
                }
                // What heads the page: why there is no list (or asking again failed), and the
                // warnings, which hold whether or not a list has been read (with no key, an
                // artist's setting may still need putting back on Lidarr).
                if (here.connected) for (head in heads(hasList = waiting != null, why = state.why)) when (head) {
                    is Head.Why -> item(key = "why", contentType = "said") { Said(head.words, onRetry = model::again) }
                    is Head.Failed -> item(key = "again-failed", contentType = "failed") { org.medianexus.music.ui.parts.FailedStrip(head.words, model::again) }
                    Head.Loading -> item(key = "loading", contentType = "loading") { SkeletonRows() }
                }
                if (waiting != null && here.connected) {
                    if (waiting.arrived.isNotEmpty()) {
                        item(key = "arrived-title", contentType = "title") { SectionTitle(stringResource(R.string.arrived)) }
                        val keys = arrivedKeys(waiting.arrived.map { it.first })
                        itemsIndexed(waiting.arrived, key = { at, _ -> keys[at] }, contentType = { _, _ -> "arrived" }) { _, (asked, about) ->
                            ArrivedRow(asked, about, onOpen = { if (asked.libraryAlbum.isNotEmpty()) ui.open(Route.Album(asked.libraryAlbum, asked.title, asked.artist, asked.cover)) })
                        }
                    }
                    val shownUnder = state.connection
                    val pending = waiting.pending.filter { (album, _) ->
                        val removal = UnderWay.offList(album, shownUnder)
                        removal !in going && removal !in taken
                    }
                    if (waiting.heading.isNotEmpty() && pending.isNotEmpty()) {
                        item(key = "pending-title", contentType = "title") { SectionTitle(waiting.heading) }
                        items(pending, key = { (album, _) -> if (album.id == 0L) "asked/${album.album}" else "pending/${album.id}" }, contentType = { "pending" }) { (album, line) ->
                            if (waiting.canRemove(album)) {
                                SwipeAway(swipeKey(album, shownUnder), onGone = { takeOff(album, shownUnder) }, Modifier.animateItem(fadeOutSpec = null)) {
                                    PendingRow(album, line, onMenu = {
                                        ui.sheet = Sheet.Drawn { choose ->
                                            MenuEntry(stringResource(R.string.take_off_the_list)) { choose { takeOff(album, shownUnder) } }
                                        }
                                    }, onTakeOff = { takeOff(album, shownUnder) })
                                }
                            } else {
                                PendingRow(album, line)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** What heads the Requests page, in order, before its lists. */
internal sealed interface Head {
    /** No list, and why: with Try again. */
    data class Why(val words: String) : Head
    /** A list, and asking again failed. */
    data class Failed(val words: String) : Head
    /** No list yet, and nothing wrong. */
    data object Loading : Head
}

internal fun heads(hasList: Boolean, why: String?): List<Head> = buildList {
    if (why != null) add(if (hasList) Head.Failed(why) else Head.Why(why))
    if (!hasList && why == null) add(Head.Loading)
}

/** A warning at the head of the page, in the warm colour. */
@Composable
private fun Warning(words: String) {
    BasicText(
        words,
        Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 8.dp),
        style = Theme.type.rowDetail.copy(color = Theme.colors.warm),
    )
}

/**
 * The Arrived rows' keys, one for each, in their order: the note's own identity (Lidarr's id
 * for the album and when it was asked for), not what it turned out to be. Two notes met by one
 * album (the same artist and title under two ids, or one album asked for again after it came)
 * are two rows, and two keys; a note alike in everything to one above it is numbered. Built
 * by [keyOf], the fields and the count apart, so no two keys are ever the same.
 */
internal fun arrivedKeys(arrived: List<org.medianexus.music.core.Asked>): List<String> {
    val seen = HashMap<String, Int>()
    return arrived.map {
        val own = keyOf("arrived", it.album, it.at, it.title, it.artist)
        val before = seen.getOrDefault(own, 0)
        seen[own] = before + 1
        // The count is a part of its own, after the note's: never words another note could have.
        keyOf(own, before)
    }
}

/**
 * The key a pending row's swipe is bound to: the row itself and the connection its list was
 * found under, as its menu is. After a refresh under a new connection, or Lidarr's number
 * standing for another album, the swipe is a new one, and hands over the new row.
 */
internal fun swipeKey(album: Pending, under: Long): String = keyOf("pending", under, album.id, album.title, album.artist, album.album)

/**
 * Text that stands for these parts and nothing else: each is written with its length in front
 * of it, so no part's words can be read as part of another, and two keys are equal only if
 * every part is.
 */
internal fun keyOf(vararg parts: Any?): String = buildString {
    for (part in parts) {
        val text = part.toString()
        append(text.length).append(':').append(text)
    }
}

/** How often the page asks again while it is on screen (Windows: every half minute). */
private const val REFRESH_MILLIS = 30_000L

/**
 * An album that has arrived, as a row like those on their way: the library's own cover (the
 * music server's), its title, and the library's line under it whole, over two lines if it
 * needs them ("The Quiet Harbour • for “Low Water”": never cut before the song's name).
 * Opens the library's own album.
 */
@Composable
private fun ArrivedRow(asked: org.medianexus.music.core.Asked, line: String, onOpen: () -> Unit) {
    val colors = Theme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = Theme.dimens.rowHeight)
            .clickable(enabled = asked.libraryAlbum.isNotEmpty(), role = androidx.compose.ui.semantics.Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) {}
            .padding(start = Theme.dimens.pagePad, end = Theme.dimens.pagePad, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        org.medianexus.music.ui.parts.Cover(asked.cover, Modifier.size(Theme.dimens.rowCover), org.medianexus.music.ui.parts.CoverShape.ROW, R.drawable.ic_disc_3)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(asked.title, style = Theme.type.rowTitle.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (line.isNotEmpty()) BasicText(line, style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** An album on its way: its title, the library's line under it, and its "…". */
@Composable
private fun PendingRow(album: Pending, line: String, onMenu: (() -> Unit)? = null, onTakeOff: (() -> Unit)? = null) {
    val colors = Theme.colors
    val takeOff = stringResource(R.string.take_off_the_list)
    Row(
        Modifier
            .fillMaxWidth()
            .height(Theme.dimens.rowHeight)
            .background(colors.base)
            .semantics(mergeDescendants = true) {
                if (onTakeOff != null) customActions = listOf(CustomAccessibilityAction(takeOff) { onTakeOff(); true })
            }
            .padding(start = Theme.dimens.pagePad, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(album.title, style = Theme.type.rowTitle.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (line.isNotEmpty()) BasicText(line, style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onMenu != null) IconButton(R.drawable.ic_ellipsis, stringResource(R.string.more_options_for, album.title), onMenu, iconSize = 20.dp)
    }
}

/** One entry of a sheet drawn here: an icon and its words, as the menus' entries are. */
@Composable
private fun MenuEntry(text: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .padding(horizontal = Theme.dimens.pagePad),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        org.medianexus.music.ui.parts.Icon(R.drawable.ic_x, size = 20.dp, tint = Theme.colors.muted)
        BasicText(text, style = Theme.type.body.copy(color = Theme.colors.text, fontSize = Theme.type.rowTitle.fontSize))
    }
}

/**
 * A Requests page with no decision yet (P39, review M2): Requests itself, or an outside artist or
 * album, opened before, kept through the process being stopped and restored with the server
 * out. While the session is not verified (and not Offline) it says what core's re-check says:
 * "checking" exactly while `app_session.checking` is true, "can't be reached" once it is false
 * (the long phase's gaps), and it fills in by itself when the session verifies.
 */
@Composable
internal fun RequestsNotHere(title: String) {
    val ui = LocalUi.current
    val router = ui.graph.requestsRouter
    val access by router.access.collectAsStateWithLifecycle()
    val session = ui.graph.nexus?.appSession?.collectAsStateWithLifecycle()?.value
    RequestsNotHereView(title, requestsWaitingWords(access.disabled, access.observation != null, session), ui.navigator::backPressed, router::refresh)
}

@Composable
internal fun RequestsNotHereView(title: String, words: String, onBack: () -> Unit, onRetry: (() -> Unit)?) {
    Column(Modifier.fillMaxSize()) {
        TitleBar(title, onBack = onBack)
        Said(words, onRetry = onRetry)
    }
}

/** The words of a Requests page with no decision: Requests switched off says so; an unverified
 *  session follows core's `checking`; otherwise as before (a decision observed and lost is
 *  "can't be reached", none yet is "checking"). */
internal fun requestsWaitingWords(disabled: Boolean, observed: Boolean, session: org.medianexus.music.nexus.AppSession?): String = when {
    disabled -> RequestsWords["disabled"]
    session != null && !session.verified && !session.offline -> RequestsWords[if (session.checking) "checking" else "unavailable"]
    observed -> RequestsWords["unavailable"]
    else -> RequestsWords["checking"]
}

@Composable
internal fun BatchActionBlock(enabled: Boolean, onOpen: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 6.dp)) {
        TextButton(stringResource(R.string.nexus_batch_open), onClick = onOpen, enabled = enabled, maxLines = 2)
    }
}

@Composable
internal fun RequestsQueueBlocks(queue: org.medianexus.music.requests.QueueView, pageError: String?) {
    val error = queue.error?.takeIf { it.isNotEmpty() && it != pageError }
    if (error == null && queue.inProgress.isEmpty() && queue.failed.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        if (error != null) BasicText(error, Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 6.dp), style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
        if (queue.inProgress.isNotEmpty()) {
            QueueSectionHeading(stringResource(R.string.requests_in_progress))
            for (row in queue.inProgress) QueueRowItem(row)
        }
        if (queue.failed.isNotEmpty()) {
            QueueSectionHeading(stringResource(R.string.requests_didnt_go_through), topPad = if (queue.inProgress.isNotEmpty()) 12.dp else 4.dp)
            for (row in queue.failed) QueueRowItem(row)
        }
    }
}

@Composable
private fun QueueSectionHeading(text: String, topPad: androidx.compose.ui.unit.Dp = 8.dp) {
    BasicText(text, Modifier.fillMaxWidth().padding(start = Theme.dimens.pagePad, end = Theme.dimens.pagePad, top = topPad, bottom = 4.dp).semantics { heading() }, style = Theme.type.section.copy(color = Theme.colors.text))
}

@Composable
private fun QueueRowItem(row: org.medianexus.music.requests.QueueRow) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 6.dp).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(row.title, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
        BasicText(row.detail, style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
    }
}

@Composable internal fun rememberBatchWords(key: Any, own: org.medianexus.music.requests.ServerBatch.View?) =
    remember(key) { mutableStateOf<Pair<String, Pair<Any?, String?>>?>(null) }.also { s ->
        val at = own?.job to own?.notice
        LaunchedEffect(at) { if (s.value?.second != at) s.value = null }
    }
internal fun batchNotice(connected: Boolean, words: Pair<String, Pair<Any?, String?>>?, own: org.medianexus.music.requests.ServerBatch.View?) =
    if (connected) words?.takeIf { it.second == (own?.job to own?.notice) }?.first ?: own?.notice else null

/** What heads the block. A list that ended keeps what it ended with beside words said since (a wrong paste, P100). */
@Composable internal fun BatchNotices(connected: Boolean, words: Pair<String, Pair<Any?, String?>>?, own: org.medianexus.music.requests.ServerBatch.View?) = Column {
    val said = batchNotice(connected, words, own)
    if (!said.isNullOrEmpty()) Warning(said)
    if (connected && own?.job != null && !own.working && own.notice != said) Warning(own.notice)
}

/** Keep the notice in its own list item. Only that item's visibility marks a result seen. */
private fun LazyListScope.batchSongs(batch: ServerBatch.View, expanded: MutableMap<JsonPrimitive, Boolean>) {
    val rows = batch.rows
    val job = batch.job
    if (job != null && batch.finished && rows.size > 30) {
        val open = expanded[job] == true
        item(key = "summary/${batch.job}") {
            // Stored rows keep the artist and outcome together. An artist may contain a middle dot.
            val counts = remember(rows) {
                rows.groupingBy { it.detail.substringAfterLast(" · ") }.eachCount()
                    .entries.joinToString(" · ") { (outcome, count) -> "$outcome ($count)" }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(counts, style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
                val songs = stringResource(R.string.songs_named, rows.size)
                TextButton(
                    if (open) stringResource(R.string.nexus_batch_hide) else stringResource(R.string.nexus_batch_show, rows.size),
                    onClick = { expanded[job] = !open },
                    modifier = if (open) Modifier.semantics { stateDescription = songs } else Modifier,
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
        if (!open) return
    }
    itemsIndexed(rows, key = { index, _ -> "batch/$job/$index" }) { _, line -> BatchLine(line) }
}

/** One song of a batch asked for here, with how it stands. */
@Composable
private fun BatchLine(line: org.medianexus.music.requests.ServerBatch.Row) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 6.dp)) {
        BasicText(line.title, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
        BasicText(line.detail, style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
    }
}
