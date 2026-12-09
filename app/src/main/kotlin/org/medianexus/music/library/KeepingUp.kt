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
    /** Additional foreground check for hints (resumed and screen interactive). */
    private val hintActive: () -> Boolean = { true },
) {
    private val own = Core.ownOpen()
    @Volatile private var closed = false
    private val hintLock = Any()
    private var hintListAfterNanos = Long.MIN_VALUE

    /** The id of the song whose heart Now Playing and the mini player draw; null when none is
     *  drawn or its id is not known yet. */
    val song = MutableStateFlow<String?>(null)

    /** The app is in front with the screen on. */
    val front = MutableStateFlow(false)

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val hintWake = Channel<Unit>(Channel.CONFLATED)
    private val onScreen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Bumped as each own-list reading settles, answered or failed (F5). */
    private val listsSettled = MutableStateFlow(0)

    /** How many heart readings have been answered and dealt with (for tests). */
    internal val heartsRead = MutableStateFlow(0)

    /** Closed, or its account's work cancelled: nothing more is asked or looked at. */
    private val over: Boolean get() = closed || !scope.isActive

    private fun hintShown(): Boolean = front.value && hintActive()

    private fun ask(given: Core.OwnIn): Core.OwnOut =
        if (closed) Core.OwnOut() else Core.own(given)

    /** Starts the bar heart's readings. */
    fun start() {
        scope.launch {
            var wasOffline = offline.value
            var wasFront = front.value
            combine(song, front, offline) { _, f, off -> f to off }.collect { (f, off) ->
                // Offline mode switched on: no answer to a look asked before now is taken.
                if (off && !wasOffline) synchronized(hintLock) { ask(Core.OwnIn(own = own, call = "offline", offline = true)) }
                if (!f && wasFront) synchronized(hintLock) { if (!hintShown()) ask(Core.OwnIn(own = own, call = "like_line_lost")) }
                wasOffline = off
                wasFront = f
                wake.trySend(Unit)
                if (f && !off) hintWake.trySend(Unit)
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
                val (out, listAfter) = synchronized(hintLock) {
                    val shown = hintShown()
                    val off = offline.value
                    val onLiked = "liked" in onScreen
                    ask(Core.OwnIn(
                        own = own, call = "like_drain", now = now, song = song.value, shown = shown, offline = off,
                        seen = Core.OwnSeen(onScreen = onLiked, windowShown = shown, offline = off),
                        pending = likes.pendingSongIds(), listWanted = likedSpec != null && (onLiked || likes.known.value),
                    )) to hintListAfterNanos
                }
                for (id in out.songs) readHintSong(id, out.number)
                out.ticket?.let { ticket -> likedSpec?.let { spec -> readListTicket(spec, ticket, hintIo, fromHint = true, afterNanos = listAfter) } }
                out.read?.let { readHeart(it, fromHint = true) }
                val at = out.at
                withTimeoutOrNull(if (at == null) Long.MAX_VALUE else (at - now).coerceAtLeast(1)) { hintWake.receive() }
            }
        }
    }

    fun likeHintReceived(ids: List<String>?, all: Boolean) {
        val wakeHint = synchronized(hintLock) {
            if (over) return
            val shown = hintShown()
            val off = offline.value
            val owed = ask(Core.OwnIn(own = own, call = "like_hint", ids = ids.orEmpty(), all = all, shown = shown, offline = off, pending = likes.pendingSongIds())).yes
            if (owed) hintListAfterNanos = maxOf(hintListAfterNanos, System.nanoTime())
            owed
        }
        if (wakeHint) hintWake.trySend(Unit)
    }

    fun likeLineLost() {
        synchronized(hintLock) {
            if (over) return
            ask(Core.OwnIn(own = own, call = "like_line_lost"))
        }
    }

    private fun readHintSong(id: String, epoch: Long) {
        scope.launch(hintIo) {
            var settled = false
            try {
                if (over || offline.value || !hintShown()) return@launch
                val askedAt = wall()
                val result = try { readSong(id) to true } catch (e: ApiError.Server) { if (e.code == 70L) Song(id = id) to false else null } catch (_: ApiError) { null }
                val take = synchronized(hintLock) {
                    settled = true
                    ask(Core.OwnIn(own = own, call = "like_song_done", key = id, number = epoch, shown = hintShown(), offline = offline.value, pending = likes.pendingSongIds())).yes
                }
                if (take && !over && !offline.value && result != null) {
                    likes.heardSong(result.first, result.second && result.first.starred != null, askedAt)
                }
            } finally {
                if (!settled) synchronized(hintLock) {
                    ask(Core.OwnIn(own = own, call = "like_song_done", key = id, number = epoch, shown = hintShown(), offline = offline.value, pending = likes.pendingSongIds()))
                }
                hintWake.trySend(Unit)
            }
        }
    }

    private fun readListTicket(
        spec: PageSpec<*>,
        ticket: Long,
        context: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext,
        fromHint: Boolean = false,
        afterNanos: Long = Long.MIN_VALUE,
    ) = scope.launch(context) {
        var settled = false
        val answered = {
            settled = true
            synchronized(hintLock) {
                if (offline.value) ask(Core.OwnIn(own = own, call = "offline", offline = true))
                ask(Core.OwnIn(own = own, call = "list_answered", key = spec.key, ticket = ticket)).yes
            }
        }
        try {
            if (fromHint && (over || offline.value || !hintShown())) return@launch
            pages.freshChange(spec, answered, sameBody = !spec.key.startsWith("playlist:"), afterNanos = afterNanos)
            if (!settled) answered()
        } catch (_: ApiError) {
            settled = true
            synchronized(hintLock) {
                ask(Core.OwnIn(own = own, call = "list_failed", key = spec.key, ticket = ticket, now = clock()))
            }
        } finally {
            if (!settled) synchronized(hintLock) {
                ask(Core.OwnIn(own = own, call = "list_skipped", key = spec.key, ticket = ticket, now = clock()))
            }
            listsSettled.update { it + 1 }
            if (spec.key == "liked") hintWake.trySend(Unit)
        }
    }

    private fun readHeart(read: Core.OwnRead, fromHint: Boolean = false) {
        scope.launch {
            var settled = false
            try {
                if (fromHint && (over || offline.value || !hintShown())) return@launch
                val askedAt = wall()
                val found = try {
                    readSong(read.id)
                } catch (_: ApiError) {
                    null
                }
                // How things stand as the answer comes (Offline mode switched on meanwhile, another
                // song shown), then the answer: core says whether it counts.
                val now = clock()
                ask(Core.OwnIn(own = own, call = "bar_look", now = now, song = song.value, shown = front.value, offline = offline.value)).read?.let(::readHeart)
                settled = true
                val take = ask(Core.OwnIn(own = own, call = "bar_answered", now = now, number = read.number, liked = found?.let { it.starred != null })).take
                if (take != null && found != null) likes.heardSong(found, take.liked, askedAt)
                heartsRead.update { it + 1 }
            } finally {
                if (fromHint && !settled) synchronized(hintLock) {
                    ask(Core.OwnIn(own = own, call = "bar_skipped", now = clock(), song = song.value, number = read.number, offline = offline.value))
                }
                wake.trySend(Unit)
                hintWake.trySend(Unit)
            }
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
                val seen = Core.OwnSeen(onScreen = true, windowShown = true, offline = offline.value)
                val ticket = ask(Core.OwnIn(own = own, call = "list_ask", key = spec.key, moment = next, now = clock(), seen = seen)).ticket
                next = "tick"
                // The reading is the account's, not this screen's: a page left (or covered) with it
                // out still tells core how it went, and a look waiting on it wakes (F5).
                if (ticket != null) readListTicket(spec, ticket).join()
                if (over) return
                val settled = listsSettled.value
                val now = clock()
                val at = ask(Core.OwnIn(own = own, call = "list_next", key = spec.key, now = now, seen = seen.copy(offline = offline.value))).at
                if (at == null) {
                    // Offline: looked at again once it is not.
                    offline.first { !it }
                    next = "front"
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
