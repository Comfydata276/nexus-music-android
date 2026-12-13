package org.medianexus.music.ui.requests

import android.content.res.Resources
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import org.medianexus.music.R
import org.medianexus.music.core.ArtistOffer
import org.medianexus.music.core.Offer
import org.medianexus.music.core.Outside
import org.medianexus.music.core.SongOffer
import org.medianexus.music.ui.parts.CardData
import org.medianexus.music.ui.parts.CardKind
import org.medianexus.music.ui.parts.Cover
import org.medianexus.music.ui.parts.CoverShape
import org.medianexus.music.ui.parts.IconButton
import org.medianexus.music.ui.parts.MediaCard
import org.medianexus.music.ui.parts.SectionTitle
import org.medianexus.music.ui.parts.Shelf
import org.medianexus.music.ui.parts.SkeletonRows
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
 * or typing again, stops what was being looked for. Something asked for from the search
 * (or anywhere) has it look again, so that it says "Requested".
 */
@Composable
fun rememberOutsideSearch(here: RequestsHere?, box: TextFieldState): OutsideSearch? {
    if (here == null || !here.connected) return null
    val key = here.key
    val pages = here.pages
    val recording = LocalUi.current.graph.recording
    val model = remember(key) {
        OutsideSearch({ query, soFar ->
            val search = recording.search(query, here.account.account.nexusPerson, requests = true)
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
        }, kept = AskedChanges.of(here.account).outsideKept?.takeIf { it.first == key }?.second,
            couldNotLook = org.medianexus.music.core.Core.say("requests.could_not_look"))
    }
    LaunchedEffect(model, box) { snapshotFlow { box.text.toString() }.collect(model::type) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model, lifecycle) { lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) { model.run() } }
    val asked = askedCount(here)
    val askedBefore = remember(model) { asked }
    LaunchedEffect(model, asked) { if (asked != askedBefore) model.again() }
    LaunchedEffect(model, lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            model.state.collectLatest { state ->
                // Keep a complete look for the same words. Recheck Requests if it was switched off.
                if (state.whole) AskedChanges.of(here.account).outsideKept = key to state
                if (state.done && state.found?.off == true) pages.recheck()
            }
        }
    }
    return model
}

/**
 * "Not in your library", under the search's own results (Windows' `OffersBlock` and its
 * shelves): the line the library gives above it, then the songs (each with the album it is
 * on, and the button that asks for that album), the artists and the albums, in the order
 * they come, filling in as more is known. Under "All", the first four songs and a row of
 * each; under a chip, that kind in full. `ruled`: there is something of the library's above
 * it, and a line between.
 */
