package org.medianexus.music.net

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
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

    private fun refusedApi(
        token: String,
        count: String = "4",
        client: OkHttpClient = http,
        offline: OfflineSwitch = OfflineSwitch(),
    ): Triple<MusicLogin, Subsonic, Handed> {
        val handed = Handed(salt = "s89", token = token, count = count)
        val login = MusicLogin(handed, generation = "7", proven = true)
        login.refuseCount(count, "7")
        assertTrue(login.isRefused)
        val api = Subsonic(server.url("/").toString(), "wren", login, client, offline)
        return Triple(login, api, handed)
    }

    @Test
    fun retryAfterZero503SendsOneRequestAndReturnsNoAnswer() = runBlocking {
        val (login, api) = refusedApi("tok89f1_503")
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("busy").build())
        ok()
        assertEquals("no_answer", api.checkLogin("4", "7"))
        assertEquals("exactly one request must reach the wire", 1, server.requestCount)
        assertTrue(login.isRefused)
    }

    @Test
    fun redirectOfPingSendsOneRequestNothingToTargetAndReturnsNoAnswer() = runBlocking {
        val (login, api) = refusedApi("tok89f1_redir")
        val target = MockWebServer().apply { start(loopback, 0) }
        try {
            target.enqueue(MockResponse.Builder().code(200).body("""{"subsonic-response":{"status":"ok"}}""").build())
            server.enqueue(MockResponse.Builder().code(307).addHeader("Location", target.url("/rest/ping").toString()).build())
            assertEquals("no_answer", api.checkLogin("4", "7"))
            assertEquals("only the initial request may be sent", 1, server.requestCount)
            assertEquals("nothing may be sent to the redirect target", 0, target.requestCount)
            assertTrue(login.isRefused)
        } finally {
            target.close()
        }
    }

    @Test
    fun renewalWhileWaitingToConnectPreventsOldCheckFromBeingWritten() = runBlocking {
        val atConnect = CountDownLatch(1)
        val release = CountDownLatch(1)
        val heldHttp = OkHttpClient.Builder()
            .dns {
                atConnect.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                listOf(loopback)
            }
            .fastFallback(false)
            .addNetworkInterceptor(MusicLogin.Gate)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
        try {
            val (login, api) = refusedApi("tok89f2_old", client = heldHttp)
            ok()
            val pending = async(Dispatchers.IO) { api.checkLogin("4", "7") }
            assertTrue("check must reach connect wait", atConnect.await(5, TimeUnit.SECONDS))
            assertTrue(login.renew(Handed(salt = "s89b", token = "tok89f2_new", count = "5"), "7"))
            release.countDown()
            assertEquals("no_answer", pending.await())
            assertEquals("old check must never be written after renewal", 0, server.requestCount)
        } finally {
            heldHttp.dispatcher.executorService.shutdown()
            heldHttp.connectionPool.evictAll()
        }
    }

    @Test
    fun offlineSwitchedOnWhileWaitingToConnectPreventsCheckFromBeingWritten() = runBlocking {
        val atConnect = CountDownLatch(1)
        val release = CountDownLatch(1)
        val heldHttp = OkHttpClient.Builder()
            .dns {
                atConnect.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                listOf(loopback)
            }
            .fastFallback(false)
            .addNetworkInterceptor(MusicLogin.Gate)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
        try {
            val offline = OfflineSwitch(false)
            val (_, api) = refusedApi("tok89f2_off", client = heldHttp, offline = offline)
            ok()
            val pending = async(Dispatchers.IO) { api.checkLogin("4", "7") }
            assertTrue("check must reach connect wait", atConnect.await(5, TimeUnit.SECONDS))
            offline.on = true
            release.countDown()
            assertEquals("no_answer", pending.await())
            assertEquals("check must never be written once Offline is on", 0, server.requestCount)
        } finally {
            heldHttp.dispatcher.executorService.shutdown()
            heldHttp.connectionPool.evictAll()
        }
    }

    @Test
    fun truncatedOkBodyReturnsNoAnswerAndKeepsRefusal() = runBlocking {
        val (login, api) = refusedApi("tok89f3_cut")
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .setHeader("Content-Type", "application/json")
                .body("""{"subsonic-response":{"status":"ok"""")
                .build()
        )
        assertEquals("no_answer", api.checkLogin("4", "7"))
        assertEquals(1, server.requestCount)
        assertTrue("refusal must remain in place", login.isRefused)
    }

    @Test
    fun html502And200ContainingError40ReturnNoAnswerWithoutAdvancingSchedule() = runBlocking {
        val (login, api) = refusedApi("tok89f3_html")
        server.enqueue(
            MockResponse.Builder()
                .code(502)
                .setHeader("Content-Type", "text/html")
                .body("""<html><body>Bad Gateway "error":{"code":40}</body></html>""")
                .build()
        )
        assertEquals("no_answer", api.checkLogin("4", "7"))

        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .setHeader("Content-Type", "text/html")
                .body("""<html><body>Proxy page "error":{"code":40}</body></html>""")
                .build()
        )
        assertEquals("no_answer", api.checkLogin("4", "7"))
        assertEquals(2, server.requestCount)
        assertTrue(login.isRefused)
    }

    @Test
    fun checkPassExemptionRejectsNonPingNonGetAndSupersededSameTokenPassUnsent() = runBlocking {
        val offline = OfflineSwitch(false)
        val (login, api, handed) = refusedApi("tok89f2_bound", offline = offline)
        val pass = login.pass
        ok()
        // Non-ping path carrying CheckPass must be rejected unsent
        try {
            http.newCall(
                Request.Builder()
                    .url(server.url("/rest/getPlaylists?u=wren&t=${handed.token}&s=${handed.salt}&v=1.16.1&c=NexusMusic&f=json"))
                    .get()
                    .tag(MusicLogin.CheckPass::class.java, MusicLogin.CheckPass(pass, offline))
                    .build()
            ).execute().close()
            fail("non-ping path must not use CheckPass exemption")
        } catch (_: NotSentYet) {
        }
        // POST /rest/ping carrying CheckPass must be rejected unsent
        try {
            http.newCall(
                Request.Builder()
                    .url(server.url("/rest/ping?u=wren&t=${handed.token}&s=${handed.salt}&v=1.16.1&c=NexusMusic&f=json"))
                    .post(okhttp3.RequestBody.EMPTY)
                    .tag(MusicLogin.CheckPass::class.java, MusicLogin.CheckPass(pass, offline))
                    .build()
            ).execute().close()
            fail("POST ping must not use CheckPass exemption")
        } catch (_: NotSentYet) {
        }
        // Same-token renewal replaces Pass -> old CheckPass tag must be rejected unsent
        assertTrue(login.renew(handed, "7"))
        try {
            http.newCall(
                Request.Builder()
                    .url(server.url("/rest/ping?u=wren&t=${handed.token}&s=${handed.salt}&v=1.16.1&c=NexusMusic&f=json"))
                    .get()
                    .tag(MusicLogin.CheckPass::class.java, MusicLogin.CheckPass(pass, offline))
                    .build()
            ).execute().close()
            fail("superseded same-token pass must not use CheckPass exemption")
        } catch (_: NotSentYet) {
        }
        assertEquals("none of the rejected requests may hit the wire", 0, server.requestCount)
    }
}
