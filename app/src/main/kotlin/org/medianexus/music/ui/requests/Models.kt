package org.medianexus.music.ui.requests

import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import org.medianexus.music.core.Outside
import org.medianexus.music.core.OutsideArtist
import org.medianexus.music.core.Popular
import org.medianexus.music.core.Waiting
import org.medianexus.music.requests.Found

// What the screens of requests hold while they are shown, as plain Kotlin so it can be
// tested on its own. Each asks only while its `run` runs, which the screen does for as long
// as it is on screen and the app is in front: leaving it cancels what it asked for (the
// requests in flight are cut off, and nothing is delivered). Asking for an album, adding an
// artist and taking one off the list are not looks, and are not here: they outlive the page
// (see `Asker` in `Here.kt`).

/**
 * "Not in your library" under a search: what is found beyond the library for the words in
 * the box, filling in as more of it is known. It waits for the typing to pause (each look
 * costs questions of MusicBrainz and Lidarr), and typing again, or clearing the box, stops
 * the look under way. Whatever the library hands over afterwards for a look that has been
 * left (`soFar` comes on one of its threads, and can come once more just after a stop) is
 * dropped. A look that finished is not asked again for the same words when the page comes
 * back ([kept]).
 */
class OutsideSearch(
    private val find: suspend (String, (Found.Got<Outside>) -> Unit) -> Found<Outside>,
    private val waitMillis: Long = WAIT_MILLIS,
    kept: State? = null,
    /** What a look says when it ended without an answer nobody stopped (core's
     *  `COULD_NOT_LOOK`). */
    private val couldNotLook: String = "",
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    /** Where the look for `query` stands: what has been found so far (null before anything
     *  is), whether it has finished, and why not, in the library's sentence, if it failed.
     *  `connection` is the connection to Lidarr that `found` was found under: what goes
     *  back with anything pressed in it. */
    data class State(
        val query: String = "", val found: Outside? = null, val done: Boolean = false, val why: String? = null,
        val connection: Long = 0, private val confirmed: Set<String> = emptySet(),
        internal val revision: Long = 0L,
    ) {
        val canAsk: Boolean get() = why == null && found?.marksReady == true && !found.off
        internal val confirmedCount: Int get() = confirmed.size

        // A one-time history reply can predate the press. Match the release even if
        // only a song from it has appeared, or before the first result has arrived.
        internal fun requested(album: String, under: Long, rev: Long = 0L): State {
            if (album.isEmpty()) return this
            val nextRev = if (rev > revision) rev else revision
            if (found == null) {
                if (done || query.isEmpty()) return this
                if (connection != 0L && under != connection) return this
                return copy(connection = under, confirmed = boundedAdd(album), revision = nextRev)
            }
            if (under != connection) return this
            if (done) {
                if (!found.containsRelease(album)) return this
                val applied = show(found, under, extra = setOf(album))
                return if (found.marksReady) applied.copy(confirmed = emptySet(), revision = nextRev)
                else applied.copy(confirmed = boundedAdd(album), revision = nextRev)
            }
            return copy(confirmed = boundedAdd(album), revision = nextRev).show(found, under)
        }

        internal fun unrequested(album: String, under: Long): State {
            if (album.isEmpty() || under != connection) return this
            val trimmed = confirmed - album
            val current = found ?: return if (trimmed.size == confirmed.size) this else copy(confirmed = trimmed)
            if (!current.containsRelease(album)) return if (trimmed.size == confirmed.size) this else copy(confirmed = trimmed)
            val updated = current.copy(
                albums = current.albums.map { if (it.album == album) it.copy(requested = false) else it },
                songs = current.songs.map { (song, marked) -> if (song.album == album) song to false else song to marked },
            )
            return copy(found = updated, confirmed = trimmed)
        }

        internal fun show(answer: Outside, under: Long, extra: Set<String> = emptySet(), atRevision: Long = 0L): State {
            val keep = if (connection == 0L || connection == under) confirmed else emptySet()
            val apply = if (extra.isEmpty()) keep else keep + extra
            val shown = if (apply.isEmpty() || !answer.marksReady) answer else answer.copy(
                albums = answer.albums.map { if (it.album in apply) it.copy(requested = true) else it },
                songs = answer.songs.map { (song, marked) -> song to (marked || song.album in apply) },
            )
            return copy(found = shown, connection = under, confirmed = keep, revision = maxOf(revision, atRevision))
        }

        internal fun finished(answer: Outside, under: Long, atRevision: Long = 0L): State {
            val shown = show(answer, under, atRevision = atRevision)
            val trimmed = if (answer.marksReady) emptySet() else shown.confirmed.filterTo(LinkedHashSet()) { answer.containsRelease(it) }
            return shown.copy(done = true, why = null, confirmed = trimmed)
        }

        private fun Outside.containsRelease(album: String): Boolean =
            albums.any { it.album == album } || songs.any { it.first.album == album }

        private fun boundedAdd(album: String): Set<String> {
            if (album in confirmed) return confirmed
            val next = LinkedHashSet<String>(minOf(confirmed.size + 1, MAX_CONFIRMED))
            val skip = (confirmed.size + 1 - MAX_CONFIRMED).coerceAtLeast(0)
            var index = 0
            for (item in confirmed) {
                if (index++ >= skip) next += item
            }
            next += album
            return next
        }

        val looking: Boolean get() = query.isNotEmpty() && !done

        /** Finished, and every lookup worked: the only look kept and shown again as it is. */
        val whole: Boolean get() = done && why == null && found?.failed == false

        /** Finished without all of it: "Try again" is offered (not for a lasting refusal). */
        val retry: Boolean get() = done && (why != null || found?.retry == true)

        /** What is said under "Not in your library": why it failed, before what was found. */
        val note: String? get() = (if (done) why else null) ?: found?.note?.takeIf { it.isNotEmpty() }

        /** Whether it is shown under a chip: still looking, something of that kind found, or a
         *  failure, which every chip says (never "No albums found" for a failed look). */
        fun shownUnder(kind: org.medianexus.music.ui.search.SearchKind): Boolean {
            if (kind == org.medianexus.music.ui.search.SearchKind.PLAYLISTS || query.isEmpty()) return false
            if (looking || kind == org.medianexus.music.ui.search.SearchKind.ALL || retry || found?.failed == true) return true
            val found = found ?: return false
            return when (kind) {
                org.medianexus.music.ui.search.SearchKind.SONGS -> found.songs.isNotEmpty()
                org.medianexus.music.ui.search.SearchKind.ARTISTS -> found.artists.isNotEmpty()
                org.medianexus.music.ui.search.SearchKind.ALBUMS -> found.albums.isNotEmpty()
                else -> false
            }
        }
    }

    private data class Ask(val query: String, val at: Long?, val serial: Long, val immediate: Boolean = false)

    private val now = MutableStateFlow(kept?.takeIf { it.whole } ?: State())
    private val typed = MutableStateFlow(Ask(now.value.query, null, 0))
    @Volatile private var revisionReader: () -> Long = { 0L }
    val state: StateFlow<State> = now.asStateFlow()

    internal fun bindRevision(reader: () -> Long) {
        revisionReader = reader
    }

    fun type(text: String) {
        val query = text.trim()
        if (query == typed.value.query) return
        now.value = State(query, revision = revisionReader())
        typed.value = Ask(query, elapsed(), typed.value.serial + 1)
    }

    fun requested(album: String, under: Long, rev: Long = 0L) = now.update { it.requested(album, under, rev) }

    fun unrequested(album: String, under: Long) = now.update { it.unrequested(album, under) }

    fun again(tryAgain: Boolean = false) {
        val ask = typed.value
        if (ask.query.isEmpty()) return
        now.update {
            if (tryAgain) State(ask.query)
            else State(ask.query, it.found, connection = it.connection)
        }
        typed.value = Ask(ask.query, elapsed(), ask.serial + 1, immediate = true)
    }

    suspend fun run() {
        typed.collectLatest { ask ->
            if (ask.query.isEmpty() || now.value.whole) return@collectLatest
            try {
                if (!ask.immediate) delay(waitMillis)
                look(ask)
            } finally {
                // On leaving the page the operation stops. A return gets a new
                // budget, never an unfinished set of cards from the old operation.
                if (typed.value === ask && !now.value.done) {
                    now.value = State(ask.query)
                    typed.value = Ask(ask.query, null, ask.serial + 1)
                }
            }
        }
    }

    private suspend fun look(ask: Ask) {
        val start = ask.at ?: elapsed()
        val startedRevision = revisionReader()
        fun remaining() = PAGE_MILLIS - (elapsed() - start)
        val result = try {
            // CoreHttp.looking releases its caller on cancellation even when a
            // native worker is queued or still unwinding a blocked read.
            kotlinx.coroutines.withTimeoutOrNull(remaining()) {
                val worker = kotlinx.coroutines.currentCoroutineContext()
                find(ask.query) { part ->
                    now.update {
                        if (worker.isActive && typed.value === ask && it.query == ask.query && !it.done && remaining() > 0)
                            it.show(part.value, part.connection, atRevision = startedRevision) else it
                    }
                }
            }
        } catch (stopped: kotlinx.coroutines.CancellationException) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw stopped
            null
        }
        // The timer can be asleep too. Check elapsedRealtime again at delivery.
        if (!kotlinx.coroutines.currentCoroutineContext().isActive) return
        now.update {
            when {
                typed.value !== ask || it.query != ask.query -> it
                result == null || remaining() <= 0 -> it.copy(done = true, why = couldNotLook)
                result is Found.Got -> it.finished(result.value, result.connection, atRevision = startedRevision)
                else -> it.copy(done = true, why = (result as Found.Not).why)
            }
        }
    }

    companion object {
        /** How long the typing must pause before a look begins. */
        const val WAIT_MILLIS = 450L
        private const val PAGE_MILLIS = 90_000L
        internal const val MAX_CONFIRMED = 128
    }
}

