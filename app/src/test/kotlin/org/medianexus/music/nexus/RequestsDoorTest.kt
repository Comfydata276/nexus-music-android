package org.medianexus.music.nexus

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.core.Core

@OptIn(ExperimentalCoroutinesApi::class)
class RequestsDoorTest {
    private fun call(ask: String) = """{"head":{"speaks":[1,1],"restore":1},"call":{"ask":"$ask","search":"iron kite","after":null}}"""

    @Test
    fun p105OnlyAnAlbumBeginCanKeepItsReceiptAcrossALock() {
        fun body(kind: String) = """{"call":{"ask":"begin","change":{"change":"$kind"}}}"""
        assertTrue(RequestsDoor.beginsAlbum(body("request")))
        for (other in listOf(body("batch"), body("add_artist"), call("after"), call("begin"), "incomplete")) {
            assertTrue(!RequestsDoor.beginsAlbum(other))
        }
    }

    @Test
    fun everyCallCoreSendsIsAChangeOrAReadOnPurpose() {
        // Core's own list of what it sends (native: an exhaustive match over its `Call`).
        val core = Core.say("requests.calls").split(',').toSet()
        assertEquals(19, core.size)
        assertEquals("every call core sends is named in the door, and nothing else", core, RequestsDoor.CHANGES + RequestsDoor.READS)
        assertTrue(RequestsDoor.CHANGES.intersect(RequestsDoor.READS).isEmpty())
        for (ask in RequestsDoor.CHANGES) assertEquals(ask, RequestsDoor.Kind.CHANGE, RequestsDoor.kindOf(call(ask)))
        for (ask in RequestsDoor.READS) assertEquals(ask, RequestsDoor.Kind.READ, RequestsDoor.kindOf(call(ask)))
        // One it can't read, or doesn't know, takes its turn as a read.
        assertEquals(RequestsDoor.Kind.READ, RequestsDoor.kindOf("not json"))
        assertEquals(RequestsDoor.Kind.READ, RequestsDoor.kindOf(call("something_new")))
    }

    @Test
    fun requestsAndSharingTogetherStayWithinCoresAppCalls() {
        assertTrue(
            "requests ${RequestsDoor.PLACES} + sharing ${org.medianexus.music.sync.SHARING_POSTS} > core's ${RequestsDoor.CORE_APP_FLIGHT_MAX}",
            RequestsDoor.PLACES + org.medianexus.music.sync.SHARING_POSTS <= RequestsDoor.CORE_APP_FLIGHT_MAX,
        )
    }

    @Test
    fun twoAtOnceInAllAChangeGoesAheadOfWaitingReadsAndEachKindKeepsItsOrder() = runTest {
        val door = RequestsDoor()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val out = mutableListOf<String>()
        fun send(name: String, ask: String) = launch {
            door.through(call(ask)) { out += name; gates.getOrPut(name) { CompletableDeferred() }.await() }
        }
        send("artists", "find_artists")
        send("releases", "find_releases")
        send("history", "asked_history")
        send("status", "status")
        send("request", "begin")
        send("poll", "after")
        runCurrent()
        assertEquals("two out; everything else waits, a Request too", listOf("artists", "releases"), out)
        assertEquals(4, door.waiting())
        gates.getValue("artists").complete(Unit)
        runCurrent()
        assertEquals("a place freed goes to the change first", listOf("artists", "releases", "request"), out)
        gates.getValue("releases").complete(Unit)
        runCurrent()
        assertEquals("then its poll, ahead of the reads", "poll", out.last())
        gates.getValue("request").complete(Unit)
        runCurrent()
        assertEquals("then the reads in the order they came", "history", out.last())
        gates.getValue("poll").complete(Unit)
        runCurrent()
        assertEquals("status", out.last())
        gates.getValue("history").complete(Unit)
        gates.getValue("status").complete(Unit)
    }

    @Test
    fun aWaiterCancelledGivesUpItsTurnAndAPlaceIsNeverLost() = runTest {
        val door = RequestsDoor()
        val held = CompletableDeferred<Unit>()
        val out = mutableListOf<String>()
        launch { door.through(call("find_artists")) { out += "a"; held.await() } }
        launch { door.through(call("find_releases")) { out += "b"; held.await() } }
        val gone = launch { door.through(call("find_any")) { out += "gone" } }
        launch { door.through(call("status")) { out += "status" } }
        runCurrent()
        gone.cancel()
        runCurrent()
        assertEquals(1, door.waiting())
        held.complete(Unit)
        runCurrent()
        assertEquals(listOf("a", "b", "status"), out)
        assertEquals(0, door.waiting())
        // Both places are free again.
        val again = mutableListOf<String>()
        val last = CompletableDeferred<Unit>()
        launch { door.through(call("find_artists")) { again += "x"; last.await() } }
        launch { door.through(call("find_artists")) { again += "y"; last.await() } }
        runCurrent()
        assertEquals(listOf("x", "y"), again)
        last.complete(Unit)
    }
}
