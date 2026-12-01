package org.medianexus.music.nexus

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Which of this device's requests calls go out together. The Nexus server (from S27) serves
 * an account's reads that go to Lidarr in a line, two at Lidarr at once and four in the line
 * (two lookups of a search on each of two devices): so this device sends **two** of those at
 * once, a search's two lookups side by side, and any more wait here, not in the account's
 * line. Everything else (a Request, resolving a batch line, a job's polls, the status check,
 * the request history, a batch's lines) goes out at once: it doesn't go to Lidarr, and
 * nothing of it was ever held for the server's sake. A change is still sent once (core never
 * resends a Begin) and its polls follow it (core asks for them after its answer).
 *
 * Until 1 Dec it was one call at a time for everything (`67cf40e`, 28 Nov): the server then
 * admitted one requests call per account, and refused the next at once.
 */
internal class RequestsDoor(atLidarr: Int = AT_LIDARR) {
    private val lidarr = Semaphore(atLidarr)

    suspend fun <T> through(body: String, post: suspend () -> T): T =
        if (goesToLidarr(body)) lidarr.withPermit { post() } else post()

    companion object {
        /** The server's `READS_AT_LIDARR`. */
        const val AT_LIDARR = 2

        /** The calls the server answers from Lidarr, through its line (its `Read::from_call`). */
        private val LIDARR_READS = setOf(
            "find_releases", "find_any", "find_artists", "tracked", "artist_numbers", "known_artist",
            "albums_of", "releases_of", "listed", "busy", "pending",
        )

        /** Whether a typed requests call is one the server answers from Lidarr. One that
         *  can't be read is taken to be (it waits its turn rather than crowd the line). */
        fun goesToLidarr(body: String): Boolean {
            val ask = runCatching {
                Json.parseToJsonElement(body).jsonObject["call"]?.jsonObject?.get("ask")?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            return ask == null || ask in LIDARR_READS
        }
    }
}
