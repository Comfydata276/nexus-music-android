package org.medianexus.music.requests

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.medianexus.music.core.AlbumPage
import org.medianexus.music.core.Asking
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.core.KeptSuggestions
import org.medianexus.music.core.LibraryLists
import org.medianexus.music.core.LidarrAt
import org.medianexus.music.core.Outcome
import org.medianexus.music.core.Outside
import org.medianexus.music.core.OutsideArtist
import org.medianexus.music.core.Pending
import org.medianexus.music.core.Popular
import org.medianexus.music.core.Suggestion
import org.medianexus.music.core.Waiting
import org.medianexus.music.core.Words
import org.medianexus.music.nexus.AppScope

sealed interface Found<out T> {
    data class Got<T>(val value: T, val connection: Long = 0) : Found<T>
    data class Not(val why: String) : Found<Nothing>
}

data class Said(val done: Boolean, val words: String, val stale: Boolean = false)

/** An accepted hand request keeps its original job. This continuation can
 * only read After. The foreground and endpoint are checked on every turn. */
internal suspend fun followAlbum(job: Long, ready: suspend () -> Unit, after: suspend (Long) -> Said?): Said {
    while (true) {
        ready()
        after(job)?.let { return it }
        kotlinx.coroutines.delay(QUEUE_ELSEWHERE_MILLIS)
    }
}

/** One set of offers per Nexus session. A row keeps its original endpoint identity so it
 * cannot submit a change after account or access changes. */
/** How long, at most, the list of what was asked for waits for the phone's first library copy. */
internal const val LIBRARY_HOLD_MILLIS = 20_000L

/** Phone-only wording for an album request interrupted before it left the phone. */
internal const val REQUEST_INTERRUPTED = "That request was interrupted. Ask again."

/** Matches core's `Asking::Already` sentence (`core/src/requests.rs`) when no album offer is cached. */
internal const val ALREADY_ASKED = "That one has already been asked for."

private const val MAX_ACCEPTED_ALBUMS = 256