fun LazyListScope.notInYourLibrary(
    look: OutsideSearch.State,
    kind: SearchKind,
    columns: Int,
    ruled: Boolean,
    asker: Asker?,
    onShowAllSongs: () -> Unit,
    onTryAgain: () -> Unit,
    current: () -> Boolean,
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
        OutsideHeading(look.note ?: if (look.looking) stringResource(R.string.search_looking_beyond) else "", ruled, retry)
    }
    if (found == null) {
        // Nothing known yet: a quiet stand-in, no words (the library gives none for this
        // moment). A look that couldn't be had says why in the heading's line.
        if (look.looking) item(key = "outside-waiting", contentType = "outside-waiting") { SkeletonRows(rows = 2) }
        return
    }
    if (songs.isNotEmpty()) {
        item(key = "outside-songs", contentType = "title") {
            SectionTitle(stringResource(R.string.songs), onShowAll = if (kind == SearchKind.ALL && found.songs.size > TOP_SONGS) ({ if (current()) onShowAllSongs() }) else null)
        }
        itemsIndexed(songs, key = { index, (song, _) -> "outside-song/$index/${song.album}/${song.title}" }, contentType = { _, _ -> "offer" }) { _, (song, requested) ->
            val ui = LocalUi.current
            OfferRow(song, requested, coverOf(song, found), sending = song.album in asker?.sending(look.connection).orEmpty(), onOpen = { if (current()) ui.openAlbumOf(song, coverOf(song, found)) }, onAsk = { if (current()) asker?.album(song.album, song.albumTitle, song.artist, song.title, song.kind, under = look.connection) })
        }
    }
    if (artists.isNotEmpty()) {
        if (kind == SearchKind.ALL) {
            item(key = "outside-artists", contentType = "shelf") {
                val ui = LocalUi.current
                val res = androidx.compose.ui.platform.LocalResources.current
                Shelf(stringResource(R.string.artists), remember(artists, res) { artists.map { it.card(res) } }, onOpen = { if (current()) ui.openOutsideArtist(it) }, cardWidth = 128.dp, state = shelfState())
            }
        } else {
            outsideGrid("outside-artists", artists, columns, { res -> card(res) }, asker = null, under = look.connection, current = current)
        }
    }
    if (albums.isNotEmpty()) {
        if (kind == SearchKind.ALL) {
            item(key = "outside-albums", contentType = "shelf") {
                val ui = LocalUi.current
                val res = androidx.compose.ui.platform.LocalResources.current
                val sending = asker?.sending(look.connection).orEmpty()
                val cards = remember(albums, res, sending) { albums.map { it.card(res, it.album in sending) } }
                Shelf(
                    stringResource(R.string.albums), cards,
                    onOpen = { card -> if (current()) ui.openOutsideAlbum(card, albums) },
                    onPlay = { card -> if (current()) albums.firstOrNull { it.album == card.id }?.let { offer -> asker?.album(offer.album, offer.title, offer.artist, kind = offer.kind, under = look.connection) } },
                    adds = true,
                    playLabel = { card -> res.getString(R.string.request_named, card.title) },
                    state = shelfState(),
                    playable = { card -> card.id !in sending && albums.firstOrNull { it.album == card.id }?.requested == false },
                )
            }
        } else {
            outsideGrid("outside-albums", albums, columns, { res -> card(res) }, asker = asker, under = look.connection, current = current)
        }
    }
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
private fun OutsideHeading(note: String, ruled: Boolean, onTryAgain: (() -> Unit)? = null) {
    val colors = Theme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = Theme.dimens.pagePad).padding(top = if (ruled) 20.dp else 8.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (ruled) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.line))
            Spacer(Modifier.height(12.dp))
        }
        BasicText(stringResource(R.string.not_in_your_library), Modifier.semantics { heading() }, style = Theme.type.title.copy(color = colors.text))
        if (note.isNotEmpty()) BasicText(note, style = Theme.type.rowDetail.copy(color = colors.muted))
        if (onTryAgain != null) org.medianexus.music.ui.parts.LinkText(stringResource(R.string.try_again), onTryAgain, color = colors.text)
    }
}

/**
 * A song that isn't in the library (Windows' `OfferRow`): the cover of the album it is on,
 * its title, who it's by and what it's on; tapped, that album's page; its button asks for
 * the album (a tick once it has been asked for, which says so if pressed again).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun OfferRow(song: SongOffer, requested: Boolean, cover: String, onOpen: () -> Unit, onAsk: () -> Unit, sending: Boolean = false) {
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
            .height(Theme.dimens.rowHeight)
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
        if (!sending && song.album.isNotEmpty()) IconButton(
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
        sending -> res.getString(R.string.requests_asking)
        requested -> res.getString(R.string.by_requested, artist)
        year.isEmpty() -> artist
        else -> "$artist • $year"
    },
    cover, web = true,
)

internal fun Ui.openOutsideArtist(card: CardData) = open(Route.OutsideArtist(card.id, card.title, card.cover))

internal fun Ui.openOutsideAlbum(card: CardData, offers: List<Offer>) =
    open(Route.OutsideAlbum(card.id, card.title, offers.firstOrNull { it.album == card.id }?.artist.orEmpty(), card.cover))

internal fun Ui.openAlbumOf(song: SongOffer, cover: String) {
    if (song.album.isEmpty()) return
    open(Route.OutsideAlbum(song.album, song.albumTitle, song.artistName.ifEmpty { song.artist }, cover))
}
