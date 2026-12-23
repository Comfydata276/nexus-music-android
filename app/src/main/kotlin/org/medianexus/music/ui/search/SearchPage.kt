package org.medianexus.music.ui.search

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.LinearProgressIndicator
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.medianexus.music.R
import org.medianexus.music.ui.menu.startRadio
import org.medianexus.music.library.SearchLimits
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.Found
import org.medianexus.music.net.Song
import org.medianexus.music.ui.lists.CardGrid
import org.medianexus.music.ui.lists.SelectionBar
import org.medianexus.music.ui.lists.Selection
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
import org.medianexus.music.ui.requests.OutsideSearch
import org.medianexus.music.ui.requests.notInYourLibrary

/**
 * Search, its own tab on the phone: results as the words are typed, in the Windows
 * sections, narrowed by its chips. With nothing typed, the genres to browse by, as on
 * Windows. (Windows keeps no list of past searches, so neither does this.) Offline it
 * searches only the songs on the phone (`LocalSearch`, as the car does), and says so.
 */
@Composable
fun SearchPage() = SearchPage(null, rememberTextFieldState(), null, playSong = { ui, song -> ui.startRadio(song, tapped = true) })

@Composable
internal fun SearchPage(
    search: SearchModel?,
    box: TextFieldState,
    outsideAnswer: StateFlow<OutsideSearch.State>?,
    downloadMarks: DownloadMarks? = null,
    onResultsComposed: (() -> Unit)? = null,
    lyrics: LyricSearch? = null,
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
        }, instant = { graph.watch.offline || account?.library?.search?.instant == true }, snapshot = {
            if (graph.watch.offline) null else account?.copy?.ready
        }, observe = { query, ordinary ->
            account?.let { graph.recording.search(query, it.account.nexusPerson, ordinary = ordinary) }?.let { observation ->
                SearchModel.Observation(observation.ordinary) { count -> graph.recording.found(observation, count) }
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
    // The navigation entry saves these with the field, chip and scroll.
    var submittedWords by rememberSaveable { mutableStateOf("") }
    var submittedKey by rememberSaveable { mutableStateOf<String?>(null) }
    // PHONE-SEARCH-OFF: words begun while recording was Off are asked for again in the ordinary
    // form, though the page is made again after an On (leaving it stops the search unfinished).
    var submittedOrdinary by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(model) {
        model.begun.collect { begun -> if (begun != null && begun.ordinary && begun.key == submittedKey) submittedOrdinary = true }
    }
    LaunchedEffect(model, box) {
        snapshotFlow { box.text.toString().trim() }.collect { words ->
            val same = words == submittedWords
            model.type(words, restoredKey = submittedKey.takeIf { same }, restoredOrdinary = same && submittedOrdinary)
            submittedWords = words
            submittedKey = model.submissionKey
            submittedOrdinary = model.submissionOrdinary
        }
    }
    val tryAgain: () -> Unit = remember(model) {
        {
            model.retry()
            submittedKey = model.submissionKey
            submittedOrdinary = model.submissionOrdinary
        }
    }
    val state = model.state.collectAsStateWithLifecycle()
    // Results only need to hear that the display changed. More keystrokes during
    // one hold still go to the field and the search effects, without invalidating it.
    val input by remember(state, box) {
        derivedStateOf(structuralEqualityPolicy()) {
            val typed = box.text.toString().trim()
            val live = state.value
            SearchInput(
                live.resultsFor(typed), live.error?.takeIf { live.query == typed },
                genres = typed.isEmpty(),
            )
        }
    }
    var kind by rememberSaveable { mutableIntStateOf(0) }
    val list = rememberLazyListState()
    var listSubmission by rememberSaveable { mutableStateOf<String?>(null) }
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
    val outside = org.medianexus.music.ui.requests.rememberOutsideSearch(here, box) { words -> submittedOrdinary && words.trim() == submittedWords }
    val stream = outsideAnswer ?: outside?.state ?: NO_LOOK
    val look = key(stream) { stream.collectAsStateWithLifecycle() }
    val asker = here?.let { org.medianexus.music.ui.requests.rememberAsker(it) }
    val source = if (offline) null else lyrics ?: rememberLyricSearch(whole)
    // A press on local results can start before hello supplies a lyric source.
    val gestures = remember(model) { SearchGestures() }
    var retained by remember(model, stream) { mutableStateOf<SearchProjection?>(null) }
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
        if (input.genres) {
            SideEffect { retained = null }
            Genres()
            return@Column
        }
        ChipRow(kinds, selected = kind, onChoose = { kind = it })
        val results = input.answer
        val error = input.error?.takeUnless { offline && it is ApiError.Network }
        org.medianexus.music.ui.parts.SetAsidePage.AgainWhenAccepted(error?.message, tryAgain)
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
        val chip = SearchKind.entries[kind]
        val projection = results?.let { answer ->
            val shownPlaylists = if (offline) {
                val kept = downloadedLists.value
                remember(playlists, kept) { playlists.filter { "playlist:${it.id}" in kept } }
            } else playlists
            val pinned = settings.value.pinnedPlaylists
            val extra = if (source != null && source.snapshot === answer.snapshot) {
                rememberLyricRows(source, answer, model, box, list, gestures)
            } else null
            val view = remember(answer, shownPlaylists, chip, pinned, extra) {
                val ordinary = SearchView.of(answer.query, answer.found, shownPlaylists, chip, pinned)
                extra?.apply(ordinary, chip) ?: ordinary
            }
            val beyond = look.value.takeIf { (outside != null || outsideAnswer != null) && it.query == answer.query && it.shownUnder(chip) }
            val beyondAsker = asker.takeIf { beyond != null }
            val emptyMessage = if (view.isEmpty && beyond == null) {
                when {
                    offline -> res.getString(R.string.search_nothing_phone, answer.query)
                    kind == 0 -> res.getString(R.string.search_nothing, answer.query)
                    else -> res.getString(R.string.search_nothing_of_kind, kinds[kind].lowercase(), answer.query)
                }
            } else null
            remember(answer, view, chip, beyond, beyondAsker, emptyMessage, error, extra, source) {
                SearchProjection(answer, view, chip, beyond, beyondAsker, emptyMessage, error?.message,
                    extra?.let { source }, extra)
            }
        }
        // Only a results area that actually drew can be held. The other pages
        // retire it on the same composition that takes its place.
        val display = when {
            results == null && error != null -> {
                SideEffect { retained = null }
                PageStatus(PageState.Error(error.message.orEmpty()), onRetry = tryAgain)
                null
            }
            projection?.emptyMessage != null -> {
                SideEffect { retained = null }
                PageStatus(PageState.Empty(projection.emptyMessage))
                null
            }
            projection != null -> {
                SideEffect { retained = projection }
                remember(projection) { SearchDisplay(projection, interactive = true) }
            }
            else -> retained?.takeIf { it.lyrics == null || it.lyrics === source }?.let { answer ->
                remember(answer) { SearchDisplay(answer, interactive = false) }
            } ?: run {
                SkeletonRows()
                null
            }
        }
        if (display != null) {
            val liked = rememberUpdatedState(likedNow)
            val answer = display.drawn.answer
            if (display.interactive) SideEffect {
                val rendered = listSubmission
                if (answer.submissionKey != rendered) {
                    // Reset before measuring the new rows, even at zero: the old
                    // first item could have moved below a shelf in the new answer.
                    if (rendered != null) list.requestScrollToItem(0)
                    listSubmission = answer.submissionKey
                }
            }
            val canChoose = remember(model, box, answer) {
                { model.state.value.accepts(answer, box.text) }
            }
            val showAllSongs = remember { { kind = SearchKind.SONGS.ordinal } }
            val tryOutsideAgain: () -> Unit = remember(outside) {
                { outside?.again(tryAgain = true) }
            }
            Box(gestures.observe(Modifier.fillMaxSize())) {
                SearchAnswer(
                    display, list, maxWidthOfPage, liked, marks, canChoose, showAllSongs,
                    tryAgain, tryOutsideAgain, playSong, onResultsComposed, gestures,
                )
                if (!display.interactive) HeldSearchProgress(Modifier.align(Alignment.TopCenter))
            }
        }
    }
}