/** Keep live progress and removal permissions until the new Pending answer arrives.
 * The earlier history answer alone cannot confer either. */
internal fun Waiting.withNewHistory(history: Waiting): Waiting {
    val shown = pending.mapTo(hashSetOf()) { it.first.album }
    val fresh = history.pending.filterNot { it.first.album in shown }
    if (fresh.isEmpty()) return this
    return copy(heading = history.heading, pending = fresh + pending, empty = "", failed = false)
}

/**
 * A page that is one call of `RequestsPages` (an album beyond the library, what is on its
 * way): asked when the page is shown, and again when the person pulls it down or something
 * done on it has changed what it says. What is shown stays while it is asked again; a
 * failure with something on show is said beside it, not in its place.
 */
class PageLoad<T>(
    private val mergePreview: (T, T) -> T = { shown, _ -> shown },
    private val ask: suspend ((Found.Got<T>) -> Unit) -> Found<T>,
) {
    /** What is shown (null until something is), why the last ask didn't come to anything
     *  (the library's sentence), and whether it is being asked. `connection` is the
     *  connection to Lidarr that `value` was found under: what goes back with anything
     *  pressed on the page. */
    data class State<T>(val value: T? = null, val why: String? = null, val asking: Boolean = true, val connection: Long = 0)

    private val asks = MutableStateFlow(0)
    private val now = MutableStateFlow(State<T>())
    val state: StateFlow<State<T>> = now.asStateFlow()

    /** Asks again (pulled down, "Try again", or after something done on the page). */
    fun again() {
        now.update { it.copy(asking = true) }
        asks.value++
    }

    suspend fun run() {
        asks.collectLatest {
            now.update { it.copy(asking = true) }
            val reading = kotlinx.coroutines.currentCoroutineContext()
            val found = ask { early ->
                now.update { was ->
                    if (!reading.isActive || !was.asking) was
                    else {
                        val old = was.value.takeIf { was.connection == early.connection }
                        State(old?.let { mergePreview(it, early.value) } ?: early.value, connection = early.connection)
                    }
                }
            }
            now.update {
                when (found) {
                    is Found.Got -> State(found.value, null, asking = false, connection = found.connection)
                    is Found.Not -> it.copy(why = found.why, asking = false)
                }
            }
        }
    }
}

