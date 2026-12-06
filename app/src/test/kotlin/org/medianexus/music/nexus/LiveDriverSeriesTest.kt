package org.medianexus.music.nexus

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.medianexus.music.core.Core
import org.medianexus.music.store.SecretBox
/**
 * The tests of the account's series and the line's back-off, whose waits are core's own times
 * (seconds to minutes): run with the driver's clock and timers [WARP] times faster than the wall
 * (PL1). Every time a test states (a wait it makes, a bound it holds a reply to) is on the driver's
 * clock, as `elapsed()`, `pause` and `onTheWall` give it; a limit that only stops a hung test is
 * left on the wall. They were 312 s of `LiveDriverTest`.
 */
class LiveDriverSeriesTest : LiveDriverRig(warp = WARP) {
    /**
     * Review of P39, LATER 2 and 3, and M3, in the series' long phase (after its first two
     * minutes): after a failed check `checking` turns false, and true again 15 s before the next
     * check, at a wake the driver made (no hello between); each flip alone is published as a
     * session; 16 s after a failure (past the press's 15 s limit) with `checking` still false, no
     * check is due within 15 s, so a hello within 3 s of the app coming to the front is the
     * person's press, not the series (a bound the series alone cannot meet); and a flip of
     * `checking` alone
     * does not change the sharing session (nothing keyed on it runs again).
     */
    @Test
    fun inTheLongPhaseCheckingFollowsTheSeriesAndThePersonsPressAsksAtOnce() = runBlocking {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        make(enabled = true)
        val sessions = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, AppSession?>>()
        val sharing = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, Any?>>()
        val watching = listOf(
            launch(Dispatchers.Default) { driver.appSession.collect { sessions += elapsed() to it } },
            launch(Dispatchers.Default) { driver.sharingSession.collect { sharing += elapsed() to it } },
        )
        try {
            // The quick phase ends after two minutes: then a failure leaves `checking` false.
            withTimeout(200_000) { driver.appSession.first { it != null && !it.verified && !it.checking && elapsed() > 100_000 } }
            val falseAt = elapsed()
            val hellosThen = hellos()
            // True again before the next check, with no hello between: the driver's wake.
            withTimeout(330_000) { driver.appSession.first { it?.checking == true } }
            val trueAt = elapsed()
            assertEquals("no hello between the flips (the flip to true came at a wake, not an answer)", hellosThen, hellos())
            withTimeout(20_000) { while (hellos() <= hellosThen) kotlinx.coroutines.delay(20) }
            val checkedAt = elapsed()
            assertTrue("true ${checkedAt - trueAt} ms before the check (C34: 15 s)", checkedAt - trueAt in 12_000..17_000)
            assertTrue("false for ${trueAt - falseAt} ms first", trueAt - falseAt > 5_000)
            // That check fails: false again, and no check due within 15 s.
            // The press asks only if nothing was asked in the last 15 s (C32), so it is made 16 s
            // after a failure, while `checking` is still false: by C34 no check is then due
            // within 15 s, so a hello within 3 s is the press's. (After a 30 s gap's failure
            // `checking` is true again at 15 s: that one is passed over for the next.)
            var before: Int
            do {
                withTimeout(250_000) { driver.appSession.first { it != null && !it.checking } }
                before = hellos()
                kotlinx.coroutines.delay(onTheWall(16_000))
            } while (driver.appSession.value?.checking != false || hellos() != before)
            val pressedAt = elapsed()
            driver.cameToFront()
            withTimeout(3_000) { while (hellos() <= before) kotlinx.coroutines.delay(20) }
            assertTrue("the person's press asked within 3 s (${elapsed() - pressedAt} ms)", elapsed() - pressedAt < 3_000)
            // Each flip was published alone: two sessions in a row that differ only in `checking`.
            val seen = sessions.map { it.second }.filterNotNull()
            assertTrue("a flip of checking alone is published: $seen", seen.zipWithNext().any { (a, b) -> a.checking != b.checking && a.copy(checking = b.checking) == b })
            // The sharing session did not change across the flips.
            val sharingSinceFalse = sharing.filter { it.first >= falseAt }.map { it.second }.distinct()
            assertTrue("the sharing session changed with checking: $sharingSinceFalse", sharingSinceFalse.size <= 1)
        } finally {
            watching.forEach { it.cancel() }
        }
    }

