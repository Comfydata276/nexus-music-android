package org.medianexus.music.ui.parts

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.medianexus.music.R
import org.medianexus.music.ui.theme.Theme

/**
 * A shelf: its name, and its cards in one row that scrolls sideways (Home's "Recently
 * added", an album's "More by…"). `cardWidth` is each card's width; the next one peeks in at
 * the edge, which says there's more.
 */
@Composable
fun Shelf(
    title: String,
    cards: List<CardData>,
    onOpen: (CardData) -> Unit,
    modifier: Modifier = Modifier,
    cardWidth: Dp = 148.dp,
    onShowAll: (() -> Unit)? = null,
    onPlay: ((CardData) -> Unit)? = null,
    /** The button on a card asks for it (an album that isn't in the library): a plus, said
     *  as `playLabel` says, and only on the cards `playable` allows. */
    adds: Boolean = false,
    playLabel: ((CardData) -> String)? = null,
    state: LazyListState = rememberLazyListState(),
    playable: (CardData) -> Boolean = { true },
    key: ((index: Int, card: CardData) -> Any)? = null,
) {
    val interactive = LocalContentInteractive.current.value
    if (!interactive && state.isScrollInProgress) LaunchedEffect(state) {
        state.stopScroll(MutatePriority.PreventUserInput)
    }
    Column(modifier.fillMaxWidth()) {
        SectionTitle(title, onShowAll = onShowAll)
        LazyRow(
            state = state,
            userScrollEnabled = interactive,
            contentPadding = PaddingValues(horizontal = Theme.dimens.pagePad),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(
                cards,
                key = { index, card -> key?.invoke(index, card) ?: if (card.id.isNotEmpty()) "${card.kind}/${card.id}" else "${card.kind}/#$index" },
                contentType = { _, card -> card.kind },
            ) { _, card ->
                MediaCard(
                    card,
                    onClick = if (card.id.isNotEmpty()) ({ onOpen(card) }) else null,
                    modifier = Modifier.width(cardWidth),
                    onPlay = onPlay?.takeIf { card.id.isNotEmpty() && playable(card) }?.let { play -> { play(card) } },
                    adds = adds,
                    playLabel = playLabel?.invoke(card),
                )
            }
        }
    }
}

/**
 * A page that can be pulled down to ask the server again. While it shows something, a check
 * that failed is a line across the top with "Try again", never in place of what's shown.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Refreshable(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val state = rememberPullToRefreshState()
    // A pull is the person waiting for the server (core C32/C34; P39).
    val ui = org.medianexus.music.ui.shell.LocalUi.current
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = { ui.waitingForServer(); onRefresh() },
        modifier = modifier.fillMaxSize(),
        state = state,
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = state,
                isRefreshing = refreshing,
                modifier = Modifier.align(Alignment.TopCenter),
                containerColor = Theme.colors.overlay,
                color = Theme.colors.accentBright,
            )
        },
        content = content,
    )
}

/** P93: "wrong username or password" while core re-checks the set-aside login by itself: said so.
 *  P95: its Try again asks core for its check now, under core's own limit (C80). */
object SetAsidePage {
    private val WRONG = org.medianexus.music.net.ApiError.Server(40L, "").message
    private val NEVER = kotlinx.coroutines.flow.MutableStateFlow(false)
    fun checkingByItself(message: String, setAside: Boolean): Boolean = setAside && message == WRONG

    @Composable
    fun now(message: String): Boolean = message == WRONG && checkingByItself(message, (org.medianexus.music.ui.shell.LocalUi.current.graph.accounts.state
        .collectAsStateWithLifecycle().value?.api?.login?.setAside ?: NEVER).collectAsStateWithLifecycle().value)

    /** P98b: that refusal is over and the page's own reload is on its way: nothing is said meanwhile. If it
     *  still stands after half a minute (a page the reload missed) it is said again, with its Try again. */
    @Composable
    fun justAccepted(message: String, aside: Boolean, patience: Long = 30_000): Boolean = message == WRONG && !aside &&
        androidx.compose.runtime.produceState(true, message) { kotlinx.coroutines.delay(patience); value = false }.value

    /** P95: Try again. Refused: core's check now, never the page's retry (it sends nothing); nothing
     *  while that check is out. Otherwise the page's retry, as ever. */
    fun tryAgain(aside: Boolean, checking: Boolean, retry: () -> Unit, checkNow: () -> Unit) { if (!aside) retry() else if (!checking) checkNow() }
    @Composable
    fun checking(): Boolean = (org.medianexus.music.ui.shell.LocalUi.current.graph.nexus?.checkPressed ?: NEVER).collectAsStateWithLifecycle().value
    /** P93b: a page that said so, and is not a feed (those follow `Graph.reconnects`), asks again once when accepted. */
    @Composable
    fun AgainWhenAccepted(message: String?, again: () -> Unit, aside: Boolean = now(WRONG.orEmpty())) {
        val was = androidx.compose.runtime.remember { booleanArrayOf(aside) }
        LaunchedEffect(aside) { if (was[0] && !aside && message == WRONG) again(); was[0] = aside }
    }
}

/** The line that says a check with the server failed, over a page that still shows what it
 *  had. */
@Composable
fun FailedStrip(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Theme.colors
    val aside = SetAsidePage.now(message)
    if (SetAsidePage.justAccepted(message, aside)) return
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = Theme.dimens.gap, vertical = 4.dp)
            .background(colors.overlay, RoundedCornerShape(Theme.dimens.radius))
            .padding(start = 14.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(R.drawable.ic_wifi_off, size = 18.dp, tint = colors.warm)
        BasicText(
            if (aside) stringResource(R.string.music_checking_by_itself) else message,
            Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 10.dp),
            style = Theme.type.rowDetail.copy(color = colors.text),
            maxLines = if (aside) 8 else 3,
            overflow = TextOverflow.Ellipsis,
        )
        val checking = aside && SetAsidePage.checking()
        val graph = org.medianexus.music.ui.shell.LocalUi.current.graph
        LinkText(stringResource(if (checking) R.string.music_checking_now else R.string.try_again),
            { SetAsidePage.tryAgain(aside, checking, onRetry, graph::checkMusicNow) }, color = colors.text)
    }
}
