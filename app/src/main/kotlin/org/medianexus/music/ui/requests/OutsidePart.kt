package org.medianexus.music.ui.requests

import android.content.res.Resources
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import org.medianexus.music.R
import org.medianexus.music.core.ArtistOffer
import org.medianexus.music.core.Offer
import org.medianexus.music.core.Outside
import org.medianexus.music.core.SongOffer
import org.medianexus.music.ui.parts.CardData
import org.medianexus.music.ui.parts.CardKind
import org.medianexus.music.ui.parts.CardLine
import org.medianexus.music.ui.parts.Cover
import org.medianexus.music.ui.parts.CoverShape
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.MediaCard
import org.medianexus.music.ui.parts.SectionTitle
import org.medianexus.music.ui.parts.LinkText
import org.medianexus.music.ui.parts.LocalContentInteractive
import org.medianexus.music.ui.parts.whenContentInteractive
import org.medianexus.music.ui.search.SearchKind
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.theme.Theme

/**
 * The look beyond the library under a search, for the account and connection signed in:
 * null unless requests are connected (and offline mode is off). It looks for the words in
 * the box only while the search is on screen and the app is in front; leaving the search,
 * or typing again, stops what was being looked for. A confirmed album updates in place.
 */
@Composable
fun rememberOutsideSearch(
    here: RequestsHere?,
    box: TextFieldState,
    /** PHONE-SEARCH-OFF: whether these words were begun while recording was Off (the page's saved words). */
    ordinary: (String) -> Boolean = { false },
): OutsideSearch? {
    if (here == null || !here.connected) return null
    val key = here.key
    val pages = here.pages
    val recording = LocalUi.current.graph.recording
    val begunOrdinary = androidx.compose.runtime.rememberUpdatedState(ordinary)
    val changes = AskedChanges.of(here.account)
    val (model, baselineRevision) = remember(changes, key) {
        val snapshot = changes.snapshotKept(key)
        OutsideSearch({ query, soFar ->
            val search = recording.search(query, here.account.account.nexusPerson, requests = true, ordinary = begunOrdinary.value(query))
            var count = 0
            try {
                pages.searchShowing(query, soFar).also { result ->
                    if (result is org.medianexus.music.requests.Found.Got) {
                        val found = result.value
                        count = found.artists.size + found.albums.size + found.songs.size
                    }
                }
            } finally {
                recording.found(search, count)
            }
        }, elapsed = android.os.SystemClock::elapsedRealtime, kept = snapshot.state,
            couldNotLook = org.medianexus.music.core.Core.say("requests.could_not_look")) to snapshot.revision
    }
    LaunchedEffect(model, box) { snapshotFlow { box.text.toString() }.collect(model::type) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model, lifecycle) { lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) { model.run() } }
    DisposableEffect(model, key, baselineRevision) {
        changes.addSearch(model, key, baselineRevision)
        onDispose { changes.removeSearch(model) }
    }
    LaunchedEffect(model, lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            model.state.collectLatest { state ->
                // Keep a complete look for the same words. Recheck Requests if it was switched off.
                changes.keepOutside(key, if (state.whole) state else null)
                if (state.done && state.found?.off == true) pages.recheck()
            }
        }
    }
    return model
}

/** All reserves one compact horizontal row per kind above songs. A single-kind
 * chip has nothing below its results, so can append cards or songs directly. */