    /** P39 (core C29/C32 pinned): signed in, unverified, linking on, and no connection at all
     *  (none is ever opened while unverified). The library's own series asks the hello again
     *  at its due times: the driver wakes the line at core's `next_ms` though there is no
     *  socket (C34's "what the phone must show"). With the app's own loop gone, nothing else
     *  asks. */
    @Test
    fun withNoConnectionTheLibrarysSeriesStillAsksTheServer() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        val livesBefore = backend.asked.count { it == "GET /nexus/api/live" }
        make(enabled = true)
        // The start's own hello, then the series' quick phase (each within 15 s of the last).
        val first = run { pause(3_000); hellos() }
        // (Core C34: "checking" while the series' check is out or within 15 s, so through
        // the quick phase.)
        val checking = (1..6).map { pause(5_000); driver.appSession.value?.checking }
        assertTrue("checking through the quick phase: $checking", checking.all { it == true })
        pause(3_000)
        val again = hellos() - first
        assertTrue("the series asked again with no connection: $again in 33 s (session ${driver.appSession.value}; asked ${backend.asked.takeLast(6)})", again >= 2)
        assertEquals("no connection was ever opened while unverified", livesBefore, backend.asked.count { it == "GET /nexus/api/live" })
        assertEquals("the app told core nothing of its own", 0, driver.rechecksTold.get())
    }

    /** The app started with a saved sign-in while the whole server is out (its hello too); the
     *  server back. */
    @Test
    fun anAppStartWithTheWholeServerOutOpensOnceItIsBack() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        make(enabled = true)
        pause(5_000)
        val triedWhileOut = wire.count { it == "refused" }
        wire.clear()
        serverDown = false
        val opened = wire.poll(75, TimeUnit.SECONDS)
        assertEquals("the line opened once the server was back (tried while out: $triedWhileOut; session ${driver.appSession.value}; " +
            "line ${driver.liveStatus?.value}; asked since: ${backend.asked.takeLast(6)})", "opened", opened)
        // Verified: the library's series stops (no hello asked again by it).
        val hellos = hellos()
        pause(20_000)
        assertEquals("no re-check once verified", hellos, hellos())
    }

    /** Unverified (started with the server out): a sign-out stops the re-checks. */
    @Test
    fun aSignOutStopsTheRechecks() = runBlocking {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        driver.stop()
        make(enabled = true)
        // (The library's series asks again within 15 s of its start's hello.)
        val start = hellos()
        withTimeout(20_000) { while (hellos() <= start) kotlinx.coroutines.delay(50) }
        driver.press(buildJsonObject { put("sign_out", buildJsonObject {}) })
        withTimeout(10_000) { driver.appSession.first { it == null } }
        // (A hello already on its way when the session ended is counted on arrival.)
        // (On the wall: a request in flight takes the wall's time, whatever the driver's clock.)
        kotlinx.coroutines.delay(1_000)
        val asked = hellos()
        kotlinx.coroutines.delay(onTheWall(20_000))
        assertEquals("no re-check after the sign-out", asked, hellos())
    }

    /** After a sign-in: accepted, and no Ready (core gives up at its deadline). */
    @Test
    fun aFirstAttemptWithNoReadyIsTriedAgain() {
        sendReady = false
        begin(enabled = true)
        assertEquals("opened", next())
        sendReady = true
        assertEquals("closed", wire.poll(30, TimeUnit.SECONDS))
        assertEquals("opened", wire.poll(75, TimeUnit.SECONDS))
        state("ready")
    }

    /** Started with the server out and Offline on: nothing is asked of the server, however
     *  long; the session waits. */
    @Test
    fun anUnverifiedStartInOfflineAsksNothing() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        serverDown = true
        offlineMode = true
        driver.stop()
        make(enabled = true)
        val asked = backend.asked.size
        pause(12_000)
        assertEquals("nothing asked in Offline: ${backend.asked.drop(asked)}", asked, backend.asked.size)
        assertEquals("core never told to look again in Offline", 0, driver.rechecksTold.get())
    }

    /** The control: a line that was Ready and drops (the server restarting) is tried again by
     *  core's own back-off today (C25), within a few seconds. */
    @Test
    fun aLineThatWasReadyAndDropsIsTriedAgainWithinSeconds() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        pause(6_000)
        checkNotNull(socket.get()).close(1012, "restarting")
        assertEquals("closed", next())
        assertEquals("opened", wire.poll(onTheWall(15_000), TimeUnit.MILLISECONDS))
    }

    @Test
    fun aHealthyLiveRouteWaitsForHelloAndRecoversByItself() {
        begin(enabled = true)
        assertEquals("opened", next())
        state("ready")
        val from = backend.asked.size
        val closedAt = elapsed()
        splitFailure.set(2)
        assertTrue(socket.get()!!.close(1001, "fixture lost the socket"))
        val first = failedHellos.poll(onTheWall(8_000), TimeUnit.MILLISECONDS) ?: error("loss did not ask hello")
        val second = failedHellos.poll(onTheWall(8_000), TimeUnit.MILLISECONDS) ?: error("first failed hello did not back off and retry")
        assertTrue(second - first >= 1_000)
        val waiting = backend.asked.drop(from)
        assertEquals(listOf("GET /nexus/api/hello", "GET /nexus/api/hello"), waiting)
        val limit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(onTheWall(8_000))
        while (wire.poll((limit - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) != "opened") {
            assertTrue("the healthy live route did not reopen", System.nanoTime() < limit)
        }
        state("ready")
        val asked = backend.asked.drop(from)
        assertEquals(listOf("GET /nexus/api/hello", "GET /nexus/api/hello", "GET /nexus/api/hello", "GET /nexus/api/live"), asked.take(4))
        println("Split failure: first hello after ${first - closedAt} ms, retry after ${second - first} ms, Ready after ${elapsed() - closedAt} ms")
    }
}
