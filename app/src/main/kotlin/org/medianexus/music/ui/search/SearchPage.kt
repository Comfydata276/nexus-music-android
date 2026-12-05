package org.medianexus.music.ui.search

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.medianexus.music.R
import org.medianexus.music.ui.menu.startRadio
import org.medianexus.music.library.SearchLimits
import org.medianexus.music.net.Found
import org.medianexus.music.net.Song
import org.medianexus.music.ui.lists.CardGrid
import org.medianexus.music.ui.parts.CardData
import org.medianexus.music.ui.parts.CardKind
import org.medianexus.music.ui.parts.ChipRow
import org.medianexus.music.ui.parts.FailedStrip
import org.medianexus.music.ui.parts.Field
import org.medianexus.music.ui.parts.LocalCardMenu
import org.medianexus.music.ui.parts.LocalContentInteractive
import org.medianexus.music.ui.parts.PageState
import org.medianexus.music.ui.parts.PageStatus
import org.medianexus.music.ui.parts.SectionTitle
import org.medianexus.music.ui.parts.Shelf
import org.medianexus.music.ui.parts.SkeletonRows
import org.medianexus.music.ui.parts.TrackRow
import org.medianexus.music.ui.parts.TrackRowData
import org.medianexus.music.ui.parts.albumCount
import org.medianexus.music.ui.parts.card
import org.medianexus.music.ui.parts.clock
import org.medianexus.music.ui.parts.songCount
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.SongMenu
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.shell.likedSongs
import org.medianexus.music.ui.shell.open
import org.medianexus.music.ui.shell.rememberPageFeed
import org.medianexus.music.ui.theme.Theme
import org.medianexus.music.ui.downloads.DownloadMarks
import org.medianexus.music.ui.downloads.RowMark
import org.medianexus.music.ui.downloads.rememberDownloadMarks
import org.medianexus.music.ui.downloads.rowMark
import org.medianexus.music.ui.requests.Asker
import org.medianexus.music.ui.requests.notInYourLibrary

/**
 * Search, its own tab on the phone: results as the words are typed, in the Windows
 * sections, narrowed by its chips. With nothing typed, the genres to browse by, as on
 * Windows. (Windows keeps no list of past searches, so neither does this.) Offline it
 * searches only the songs on the phone (`LocalSearch`, as the car does), and says so.
 */
@Composable
fun SearchPage() = SearchPage(null, rememberTextFieldState(), null, playSong = Ui::startRadio)

