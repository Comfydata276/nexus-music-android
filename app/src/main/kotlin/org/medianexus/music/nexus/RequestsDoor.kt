package org.medianexus.music.nexus

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * How this device's requests calls go out: [PLACES] at once, **every** requests call, so that
 * requests never take more of core's app calls in flight ([CORE_APP_FLIGHT_MAX]) than sharing
 * leaves them ([org.medianexus.music.sync.SHARING_POSTS]). Over that, core refuses
 * a call on the phone itself, unsent, as unreachable: a Request failed with nothing wrong, a
 * saved queue dropped (review of P33, MUST).
 *
 * A search's two lookups take both places and go side by side (the server, S27, serves two of
 * an account's reads at Lidarr at once). **A change and its own polls go ahead of waiting
 * reads** ([CHANGES]), in the order they came within each kind: a Request tapped while both
 * lookups are out waits for the first of them to end (a read is answered within 27 s), not for
 * the search, and meanwhile the page says "Asking for …".
 *
 * Until 1 Dec it was one call at a time (`67cf40e`, 28 Nov): the server then admitted one
 * requests call per account, and refused the next at once.
 */
internal class RequestsDoor(private val places: Int = PLACES) {
    private val lock = Any()
    private var inUse = 0
    private val changes = ArrayDeque<CompletableDeferred<Unit>>()
    private val reads = ArrayDeque<CompletableDeferred<Unit>>()

    suspend fun <T> through(body: String, post: suspend () -> T): T {
        val change = kindOf(body) == Kind.CHANGE
        val ticket = synchronized(lock) {
            // (A read waits behind changes and earlier reads; a change only behind changes.)
            if (inUse < places && changes.isEmpty() && (change || reads.isEmpty())) {
                inUse++
                null
            } else {
                CompletableDeferred<Unit>().also { (if (change) changes else reads).addLast(it) }
            }
        }
        if (ticket != null) {
            try {
                ticket.await()
            } catch (cancelled: CancellationException) {
                synchronized(lock) {
                    // (Given its place just as it was cancelled: the place goes on to the next.)
                    if (!changes.remove(ticket) && !reads.remove(ticket)) passOn()
                }
                throw cancelled
            }
        }
        try {
            return post()
        } finally {
            synchronized(lock) { passOn() }
        }
    }

    /** Under [lock]: a place freed goes to the first change waiting, else the first read. */
    private fun passOn() {
        val next = changes.removeFirstOrNull() ?: reads.removeFirstOrNull()
        if (next != null) next.complete(Unit) else inUse--
    }

    /** How many wait now (for the tests). */
    internal fun waiting(): Int = synchronized(lock) { changes.size + reads.size }

    enum class Kind { CHANGE, READ }

    companion object {
        /** Requests calls in flight at once, all of them. */
        const val PLACES = 2

        /** Core's `APP_FLIGHT_MAX` (`core/src/nexus/client.rs`, private) at the pinned commit
         *  `e0a61e2b`: app calls in flight at once, over which core refuses one unsent. */
        const val CORE_APP_FLIGHT_MAX = 4

        /** The calls that change something, or follow a change: they go ahead of reads. */
        val CHANGES = setOf("begin", "resolve_batch_line", "after", "cancel_queued")

        /** Every call core's requests client sends (`Call::read`'s names; the native
         *  `Core.requestsCalls` lists them from an exhaustive match): each is a change or a
         *  read on purpose. */
        val READS = setOf(
            "status", "find_releases", "find_any", "find_artists", "tracked", "artist_numbers", "known_artist",
            "albums_of", "releases_of", "listed", "busy", "pending", "asked_history", "batch_lines", "queue",
        )

        /** Only this receipt gives an album request its job number to follow on return. */
        fun beginsAlbum(body: String): Boolean = runCatching {
            val call = Json.parseToJsonElement(body).jsonObject.getValue("call").jsonObject
            call["ask"]?.jsonPrimitive?.contentOrNull == "begin" &&
                call["change"]?.jsonObject?.get("change")?.jsonPrimitive?.contentOrNull == "request"
        }.getOrDefault(false)

        /** A typed requests call's kind. One that can't be read, or that isn't named here, is
         *  a read: it takes its turn. */
        fun kindOf(body: String): Kind {
            val ask = runCatching {
                Json.parseToJsonElement(body).jsonObject["call"]?.jsonObject?.get("ask")?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            return if (ask in CHANGES) Kind.CHANGE else Kind.READ
        }
    }
}
