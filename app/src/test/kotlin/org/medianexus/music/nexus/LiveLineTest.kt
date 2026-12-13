package org.medianexus.music.nexus

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import okhttp3.internal.concurrent.TaskRunner
import okhttp3.internal.ws.WebSocketWriter
import okio.Buffer
import okio.Socket
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(okhttp3.internal.OkHttpInternalApi::class)
class LiveLineTest {
    private lateinit var server: SSLServerSocket
    private lateinit var http: OkHttpClient
    private val workers = Executors.newCachedThreadPool()
    private val backend = TaskRunner.RealBackend { Thread(it).apply { isDaemon = true } }
    private val tasks = TaskRunner(backend)
    private val events = LinkedBlockingQueue<String>()
    private val stamps = LinkedBlockingQueue<String>()
    private val line = LiveLine(object : LiveLine.Listener {
        override fun opened() { events.add("opened") }
        override fun opened(sample: SharingClock.Sample?, backend: String?) {
            backend?.let(stamps::add)
            opened()
        }
        override fun text(text: String) { events.add(text) }
        override fun rejected(status: Int, body: String) { events.add("rejected $status $body") }
        override fun rejected(status: Int, body: String, backend: String?) {
            backend?.let(stamps::add)
            rejected(status, body)
        }
        override fun malformed() { events.add("malformed") }
        override fun closed() { events.add("closed") }
    })