@Composable
internal fun SearchPage(
    search: SearchModel?,
    box: TextFieldState,
    outsideAnswer: StateFlow<org.medianexus.music.ui.requests.OutsideSearch.State>?,
    downloadMarks: DownloadMarks? = null,
    playSong: (Ui, Song) -> Unit,
) {
    val ui = LocalUi.current
    val res = LocalResources.current
    val account = ui.account
    val graph = ui.graph
    val model = search ?: remember(account) {
        SearchModel(null, search = { query ->
            if (graph.watch.offline && account != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    // Stopped part-way when more typing replaces it, as online.
                    val job = coroutineContext[kotlinx.coroutines.Job]
                    org.medianexus.music.library.LocalSearch.find(query, account.availability.playable(), LIMITS, { account.likes.isLiked(it) }) { job?.isActive == false }
                }
            } else {
                account?.library?.search?.find(query, LIMITS) ?: Found()
            }
        }, instant = { graph.watch.offline || account?.library?.search?.instant == true }, observe = { query ->
            account?.let { graph.recording.search(query, it.account.nexusPerson) }?.let { observation ->
                { count -> graph.recording.found(observation, count) }
            }
        })
    }
    val marks = downloadMarks ?: rememberDownloadMarks()
    val offline by remember(marks) { androidx.compose.runtime.derivedStateOf { marks.offline } }
    // Offline, or back: the words in the box are looked for again, in the other place. And
    // when the phone's whole copy of the library arrives (or a newer one), or what is liked
    // changes: a search answered "nothing" by the server, or ranked before a like, is asked
    // again of what can now answer it.
    val whole by remember(account) {
        account?.copy?.state?.map { it?.takeIf { copy -> copy.complete } }?.distinctUntilChanged() ?: kotlinx.coroutines.flow.flowOf(null)
    }.collectAsStateWithLifecycle(null)
    val likedNow = likedSongs()
    LaunchedEffect(model, offline, whole, likedNow) { model.libraryChanged() }
    // It searches only while the app is in front, as the pages' feeds fetch.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model, lifecycle) { lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) { model.run() } }
    LaunchedEffect(model) { snapshotFlow { box.text.toString() }.collect { model.type(it) } }
    val state by model.state.collectAsStateWithLifecycle()
    var kind by rememberSaveable { mutableIntStateOf(0) }
    // Offline: the playlists on the phone (every one downloaded whole, kept list or no; and
    // none that has nothing to play), as Library lists them.
    val listed = rememberPageFeed("playlists") { it.playlists() }.value
    val playlists = org.medianexus.music.ui.downloads.playlistsOffline(listed) ?: listed.orEmpty()
    val keyboard = LocalSoftwareKeyboardController.current
    val kinds = listOf(R.string.search_all, R.string.songs, R.string.artists, R.string.albums, R.string.playlists).map { stringResource(it) }

    val maxWidthOfPage = with(androidx.compose.ui.platform.LocalDensity.current) { androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.toDp() }
    // "Not in your library" (requests): a look of its own beyond the library, for the words in
    // the box, which the library's own results never wait for.
    val here = org.medianexus.music.ui.requests.requestsHere()
    val outside = org.medianexus.music.ui.requests.rememberOutsideSearch(here, box.text.toString())
    val look by (outsideAnswer ?: outside?.state ?: NO_LOOK).collectAsStateWithLifecycle()
    val asker = here?.let { org.medianexus.music.ui.requests.rememberAsker(it) }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(start = Theme.dimens.pagePad, end = Theme.dimens.pagePad, top = 8.dp, bottom = 4.dp)) {
            Field(
                box,
                stringResource(R.string.search_hint),
                Modifier.fillMaxWidth(),
                placeholder = stringResource(R.string.search_hint),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Search),
                // (The search key: the person waiting, the outside part asking the server. P39.)
                onKeyboardAction = { ui.waitingForServer(); keyboard?.hide() },
            )
        }
        if (offline) {
            // Tapped, the same as the title bars' pill: what offline means, and the way out.
            androidx.compose.foundation.layout.Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = Theme.dimens.touch)
                    .clickable(role = androidx.compose.ui.semantics.Role.Button) { ui.sheet = org.medianexus.music.ui.shell.Sheet.Offline }
                    .padding(horizontal = Theme.dimens.pagePad),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
            ) {
                org.medianexus.music.ui.parts.Icon(R.drawable.ic_wifi_off, size = 16.dp, tint = Theme.colors.warm)
                androidx.compose.foundation.text.BasicText(stringResource(R.string.searching_phone), style = Theme.type.rowDetail.copy(color = Theme.colors.warm))
            }
        }
        if (state.query.isEmpty() && box.text.isBlank()) {
            Genres()
            return@Column
        }
        ChipRow(kinds, selected = kind, onChoose = { kind = it })
        // Only the answer for the words actually in the box can take an action. The
        // model can hear the edit a frame after the field has already drawn it.
        val typed = box.text.toString()
        val results = state.resultsFor(typed)
        // A debug build says how soon after a keystroke its results were on the screen (the
        // frame after they were composed); never the words.
        if (org.medianexus.music.BuildConfig.DEBUG && results != null) {
            LaunchedEffect(results) {
                androidx.compose.runtime.withFrameNanos { }
                android.util.Log.d("NexusSearch", "results for ${results.query.length} characters drawn ${(System.nanoTime() - model.typedAt) / 100_000 / 10.0} ms after the keystroke (${results.found.songs.size} songs, ${if (account?.library?.search?.instant == true) "the phone's copy" else "the server"})")
            }
        }
        // Offline, the playlists are those downloaded whole.
        val downloadedLists = remember(marks) { derivedStateOf { marks.now.collections.mapTo(HashSet()) { it.key } } }
        val settings = graph.settings.state.collectAsStateWithLifecycle()
        // Several of the songs found chosen together (a long press starts it): for the words
        // that found them, by their place among the songs found.
        val selection = org.medianexus.music.ui.lists.rememberSelection(results)
        val chip = SearchKind.entries[kind]
        val projection = results?.let { answer ->
            val shownPlaylists = if (offline) {
                val kept = downloadedLists.value
                remember(playlists, kept) { playlists.filter { "playlist:${it.id}" in kept } }
            } else playlists
            val pinned = settings.value.pinnedPlaylists
            val view = remember(answer, shownPlaylists, chip, pinned) {
                SearchView.of(answer.query, answer.found, shownPlaylists, chip, pinned)
            }
            val beyond = look.takeIf { (outside != null || outsideAnswer != null) && it.query == answer.query && it.shownUnder(chip) }
            val beyondAsker = asker.takeIf { beyond != null }
            val emptyMessage = if (view.isEmpty && beyond == null) {
                when {
                    offline -> res.getString(R.string.search_nothing_phone, answer.query)
                    kind == 0 -> res.getString(R.string.search_nothing, answer.query)
                    else -> res.getString(R.string.search_nothing_of_kind, kinds[kind].lowercase(), answer.query)
                }
            } else null
            remember(answer, view, chip, beyond, beyondAsker, emptyMessage) {
                SearchProjection(answer, view, chip, beyond, beyondAsker, emptyMessage)
            }
        }
        // A chip, playlist or outside reply can change while we wait. Keep the last
        // rendered projection intact until there is an answer for the new words.
        var retained by remember(model) { mutableStateOf<SearchProjection?>(null) }
        if (projection != null) SideEffect { retained = projection }
        val display = SearchDisplay(projection, if (projection == null) retained else null)
        val drawn = display.drawn
        val view = drawn?.view
        val interactive = rememberUpdatedState(display.interactive)
        val drawnAnswer = rememberUpdatedState(results)
        val drawnView = rememberUpdatedState(view)
        val currentSelection = rememberUpdatedState(selection)
        val outsideLookup = rememberUpdatedState(outside)
        val liked = rememberUpdatedState(likedNow)
        val canChoose = remember(model, box) { { model.state.value.accepts(drawnAnswer.value, box.text) } }
        if (results != null && selection.active) {
            org.medianexus.music.ui.lists.SelectionBar(
                selection, songs = {
                    if (canChoose()) selection.places.sorted().mapNotNull { results.found.songs.getOrNull(it) } else emptyList()
                }, top = false,
            )
        }
        val canChooseSong = remember(canChoose) {
            { index: Int, song: Song -> canChoose() && drawnView.value?.songs?.getOrNull(index) == song }
        }
        val canChooseCard = remember(canChoose) {
            { card: CardData -> canChoose() && drawnView.value?.contains(card) == true }
        }
        val openCard: (CardData) -> Unit = { card ->
            if (canChooseCard(card)) ui.open(card)
        }
        val cardMenu = if (display.interactive) LocalCardMenu.current else null
        val openCardMenu = remember(cardMenu, canChooseCard) {
            cardMenu?.let { menu -> { card: CardData -> if (canChooseCard(card)) menu(card) } }
        }
        val error = state.error?.takeIf { state.query == typed.trim() && !(offline && it is org.medianexus.music.net.ApiError.Network) }
        val beyond = drawn?.beyond
        // Typing can change the playlist shelf without changing the visible songs or albums.
        val songs = remember(view?.songs) { view?.songs.orEmpty() }
        val artistsFound = remember(view?.artists) { view?.artists.orEmpty() }
        val albums = remember(view?.albums) { view?.albums.orEmpty() }
        when {
            results == null && error != null -> PageStatus(PageState.Error(error.message.orEmpty()), onRetry = model::retry)
            drawn == null || view == null -> SkeletonRows()
            drawn.emptyMessage != null -> PageStatus(PageState.Empty(drawn.emptyMessage), Modifier.answerInput(display.interactive))
            else -> SearchResultsList(drawn.answer.query, interactive, openCardMenu) {
                val width = maxWidthOfPage
                val shelfKey = drawn.answer.shelfKey
                if (error != null) item(key = "failed") {
                    FailedStrip(error.message.orEmpty(), onRetry = { if (canChoose()) model.retry() })
                }
                val artists = @Composable {
                    if (artistsFound.isNotEmpty()) {
                        Shelf(
                            stringResource(R.string.artists),
                            remember(artistsFound) { artistsFound.map { CardData(CardKind.ARTIST, it.id, it.name, albumCount(res, it.albumCount), it.coverArt) } },
                            onOpen = openCard,
                            cardWidth = 128.dp,
                            state = rememberShelfScroll(shelfKey),
                        )
                    }
                }
                val chosen = drawn.kind
                val wide = chosen != SearchKind.ALL
                if (view.artistsFirst && artistsFound.isNotEmpty()) item(key = "artists-first", contentType = "shelf") { artists() }
                if (songs.isNotEmpty()) {
                    item(key = "songs-title", contentType = "title") {
                        SectionTitle(stringResource(R.string.songs), onShowAll = if (view.moreSongs) ({ if (canChoose()) kind = SearchKind.SONGS.ordinal }) else null)
                    }
                    itemsIndexed(songs, key = { index, song -> "song/$index/${song.id}" }, contentType = { _, _ -> "song" }) { index, song ->
                        // Keep the geometry of the drawn row without reading its live inputs.
                        val last = remember(song) { RetainedRowAppearance() }
                        val appearance = if (LocalContentInteractive.current.value) {
                            val selected by remember(index) { derivedStateOf { index in currentSelection.value.places } }
                            val selecting by remember { derivedStateOf { currentSelection.value.active } }
                            val current = RowAppearance(marks.rowMark(song), song.id in liked.value, selected, selecting)
                            SideEffect { last.value = current }
                            current
                        } else last.value
                        val stillCurrent = remember(index, song, canChooseSong) { { canChooseSong(index, song) } }
                        TrackRow(
                            remember(song) { TrackRowData(song.id, song.title, song.artistLabel + if (song.album.isNotEmpty()) " • ${song.album}" else "", song.coverArt, duration = clock(song.duration)) }
                                .copy(liked = appearance.liked, selected = appearance.selected),
                            onLongClick = { if (stillCurrent()) currentSelection.value.toggle(index) },
                            // As on Windows: a song chosen from search starts its radio (that song,
                            // then others like it), rather than playing the results.
                            onClick = {
                                if (stillCurrent()) {
                                    if (currentSelection.value.active) currentSelection.value.toggle(index) else playSong(ui, song)
                                }
                            },
                            // TrackRow retires the aim and gesture at the same gate while
                            // keeping the layout of the ordinary row in place.
                            queueSong = song.takeUnless { appearance.selecting },
                            onMore = { if (stillCurrent()) ui.menu = SongMenu(song) },
                            canQueue = { stillCurrent() && !currentSelection.value.active },
                            mark = appearance.mark,
                        )
                    }
                }
                val columns = org.medianexus.music.ui.lists.gridColumns(width)
                if (wide && artistsFound.isNotEmpty()) {
                    // In full, a line of cards at a time, so only the lines on screen draw.
                    gridLines("artists", artistsFound.map { CardData(CardKind.ARTIST, it.id, it.name, albumCount(res, it.albumCount), it.coverArt) }, columns, onOpen = openCard)
                } else if (!view.artistsFirst && artistsFound.isNotEmpty()) {
                    item(key = "artists", contentType = "shelf") { artists() }
                }
                if (albums.isNotEmpty()) {
                    if (wide) {
                        gridLines("albums", albums.map { it.card() }, columns, onOpen = openCard)
                    } else {
                        item(key = "albums", contentType = "shelf") {
                            Shelf(
                                stringResource(R.string.albums),
                                remember(albums) { albums.map { it.card() } },
                                onOpen = openCard,
                                state = rememberShelfScroll(shelfKey),
                            )
                        }
                    }
                }
                if (view.playlists.isNotEmpty()) {
                    val cards = view.playlists.map { CardData(CardKind.PLAYLIST, it.id, it.name, songCount(res, it.songCount), it.coverArt) }
                    if (wide) {
                        gridLines("playlists", cards, columns, onOpen = openCard)
                    } else {
                        item(key = "playlists", contentType = "shelf") {
                            Shelf(stringResource(R.string.playlists), cards, onOpen = openCard, state = rememberShelfScroll(shelfKey))
                        }
                    }
                }
                if (beyond != null) {
                    // (Nothing of the library's matched: said, as on Windows, above what is beyond it.)
                    if (view.isEmpty && chosen == SearchKind.ALL) item(key = "nothing-here", contentType = "empty") {
                        androidx.compose.foundation.text.BasicText(
                            res.getString(R.string.search_nothing, drawn.answer.query),
                            Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad, vertical = 12.dp),
                            style = Theme.type.body.copy(color = Theme.colors.muted),
                        )
                    }
                    notInYourLibrary(
                        beyond, chosen, columns, ruled = !view.isEmpty, asker = drawn.asker,
                        onShowAllSongs = { kind = SearchKind.SONGS.ordinal },
                        onTryAgain = { ui.waitingForServer(); outsideLookup.value?.again(tryAgain = true) },
                        current = { canChoose() && box.text.toString().trim() == beyond.query },
                        shelfState = { rememberShelfScroll(shelfKey) },
                    )
                }
            }
        }
    }
}