class RequestsPages internal constructor(
    private val router: RequestsRouter,
    private val person: String,
    private val home: String?,
    scope: CoroutineScope,
    dir: File,
    library: Flow<LibraryLists>,
    private val played: () -> List<Core.Played>,
    private val similar: suspend (String) -> List<String>,
    private val note: (String) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    underWayGoing: StateFlow<Set<String>> = MutableStateFlow(emptySet()),
    ownAlbumsNow: (Long) -> Set<String> = { emptySet() },
    private val onAlbumRequested: (String, Long) -> Unit = { _, _ -> },
    private val onAlbumUnrequested: (String, Long) -> Unit = { _, _ -> },
) {
    internal val serverBatch = ServerBatch(dir)
    internal val queue = RequestsQueue(
        person, scope,
        liveTarget = router.liveEndpoint.map { it?.let(::EndpointQueueTarget) }.stateIn(scope, SharingStarted.Eagerly, router.liveEndpoint.value?.let(::EndpointQueueTarget)),
        currentScope = router.access.map { it.scope }.stateIn(scope, SharingStarted.Eagerly, router.access.value.scope),
        front = router.front, interactive = router.interactive, requestsPage = router.requestsPage,
        ownWork = combine(underWayGoing, serverBatch.state) { going, batch -> going.isNotEmpty() || batch.working || batch.pending },
        read = { target -> parseQueueReply(Core.nexusRequestsQueue((target as EndpointQueueTarget).endpoint)) },
        onRecovered = router::refresh,
        ownAlbumsNow = ownAlbumsNow,
        onAlbumsRequested = ::handleRequestedAlbums,
        onAlbumsFailed = ::handleFailedAlbums,
    )
    private val suggestionsFile = Kept(File(dir, "nexus-requests-suggestions.json"), KeptSuggestions.serializer(), KeptSuggestions(), note)
    private var suggested: KeptSuggestions? = null
    private val turn = Mutex()
    private val looking = Mutex()
    private val suggestionsNow = MutableStateFlow<List<Suggestion>>(emptyList())
    val suggestions = suggestionsNow.asStateFlow()

    private var place: Long? = null
    private var closed = false
    private var shownUnder = 0L
    private val shownPending = HashMap<Long, Pending>()
    @Volatile private var haveLibrary = false
    private val placedNow = MutableStateFlow(0)

    private var holdEnds = 0L
    private var acceptedUnder = 0L
    private var acceptanceEpoch = 0L
    private val acceptedAlbums = LinkedHashMap<String, Long>()

    private fun currentAcceptanceEpoch(): Long = synchronized(this) { acceptanceEpoch }

    private fun recordAcceptedLocked(album: String, connection: Long) {
        if (album.isEmpty() || connection == 0L) return
        if (acceptedUnder != connection) {
            acceptedUnder = connection
            acceptedAlbums.clear()
        }
        acceptanceEpoch++
        acceptedAlbums.remove(album)
        acceptedAlbums[album] = acceptanceEpoch
        while (acceptedAlbums.size > MAX_ACCEPTED_ALBUMS) {
            val it = acceptedAlbums.entries.iterator()
            it.next()
            it.remove()
        }
    }

    private fun forgetAcceptedLocked(album: String, connection: Long, maxEpoch: Long = Long.MAX_VALUE): Boolean {
        if (album.isEmpty() || acceptedUnder != connection) return false
        val recorded = acceptedAlbums[album] ?: return false
        if (recorded > maxEpoch) return false
        acceptedAlbums.remove(album)
        return true
    }

    private fun forgetUnrequested(connection: Long, releases: Collection<String>, startedAt: Long) {
        if (releases.isEmpty() || connection == 0L) return
        val (handle, toUnmark, forgotten) = synchronized(this) {
            if (closed) return
            val unmark = releases.filter { release ->
                release.isNotEmpty() && !(acceptedUnder == connection && (acceptedAlbums[release] ?: 0L) > startedAt)
            }
            val removed = unmark.filter { forgetAcceptedLocked(it, connection, startedAt) }
            Triple(place, unmark, removed)
        }
        if (handle != null) {
            for (release in toUnmark) runCatching { Core.marked(handle, release, false, connection) }
        }
        for (release in forgotten) onAlbumUnrequested(release, connection)
    }

    private fun handleFailedAlbums(connection: Long, releases: List<String>) {
        // A visible failure for a release on this connection supersedes any older cached acceptance.
        val (handle, forgotten) = synchronized(this) {
            if (closed) return
            place to releases.filter { forgetAcceptedLocked(it, connection) }
        }
        if (handle != null) {
            for (release in releases) runCatching { Core.marked(handle, release, false, connection) }
        }
        for (release in forgotten) onAlbumUnrequested(release, connection)
    }

    private fun isAccepted(album: String, connection: Long): Boolean = synchronized(this) {
        !closed && connection != 0L && acceptedUnder == connection && album in acceptedAlbums
    }

    internal fun alreadyRequested(album: String, connection: Long): String? {
        if (album.isEmpty() || connection == 0L) return null
        val handle = synchronized(this) {
            if (closed) return null
            if (acceptedUnder == connection && album in acceptedAlbums) return ALREADY_ASKED
            val endpoint = router.forPerson(person)
            if (endpoint == null || endpoint.identity != connection) return null
            place
        } ?: return null
        val fresh = runCatching { Core.asking(handle, album, "", "", "", "", connection) }.getOrNull()
        return (fresh as? Asking.Already)?.said
    }

    /** How many library copies have been given to core (0: none yet): an open Requests page
     *  reads what was asked for again at each, so what has arrived moves to "Arrived" at once. */
    val libraryPlaced: StateFlow<Int> = placedNow.asStateFlow()

    /** Waits for the phone's first library copy (true once it is in), so an album that has
     *  arrived isn't drawn as on its way first and then moved: for [hold] at most, counted
     *  from the first wait, so a copy that can't be had (no music server) holds the list once. */
    internal suspend fun libraryIn(hold: Long = LIBRARY_HOLD_MILLIS): Boolean {
        if (placedNow.value > 0) return true
        val now = System.nanoTime() / 1_000_000
        val ends = synchronized(this) { holdEnds.takeIf { it != 0L } ?: (now + hold).also { holdEnds = it } }
        return kotlinx.coroutines.withTimeoutOrNull((ends - now).coerceAtLeast(0)) { placedNow.first { it > 0 } } != null
    }

    init {
        scope.launch(Dispatchers.IO) {
            library.collectLatest { lists ->
                val handle = ready() ?: return@collectLatest
                try {
                    Core.placeLibrary(handle, lists)
                    haveLibrary = lists.albums.isNotEmpty() || lists.songs.isNotEmpty()
                    placedNow.value += 1
                } catch (failure: org.medianexus.music.core.CoreException) {
                    if (synchronized(this@RequestsPages) { !closed }) throw failure
                }
            }
        }
    }

    internal suspend fun followBatches(onError: (String) -> Unit = {}) {
        val endpoint = router.forPerson(person) ?: return
        serverBatch.follow(EndpointQueueTarget(endpoint), queue::refresh, { if (endpoint.active()) { note(it); onError(it) } }, router::refresh)
    }

    internal fun submitBatch(songs: String, singles: Boolean): String? {
        val endpoint = router.forPerson(person) ?: return RequestsWords["unavailable"]
        return serverBatch.submit(EndpointQueueTarget(endpoint), songs, singles)
    }

    internal fun batchVisible(scope: AppScope?): Boolean =
        scope != null && router.access.value.scope == scope && scope.person == person

    private fun handleRequestedAlbums(connection: Long, releases: List<String>) {
        val handle = synchronized(this) {
            if (closed) return
            for (release in releases) recordAcceptedLocked(release, connection)
            place
        }
        for (release in releases) {
            if (handle != null) runCatching { Core.marked(handle, release, true, connection) }
            onAlbumRequested(release, connection)
        }
    }

    internal fun close() {
        val handle = synchronized(this) {
            closed = true
            acceptedAlbums.clear()
            acceptedUnder = 0L
            place.also { place = null }
        }
        if (handle != null) Core.placeClose(handle)
    }

    private fun ready(): Long? = synchronized(this) {
        if (closed) null else place ?: Core.placeOpen().also { place = it }
    }

    private fun current(at: LidarrAt): Boolean = router.forPerson(person)?.identity == at.connection

    private fun connected(): Triple<LidarrAt?, Long, String> {
        val endpoint = router.forPerson(person) ?: return Triple(null, 0, RequestsWords["unavailable"])
        val at = LidarrAt.server(endpoint, endpoint.identity, home)
        val handle = ready() ?: return Triple(null, 0, RequestsWords["unavailable"])
        synchronized(this) {
            if (shownUnder > at.connection) return Triple(null, 0, RequestsWords["changed"])
            if (shownUnder != at.connection) {
                shownUnder = at.connection
                shownPending.clear()
            }
        }
        return Triple(at, handle, "")
    }

    private val changed get() = Said(false, RequestsWords["changed"], stale = true)

    /** `failed`: what a failure says (a search says core's `COULD_NOT_LOOK`). A stop the
     *  caller didn't ask for (the library said "stopped" while the caller still waits) is a
     *  failure too, never left unanswered. */
    private suspend fun <T> page(
        shown: (T) -> Unit = {},
        failed: String = RequestsWords["unavailable"],
        ask: suspend (LidarrAt, Long) -> Outcome<T>,
    ): Found<T> =
        withContext(Dispatchers.IO) {
            val (at, place, why) = connected()
            if (at == null) return@withContext Found.Not(why)
            val outcome = try {
                ask(at, place)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Outcome.Failed(failed)
            }
            if (!current(at)) throw CancellationException("Requests endpoint changed")
            when (outcome) {
                is Outcome.Got -> {
                    shown(outcome.value)
                    Found.Got(outcome.value, at.connection)
                }
                is Outcome.Failed -> Found.Not(outcome.why)
                Outcome.Stopped -> if (coroutineContext.isActive) Found.Not(failed) else throw CancellationException("Requests stopped")
            }
        }

    suspend fun search(query: String, soFar: (Outside) -> Unit = {}): Found<Outside> = searchShowing(query) { soFar(it.value) }

    /** Requests are to be checked again now: a search was told they are switched off. */
    fun recheck() = router.refresh()

    suspend fun searchShowing(query: String, soFar: (Found.Got<Outside>) -> Unit): Found<Outside> {
        val startedAt = currentAcceptanceEpoch()
        fun reconcile(outside: Outside, connection: Long) {
            if (!outside.marksReady) return
            val open = buildList {
                for (offer in outside.albums) if (!offer.requested && offer.album.isNotEmpty()) add(offer.album)
                for ((song, marked) in outside.songs) if (!marked && song.album.isNotEmpty()) add(song.album)
            }
            forgetUnrequested(connection, open, startedAt)
        }
        return page(failed = Core.say("requests.could_not_look")) { at, place ->
            Core.pageSearch(at, place, query) {
                if (current(at)) {
                    reconcile(it, at.connection)
                    soFar(Found.Got(it, at.connection))
                }
            }
        }.also { result ->
            if (result is Found.Got) reconcile(result.value, result.connection)
        }
    }

    // (These pages don't ask again by themselves, so a failure says "couldn't look", with
    // Try again, never "…will retry". The list of what's on its way does: every 30 s.)
    suspend fun artist(id: String): Found<OutsideArtist> {
        val startedAt = currentAcceptanceEpoch()
        return page(failed = Core.say("requests.could_not_look")) { at, place -> Core.pageArtist(at, place, id) }.also { result ->
            if (result is Found.Got && !result.value.failed) {
                val open = (result.value.albums + result.value.smaller)
                    .filter { !it.offer.requested && !it.arrived && it.library == null && it.offer.album.isNotEmpty() }
                    .map { it.offer.album }
                forgetUnrequested(result.connection, open, startedAt)
            }
        }
    }

    suspend fun popular(id: String, name: String): Found<Popular> {
        val startedAt = currentAcceptanceEpoch()
        return page(failed = Core.say("requests.could_not_look")) { at, place -> Core.pageArtistPopular(at, place, id, name) }.also { result ->
            if (result is Found.Got) {
                val open = result.value.songs.filter { (song, requested) -> !requested && song.album.isNotEmpty() }.map { it.first.album }
                forgetUnrequested(result.connection, open, startedAt)
            }
        }
    }

    suspend fun album(id: String): Found<AlbumPage> {
        val startedAt = currentAcceptanceEpoch()
        return page(failed = Core.say("requests.could_not_look")) { at, place -> Core.pageAlbum(at, place, id) }.also { result ->
            if (result is Found.Got) {
                val found = result.value as? AlbumPage.Found
                if (found != null && !found.album.offer.requested && found.album.offer.album.isNotEmpty()) {
                    forgetUnrequested(result.connection, listOf(found.album.offer.album), startedAt)
                }
            }
        }
    }

    suspend fun onTheirWay(history: (Found.Got<Waiting>) -> Unit = {}): Found<Waiting> {
        var asked: LidarrAt? = null
        return page(shown = { waiting ->
            // (What can be taken off the list is what this very connection has just listed.)
            val entries = waiting.pending.map { it.first }.filter(waiting::canRemove).associateBy { it.id }
            synchronized(this) {
                if (asked?.connection == shownUnder) {
                    shownPending.clear()
                    shownPending += entries
                }
            }
        }) { at, place ->
            asked = at
            libraryIn()
            Core.pageOnTheirWay(at, place) { if (current(at)) history(Found.Got(it, at.connection)) }
        }
    }

    // ---- asking ------------------------------------------------------------------------------------

    suspend fun asking(album: String, title: String, by: String = "", song: String = "", kind: String = "", connection: Long): Asking = withContext(Dispatchers.IO) {
        val (at, place, why) = connected()
        when {
            at == null -> Asking.Refused(why, stale = false)
            connection != at.connection -> Asking.Refused(RequestsWords["changed"], stale = true)
            else -> {
                val fromCore = Core.asking(place, album, title, by, song, kind, connection)
                if (fromCore is Asking.Ask && isAccepted(album, connection)) Asking.Already(ALREADY_ASKED) else fromCore
            }
        }
    }

    fun askingFor(title: String): String = Words.askingFor(title)

    suspend fun request(album: String, title: String, connection: Long): Said = withContext(Dispatchers.IO) {
        val (at, place, why) = connected()
        if (at == null) return@withContext Said(false, why)
        if (connection != at.connection) return@withContext changed
        val begun = Core.request(at, place, album)
        val success = Said(true, Words.askedFor(title))
        suspend fun ready() {
            combine(router.access, router.liveEndpoint) { access, live ->
                if (access.endpoint?.identity != connection) throw CancellationException("Requests endpoint changed")
                live?.identity == connection && live.active()
            }.first { it }
        }
        try {
            val answer = begun.done.await()
            val stoppedJob = if (answer is Outcome.Stopped) {
                ready()
                queue.state.value.liveAlbumRows(connection).firstOrNull { it.release == album }?.job
                    ?: return@withContext Said(false, REQUEST_INTERRUPTED)
            } else null
            ready()
            val follow = stoppedJob ?: (answer as? Outcome.Got)?.value?.follow
            val said = when {
                follow != null -> followAlbum(follow, ::ready) { number ->
                    val endpoint = router.forPerson(person)?.takeIf { it.identity == connection } ?: return@followAlbum null
                    val reply = try {
                        Core.nexusRequest(endpoint, "album_progress") { put("job", number) }
                    } catch (_: CoreHttp.Busy) { return@followAlbum null }
                    fun flag(name: String) = reply[name]?.jsonPrimitive?.booleanOrNull == true
                    when {
                        flag("requested") -> success
                        "failed" in reply -> Said(false, reply.getValue("failed").jsonPrimitive.content)
                        flag("working") || flag("temporary") || flag("busy") || flag("stopped") -> null
                        else -> Said(false, reply["error"]?.jsonPrimitive?.contentOrNull ?: RequestsWords["unavailable"], stale = flag("missing"))
                    }
                }
                answer is Outcome.Got -> success
                answer is Outcome.Failed -> Said(false, answer.why)
                else -> throw CancellationException("Requests stopped")
            }
            ready()
            if (said.done) {
                synchronized(this@RequestsPages) { recordAcceptedLocked(album, connection) }
                Core.marked(place, album, true, connection)
            }
            said
        } catch (e: CancellationException) {
            begun.stop()
            throw e
        } catch (_: Exception) {
            if (!current(at)) throw CancellationException("Requests stopped")
            Said(false, RequestsWords["unavailable"])
        } finally {
            if (current(at)) queue.pageRefreshed()
        }
    }

    suspend fun adding(name: String, open: Int): Pair<String, String> = withContext(Dispatchers.IO) { Core.adding(name, open) }

    private suspend fun serverChange(
        begun: CoreHttp.Begun<out Outcome<*>>,
        at: LidarrAt,
        words: String,
        done: suspend () -> Unit,
    ): Said = try {
        val answer = begun.done.await()
        if (!current(at)) throw CancellationException("stopped")
        when (answer) {
            is Outcome.Got -> { done(); Said(true, words) }
            is Outcome.Failed -> Said(false, answer.why)
            Outcome.Stopped -> throw CancellationException("stopped")
        }
    } catch (e: CancellationException) {
        begun.stop()
        throw e
    } catch (_: Exception) {
        if (!current(at)) throw CancellationException("stopped")
        Said(false, RequestsWords["unavailable"])
    }

    fun addingNow(name: String): String = Words.addingNow(name)

    suspend fun addArtist(id: String, name: String, connection: Long): Said = withContext(Dispatchers.IO) {
        val (at, place, why) = connected()
        if (at == null) return@withContext Said(false, why)
        if (connection != at.connection) return@withContext changed
        val begun = Core.addArtist(at, place, id, name)
        serverChange(begun, at, Words.added(name)) {
            turn.withLock { forgetSuggestion(place, id) }
        }
    }

    suspend fun cancel(entry: org.medianexus.music.core.Pending, connection: Long): Said = withContext(Dispatchers.IO) {
        val (at, place, why) = connected()
        if (at == null) return@withContext Said(false, why)
        val (id, title) = entry.id to entry.title
        // Lidarr's own number means another album on another Lidarr, and can come to mean
        // another on the same one: besides coming from a row of this connection, the row
        // must be **the entry this very connection's list last showed** under it.
        val listed = synchronized(this@RequestsPages) { shownPending[id].takeIf { shownUnder == at.connection } }
        val same = listed != null && listed.album == entry.album && listed.title == entry.title && listed.artist == entry.artist
        if (!same || connection != at.connection) return@withContext changed
        val begun = Core.cancelling(at, id, entry.album)
        serverChange(begun, at, Words.offTheList(title)) {
            val removed = synchronized(this@RequestsPages) { forgetAcceptedLocked(entry.album, at.connection) }
            if (removed) onAlbumUnrequested(entry.album, at.connection)
            Core.marked(place, entry.album, false, at.connection)
        }
    }

    private fun keptSuggestions(): KeptSuggestions = suggested ?: (suggestionsFile.read() ?: KeptSuggestions()).also {
        suggested = it
    }

    private fun keepSuggestions(value: KeptSuggestions) {
        suggested = value
        suggestionsFile.read()
        suggestionsFile.write(value)
    }

    private fun forgetSuggestion(place: Long, id: String) {
        val read = Core.discoverKept(place, keptSuggestions(), clock(), forget = id)
        if (read.changed) keepSuggestions(read.kept)
        suggestionsNow.value = read.shown
    }

    suspend fun suggest(): List<Suggestion> = withContext(Dispatchers.IO) {
        val (at, place, _) = connected()
        if (at == null) return@withContext emptyList()
        val read = turn.withLock { Core.discoverKept(place, keptSuggestions(), clock()) }
        suggestionsNow.value = read.shown
        if (read.fresh || !haveLibrary || !looking.tryLock()) return@withContext read.shown
        try {
            val favourites = Core.discoverFavourites(played())
            // Four questions at a time, so the music server isn't leaned on (as on Windows).
            val alike = ArrayList<Pair<String, List<String>>>()
            for (group in favourites.chunked(4)) {
                val answers = coroutineScope { group.map { (id, _) -> async { runCatching { similar(id) }.getOrElse { if (it is CancellationException) throw it else emptyList() } } }.awaitAll() }
                alike += group.map { it.second }.zip(answers)
            }
            when (val found = Core.discoverLook(at, place, alike, clock())) {
                is Outcome.Got -> turn.withLock {
                    keepSuggestions(found.value)
                    Core.discoverKept(place, found.value, clock()).shown.also { suggestionsNow.value = it }
                }
                // (Not kept: what was there before stands, and is tried again next time.)
                else -> read.shown
            }
        } finally {
            looking.unlock()
        }
    }
}
