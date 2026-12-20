package org.medianexus.music.ui.search

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Album
import org.medianexus.music.net.Found
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.library.SearchRank

/** One reply, with a saveable identity shared by the replies to the same submission. */
class Results(
    val query: String,
    val found: Found,
    internal val submissionKey: String = java.util.UUID.randomUUID().toString(),
    internal val snapshot: LibrarySnapshot? = null,
)

/** A search that failed, and the words it was for. */
data class Failure(val query: String, val error: ApiError)

/** How a search is going: the words in the box, what was found for them (only ever for
 *  these words), and whether it is still looking or failed (a failure, like what was found,
 *  belongs to the words it was for). */
data class SearchState(
    val query: String = "",
    val results: Results? = null,
    val searching: Boolean = false,
    val failed: Failure? = null,
) {
    /** What was found, if it was found for the words in the box. */
    val found: Found? get() = results?.takeIf { it.query == query }?.found

    /** Why the search for the words in the box failed, if it did. */
    val error: ApiError? get() = failed?.takeIf { it.query == query }?.error

    /** What was found, only if it was found for `typed`, the words in the box as they are this
     *  moment. The page can still paint its retained reply while it waits. */
    fun resultsFor(typed: String): Results? = results?.takeIf { it.query == query && it.query == typed.trim() }

    /** A gesture can finish after the answer was held or replaced. */
    internal fun accepts(drawn: Results?, typed: CharSequence): Boolean =
        drawn != null && resultsFor(typed.toString()) === drawn
}

/**
 * Searching as the words are typed: each change waits a moment for the next keystroke
 * (`waitMillis`), and a newer search always replaces an older one still on its way, so what
 * is shown is never for words that have since changed. Every change of words, and every
 * "Try again", is a request of its own: going back to words already searched for (or that
 * failed) asks again. "Try again" goes the same way as typing, so a slow retry can't arrive
 * after, and over, a newer search either. It searches only while [run] runs (the page runs it
 * while the app is in front); stopped part-way, it asks again for the words in the box when it
 * runs again. Plain Kotlin, so it can be tested on its own.
 */
@OptIn(FlowPreview::class)
class SearchModel(
    scope: CoroutineScope?,
    private val search: suspend (String) -> Found,
    private val waitMillis: Long = WAIT_MILLIS,
    /** Whether an answer comes at once, from the phone (its copy of the library, or what is
     *  on it offline): then typing doesn't pause first, as Windows' preview doesn't, and each
     *  keystroke replaces the search before it. */
    private val instant: () -> Boolean = { false },
    private val snapshot: () -> LibrarySnapshot? = { null },
    /** A submitted search's observation, given its count when the request finishes. Asked with
     *  `ordinary` when the submission was begun where nothing goes in the recap form. */
    private val observe: (query: String, ordinary: Boolean) -> Observation? = { _, _ -> null },
) {
    /** What a submission's observation does with its count, and whether it was begun where
     *  nothing goes in the recap form (PHONE-SEARCH-OFF: what counts is when it happened). */
    class Observation(val ordinary: Boolean, val finish: (Int) -> Unit)

    /** The submission whose observation began last, and whether it is ordinary for good. */
    internal data class Begun(val key: String, val ordinary: Boolean)

    /** Automatic replacements keep the scroll positions and single observation of a submission. */
    private class Submission(restoredKey: String? = null, restoredOrdinary: Boolean = false) {
        val key: String by lazy { restoredKey ?: java.util.UUID.randomUUID().toString() }
        private var began = false
        private var observation: ((Int) -> Unit)? = null
        /** Begun where nothing goes in the recap form, here or before the page was made again:
         *  the saved words carry it, so asking again for them later stays ordinary. */
        @Volatile var ordinary = restoredOrdinary
            private set

        fun begin(query: String, observe: (String, Boolean) -> Observation?): Boolean {
            if (began) return false
            began = true
            val observed = observe(query, ordinary)
            if (observed?.ordinary == true) ordinary = true
            observation = observed?.finish
            return true
        }

        fun finish(count: Int) {
            val complete = observation
            observation = null
            complete?.invoke(count)
        }
    }

    private data class Ask(
        val query: String,
        val serial: Long,
        val now: Boolean = false,
        val submission: Submission = Submission(),
    )

    private var serials = 0L
    private val typed = MutableStateFlow(Ask("", 0))
    /** The last ask carried through to an answer or a failure. */
    @Volatile private var done = -1L
    private val now = MutableStateFlow(SearchState())
    val state: StateFlow<SearchState> = now.asStateFlow()
    private val begunNow = MutableStateFlow<Begun?>(null)
    /** For the page to save with the words: the submission last begun, and whether it is ordinary. */
    internal val begun: StateFlow<Begun?> = begunNow.asStateFlow()

    init {
        // Given a scope, it runs in it for as long as the scope lasts (the tests).
        scope?.launch { run() }
    }

    /** Searches as asked, for as long as this runs. */
    suspend fun run() {
        typed
            // Clearing the box, or trying again, is acted on at once; words wait for the
            // typing to pause.
            .debounce { if (it.query.isBlank() || it.now || instant()) 0 else waitMillis }
            .collectLatest { ask -> if (ask.serial != done) carryOut(ask) }
    }

    /** When the words in the box last changed (System.nanoTime), for timing how soon what
     *  they found is shown. */
    @Volatile var typedAt = 0L
        private set

    /** The words in the box now. */
    fun type(text: String) = type(text, restoredKey = null)

    internal val submissionKey: String? get() = typed.value.takeIf { it.query.isNotBlank() }?.submission?.key

    /** Whether the words in the box were begun where nothing goes in the recap form. */
    internal val submissionOrdinary: Boolean get() = typed.value.takeIf { it.query.isNotBlank() }?.submission?.ordinary == true

    /** Recreating a page may ask again using the identity saved with these words, and in the
     *  ordinary form when they were begun so. */
    internal fun type(text: String, restoredKey: String?, restoredOrdinary: Boolean = false) {
        val query = text.trim()
        if (query == typed.value.query) return
        typedAt = System.nanoTime()
        typed.value = Ask(query, ++serials, submission = Submission(restoredKey, restoredOrdinary))
        // A reply stops taking actions as soon as another query is submitted. A later
        // request for the old words gets its own reply; only the page controls retention.
        now.value = SearchState(query, searching = query.isNotBlank())
    }

    /** Asks again for the words shown, after a failure. */
    fun retry() = askAgain(newSubmission = true)

    /** The library changed under the same submitted search. Keep its displayed result current. */
    fun libraryChanged() = askAgain(newSubmission = false)

    private fun askAgain(newSubmission: Boolean) {
        val ask = typed.value
        if (ask.query.isBlank()) return
        val submission = if (newSubmission) Submission() else ask.submission
        typed.value = Ask(ask.query, ++serials, now = true, submission = submission)
        now.update { if (it.query == ask.query) it.copy(searching = true, failed = null) else it }
    }

    private suspend fun carryOut(ask: Ask) {
        val query = ask.query
        if (query.isBlank()) {
            now.value = SearchState()
            done = ask.serial
            return
        }
        now.update { if (it.query == query) it.copy(searching = true, failed = null) else it }
        if (ask.submission.begin(query, observe)) begunNow.value = Begun(ask.submission.key, ask.submission.ordinary)
        // Never project optional matches onto a fallback answer or across a copy change.
        val copy = snapshot()
        val found = try {
            search(query)
        } catch (e: ApiError) {
            done = ask.serial
            if (typed.value.serial == ask.serial) {
                now.update { it.copy(searching = false, failed = Failure(query, e)) }
            }
            finish(ask, 0)
            return
        }
        done = ask.serial
        if (typed.value.serial == ask.serial) {
            val whole = copy?.takeIf { it.complete && it === snapshot() }
            now.value = SearchState(query, Results(query, found, ask.submission.key, whole))
        }
        finish(ask, found.songs.size + found.albums.size + found.artists.size)
    }

    private fun finish(ask: Ask, count: Int) {
        val latest = typed.value
        // An automatic replacement has already been requested. It owns the final count
        // even if the previous search returned before cancellation reached it.
        if (latest.serial == ask.serial || latest.submission !== ask.submission) {
            ask.submission.finish(count)
        }
    }

    companion object {
        const val WAIT_MILLIS = 250L
    }
}