private data class RowAppearance(
    val mark: RowMark = RowMark.NONE,
    val liked: Boolean = false,
    val selected: Boolean = false,
    val selecting: Boolean = false,
)

private class RetainedRowAppearance(var value: RowAppearance = RowAppearance())

private data class SearchProjection(
    val answer: Results,
    val view: SearchView,
    val kind: SearchKind,
    val beyond: org.medianexus.music.ui.requests.OutsideSearch.State?,
    val asker: Asker?,
    val emptyMessage: String?,
)

private class SearchDisplay(current: SearchProjection?, previous: SearchProjection?) {
    val drawn = current ?: previous
    val interactive = current != null
}

/** A pending answer can draw in place with the input and accessibility of its rows suspended. */
@Composable
private fun SearchResultsList(
    query: String,
    interactive: State<Boolean>,
    cardMenu: ((CardData) -> Unit)?,
    content: LazyListScope.() -> Unit,
) {
    val canUse = interactive.value
    val list = rememberResultsScroll(query)
    if (!canUse && list.isScrollInProgress) LaunchedEffect(list) {
        list.stopScroll(MutatePriority.PreventUserInput)
    }
    CompositionLocalProvider(LocalContentInteractive provides interactive, LocalCardMenu provides cardMenu) {
        LazyColumn(
            Modifier.fillMaxSize().answerInput(canUse),
            state = list,
            userScrollEnabled = canUse,
            contentPadding = PaddingValues(bottom = 24.dp),
            content = content,
        )
    }
}

