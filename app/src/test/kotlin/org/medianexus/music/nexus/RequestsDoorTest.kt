package org.medianexus.music.nexus

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RequestsDoorTest {
    private fun call(ask: String) = """{"head":{"speaks":[1,1],"restore":1},"call":{"ask":"$ask","search":"iron kite","after":null}}"""

    @Test
    fun theCallsAnsweredFromLidarrAreTheServersReadsAndNothingElse() {
        for (ask in listOf("find_releases", "find_any", "find_artists", "tracked", "artist_numbers", "known_artist", "albums_of", "releases_of", "listed", "busy", "pending")) {
            assertTrue(ask, RequestsDoor.goesToLidarr(call(ask)))
        }
        for (ask in listOf("status", "asked_history", "batch_lines", "resolve_batch_line", "begin", "after")) {
            assertFalse(ask, RequestsDoor.goesToLidarr(call(ask)))
        }
        // One that can't be read waits its turn rather than crowd the server's line.
        assertTrue(RequestsDoor.goesToLidarr("not json"))
        assertTrue(RequestsDoor.goesToLidarr("""{"call":{}}"""))
    }

    @Test
    fun twoLidarrReadsGoTogetherAThirdWaitsAndNothingElseWaits() = runTest {
        val door = RequestsDoor()
        val held = CompletableDeferred<Unit>()
        val out = mutableListOf<String>()
        fun send(name: String, ask: String) = launch { door.through(call(ask)) { out += name; held.await() } }
        send("artists", "find_artists")
        send("releases", "find_releases")
        send("pictures", "find_artists")
        runCurrent()
        assertEquals("a search's two lookups go together; a third waits", listOf("artists", "releases"), out)
        send("request", "begin")
        send("poll", "after")
        send("status", "status")
        send("history", "asked_history")
        runCurrent()
        assertEquals("nothing that doesn't go to Lidarr waits behind them", listOf("artists", "releases", "request", "poll", "status", "history"), out)
        held.complete(Unit)
        runCurrent()
        assertEquals("pictures", out.last())
    }
}