fun LazyListScope.notInYourLibrary(
    look: OutsideSearch.State,
    kind: SearchKind,
    columns: Int,
    ruled: Boolean,
    asker: Asker?,
    onShowAllSongs: () -> Unit,
    onTryAgain: () -> Unit,
    current: () -> Boolean,
    list: LazyListState,
    shelfState: @Composable () -> LazyListState,
) {
    if (kind == SearchKind.PLAYLISTS || look.query.isEmpty()) return
    val found = look.found
    val songs = when (kind) {
        SearchKind.ALL -> found?.songs.orEmpty().take(TOP_SONGS)
        SearchKind.SONGS -> found?.songs.orEmpty()
        else -> emptyList()
    }
    val artists = if (kind == SearchKind.ALL || kind == SearchKind.ARTISTS) found?.artists.orEmpty() else emptyList()
    val albums = if (kind == SearchKind.ALL || kind == SearchKind.ALBUMS) found?.albums.orEmpty() else emptyList()
    // Under a chip, with nothing of that kind found beyond the library, nothing is said of it;
    // unless a lookup failed, which every chip says.
    if (!look.shownUnder(kind)) return
    // (Waiting for the first of it: the page says it is looking, as Windows' does. A failure
    // says why, before anything found earlier, and offers to try again.)
    val retry = if (look.retry) ({ if (current()) onTryAgain() }) else null
    item(key = "outside-title", contentType = "outside-title") {
        OutsideHeading(look.note ?: if (look.looking) stringResource(R.string.search_looking_beyond) else "", ruled, look.done, retry)
    }
    val all = kind == SearchKind.ALL
    val actions = asker.takeIf { look.canAsk }
    if (all && (look.looking || artists.isNotEmpty() || albums.isNotEmpty() || songs.isNotEmpty())) {
        item(key = "outside-artists", contentType = "outside-shelf") {
            val ui = LocalUi.current
            val res = androidx.compose.ui.platform.LocalResources.current
            OutsideShelf(list, "outside-artists", R.string.artists, artists.map { it.card(res) }, shelfState(), look.looking,
                onOpen = { if (current()) ui.openOutsideArtist(it) })
        }
    } else if (artists.isNotEmpty()) {
        outsideGrid("outside-artists", artists, columns, { res -> card(res) }, asker = null, under = look.connection, current = current)
    }
    if (all && (look.looking || albums.isNotEmpty() || songs.isNotEmpty())) {
        item(key = "outside-albums", contentType = "outside-shelf") {
            val ui = LocalUi.current
            val res = androidx.compose.ui.platform.LocalResources.current
            val sending = actions?.sending(look.connection).orEmpty()
            val cards = albums.map { it.card(res, it.album in sending) }
            OutsideShelf(list, "outside-albums", R.string.albums, cards, shelfState(), look.looking,
                onOpen = { if (current()) ui.openOutsideAlbum(it, albums) },
                action = { card ->
                    val offer = albums.first { it.album == card.id }
                    if (actions != null && !offer.requested && offer.album !in sending) IconButton(
                        R.drawable.ic_plus, res.getString(R.string.request_named, card.title),
                        { if (current()) actions.album(offer.album, offer.title, offer.artist, kind = offer.kind, under = look.connection) },
                        tint = Theme.colors.muted, iconSize = 20.dp,
                    )
                },
            )
        }
    } else if (albums.isNotEmpty()) {
        outsideGrid("outside-albums", albums, columns, { res -> card(res) }, asker = actions, under = look.connection, current = current)
    }
    if (songs.isNotEmpty() && found != null) {
        item(key = "outside-songs", contentType = "title") {
            SectionTitle(stringResource(R.string.songs), onShowAll = if (all && found.songs.size > TOP_SONGS) ({ if (current()) onShowAllSongs() }) else null)
        }
        itemsIndexed(songs, key = { index, (song, _) -> "outside-song/$index/${song.album}/${song.title}/${song.artist}" }, contentType = { _, _ -> "offer" }) { _, (song, requested) ->
            val ui = LocalUi.current
            OfferRow(song, requested, coverOf(song, found), canAsk = actions != null,
                sending = song.album in actions?.sending(look.connection).orEmpty(),
                onOpen = { if (current()) ui.openAlbumOf(song, coverOf(song, found)) },
                onAsk = { if (current()) actions?.album(song.album, song.albumTitle, song.artist, song.title, song.kind, under = look.connection, already = requested) })
        }
    }
}

/** The picture is centred in the last row of the shelf, below its heading. */
internal fun shelfCoverInView(bottom: Int, rowHeight: Int, start: Int, end: Int) =
    bottom - rowHeight / 2 in start until end

@Composable
private fun OutsideShelf(
    list: LazyListState, key: String, title: Int, cards: List<CardData>, state: LazyListState, looking: Boolean,
    onOpen: (CardData) -> Unit, action: @Composable (CardData) -> Unit = {},
) {
    val colors = Theme.colors
    val large = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
    val height = shelfHeight(large)
    Column {
        SectionTitle(stringResource(title))
        if (cards.isEmpty()) {
            Box(Modifier.height(height).padding(horizontal = Theme.dimens.pagePad), contentAlignment = Alignment.CenterStart) {
                BasicText(stringResource(if (looking) R.string.loading else R.string.search_none_outside),
                    style = Theme.type.rowDetail.copy(color = colors.muted))
            }
            return@Column
        }
        // The vertical list also composes ahead of the viewport. Reserve the
        // same height there without keeping horizontal cards or loading covers.
        val visible by remember(list, key) {
            derivedStateOf { list.layoutInfo.visibleItemsInfo.any { it.key == key } }
        }
        if (!visible) {
            Spacer(Modifier.height(height))
            return@Column
        }
        // A heading or a sliver of portrait above the navigation bar isn't
        // enough to start a picture request. Keep loaded art when scrolling back.
        val rowHeight = with(androidx.compose.ui.platform.LocalDensity.current) { height.roundToPx() }
        var pictures by remember(state) { mutableStateOf(false) }
        LaunchedEffect(list, key, state, rowHeight) {
            snapshotFlow {
                val view = list.layoutInfo
                view.visibleItemsInfo.any {
                    it.key == key && shelfCoverInView(it.offset + it.size, rowHeight, view.viewportStartOffset, view.viewportEndOffset)
                }
            }.first { it }
            pictures = true
        }
        LazyRow(state = state, userScrollEnabled = LocalContentInteractive.current.value,
            contentPadding = PaddingValues(horizontal = Theme.dimens.pagePad),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(cards, key = { it.id }) { card -> OutsideShelfCard(card, large, pictures, onOpen, action) }
        }
    }
}