/**
 * An artist beyond the library: their page, then, once it is on screen, the songs they are
 * most played for (the slow part, asked after). Until those have come there is room for
 * them (`popular` null); if there are none, or they couldn't be had, there is nothing.
 */
class OutsideArtistModel(
    private val page: suspend () -> Found<OutsideArtist>,
    private val popular: suspend (String) -> Found<Popular>,
) {
    data class State(
        val artist: OutsideArtist? = null,
        val why: String? = null,
        val asking: Boolean = true,
        /** Null while being asked; then what to show (with no songs, nothing). */
        val popular: Popular? = null,
        /** The connection to Lidarr the page was found under, and the one its most played
         *  songs were: what goes back with anything pressed in each. */
        val connection: Long = 0,
        val popularUnder: Long = 0,
    )

    private val asks = MutableStateFlow(0)
    private val now = MutableStateFlow(State())
    val state: StateFlow<State> = now.asStateFlow()

    fun again() {
        now.update { it.copy(asking = true) }
        asks.value++
    }

    suspend fun run() {
        asks.collectLatest {
            now.update { it.copy(asking = true) }
            when (val found = page()) {
                is Found.Not -> now.update { it.copy(why = found.why, asking = false, popular = it.popular ?: Popular()) }
                is Found.Got -> {
                    val artist = found.value
                    // (What was most played is kept while it is asked again: it doesn't
                    // change from one minute to the next.)
                    now.update { State(artist, null, asking = false, popular = it.popular, connection = found.connection, popularUnder = it.popularUnder) }
                    if (artist.failed || artist.name.isEmpty()) {
                        now.update { it.copy(popular = Popular()) }
                        return@collectLatest
                    }
                    val most = popular(artist.name) as? Found.Got
                    now.update { it.copy(popular = most?.value ?: Popular(), popularUnder = most?.connection ?: it.popularUnder) }
                }
            }
        }
    }
}
