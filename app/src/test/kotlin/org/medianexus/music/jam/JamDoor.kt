package org.medianexus.music.jam

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okio.Buffer

/**
 * Somebody else's Jam server, as far as a guest sees one: HTTPS on this machine, an opening looked
 * at and answered as the test says, and text both ways. What it says is written out here as the
 * server's own forms have it (`core/src/nexus/jam/guest.rs`); core reads it, strictly.
 */
internal class JamDoor : AutoCloseable {
    private val password = "testing".toCharArray()
    private val store = KeyStore.getInstance("PKCS12").apply {
        JamDoor::class.java.getResourceAsStream("/localhost.p12")!!.use { load(it, password) }
    }
    private val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    private val tls = SSLContext.getInstance("TLS").apply {
        init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }.keyManagers, trust.trustManagers, null)
    }
    private val server = tls.serverSocketFactory.createServerSocket(0, 8, InetAddress.getLoopbackAddress()) as SSLServerSocket

    /** What the next openings are answered with: null, a socket. */
    @Volatile var refuses: String? = null
    /** Headers beside the usual ones of an opened socket. */
    @Volatile var adds = ""
    private val came = LinkedBlockingQueue<Guest>()
    private val all = java.util.concurrent.CopyOnWriteArrayList<Guest>()

    val origin = "https://localhost:${server.localPort}"
    val link = "$origin/jam/$CODE"

    init {
        thread(isDaemon = true, name = "jam-door") {
            while (true) {
                val socket = try { server.accept() as SSLSocket } catch (_: IOException) { return@thread }
                thread(isDaemon = true, name = "jam-door-guest") { runCatching { Guest(socket).also { all += it }.hold() } }
            }
        }
    }

    /** The app's own client, that trusts this door's certificate too. */
    fun trusting(http: OkHttpClient): OkHttpClient =
        http.newBuilder().sslSocketFactory(tls.socketFactory, trust.trustManagers[0] as X509TrustManager).build()

    fun guest(): Guest = came.poll(5, SECONDS) ?: throw AssertionError("nobody came to the door")
    fun nobody(millis: Long = 300): Boolean = came.poll(millis, java.util.concurrent.TimeUnit.MILLISECONDS) == null

    override fun close() {
        server.close()
        all.forEach { it.cut() }
    }

    inner class Guest(private val socket: SSLSocket) {
        private val input = BufferedInputStream(socket.inputStream)
        private val output = socket.outputStream
        /** The request line and every header, as they came. */
        lateinit var opening: List<String>
        private val frames = LinkedBlockingQueue<String>()

        fun hold() {
            opening = head()
            val refusal = refuses
            if (refusal != null) {
                output.write("HTTP/1.1 $refusal\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                came += this
                return cut()
            }
            val key = opening.single { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(": ")
            val accept = MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            output.write(
                ("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                    "Sec-WebSocket-Accept: ${Base64.getEncoder().encodeToString(accept)}\r\n$adds\r\n").toByteArray(),
            )
            output.flush()
            came += this
            try {
                while (true) frames += frame()
            } catch (_: IOException) {
                frames += GONE
            }
        }

        private fun head(): List<String> {
            val lines = mutableListOf<String>()
            val line = StringBuilder()
            while (true) when (val byte = input.read()) {
                -1 -> throw EOFException()
                '\n'.code -> {
                    if (line.isEmpty()) return lines
                    lines += line.toString()
                    line.setLength(0)
                }
                '\r'.code -> Unit
                else -> line.append(byte.toChar())
            }
        }

        private fun frame(): String {
            val flags = input.read().also { if (it == -1) throw EOFException() }
            val small = input.read() and 0x7f
            val size = when (small) {
                126 -> (input.read() shl 8) or input.read()
                127 -> error("nothing a guest says is so long")
                else -> small
            }
            val mask = input.readNBytes(4)
            val bytes = input.readNBytes(size).mapIndexed { at, byte -> (byte.toInt() xor mask[at % 4].toInt()).toByte() }.toByteArray()
            return when (flags) {
                0x81 -> bytes.decodeToString()
                0x88 -> CLOSE
                0x89 -> "ping"
                0x8a -> "pong"
                else -> "flags $flags"
            }
        }

        /** The next thing the guest said, or [CLOSE], or [GONE]. */
        fun hears(within: Long = 5): String = frames.poll(within, SECONDS) ?: throw AssertionError("the guest said nothing")
        fun said(): JsonObject = Json.parseToJsonElement(hears()).jsonObject
        /** The next thing that is no beat. */
        fun pressed(): JsonObject {
            while (true) said().let { if ("beat" !in it) return it }
        }

        fun says(text: String) = frame(0x81, text.encodeToByteArray())

        @Synchronized
        fun frame(flags: Int, payload: ByteArray, declared: Long = payload.size.toLong()) {
            val head = Buffer().writeByte(flags)
            when {
                declared < 126 -> head.writeByte(declared.toInt())
                declared < 65_536 -> head.writeByte(126).writeShort(declared.toInt())
                else -> head.writeByte(127).writeLong(declared)
            }
            output.write(head.write(payload).readByteArray())
            output.flush()
        }

        fun cut() {
            runCatching { socket.close() }
        }

        /** In, and shown the Jam. */
        fun welcome(name: String = "Ash", proof: String = PROOF, view: String = view()) {
            says("""{"welcome":{"participant":1,"name":"$name","proof":"$proof","run":"$RUN","generation":1,"next":1,"next_search":1,"picks_max":5,"terms":1}}""")
            says(view)
        }
    }

    companion object {
        const val CODE = "0123456789abcdef0123456789abcdef0123456789abcdef"
        const val CLOSE = "(close)"
        const val GONE = "(gone)"
        val PROOF = "ab".repeat(32)
        val RUN = "11".repeat(16)
        val SONG = "21".repeat(16)

        fun entry(n: Int, title: String = "Queued $n", by: Int? = null, name: String? = null) =
            """{"entry":"${"%02x".format(0x30 + n).repeat(16)}","title":"$title","artist":"A band","by":$by,"name":${name?.let { "\"$it\"" }}}"""

        fun view(
            n: Int = 1, title: String = "Now", steer: Boolean = true, sounding: Boolean = true, positionMs: Long = 61_000, song: String = SONG,
            queue: List<String> = listOf(entry(1), entry(2)), people: String = """{"participant":1,"name":"Ash"}""", here: Int = 1, state: String = "playing",
        ): String {
            val now = """{"song":"$song","title":"$title","artist":"A band","duration_ms":200000,"position_ms":$positionMs,"ago_ms":0,"sounding":$sounding,"by":null,"name":null}"""
            return """{"view":{"run":"$RUN","generation":1,"n":$n,"revision":$n,"state":"$state","open":true,"search":true,"steer":$steer,"here":$here,"people":[$people],""" +
                """"now":${if (state == "playing") now else "null"},"queue":[${queue.joinToString(",")}],"more":0,"later":[],"shuffle":false,"repeat":"off"}}"""
        }

        fun cover(song: String = SONG, dot: Int = 7): String =
            """{"cover":{"song":"$song","pixels":"${Base64.getEncoder().encodeToString(ByteArray(64 * 64 * 3) { dot.toByte() })}"}}"""

        fun over(why: String) = """{"over":{"why":"$why"}}"""
        fun result(n: Long, outcome: String) = """{"result":{"n":$n,"outcome":"$outcome"}}"""
    }
}