/** One card of a shelf beyond the library: a small cover, the name, the line under it, and for an
 *  album the button that asks for it. */
@Composable
internal fun OutsideShelfCard(card: CardData, large: Boolean, pictures: Boolean, onOpen: (CardData) -> Unit, action: @Composable (CardData) -> Unit) {
    val colors = Theme.colors
    val artist = card.kind == CardKind.ARTIST
    Row(Modifier.width(if (large) 272.dp else 202.dp).height(shelfHeight(large))
        .whenContentInteractive { clickable { onOpen(card) } },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Cover(if (pictures) card.cover else "", Modifier.size(44.dp), if (artist) CoverShape.ROUND else CoverShape.ROW,
            if (artist) R.drawable.ic_user_round else R.drawable.ic_disc_3, web = true)
        Column(Modifier.weight(1f)) {
            BasicText(card.title, style = Theme.type.cardTitle.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
            CardLine(card.subtitle, card.mark, Theme.type.rowDetail.copy(color = colors.muted))
        }
        if (!artist) Box(Modifier.size(48.dp)) { action(card) }
    }
}

/** A shelf's height: room for a name and two lines under it (the second when a word that is never
 *  cut, "Requested", takes a line of its own), and never less than it was. */
@Composable
private fun shelfHeight(large: Boolean): androidx.compose.ui.unit.Dp {
    val type = Theme.type
    // (Measured as the text is laid out, so the rounding of each line is counted.)
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val lines = remember(type, density, measurer) {
        fun line(style: androidx.compose.ui.text.TextStyle) = measurer.measure("Ág", style, maxLines = 1).size.height
        with(density) { (line(type.cardTitle) + 2 * line(type.rowDetail)).toDp() }
    }
    return maxOf(if (large) 80.dp else 56.dp, lines + 4.dp)
}

/** A kind in full under its chip: a few cards to a line, each line an item of its own. */
private fun <T> LazyListScope.outsideGrid(name: String, all: List<T>, columns: Int, card: T.(Resources) -> CardData, asker: Asker?, under: Long, current: () -> Boolean) {
    item(key = "$name-title", contentType = "title") { SectionTitle(stringResource(if (name == "outside-artists") R.string.artists else R.string.albums)) }
    val lines = (all.size + columns - 1) / columns
    items(lines, key = { "$name/$it" }, contentType = { "cards" }) { line ->
        val ui = LocalUi.current
        val res = androidx.compose.ui.platform.LocalResources.current
        val sending = asker?.sending(under).orEmpty()
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val end = minOf(all.size, line * columns + columns)
            for (at in line * columns until end) {
                val item = all[at]
                val offer = item as? Offer
                val asking = offer?.album in sending
                val data = remember(item, res, asking) { offer?.card(res, asking) ?: item.card(res) }
                MediaCard(
                    data,
                    onClick = {
                        if (current()) {
                            if (offer != null) ui.openOutsideAlbum(data, listOf(offer)) else ui.openOutsideArtist(data)
                        }
                    },
                    modifier = Modifier.weight(1f),
                    onPlay = if (offer != null && asker != null && !offer.requested && !asking) ({
                        if (current()) asker.album(offer.album, offer.title, offer.artist, kind = offer.kind, under = under)
                    }) else null,
                    adds = true,
                    playLabel = res.getString(R.string.request_named, data.title),
                )
            }
            repeat(columns - (end - line * columns)) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** How many songs "All" shows before "Show all", as Windows' `TOP_SONGS`. */
private const val TOP_SONGS = 4

/** "Not in your library", the library's line under it, and "Try again" when a lookup failed. */
@Composable
private fun OutsideHeading(note: String, ruled: Boolean, done: Boolean, onTryAgain: (() -> Unit)? = null) {
    val colors = Theme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad).padding(top = if (ruled) 20.dp else 8.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (ruled) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.line))
            Spacer(Modifier.height(12.dp))
        }
        BasicText(stringResource(R.string.not_in_your_library), Modifier.semantics { heading() }, style = Theme.type.title.copy(color = colors.text))
        // Keep two lines while answers arrive. A longer instruction can be
        // opened by the reader without shifting a row under a pending press.
        var expanded by remember(note) { mutableStateOf(false) }
        var overflow by remember(note) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().heightIn(min = Theme.dimens.touch), verticalAlignment = Alignment.CenterVertically) {
            BasicText(note, Modifier.weight(1f).whenContentInteractive { clickable(enabled = done && (overflow || expanded)) { expanded = !expanded } },
                style = Theme.type.rowDetail.copy(color = colors.muted), minLines = 2,
                maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                onTextLayout = { overflow = it.hasVisualOverflow })
            if (onTryAgain != null) LinkText(stringResource(R.string.try_again), onTryAgain, color = colors.text)
            else if (done && overflow && !expanded) LinkText(stringResource(R.string.more), { expanded = true })
        }
    }
}

