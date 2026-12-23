@file:OptIn(okhttp3.internal.OkHttpInternalApi::class)
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package org.medianexus.music.nexus

import java.io.IOException
import java.net.ProtocolException
import java.net.Proxy
import java.nio.charset.CharacterCodingException
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.internal.connection.ConnectInterceptor
import okhttp3.internal.connection.RealCall
import okhttp3.internal.http.BridgeInterceptor
import okhttp3.internal.http.CallServerInterceptor
import okhttp3.internal.http.RealInterceptorChain
import okhttp3.internal.ws.WebSocketWriter
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.ForwardingSink
import okio.Sink
import okio.Socket
import okio.Timeout
import okio.buffer

private const val LIVE_PATH = "/nexus/api/live"
private const val REFUSAL_BYTES = 4096L

/** The opening grant. Kept in memory only, for this call. */
internal class LiveOpening(
    val url: HttpUrl, val authorization: String, val speaks: String, val restore: String,
    /** One-host mode only: `X-Nexus-Host: 1`, asking a server that judges for its word. */
    val host: String? = null,
)

/**
 * One possible live connection. OkHttp makes and checks the opening and reads the frames.
 * Its writer encodes each granted text message directly on the writer's thread.
 */
internal class LiveLine(
    private val listener: Listener,
    private val clock: SharingClock? = null,
    private val wireForTests: ((Socket) -> Socket)? = null,
) {
    interface Listener {
        fun opened()
        fun opened(sample: SharingClock.Sample?, backend: String?) = opened()
        fun text(text: String)
        fun rejected(status: Int, body: String)
        fun rejected(status: Int, body: String, backend: String?) = rejected(status, body)
        fun malformed()
        fun closed()
    }

    private val done = AtomicBoolean()
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var wire: LineSocket? = null
    val isOpen: Boolean get() = wire != null && !done.get()
    private var openingSample: SharingClock.Sample? = null
    private var openingBackend: String? = null

    fun open(
        http: OkHttpClient, reader: ExecutorService, url: HttpUrl,
        stillWanted: () -> Boolean = { true }, authorize: () -> LiveOpening?,
    ) {
        require(url.isHttps && url.encodedPath == LIVE_PATH && url.query == null &&
            url.fragment == null && url.username.isEmpty() && url.password.isEmpty())
        val liveHttp = http.newBuilder()
            .dispatcher(Dispatcher(reader))
            .proxy(Proxy.NO_PROXY)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .pingInterval(java.time.Duration.ZERO)
            .addInterceptor { chain ->
                val opening = chain.request().newBuilder()
                    .removeHeader("Sec-WebSocket-Extensions")
                    .header("Accept-Encoding", "identity")
                    .build()
                val allowed = { !done.get() && stillWanted() }
                val response = oneUpgrade(chain, opening, allowed, authorize, clock) { openingSample = it }
                val socket = response.socket
                openingBackend = try {
                    response.headers.backendStamp()
                } catch (bad: ProtocolException) {
                    socket?.cancel()
                    runCatching { response.close() }
                    runCatching { socket?.source?.close() }
                    runCatching { socket?.sink?.close() }
                    throw bad
                }
                if (response.code != 101 || socket == null) return@addInterceptor response
                if (response.headers("Sec-WebSocket-Extensions").isNotEmpty() ||
                    response.headers("Sec-WebSocket-Protocol").isNotEmpty()
                ) {
                    socket.cancel()
                    runCatching { socket.source.close() }
                    runCatching { socket.sink.close() }
                    throw ProtocolException("Unexpected live line negotiation.")
                }
                if (!allowed()) {
                    socket.cancel()
                    runCatching { response.close() }
                    runCatching { socket.source.close() }
                    runCatching { socket.sink.close() }
                    throw NotWaited()
                }
                val wrapped = LineSocket(wireForTests?.invoke(socket) ?: socket, allowed)
                wire = wrapped
                response.newBuilder().socket(wrapped).build()
            }.build()
        webSocket = liveHttp.newWebSocket(Request.Builder().url(url).build(), receiver)
        if (done.get()) webSocket?.cancel()
    }

    enum class Sent { NOT_ATTEMPTED, WRITTEN, FAILED }

    /** Called only by the line's writer. The grant and text are never queued inside OkHttp. */
    fun send(authorize: () -> String?): Sent {
        val socket = wire ?: run {
            cancel()
            return Sent.NOT_ATTEMPTED
        }
        if (done.get()) return Sent.NOT_ATTEMPTED
        try {
            val text = authorize() ?: return Sent.NOT_ATTEMPTED
            if (done.get()) return Sent.NOT_ATTEMPTED
            socket.write(text)
            return Sent.WRITTEN
        } catch (_: Exception) {
            cancel()
        } catch (_: LinkageError) {
            cancel()
        }
        return Sent.FAILED
    }

    fun cancel() {
        finish { listener.closed() }
    }

    private inline fun finish(report: () -> Unit) {
        if (done.compareAndSet(false, true)) {
            webSocket?.cancel()
            wire?.cancel()
            report()
        }
    }

    private val receiver = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!done.get()) listener.opened(openingSample, openingBackend)
        }

        override fun onMessage(webSocket: WebSocket, text: String) = finish { listener.malformed() }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            if (done.get()) return
            val text = try {
                Charsets.UTF_8.newDecoder().decode(bytes.asByteBuffer()).toString()
            } catch (_: CharacterCodingException) {
                return finish { listener.malformed() }
            }
            listener.text(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            cancel()
            // We cancel instead of replying with an ungranted Close. Release OkHttp's
            // writer allocation even though its graceful-close path won't run.
            wire?.let { runCatching { it.sink.close() } }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (response != null && response.code != 101) {
                val body = readRefusal(response)
                finish { listener.rejected(response.code, body, openingBackend) }
            } else if (t is ProtocolException) {
                finish { listener.malformed() }
            } else {
                cancel()
            }
            // A cancellation can reach the call between receiving 101 and installing
            // the WebSocket reader. On this network thread it is safe to release both.
            wire?.let {
                runCatching { it.source.close() }
                runCatching { it.sink.close() }
            }
        }
    }
}