/** The kinds a search can be narrowed to, as its chips name them (Windows'
 *  `SEARCH_FILTERS`): All, Songs, Artists, Albums, Playlists. */
enum class SearchKind { ALL, SONGS, ARTISTS, ALBUMS, PLAYLISTS }

/** What a search page shows with one of its chips chosen. */
data class SearchView(
    /** An artist matches the words better than any song: the artists go above the songs
     *  (Windows' `artist_first`). */
    val artistsFirst: Boolean = false,
    val songs: List<Song> = emptyList(),
    /** More songs than are shown: "Show all" leads to the Songs chip. */
    val moreSongs: Boolean = false,
    val artists: List<Artist> = emptyList(),
    val albums: List<Album> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
) {
    val isEmpty: Boolean get() = songs.isEmpty() && artists.isEmpty() && albums.isEmpty() && playlists.isEmpty()

    companion object {
        /** Songs "All" shows before "Show all", as on Windows. */
        const val TOP_SONGS = 4

        /**
         * Arranges what was found as Windows does (`search` and `search_view` in
         * src/pages.rs): under "All", the top few songs, then artists, albums and the
         * playlists whose names match, an artist who matches the words better than any song
         * coming first; under any other chip, that kind in full. `pinned` are the playlists
         * pinned, in the order they were pinned.
         */
        fun of(query: String, found: Found, playlists: List<Playlist>, kind: SearchKind, pinned: List<String> = emptyList()): SearchView {
            // In Windows' order, not the server's: pinned first, then by name.
            val matching = SearchRank.playlistsMatching(query, SearchRank.playlistsInOrder(playlists, pinned))
            return when (kind) {
                SearchKind.ALL -> SearchView(
                    // As the phone's own search found it, over everything it rated; the
                    // server's search says nothing of it, so it is judged from what came back.
                    artistsFirst = found.artistFirst ?: SearchRank.artistFirst(query, found.songs, found.artists),
                    songs = found.songs.take(TOP_SONGS),
                    moreSongs = found.songs.size > TOP_SONGS,
                    artists = found.artists,
                    albums = found.albums,
                    playlists = matching,
                )
                SearchKind.SONGS -> SearchView(songs = found.songs)
                SearchKind.ARTISTS -> SearchView(artists = found.artists)
                SearchKind.ALBUMS -> SearchView(albums = found.albums)
                SearchKind.PLAYLISTS -> SearchView(playlists = matching)
            }
        }
    }
}