private fun Modifier.answerInput(interactive: Boolean): Modifier =
    if (interactive) this else focusProperties { canFocus = false }.clearAndSetSemantics { hideFromAccessibility() }

/** A shelf can keep its composition across answers, but cannot restore another answer's scroll. */
@Composable
private fun rememberShelfScroll(answer: String): LazyListState = key(answer) { rememberLazyListState() }

private class ResultsScroll(var query: String)

@Composable
private fun rememberResultsScroll(query: String): LazyListState {
    val list = rememberLazyListState()
    val shown = remember { ResultsScroll(query) }
    if (shown.query != query) SideEffect {
        shown.query = query
        if (list.firstVisibleItemIndex != 0 || list.firstVisibleItemScrollOffset != 0) list.requestScrollToItem(0)
    }
    return list
}

private fun SearchView.contains(card: CardData): Boolean = when (card.kind) {
    CardKind.ARTIST -> artists.any { it.id == card.id }
    CardKind.ALBUM -> albums.any { it.id == card.id }
    CardKind.PLAYLIST -> playlists.any { it.id == card.id }
    else -> false
}

/** Cards of one kind in full, a few to a line, each line an item of the results' list. */
private fun androidx.compose.foundation.lazy.LazyListScope.gridLines(kind: String, cards: List<CardData>, columns: Int, onOpen: (CardData) -> Unit) {
    item(key = "$kind-top", contentType = "gap") { Box(Modifier.padding(top = 8.dp)) }
    val lines = (cards.size + columns - 1) / columns
    items(lines, key = { "$kind/$it" }, contentType = { "cards" }) { line ->
        androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 4.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
            val end = minOf(cards.size, line * columns + columns)
            for (at in line * columns until end) {
                val card = cards[at]
                org.medianexus.music.ui.parts.MediaCard(card, onClick = { onOpen(card) }, modifier = Modifier.weight(1f))
            }
            repeat(columns - (end - line * columns)) { androidx.compose.foundation.layout.Spacer(Modifier.weight(1f)) }
        }
    }
}