/**
 * The application interceptor replaces OkHttp 5.5.1's retry/follow-up stage for this GET.
 * The inner interceptor runs after ConnectInterceptor immediately before CallServerInterceptor.
 * RealWebSocket skips client network interceptors and installs its own EventListener.NONE.
 */
private fun oneUpgrade(
    outer: Interceptor.Chain, request: Request, stillWanted: () -> Boolean, authorize: () -> LiveOpening?,
    clock: SharingClock?, observed: (SharingClock.Sample?) -> Unit,
): Response {
    val gate = Interceptor { next ->
        val permitted = authorize()
        if (permitted == null || permitted.url != next.request().url) throw NotWaited()
        val withGrant = next.request().newBuilder()
            .header("Authorization", permitted.authorization)
            .header("X-Nexus-Speaks", permitted.speaks)
            .header("X-Nexus-Restore", permitted.restore)
            .apply { permitted.host?.let { header("X-Nexus-Host", it) } }
            .build()
        if (!stillWanted()) throw NotWaited()
        val started = clock?.take()
        next.proceed(withGrant).also { reply ->
            if (reply.code == 101 && clock != null && started != null) observed(clock.sample(started, reply))
        }
    }
    return upgradeOnce(outer, request, gate)
}

/** The same with nothing to check at the write, or whatever `gates` check: a Jam's line, too. */
internal fun upgradeOnce(outer: Interceptor.Chain, request: Request, vararg gates: Interceptor): Response {
    val call = outer.call() as RealCall
    val chain = RealInterceptorChain(
        call, listOf(BridgeInterceptor(), ConnectInterceptor, *gates, CallServerInterceptor), 0, null, request,
    )
    call.enterNetworkInterceptorExchange(request, true, chain)
    var failed = true
    try {
        if (call.isCanceled()) throw NotWaited()
        val response = chain.proceed(request)
        failed = false
        return response
    } finally {
        call.exitNetworkInterceptorExchange(failed)
    }
}

private fun readRefusal(response: Response): String = try {
    val body = Buffer()
    val source = response.body.source()
    while (body.size <= REFUSAL_BYTES && source.read(body, REFUSAL_BYTES + 1 - body.size) != -1L) {
        // Limit the complete refusal before it can reach the machine.
    }
    if (body.size > REFUSAL_BYTES) "" else Charsets.UTF_8.newDecoder().decode(body.readByteString().asByteBuffer()).toString()
} catch (_: IOException) {
    ""
}

/** RealWebSocket never sends automatically on this line. Its reader still owns the socket lifetime. */
internal class LineSocket(private val delegate: Socket, stillWanted: () -> Boolean) : Socket {
    override val source = LiveMessageLimit(delegate.source)
    override val sink = object : Sink {
        override fun write(source: Buffer, byteCount: Long) {
            throw IOException("Unpermitted live frame.")
        }
        override fun close() = closeWriter()
        override fun flush() {}
        override fun timeout(): Timeout = delegate.sink.timeout()
    }

    private val output = object : ForwardingSink(delegate.sink) {
        override fun write(source: Buffer, byteCount: Long) {
            if (!stillWanted()) throw NotWaited()
            super.write(source, byteCount)
        }
    }
    private val writer = WebSocketWriter(
        true, output.buffer(), SecureRandom(), false, false, Long.MAX_VALUE,
    )

    @Synchronized
    fun write(text: String) {
        val bytes = text.encodeUtf8()
        if (bytes.size > LIVE_MESSAGE_BYTES) throw ProtocolException("Invalid live frame.")
        writer.writeMessageFrame(1, bytes)
    }

    @Synchronized
    private fun closeWriter() = delegate.sink.close()

    override fun cancel() = delegate.cancel()
}
