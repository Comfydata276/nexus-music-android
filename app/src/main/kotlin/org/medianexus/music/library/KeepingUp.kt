package org.medianexus.music.library

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.medianexus.music.core.Core
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.Song
import org.medianexus.music.store.PageCache
import org.medianexus.music.store.PageSpec

/**
 * P76: the hearts and the person's own lists keeping up with the server by themselves, at the
 * pace core sets (`native/src/own.rs`: `likes::BarHeart`, `own_lists::Lists`). Nothing here
 * decides when to ask or which answer counts; it asks core, does what it says, and hands the
 * answers back.
 *
 * - **The heart of the song shown** on Now Playing and the mini player ([song]) is read with
 *   the server while the app is in front ([front]) and not offline: at once when the song
 *   changes, then every 30 s. What a reading says goes to [Likes] as the server's word of that
 *   song, asked at the time it was asked, so a press made here meanwhile wins.
 * - **An own list on screen** (Liked songs, a playlist, the list of playlists) is looked at
 *   again every 30 s while its page is on screen in front ([look]).
 *
 * One per signed-in account; [close] at sign-out, after which no answer to anything asked under
 * it is taken.
 */
class KeepingUp(
    private val pages: PageCache,
    private val likes: Likes,
    /** Reads one song from the server (`getSong`). */
    private val readSong: suspend (String) -> Song,
    private val offline: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    /** Core's clock: milliseconds that only go forward. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The clock [Likes] orders what it hears by. */
    private val wall: () -> Long = System::currentTimeMillis,
    /** Liked songs page spec for bulk peer hints (P84). */
    private val likedSpec: PageSpec<*>? = null,
    /** Bounded worker pool for hint-started reads so playback/steering workers stay free (P5). */
    private val hintIo: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
    /** P85: playlists list and single-playlist page specs, plus playing playlist route key. */
    private val playlistsSpec: (() -> PageSpec<*>)? = null,
    private val playlistSpec: ((String) -> PageSpec<*>)? = null,
    private val playingPlaylist: () -> String? = { null },
) {
    private val own = Core.ownOpen()
    @Volatile private var closed = false

    /** The id of the song whose heart Now Playing and the mini player draw; null when none is
     *  drawn or its id is not known yet. */
    val song = MutableStateFlow<String?>(null)

    /** The app is in front with the screen on. */
    val front = MutableStateFlow(false)

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val hintWake = Channel<Unit>(Channel.CONFLATED)
    private val hintLock = Any()
    private val onScreen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Bumped as each own-list reading settles, answered or failed (F5). */
    private val listsSettled = MutableStateFlow(0)

    /** How many heart readings have been answered and dealt with (for tests). */
    internal val heartsRead = MutableStateFlow(0)

    /** Closed, or its account's work cancelled: nothing more is asked or looked at. */
    private val over: Boolean get() = closed || !scope.isActive

    private fun ask(given: Core.OwnIn): Core.OwnOut =
        if (closed) Core.OwnOut() else Core.own(given)

    /** Starts the bar heart's readings. */
    fun start() {
        var wasOffline = offline.value; var wasActive = front.value && !wasOffline
        scope.launch {
            combine(song, front, offline) { _, inFront, off -> inFront to off }.collect { (inFront, off) ->
                // Offline mode switched on: no answer to a look asked before now is taken.
                if (off && !wasOffline) synchronized(hintLock) { if (offline.value) ask(Core.OwnIn(own = own, call = "offline", offline = true)) }
                val active = inFront && !off
                if (active && !wasActive) playingPlaylist()?.takeIf { it.startsWith("playlist:") }?.let { readPlaylistOnce(it, requireFront = true) }
                wasOffline = off; wasActive = active
                wake.trySend(Unit)
                hintWake.trySend(Unit)
            }
        }
        scope.launch {
            while (isActive) {
                val now = clock()
                val read = ask(Core.OwnIn(own = own, call = "bar_look", now = now, song = song.value, shown = front.value, offline = offline.value)).read
                if (read != null) readHeart(read)
                val at = ask(Core.OwnIn(own = own, call = "bar_next", now = now, shown = front.value, offline = offline.value)).at
                withTimeoutOrNull(if (at == null) Long.MAX_VALUE else (at - now).coerceAtLeast(1)) { wake.receive() }
            }
        }
        scope.launch {
            while (isActive) {
                val now = clock()
                val out = synchronized(hintLock) {
                    val onLiked = "liked" in onScreen
                    val shown = front.value
                    val off = offline.value
                    ask(Core.OwnIn(
                        own = own, call = "like_drain", now = now, song = song.value, shown = shown, offline = off,
                        seen = Core.OwnSeen(onScreen = onLiked, windowShown = shown, offline = off),
                        pending = likes.pendingSongIds(), listWanted = likedSpec != null && (onLiked || likes.known.value),
                    ))
                }
                for (id in out.songs) readHintSong(id)
                out.ticket?.let { ticket -> likedSpec?.let { spec -> readListTicket(spec, ticket, hintIo) } }
                out.read?.let(::readHeart)
                val at = out.at
                withTimeoutOrNull(if (at == null) Long.MAX_VALUE else (at - now).coerceAtLeast(1)) { hintWake.receive() }
            }
        }
    }

    fun likeHintReceived(ids: List<String>?, all: Boolean) {
        if (over) return
        synchronized(hintLock) { ask(Core.OwnIn(own = own, call = "like_hint", ids = ids.orEmpty(), all = all, shown = front.value, offline = offline.value, pending = likes.pendingSongIds())) }
        hintWake.trySend(Unit)
    }

    fun likeLineLost() {
        if (over) return
        synchronized(hintLock) { ask(Core.OwnIn(own = own, call = "like_line_lost")) }
        hintWake.trySend(Unit)
    }

    fun playlistChanging(keys: List<String>, active: Boolean) {
        if (over || keys.isEmpty()) return
        val call = if (active) "list_changing" else "list_changed"
        synchronized(hintLock) { for (k in keys) ask(Core.OwnIn(own = own, call = call, key = k)) }
        if (!active) listsSettled.update { it + 1 }
    }

    fun playlistsChanged() = readPlaylistOnce("playlists")

    private fun readPlaylistOnce(key: String, requireFront: Boolean = false) {
        if (over) return
        val ticket = synchronized(hintLock) {
            val shown = front.value; val off = offline.value
            if (off || (requireFront && !shown) || ask(Core.OwnIn(own = own, call = "list_editing", key = key)).yes) null
            else ask(Core.OwnIn(own = own, call = "list_ask", key = key, moment = "playing", now = clock(), seen = Core.OwnSeen(onScreen = key in onScreen, windowShown = true, offline = false))).ticket
        }
        if (ticket != null) specFor(key)?.let { readListTicket(it, ticket, hintIo) }
    }

    fun playlistHintReceived(ids: List<String>?, all: Boolean) {
        if (over) return
        val tickets = synchronized(hintLock) {
            val open = onScreen.firstOrNull { it.startsWith("playlist:") }.orEmpty()
            ask(Core.OwnIn(own = own, call = "playlist_hint", now = clock(), key = open, song = playingPlaylist(), ids = ids.orEmpty(), all = all, shown = front.value, offline = offline.value)).tickets
        }
        for (item in tickets) specFor(item.key)?.let { readListTicket(it, item.ticket, hintIo) }
    }

    private fun specFor(key: String): PageSpec<*>? = if (key == "playlists") playlistsSpec?.invoke() else key.removePrefix("playlist:").takeIf { it != key }?.let { playlistSpec?.invoke(it) }

    private fun readHintSong(id: String) {
        scope.launch(hintIo) {
            val askedAt = wall()
            val result = try { readSong(id) to true } catch (e: ApiError.Server) { if (e.code == 70L) Song(id = id) to false else null } catch (_: ApiError) { null }
            if (!over && !offline.value && result != null) likes.heardSong(result.first, result.second && result.first.starred != null, askedAt)
            synchronized(hintLock) { ask(Core.OwnIn(own = own, call = "like_song_done", key = id, shown = front.value, offline = offline.value, pending = likes.pendingSongIds())) }
            hintWake.trySend(Unit)
        }
    }

    private fun readListTicket(spec: PageSpec<*>, ticket: Long, context: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext): kotlinx.coroutines.Job =
        scope.launch(context) {
            var told = false
            val answered = {
                told = true
                synchronized(hintLock) { if (offline.value) ask(Core.OwnIn(own = own, call = "offline", offline = true)) }
                ask(Core.OwnIn(own = own, call = "list_answered", key = spec.key, ticket = ticket)).yes
            }
            try {
                pages.freshChange(spec, answered, sameBody = !spec.key.startsWith("playlist:"))
                if (!told) answered()
            } catch (e: ApiError) {
                val call = if (e is ApiError.Server && e.code == 70L) "list_gone" else "list_failed"
                ask(Core.OwnIn(own = own, call = call, key = spec.key, ticket = ticket, now = clock()))
            } finally {
                listsSettled.update { it + 1 }
                if (spec.key == "liked") hintWake.trySend(Unit)
                else if (!over && spec.key !in onScreen && (spec.key == "playlists" || spec.key.startsWith("playlist:"))) {
                    synchronized(hintLock) {
                        val shown = front.value; val off = offline.value
                        if (shown && !off && ask(Core.OwnIn(own = own, call = "list_owed", key = spec.key)).yes)
                            ask(Core.OwnIn(own = own, call = "list_ask", key = spec.key, moment = "hint", now = clock(), seen = Core.OwnSeen(onScreen = false, windowShown = shown, offline = off))).ticket
                        else null
                    }?.let { readListTicket(spec, it, hintIo) }
                }
            }
        }

    private fun readHeart(read: Core.OwnRead) {
        val askedAt = wall()
        scope.launch {
            val found = try {
                readSong(read.id)
            } catch (_: ApiError) {
                null
            }
            // How things stand as the answer comes (Offline mode switched on meanwhile, another
            // song shown), then the answer: core says whether it counts.
            val now = clock()
            ask(Core.OwnIn(own = own, call = "bar_look", now = now, song = song.value, shown = front.value, offline = offline.value)).read?.let(::readHeart)
            val take = ask(Core.OwnIn(own = own, call = "bar_answered", now = now, number = read.number, liked = found?.let { it.starred != null })).take
            if (take != null && found != null) likes.heardSong(found, take.liked, askedAt)
            heartsRead.update { it + 1 }
            wake.trySend(Unit)
            hintWake.trySend(Unit)
        }
    }

    /**
     * Keeps the own list `spec` up to date for as long as it is called (its page on screen,
     * the app in front): a look on opening (`moment` "opened", "front" coming back to it, or
     * "forced" for a pull-down), then every 30 s. Returns only when cancelled.
     */
    suspend fun look(spec: PageSpec<*>, moment: String) {
        onScreen.add(spec.key)
        try {
            var next = moment
            // (Signed out, or its account let go of: the look ends, never taken for Offline.)
            while (!over) {
                val settledBefore = listsSettled.value
                val seen = Core.OwnSeen(onScreen = true, windowShown = true, offline = offline.value)
                var editing = false
                val ticket = synchronized(hintLock) {
                    editing = ask(Core.OwnIn(own = own, call = "list_editing", key = spec.key)).yes
                    if (editing) null else ask(Core.OwnIn(own = own, call = "list_ask", key = spec.key, moment = next, now = clock(), seen = seen)).ticket
                }
                if (editing) { listsSettled.first { it != settledBefore }; continue }
                next = "tick"
                // The reading is the account's, not this screen's: a page left (or covered) with it
                // out still tells core how it went, and a look waiting on it wakes (F5).
                if (ticket != null) readListTicket(spec, ticket).join()
                if (over) return
                val settled = listsSettled.value
                val now = clock()
                val off = offline.value
                val at = ask(Core.OwnIn(own = own, call = "list_next", key = spec.key, now = now, seen = seen.copy(offline = off))).at
                if (at == null) {
                    if (off) {
                        // Offline: looked at again once it is not.
                        offline.first { !it }
                        next = "front"
                    } else {
                        // Gone (page closing) or another read for this key is still out: wait
                        // for a read to settle rather than spinning on the UI thread.
                        listsSettled.first { it != settled }
                    }
                } else {
                    // (Or sooner, when a reading out under an earlier look settles: the pace is
                    // taken from then, not from that reading's lost-read deadline.)
                    withTimeoutOrNull((at - now).coerceAtLeast(1)) { listsSettled.first { it != settled } }
                }
            }
        } finally {
            onScreen.remove(spec.key)
        }
    }

    fun close() {
        closed = true
        Core.ownClose(own)
    }
}