/** With nothing typed: every genre, the ones with most albums first ("Browse by genre").
 *  Pulled down, it asks again; a failed check with genres on show is the strip every page
 *  has, above them. */
@Composable
private fun Genres() {
    val ui = LocalUi.current
    val res = LocalResources.current
    val feed = rememberPageFeed("genres") { it.genres() }
    // Offline, the genres of the songs on the phone.
    val phone = org.medianexus.music.ui.downloads.playableOffline()
    val genres = remember(feed.value, phone) {
        (if (phone != null) org.medianexus.music.library.OnThePhone.genres(phone) else feed.value)
            ?.sortedWith(compareByDescending<org.medianexus.music.net.Genre> { it.albumCount }.thenBy { it.name })
    }
    org.medianexus.music.ui.parts.Refreshable(feed.refreshing, feed::refresh) {
        val error = feed.page.error?.takeIf { phone == null }
        when {
            genres == null && error != null -> PageStatus(PageState.Error(error.message.orEmpty()), onRetry = feed::refresh)
            genres == null -> SkeletonRows()
            genres.isEmpty() -> PageStatus(PageState.Empty(stringResource(R.string.search_intro), icon = R.drawable.ic_search))
            else -> CardGrid(
                genres,
                card = { CardData(CardKind.GENRE, it.name, it.name, "${albumCount(res, it.albumCount)}, ${songCount(res, it.songCount)}") },
                key = { it.name },
                onOpen = { ui.open(it) },
                minWidth = 160.dp,
                failed = error?.message,
                onRetry = feed::refresh,
                header = {
                    androidx.compose.foundation.text.BasicText(
                        stringResource(R.string.browse_by_genre),
                        Modifier.padding(vertical = 12.dp),
                        style = Theme.type.section.copy(color = Theme.colors.text),
                    )
                },
            )
        }
    }
}

/** No look beyond the library (requests off, not connected, or offline mode on). */
private val NO_LOOK = kotlinx.coroutines.flow.MutableStateFlow(org.medianexus.music.ui.requests.OutsideSearch.State())

/** How much a search asks for, as Windows does (24 artists, 36 albums, 60 songs). */
private val LIMITS = SearchLimits(artists = 24, albums = 36, songs = 60)