    @Before
    fun start() {
        val password = "testing".toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply {
            LiveLineTest::class.java.getResourceAsStream("/localhost.p12")!!.use { load(it, password) }
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        server = tls.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket
        server.soTimeout = 5000
        http = nexusHttp(workers, tasks, AtomicInteger(), null).newBuilder()
            .sslSocketFactory(tls.socketFactory, trust.trustManagers[0] as X509TrustManager)
            .build()
    }

    @After
    fun stop() {
        line.cancel()
        server.close()
        workers.shutdown()
        assertTrue(workers.awaitTermination(5, SECONDS))
        http.connectionPool.evictAll()
        for (queue in tasks.activeQueues()) assertTrue(queue.idleLatch().await(5, SECONDS))
        backend.shutdown()
    }

    private val url: HttpUrl get() = "https://localhost:${server.localPort}/nexus/api/live".toHttpUrl()
    private val authorization = "Bearer " + "ab".repeat(32)
    private fun grant() = LiveOpening(url, authorization, "1,1", "0")
    private fun open() = line.open(http, workers, url, authorize = ::grant)
    private fun event() = events.poll(5, SECONDS)

    @Test
    fun theThreeGuardsAreProvedOnTheResolvedOkHttpVersion() {
        assertEquals("When OkHttp changes, re-prove the three guards.", "5.5.1", OkHttp.VERSION)
    }

    @Test
    fun aDeniedOpeningSendsNoRequestAfterTls() {
        val checks = AtomicInteger()
        line.open(http, workers, url) {
            checks.incrementAndGet()
            null
        }
        peer().use {
            assertEquals(-1, it.input.read())
            assertEquals("closed", event())
            assertEquals(1, checks.get())
        }
    }

    @Test
    fun p104ThePhoneNeverOptsIntoJams() {
        open()
        peer().use {
            val head = it.upgrade()
            assertTrue(head.none { row -> row.substringBefore(':').equals("X-Nexus-Jam", ignoreCase = true) })
            assertEquals("opened", event())
        }
    }

    @Test
    fun aStampedSuccessfulUpgradeReachesTheListenerWithItsBackend() {
        open()
        val stamp = "01".repeat(16)
        peer().use {
            it.upgrade("X-Nexus-Backend: $stamp\r\n")
            assertEquals("opened", event())
            assertEquals(stamp, stamps.poll(5, SECONDS))
        }
    }

    @Test
    fun aStampedRefusedUpgradeAlsoCarriesItsBackend() {
        val stamp = "01".repeat(16)
        refusedOnce(403, "X-Nexus-Backend: $stamp\r\n")
        assertEquals(stamp, stamps.poll(5, SECONDS))
    }

    @Test
    fun anUpgradeWithTwoBackendStampsIsMalformed() {
        open()
        val stamp = "01".repeat(16)
        peer().use {
            it.upgrade("X-Nexus-Backend: $stamp\r\nX-Nexus-Backend: $stamp\r\n")
            assertEquals("malformed", event())
        }
    }

    @Test
    fun aDeniedHeartbeatSendsNoFrameAfterAnAllowedHeartbeat() {
        open()
        peer().use {
            val head = it.upgrade()
            assertEquals("GET /nexus/api/live HTTP/1.1", head.first())
            assertEquals(1, head.count { row -> row.equals("Authorization: $authorization", ignoreCase = true) })
            assertTrue(head.none { row -> row.startsWith("Sec-WebSocket-Extensions:", ignoreCase = true) })
            assertEquals("opened", event())
            line.send { """{"heartbeat":{}}""" }
            assertEquals("""{"heartbeat":{}}""", it.clientText())
            line.send { null }
            it.socket.soTimeout = 300
            assertThrows(SocketTimeoutException::class.java) { it.input.read() }
        }
    }

    @Test
    fun eligibilityLostAfterAFrameGrantClosesBeforeTheBytesLeave() {
        val eligible = AtomicBoolean(true)
        line.open(http, workers, url, eligible::get, ::grant)
        peer().use {
            it.upgrade()
            assertEquals("opened", event())
            line.send {
                eligible.set(false)
                """{"heartbeat":{}}"""
            }
            assertEquals(-1, it.input.read())
            assertEquals("closed", event())
        }
    }

    @Test
    fun anUnsolicitedExtensionClosesBeforeOpeningTheLine() {
        open()
        peer().use {
            it.upgrade("Sec-WebSocket-Extensions: permessage-deflate\r\n")
            assertEquals("malformed", event())
            assertEquals(-1, it.input.read())
        }
    }

    @Test
    fun aPeerPingIsRejectedBeforeOkHttpCanAnswerIt() {
        open()
        peer().use {
            it.upgrade()
            assertEquals("opened", event())
            it.frame(0x89, byteArrayOf())
            assertEquals(-1, it.input.read())
            assertEquals("malformed", event())
        }
    }

    @Test
    fun aPeerCloseGetsEofWithoutAReply() {
        open()
        peer().use {
            it.upgrade()
            assertEquals("opened", event())
            it.frame(0x88, byteArrayOf(0x03, 0xe8.toByte()))
            assertEquals(-1, it.input.read())
            assertEquals("closed", event())
        }
    }

    @Test
    fun evenAnOkHttpCloseWriterCannotReachTheSocket() {
        val written = Buffer()
        val socket = object : Socket {
            override val source = Buffer()
            override val sink = written
            override fun cancel() {}
        }
        // OkHttp only writes its Close reply if a listener asks it to. Exercise the
        // same writer and the sink it gets, even though LiveLine cancels in onClosing.
        val lineSocket = LineSocket(socket, stillWanted = { true })
        val stockWriter = WebSocketWriter(true, lineSocket.sink.buffer(), Random(1), false, false, Long.MAX_VALUE)
        assertThrows(IOException::class.java) { stockWriter.writeClose(1000, null) }
        assertEquals(0L, written.size)
    }

    @Test
    fun retryAfterZeroDoesNotCauseASecondOpening() =
        refusedOnce(503, "Retry-After: 0\r\n")

    @Test
    fun redirectDoesNotCauseASecondOpening() =
        refusedOnce(302, "Location: $url\r\n")

    @Test
    fun challengeDoesNotCauseASecondOpening() =
        refusedOnce(401, "WWW-Authenticate: Basic realm=\"test\"\r\n")

    private fun refusedOnce(status: Int, header: String) {
        open()
        peer().use {
            it.head()
            it.write("HTTP/1.1 $status Test\r\n${header}Connection: close\r\nContent-Length: 2\r\n\r\n{}")
        }
        assertNoSecondConnection()
        assertEquals("rejected $status {}", event())
    }

    @Test
    fun resetAfterTheOpeningDoesNotCauseASecondOpening() {
        open()
        peer().use {
            it.head()
            it.socket.setSoLinger(true, 0)
        }
        assertEquals("closed", event())
        assertNoSecondConnection()
    }

    private fun assertNoSecondConnection() {
        server.soTimeout = 300
        val second = try {
            server.accept().apply { close() }
        } catch (_: SocketTimeoutException) {
            null
        }
        assertNull(second)
    }

    @Test
    fun exactlyTheMessageLimitCanArriveAsFragments() {
        open()
        peer().use {
            it.upgrade()
            assertEquals("opened", event())
            repeat(4) { fragment ->
                it.fragment(if (fragment == 0) 1 else if (fragment == 3) 0x80 else 0, 64 * 1024)
            }
            val text = event()
            assertEquals(256 * 1024, text?.length)
            assertTrue(text!!.all { ch -> ch == 'x' })
        }
    }

    @Test
    fun aFragmentedOneMiBMessageClosesBeforeReadingPastTheLimit() {
        open()
        peer().use {
            it.upgrade()
            assertEquals("opened", event())
            // Sixteen 64 KiB frames would total 1 MiB. Hold back the fifth payload:
            // failure must follow its header alone, with only the first 256 KiB sent.
            repeat(4) { fragment -> it.fragment(if (fragment == 0) 1 else 0, 64 * 1024) }
            it.fragment(0, 64 * 1024, omitPayload = true)
            assertEquals("malformed", event())
            assertEquals(-1, it.input.read())
        }
    }

    @Test
    fun aFragmentedMessageOfferedAtOneMiBIsNeverDelivered() {
        open()
        peer().use {
            it.upgrade()
            assertEquals("opened", event())
            // The socket can also reject part of the test peer's write once the cap is hit.
            try {
                repeat(16) { fragment ->
                    it.fragment(if (fragment == 0) 1 else if (fragment == 15) 0x80 else 0, 64 * 1024)
                }
            } catch (_: java.io.IOException) {
            }
            assertEquals("malformed", event())
        }
    }

    @Test
    fun malformedUtf8IsNeverPassedToCoreAsReplacementText() {
        open()
        peer().use {
            it.upgrade()
            assertEquals("opened", event())
            it.frame(0x81, byteArrayOf(0xc3.toByte(), 0x28))
            assertEquals("malformed", event())
        }
    }

    private fun peer() = Peer((server.accept() as SSLSocket).apply { soTimeout = 5000 })

    private class Peer(val socket: SSLSocket) : AutoCloseable {
        val input = BufferedInputStream(socket.inputStream)
        private val output = socket.outputStream

        fun head(): List<String> {
            val lines = mutableListOf<String>()
            val line = StringBuilder()
            while (true) {
                val byte = input.read()
                if (byte == -1) throw EOFException()
                if (byte == '\n'.code) {
                    if (line.isEmpty()) return lines
                    lines.add(line.toString())
                    line.setLength(0)
                } else if (byte != '\r'.code) {
                    line.append(byte.toChar())
                }
            }
        }

        fun upgrade(headers: String = ""): List<String> {
            val opening = head()
            val key = opening.single { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(": ")
            val accept = MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            write("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                "Sec-WebSocket-Accept: ${Base64.getEncoder().encodeToString(accept)}\r\n$headers\r\n")
            return opening
        }

        fun clientText(): String {
            assertEquals(0x81, input.read())
            val size = input.read()
            assertTrue(size in 0x80..0xfd)
            val mask = input.readNBytes(4)
            val bytes = input.readNBytes(size and 0x7f)
            return bytes.mapIndexed { at, byte -> (byte.toInt() xor mask[at % 4].toInt()).toByte() }
                .toByteArray().decodeToString()
        }

        fun write(text: String) {
            output.write(text.encodeToByteArray())
            output.flush()
        }

        fun frame(flags: Int, payload: ByteArray) {
            require(payload.size < 126)
            output.write(Buffer().writeByte(flags).writeByte(payload.size).write(payload).readByteArray())
            output.flush()
        }

        fun fragment(flags: Int, bytes: Int, omitPayload: Boolean = false) {
            output.write(Buffer().writeByte(flags).writeByte(127).writeLong(bytes.toLong()).readByteArray())
            if (!omitPayload) output.write(ByteArray(bytes) { 'x'.code.toByte() })
            output.flush()
        }

        override fun close() = socket.close()
    }
}
