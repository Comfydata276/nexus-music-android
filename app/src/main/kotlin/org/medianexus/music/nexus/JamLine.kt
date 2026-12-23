@file:OptIn(okhttp3.internal.OkHttpInternalApi::class)

package org.medianexus.music.nexus

import java.net.ProtocolException
import java.nio.charset.CharacterCodingException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Authenticator
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.Socket
import org.medianexus.music.jam.JamDo
import org.medianexus.music.jam.JamHeard
import org.medianexus.music.jam.JamSpeaks

/** The longest an opening may take, from nothing to a socket. */
private val OPENS_WITHIN = Duration.ofSeconds(15)
/** What a goodbye may take to go, and the server's answer to it. */
private val CLOSES_WITHIN = Duration.ofSeconds(2)

/**
 * The client of the Jams' lines and of nothing else. It begins from an empty builder, never from one
 * of the app's own: a Jam may be on anybody's server, and nothing of the account goes there.
 */
internal fun jamHttp(opensWithin: Duration = OPENS_WITHIN): OkHttpClient = OkHttpClient.Builder()
    .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
    .protocols(listOf(Protocol.HTTP_1_1))
    .cookieJar(CookieJar.NO_COOKIES)
    .cache(null)
    .authenticator(Authenticator.NONE)
    .proxyAuthenticator(Authenticator.NONE)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .callTimeout(opensWithin)
    .webSocketCloseTimeout(CLOSES_WITHIN)
    // Its beats are the machine's. One of OkHttp's would count towards what a guest may say in a second.
    .pingInterval(Duration.ZERO)
    .build()

/**
 * One line of a Jam this person joins. It says what it is given and hands over what it hears; there
 * is no retry here, and nothing is written down. `heard` is told [JamHeard.Opened] at most once, and
 * [JamHeard.Refused] or [JamHeard.Closed] once and last of all.
 */
internal class JamLine(http: OkHttpClient, what: JamDo.Open, private val heard: (JamHeard) -> Unit) : JamSpeaks {
    private val done = AtomicBoolean()
    @Volatile private var opened = false
    private val socket: WebSocket

    init {
        val url = what.address.toHttpUrl()
        // The manifest allows plain HTTP, for people's own servers at home. Never here.
        require(url.isHttps && what.address.startsWith(what.origin + "/")) { "Not a Jam's address." }
        val client = http.newBuilder().addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .removeHeader("Sec-WebSocket-Extensions")
                .header("Accept-Encoding", "identity")
                .build()
            // One question, asked once: no redirect, no second try, no cookie, no cache.
            val response = upgradeOnce(chain, request)
            val socket = response.socket
            if (response.code != 101 || socket == null) return@addInterceptor response
            if (response.headers("Sec-WebSocket-Extensions").isNotEmpty() || response.headers("Sec-WebSocket-Protocol").isNotEmpty()) {
                socket.cancel()
                runCatching { socket.source.close() }
                runCatching { socket.sink.close() }
                throw ProtocolException("Unexpected negotiation.")
            }
            response.newBuilder().socket(Limited(socket, what.most)).build()
        }.build()
        socket = client.newWebSocket(Request.Builder().url(url).header("Origin", what.origin).build(), Receiver())
    }

    override fun say(text: String) {
        // (Refused: the line is as good as gone. It is cut, and says so itself.)
        if (!socket.send(text)) socket.cancel()
    }

    override fun close() {
        // One that was never open has nobody to say goodbye to.
        if (!opened || !socket.close(1000, null)) socket.cancel()
    }

    private fun gone(how: JamHeard) {
        if (done.compareAndSet(false, true)) heard(how)
    }

    private inner class Receiver : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened = true
            heard(JamHeard.Opened)
        }

        // The limit below hands text on as bytes, so that it is read strictly, and bytes as text.
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = heard(
            JamHeard.Message(
                try {
                    Charsets.UTF_8.newDecoder().decode(bytes.asByteBuffer()).toString()
                } catch (_: CharacterCodingException) {
                    ""
                },
            ),
        )

        override fun onMessage(webSocket: WebSocket, text: String) = heard(JamHeard.Message(""))

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            gone(JamHeard.Closed)
            webSocket.close(1000, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (response != null && response.code != 101) return gone(JamHeard.Refused(response.code))
            if (t is TooLong && !done.get()) heard(JamHeard.Message(""))
            gone(JamHeard.Closed)
        }
    }

    /** What the server says, no message of it longer than `most`: refused as it is read. */
    private class Limited(private val delegate: Socket, most: Long) : Socket by delegate {
        override val source = LiveMessageLimit(delegate.source, most, anyKind = true)
    }
}
