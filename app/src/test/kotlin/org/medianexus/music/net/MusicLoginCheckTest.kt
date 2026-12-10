package org.medianexus.music.net

import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** P89 phone oracles: marked check passes Gate while other requests stay blocked unsent,
 *  never writes reach state, and recovery via Hand::Login (`renew`) ticks `renewals` once. */
class MusicLoginCheckTest {
    private val loopback = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before
    fun start() {
        server = MockWebServer()
        server.start(loopback, 0)
        http = OkHttpClient.Builder()
            .dns { listOf(loopback) }
            .fastFallback(false)
            .addNetworkInterceptor(MusicLogin.Gate)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun stop() {
        server.close()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        MusicLogin.Gate.forgetForTests()
    }

    private fun ok() = server.enqueue(
        MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
            .body("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.64.2"}}""")
            .build()
    )

    private fun err40() = server.enqueue(
        MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
            .body("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong username or password"}}}""")
            .build()
    )

    @Test
    fun markedPingPassesGateWhileRefusedOtherRequestsBlockedAndRenewalsTicksOnce() = runBlocking {
        val handed = Handed(salt = "s89", token = "tok89unique1", count = "4")
        val login = MusicLogin(handed, generation = "7", proven = true)
        val reachedCalls = AtomicInteger()
        val unsoundCalls = AtomicInteger()
        val api = Subsonic(server.url("/").toString(), "wren", login, http, OfflineSwitch()).apply {
            onReached = { reachedCalls.incrementAndGet() }
            onUnsound = { unsoundCalls.incrementAndGet() }
        }

        // First refusal sets pass aside
        err40()
        try {
            api.ping()
            fail("expected ApiError.Server(40)")
        } catch (e: ApiError.Server) {
            assertEquals(40L, e.code)
        }
        assertTrue(login.isRefused)
        assertTrue(login.setAside.value)
        val sentAfterRefusal = server.requestCount
        assertEquals(1, sentAfterRefusal)

        // Unmarked API and raw OkHttp stream requests stay blocked UNSENT
        try {
            api.playlists()
            fail("expected ApiError.Server(40) unsent")
        } catch (e: ApiError.Server) {
            assertEquals(40L, e.code)
        }
        try {
            http.newCall(Request.Builder().url(api.streamUrl("song1", 0)).build()).execute().close()
            fail("expected RefusedLogin unsent")
        } catch (_: RefusedLogin) {
        }
        assertEquals("unmarked calls must never reach the wire", sentAfterRefusal, server.requestCount)

        // Marked checkLogin gets through Gate: refused -> "refused", proxy HTML -> "no_answer", 200 ok -> "accepted"
        val reachBefore = reachedCalls.get()
        err40()
        assertEquals("refused", api.checkLogin("4", "7"))
        assertTrue("check itself never clears refused", login.isRefused)

        server.enqueue(MockResponse.Builder().code(502).setHeader("Content-Type", "text/html").body("<html>502</html>").build())
        assertEquals("no_answer", api.checkLogin("4", "7"))
        assertTrue(login.isRefused)

        ok()
        assertEquals("accepted", api.checkLogin("4", "7"))
        assertTrue("only core Hand::Login clears refused", login.isRefused)
        assertEquals("checkLogin must never write reach state", reachBefore, reachedCalls.get())
        assertEquals("checkLogin must never call onUnsound", 0, unsoundCalls.get())
        assertEquals(sentAfterRefusal + 3, server.requestCount)

        // Mismatched count or generation returns null unsent
        assertNull(api.checkLogin("5", "7"))
        assertNull(api.checkLogin("4", "8"))
        assertEquals(sentAfterRefusal + 3, server.requestCount)

        // Core hands held login back through Hand::Login -> renew(sameHanded) clears refused and ticks renewals ONCE
        val beforeRenewals = login.renewals.value
        assertTrue(login.renew(handed, "7"))
        assertFalse(login.isRefused)
        assertFalse(login.setAside.value)
        assertEquals(beforeRenewals + 1, login.renewals.value)

        // Normal traffic flows again
        ok()
        assertEquals("0.64.2", api.ping().version)

        // Retired login blocks even marked check unsent
        login.retire()
        assertNull(api.checkLogin("4", "7"))
    }
}