@Composable
private fun SearchAnswer(
    display: SearchDisplay,
    list: LazyListState,
    maxWidthOfPage: Dp,
    liked: State<Set<String>>,
    marks: DownloadMarks,
    canChoose: () -> Boolean,
    showAllSongs: () -> Unit,
    retry: () -> Unit,
    tryOutsideAgain: () -> Unit,
    playSong: (Ui, Song) -> Unit,
    onResultsComposed: (() -> Unit)?,
    gestures: SearchGestures,
) {
    if (onResultsComposed != null) SideEffect(onResultsComposed)
    val ui = LocalUi.current
    val res = LocalResources.current
    val drawn = display.drawn
    val view = drawn.view
    val submissionKey = drawn.answer.submissionKey
    // A selection names the ordered song rows. A fresh copy of their metadata
    // (for example a like) can keep those choices.
    val songIds = remember(view.songs) { view.songs.map { it.id } }
    val selection = remember(submissionKey, songIds) { Selection() }
    gestures.track(list)
    DisposableEffect(gestures, selection) {
        gestures.selection = selection
        onDispose { gestures.selection = null }
    }
    val interactive = rememberUpdatedState(display.interactive)
    var paintedSelection by remember(selection) { mutableStateOf(false) }
    val showSelection = if (display.interactive) {
        val active = selection.active
        SideEffect { paintedSelection = active }
        active
    } else paintedSelection
    val currentRows = rememberUpdatedState(view.songs)
    val canChooseRows = remember(canChoose, drawn.lyrics, view.songs) {
        { canChoose() && currentRows.value == view.songs && drawn.lyrics?.current?.invoke() != false }
    }
    val canChooseSong = remember(canChooseRows) {
        { index: Int, song: Song -> canChooseRows() && view.songs.getOrNull(index) == song }
    }
    val canChooseCard = remember(canChoose, view) { { card: CardData -> canChoose() && view.contains(card) } }
    val openCard: (CardData) -> Unit = { card -> if (canChooseCard(card)) ui.open(card) }
    val cardMenu = LocalCardMenu.current
    val currentCard = rememberUpdatedState(canChooseCard)
    // This composition local is static. Keep the provider stable while the
    // answer changes so it does not invalidate rows that do not read it.
    val openCardMenu = remember(cardMenu) {
        cardMenu?.let { menu -> { card: CardData -> if (currentCard.value(card)) menu(card) } }
    }
    val songs = remember(view.songs) { view.songs }
    val artistsFound = remember(view.artists) { view.artists }
    val albums = remember(view.albums) { view.albums }
    val beyond = drawn.beyond
    // During the hold the field and progress indicator can redraw independently
    // of this layer's recorded result layout.
    CompositionLocalProvider(LocalContentInteractive provides interactive, LocalCardMenu provides openCardMenu) {
        Column(Modifier.fillMaxSize().graphicsLayer().answerInput(display.interactive)) {
            if (showSelection) {
                SelectionBar(
                    selection, songs = { selection.places.sorted().mapNotNull { songs.getOrNull(it) } },
                    top = false, current = canChooseRows,
                )
            }
            SearchResultsList(list, display.interactive) {
                val width = maxWidthOfPage
                val shelfKey = submissionKey
                drawn.refreshFailure?.let { failure ->
                    item(key = "failed") { FailedStrip(failure, onRetry = { if (canChoose()) retry() }) }
                }
                val artists = @Composable {
                    if (artistsFound.isNotEmpty()) {
                        Shelf(
                            stringResource(R.string.artists),
                            remember(artistsFound) { artistsFound.map { CardData(CardKind.ARTIST, it.id, it.name, albumCount(res, it.albumCount), it.coverArt) } },
                            onOpen = openCard,
                            cardWidth = 128.dp,
                            state = rememberShelfScroll(shelfKey, gestures),
                        )
                    }
                }
                val chosen = drawn.kind
                val wide = chosen != SearchKind.ALL
                if (view.artistsFirst && artistsFound.isNotEmpty()) item(key = "artists", contentType = "shelf") { artists() }
                if (songs.isNotEmpty()) {
                    item(key = "songs-title", contentType = "title") {
                        SectionTitle(stringResource(R.string.songs), onShowAll = if (view.moreSongs) ({ if (canChoose()) showAllSongs() }) else null)
                    }
                    itemsIndexed(songs, key = { index, song -> "song/$index/${song.id}" }, contentType = { _, _ -> "song" }) { index, song ->
                        // Keep the geometry of the drawn row without reading its live inputs.
                        val last = remember(song) { RetainedRowAppearance() }
                        val appearance = if (LocalContentInteractive.current.value) {
                            val selected by remember(index, selection) { derivedStateOf { index in selection.places } }
                            val selecting by remember(selection) { derivedStateOf { selection.active } }
                            val current = RowAppearance(marks.rowMark(song), song.id in liked.value, selected, selecting)
                            SideEffect { last.value = current }
                            current
                        } else last.value
                        val stillCurrent = remember(index, song, canChooseSong) { { canChooseSong(index, song) } }
                        val large = androidx.compose.ui.platform.LocalDensity.current.fontScale >= org.medianexus.music.ui.lists.LARGE_TYPE
                        val lines = drawn.extra?.lines
                        val lyric = if (lines != null && song.id in lines) {
                            if (large || width <= 320.dp) "" else lines[song.id].orEmpty()
                        } else null
                        TrackRow(
                            remember(song) { TrackRowData(song.id, song.title, song.artistLabel + if (song.album.isNotEmpty()) " • ${song.album}" else "", song.coverArt, duration = clock(song.duration)) }
                                .copy(liked = appearance.liked, selected = appearance.selected),
                            onLongClick = { if (stillCurrent()) selection.toggle(index) },
                            // As on Windows: a song chosen from search starts its radio (that song,
                            // then others like it), rather than playing the results.
                            onClick = {
                                if (stillCurrent()) {
                                    if (selection.active) selection.toggle(index) else playSong(ui, song)
                                }
                            },
                            // TrackRow retires the aim and gesture at the same gate while
                            // keeping the layout of the ordinary row in place.
                            queueSong = song.takeUnless { appearance.selecting },
                            onMore = { if (stillCurrent()) ui.menu = SongMenu(song) },
                            canQueue = { stillCurrent() && !selection.active },
                            mark = appearance.mark,
                            titleLines = if (large || lyric == "") 2 else 1,
                            lyricLine = lyric,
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
                                state = rememberShelfScroll(shelfKey, gestures),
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
                            Shelf(stringResource(R.string.playlists), cards, onOpen = openCard, state = rememberShelfScroll(shelfKey, gestures))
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
                        onShowAllSongs = showAllSongs,
                        onTryAgain = {
                            ui.waitingForServer()
                            tryOutsideAgain()
                        },
                        current = canChoose,
                        list = list,
                        shelfState = { rememberShelfScroll(shelfKey, gestures) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HeldSearchProgress(modifier: Modifier) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(300)
        show = true
    }
    if (show) {
        val label = stringResource(R.string.searching)
        LinearProgressIndicator(
            modifier.fillMaxWidth().height(2.dp).semantics { contentDescription = label },
            color = Theme.colors.accentBright,
            // The resting track still says that we are waiting when animations are off.
            trackColor = Theme.colors.accent.copy(alpha = 0.45f),
        )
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
    val beyond: OutsideSearch.State?,
    val asker: Asker?,
    val emptyMessage: String?,
    val refreshFailure: String?,
    val lyrics: LyricSearch?,
    val extra: LyricRows?,
)

private data class SearchInput(
    val answer: Results?,
    val error: ApiError?,
    val genres: Boolean,
)

private data class SearchDisplay(val drawn: SearchProjection, val interactive: Boolean)

@Composable
private fun SearchResultsList(
    list: LazyListState,
    interactive: Boolean,
    content: LazyListScope.() -> Unit,
) {
    if (!interactive && list.isScrollInProgress) LaunchedEffect(list) {
        list.stopScroll(MutatePriority.PreventUserInput)
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = list,
        userScrollEnabled = interactive,
        contentPadding = PaddingValues(bottom = 24.dp),
        content = content,
    )
}

private fun Modifier.answerInput(interactive: Boolean): Modifier =
    if (interactive) this else focusProperties { canFocus = false }.clearAndSetSemantics { hideFromAccessibility() }

/** A shelf can keep its composition across replies, with fresh scroll state for a new submission. */
@Composable
private fun rememberShelfScroll(submission: String, gestures: SearchGestures): LazyListState = key(submission) {
    val state = rememberLazyListState()
    gestures.track(state)
    state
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
