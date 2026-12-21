package org.medianexus.music.nexus

import java.security.KeyStore
import kotlinx.coroutines.flow.first
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.internal.concurrent.TaskRunner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * **The backend's line** (`nexus/Line.kt`; the review of P7, MUST 3 and 8): the machine is asked at
 * the send itself and an ask it no longer waits for is dropped with nothing written; no request is
 * ever sent on a connection left idle in a pool (a proxy closes idle ones); a follow-up OkHttp
 * would send by itself (a 503 with "Retry-After: 0") is never written, and the ask is given the
 * first answer; a request the server closed on after receiving it is never sent again.
 */
@OptIn(okhttp3.internal.OkHttpInternalApi::class)
class LineTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    private val calls = Executors.newFixedThreadPool(2)
    private val backend = TaskRunner.RealBackend { Thread(it).apply { isDaemon = true } }
    private val sent = AtomicInteger()

    @Before
    fun start() {
        val password = "testing".toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply { LineTest::class.java.getResourceAsStream("/localhost.p12")!!.use { load(it, password) } }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        server = MockWebServer().apply { useHttps(context.socketFactory) }
        server.start()
        http = nexusHttp(calls, TaskRunner(backend), sent, null).newBuilder().sslSocketFactory(context.socketFactory, trust.trustManagers[0] as X509TrustManager).build()
    }

    @After
    fun stop() {
        server.close()
        calls.shutdownNow()
        backend.shutdown()
    }

    private val url: HttpUrl get() = server.url("/nexus/api/signin").newBuilder().host("localhost").build()

    private fun ask(stillWanted: () -> Boolean = { true }): Sent =
        exchange(http, url, post = true, authorization = "", body = "{}".toByteArray(), userAgent = "test", withinMs = 10_000, most = 4096, stillWanted = stillWanted)

    @Test
    fun anAskNoLongerWaitedForAtItsSendIsDroppedWithNothingWritten() {
        server.enqueue(MockResponse.Builder().body("{}").build())
        assertTrue(ask(stillWanted = { false }) is Sent.Dropped)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun anAccountChangeAfterTheGrantAndBeforeRequestHeadersWritesNothing() {
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val afterGrant = http.newBuilder().addNetworkInterceptor { chain ->
            allowed.set(false)
            chain.proceed(chain.request())
        }.build()
        server.enqueue(MockResponse.Builder().body("{}").build())
        val result = exchange(afterGrant, url, false, "", ByteArray(0), "test", 10_000, 4096,
            stillWanted = allowed::get, mayWrite = allowed::get)
        assertEquals(Sent.Dropped, result)
        assertEquals(0, server.requestCount)
        assertEquals(0, sent.get())
    }

    @Test
    fun theHeaderCheckRunsBeforeTheRequestReachesTheServer() {
        server.enqueue(MockResponse.Builder().body("{}").build())
        val result = exchange(http, url, false, "", ByteArray(0), "test", 10_000, 4096, mayWrite = {
            assertEquals(0, server.requestCount)
            assertEquals(0, sent.get())
            true
        })
        assertTrue(result is Sent.Answer)
        assertEquals("GET", server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS)?.method)
        assertEquals(1, sent.get())
    }

    @Test
    fun diagnosticsOffDropsAnUploadWaitingForTheMachineAtTheSend() {
        val root = java.nio.file.Files.createTempDirectory("diagnostics-send").toFile()
        val diagnostics = CleanDiagnostics(root, "test", System::currentTimeMillis, { JournalLoss() }) { }
        try {
            val upload = url.newBuilder().encodedPath("/nexus/api/diag/send").build()
            server.enqueue(MockResponse.Builder().body("{}").build())
            val got = exchange(
                http, upload, post = true, authorization = "", body = "{}".toByteArray(),
                userAgent = "test", withinMs = 10_000, most = 4096,
                stillWanted = {
                    // The tap lands after waits_for was queued but before it returns yes.
                    diagnostics.choose(false)
                    true
                },
                diagnosticsOff = { diagnostics.explicitlyOff },
            )
            assertEquals(Sent.Dropped, got)
            assertEquals(0, server.requestCount)
            assertTrue(ask() is Sent.Answer)
            assertEquals(1, server.requestCount)
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(10_000) {
                    diagnostics.settings.first { !it.switchedOn && it.choiceWrite == ChoiceWrite.SAVED }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theValidatedBackendIsReportedAtTheHeadAndKeptWithTheAnswer() {
        val stamp = "01".repeat(16)
        server.enqueue(MockResponse.Builder().addHeader("X-Nexus-Backend", stamp).body("{}").build())
        val heads = mutableListOf<String>()
        val answer = exchange(
            http, url, false, "", ByteArray(0), "test", 10_000, 4096, heardBackend = { heads += it },
        ) as Sent.Answer
        assertEquals(listOf(stamp), heads)
        assertEquals(stamp, answer.backend)
        server.enqueue(MockResponse.Builder().body("{}").build())
        assertEquals(null, (ask() as Sent.Answer).backend)
    }

    @Test
    fun theStandInAnswersTheRequestsQueueWithAStampedEmptyPage() {
        val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
        standIn.backendThere = true
        standIn.start()
        try {
            val body = """{"head":{"speaks":[1,1],"restore":1},"call":{"ask":"queue","after":null}}"""
            val answer = exchange(
                http, (standIn.address + "/nexus/api/requests").toHttpUrl(), post = true, authorization = "",
                body = body.toByteArray(), userAgent = "test", withinMs = 10_000, most = 4096,
            ) as Sent.Answer
            assertEquals(200, answer.status)
            assertEquals(BackendStandIn.BACKEND_ID, answer.backend)
            val done = Json.parseToJsonElement(answer.body.decodeToString()).jsonObject.getValue("done").jsonObject
            assertEquals(Json.parseToJsonElement("""{"answer":"queue","items":[],"next":null}"""), done["result"])
            val stamp = done.getValue("receipt").jsonObject.getValue("stamp").jsonObject
            assertEquals(JsonPrimitive(BackendStandIn.BACKEND_ID), stamp["backend"])
        } finally {
            standIn.stop()
        }
    }

    @Test
    fun anAmbiguousBackendStampDoesNotReachTheAccountMachineAsAnAnswer() {
        val stamp = "01".repeat(16)
        server.enqueue(MockResponse.Builder().addHeader("X-Nexus-Backend", stamp)
            .addHeader("X-Nexus-Backend", stamp).body("{}").build())
        server.enqueue(MockResponse.Builder().addHeader("X-Nexus-Backend", "bad").body("{}").build())
        repeat(2) {
            val result = ask()
            assertEquals("cut", (result as? Sent.Failed)?.how)
        }
    }

    @Test
    fun aFollowUpOkHttpWouldSendIsNeverWrittenAndTheFirstAnswerIsGiven() {
        server.enqueue(MockResponse.Builder().code(503).setHeader("Retry-After", "0").body("""{"busy":true}""").build())
        server.enqueue(MockResponse.Builder().code(200).body("{}").build())
        val got = ask()
        assertTrue("$got", got is Sent.Answer)
        assertEquals(503, (got as Sent.Answer).status)
        assertEquals("""{"busy":true}""", String(got.body))
        assertEquals("a second request was written", 1, server.requestCount)
    }

    @Test
    fun noRequestGoesOnAConnectionLeftIdle() {
        server.enqueue(MockResponse.Builder().body("{}").build())
        server.enqueue(MockResponse.Builder().body("{}").build())
        assertTrue(ask() is Sent.Answer)
        assertTrue(ask() is Sent.Answer)
        val first = server.takeRequest()
        val second = server.takeRequest()
        assertNotEquals("the second ask was sent on the first one's connection", first.connectionIndex, second.connectionIndex)
    }

    @Test
    fun aServerThatClosesAfterEachAnswerIsAnsweredEveryTime() {
        repeat(3) { server.enqueue(MockResponse.Builder().setHeader("Connection", "close").body("{}").onResponseEnd(SocketEffect.CloseSocket()).build()) }
        repeat(3) { assertTrue(ask() is Sent.Answer) }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aRequestTheServerClosedOnAfterReceivingItIsNeverSentAgain() {
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build())
        server.enqueue(MockResponse.Builder().body("{}").build())
        val got = ask()
        assertTrue("$got", got is Sent.Failed)
        assertEquals("sent again", 1, server.requestCount)
    }
}
