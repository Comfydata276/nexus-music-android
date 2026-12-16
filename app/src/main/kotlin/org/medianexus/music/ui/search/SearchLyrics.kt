package org.medianexus.music.ui.search

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.ui.lists.Selection
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route

/** Only the ordinary page uses this capability. No discovery call or Requests dependency. */
@Composable
internal fun rememberLyricSearch(whole: LibrarySnapshot?): LyricSearch? {
    val ui = LocalUi.current
    val graph = ui.graph
    val account = ui.account ?: return null
    val nexus = graph.nexus ?: return null
    val accountState = nexus.appSession.collectAsStateWithLifecycle()
    val session by remember(accountState) { derivedStateOf { accountState.value?.copy(checking = false) } }
    val scope = session?.takeIf { it.lyricsSearch && it.verified && !it.offline }?.scope ?: return null
    if (whole == null || account.copy.ready !== whole || scope.person != account.account.nexusPerson) return null
    val resumed by graph.resumed.collectAsState()
    if (!resumed || ui.nowPlaying || ui.navigator.visible.lastOrNull()?.route != Route.Search) return null
    return remember(account, nexus, scope, whole) {
        LyricSearch(whole, scope, current = {
            graph.accounts.state.value === account && graph.nexus === nexus && graph.resumed.value &&
                !graph.watch.offline && account.copy.ready === whole && nexus.featureOnline(scope) &&
                nexus.appSession.value?.lyricsSearch == true
        }) { request, allowed -> nexus.postFeature(scope, request, allowed) }
    }
}

/** Observe the entire results area without consuming input, including nested shelves. */
internal class SearchGestures {
    var selection by mutableStateOf<Selection?>(null)
    private var pressed by mutableStateOf(false)
    private val scrolls = mutableStateListOf<LazyListState>()

    // An interrupted fling can lose its post-fling callback. Each list or shelf
    // contributes its own live state only while it is part of this answer.
    @Composable
    fun track(state: LazyListState) {
        DisposableEffect(this, state) {
            scrolls.add(state)
            onDispose { scrolls.remove(state) }
        }
    }

    fun observe(modifier: Modifier) = modifier.pointerInput(this) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            pressed = true
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
            } finally {
                pressed = false
            }
        }
    }

    fun idle() = !pressed && selection?.active != true && scrolls.none { it.isScrollInProgress }
}

/** Changing chips or refreshing likes must never repeat the POST. A fresh snapshot,
 *  session, foreground visit or submission (even A → B → A) owns a separate effect. */
@Composable
internal fun rememberLyricRows(
    source: LyricSearch,
    answer: Results,
    model: SearchModel,
    box: TextFieldState,
    list: LazyListState,
    gestures: SearchGestures,
): LyricRows? {
    val ui = LocalUi.current
    val submission = answer.submissionKey
    val ordinary = answer.found.songs
    var hits by remember(source, submission) { mutableStateOf<LyricHits?>(null) }
    LaunchedEffect(source, submission) {
        val quiet = (SearchModel.WAIT_MILLIS - (System.nanoTime() - model.typedAt) / 1_000_000L).coerceIn(0, SearchModel.WAIT_MILLIS)
        val heard = optional {
            source.lookup(answer.query, quiet) { model.submissionKey == submission }
        } ?: return@LaunchedEffect
        // A frozen main thread can resume long after a timely HTTP reply. Once
        // admitted here the answer may wait for a gesture without a second timer.
        if (heard.inTime() && source.current() && model.submissionKey == submission &&
            box.text.toString().trim() == answer.query) hits = heard
    }
    val found = hits ?: return null
    // A like can reorder titles. Keep this answer drawn until its new order can replace it.
    var rows by remember(found) { mutableStateOf<LyricRows?>(null) }
    LaunchedEffect(found, ordinary, gestures) {
        val merged = optional { found.rows(ordinary) } ?: return@LaunchedEffect
        fun idle() = gestures.idle() && ui.menu == null && ui.sheet == null
        do {
            snapshotFlow { idle() }.first { it }
            if (!source.current() || model.submissionKey != submission ||
                model.state.value.resultsFor(box.text.toString())?.found?.songs != ordinary) return@LaunchedEffect
            // A press may have begun between the idle emission and resuming on Main.
        } while (!idle())
        // At the very top an artist/album shelf that was first must let new songs
        // appear above it. Elsewhere the existing LazyColumn keys anchor the scroll.
        if (list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0) list.requestScrollToItem(0)
        rows = merged
    }
    return rows
}

private suspend fun <T> optional(work: suspend () -> T): T? = try {
    withContext(Dispatchers.Default) { work() }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    // The ordinary results stand alone. Never quote a query, snippet or reply in diagnostics.
    null
}