/**
 * A song that isn't in the library (Windows' `OfferRow`): the cover of the album it is on,
 * its title, who it's by and what it's on; tapped, that album's page; its button asks for
 * the album (a tick once it has been asked for, which says so if pressed again).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun OfferRow(song: SongOffer, requested: Boolean, cover: String, onOpen: () -> Unit, onAsk: () -> Unit, sending: Boolean = false, canAsk: Boolean = true) {
    val colors = Theme.colors
    val on = when (song.kind) {
        "Single" -> stringResource(R.string.kind_single)
        "EP" -> stringResource(R.string.offer_on_ep, song.albumTitle)
        else -> song.albumTitle
    }
    val about = if (sending) stringResource(R.string.requests_asking) else listOf(song.artist, on, song.year).filter { it.isNotEmpty() }.joinToString(" • ")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = Theme.dimens.rowHeight)
            .whenContentInteractive { combinedClickable(enabled = song.album.isNotEmpty(), onClick = onOpen) }
            .semantics(mergeDescendants = true) {}
            .padding(start = Theme.dimens.pagePad, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Cover(cover, Modifier.size(Theme.dimens.rowCover), CoverShape.ROW, R.drawable.ic_disc_3, web = true)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(song.title, style = Theme.type.rowTitle.copy(color = colors.text), maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(about, style = Theme.type.rowDetail.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // (A row that only names what couldn't be asked for has nothing to ask.)
        if (canAsk && !sending && song.album.isNotEmpty()) IconButton(
            if (requested) R.drawable.ic_check else R.drawable.ic_plus,
            stringResource(if (requested) R.string.asked_for_named else R.string.request_named, song.albumTitle),
            onAsk,
            tint = if (requested) colors.accentBright else colors.muted,
            iconSize = 20.dp,
        )
    }
}

/** The picture for a song's album, where the look has one: the albums of the first songs
 *  found come with their covers. (A song itself carries none.) */
internal fun coverOf(song: SongOffer, found: Outside?): String = found?.albums?.firstOrNull { it.album == song.album }?.cover.orEmpty()

internal fun ArtistOffer.card(res: Resources) = CardData(CardKind.ARTIST, id, name, about.ifEmpty { res.getString(R.string.kind_artist) }, cover, web = true)

/** An album that isn't in the library, as a card: who it's by, and the year or that it has
 *  been asked for (Windows' `request_card`). */
internal fun Offer.card(res: Resources, sending: Boolean = false) = CardData(
    CardKind.ALBUM, album, title,
    when {
        sending -> ""
        requested -> artist
        year.isEmpty() -> artist
        else -> "$artist • $year"
    },
    cover, web = true,
    // (Never the part cut: the artist gives way for it, or it takes a line of its own.)
    mark = when {
        sending -> res.getString(R.string.requests_asking)
        requested -> res.getString(R.string.requested)
        else -> ""
    },
)

internal fun Ui.openOutsideArtist(card: CardData) = open(Route.OutsideArtist(card.id, card.title, card.cover))

internal fun Ui.openOutsideAlbum(card: CardData, offers: List<Offer>) =
    open(Route.OutsideAlbum(card.id, card.title, offers.firstOrNull { it.album == card.id }?.artist.orEmpty(), card.cover))

internal fun Ui.openAlbumOf(song: SongOffer, cover: String) {
    if (song.album.isEmpty()) return
    open(Route.OutsideAlbum(song.album, song.albumTitle, song.artistName.ifEmpty { song.artist }, cover))
}
