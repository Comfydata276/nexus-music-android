package org.medianexus.music.net

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** P93 A: core's check of a set-aside login says whether it asked the server at all, so that
 *  "no answer" from a server that is not there is told apart from a check never sent. What is
 *  sent is unchanged (P89's own tests). */
class MusicCheckAskedTest {
    private val loopback = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))
    private lateinit var server: MockWebServer

    private fun client(dns: okhttp3.Dns = okhttp3.Dns { listOf(loopback) }) = OkHttpClient.Builder()
        .dns(dns).fastFallback(false).addNetworkInterceptor(MusicLogin.Gate)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

    @Before
    fun start() {
        server = MockWebServer()
        server.start(loopback, 0)
    }

    @After
    fun stop() {
        server.close()
        MusicLogin.Gate.forgetForTests()
    }

    private fun refused(token: String, http: OkHttpClient = client(), offline: OfflineSwitch = OfflineSwitch()): Pair<MusicLogin, Subsonic> {
        val login = MusicLogin(Handed(salt = "s93", token = token, count = "4"), generation = "7", proven = true)
        login.refuseCount("4", "7")
        return login to Subsonic(server.url("/").toString(), "wren", login, http, offline)
    }

    private fun check(api: Subsonic): Pair<String?, Boolean> = runBlocking {
        var asked = true
        api.checkLogin("4", "7") { asked = false } to asked
    }

    @Test
    fun offlineNeverAsks() {
        val (_, api) = refused("tok93_off", offline = OfflineSwitch(true))
        assertEquals("no_answer" to false, check(api))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theServerSayingNoOrNothingUsableWasAsked() {
        val (_, api) = refused("tok93_no")
        server.enqueue(MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
            .body("""{"subsonic-response":{"status":"failed","error":{"code":40,"message":"Wrong username or password"}}}""").build())
        assertEquals("refused" to true, check(api))
        server.enqueue(MockResponse.Builder().code(502).body("Bad Gateway").build())
        assertEquals("no_answer" to true, check(api))
    }

    @Test
    fun aServerThatIsNotThereWasAsked() {
        val (_, api) = refused("tok93_gone")
        server.close()
        assertEquals("no_answer" to true, check(api))
    }

    @Test
    fun aCheckStoppedAtTheWriteByARenewalNeverAsked() = runBlocking {
        val atConnect = CountDownLatch(1)
        val release = CountDownLatch(1)
        val held = client { atConnect.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); listOf(loopback) }
        try {
            val (login, api) = refused("tok93_old", held)
            var asked = true
            val pending = async(Dispatchers.IO) { api.checkLogin("4", "7") { asked = false } }
            assertTrue(atConnect.await(5, TimeUnit.SECONDS))
            assertTrue(login.renew(Handed(salt = "s93b", token = "tok93_new", count = "5"), "7"))
            release.countDown()
            assertEquals("no_answer", pending.await())
            assertEquals(false, asked)
            assertEquals(0, server.requestCount)
        } finally {
            held.dispatcher.executorService.shutdown()
            held.connectionPool.evictAll()
        }
    }
}
