package org.medianexus.music.playback

import android.app.Application
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.medianexus.music.Reach
import org.medianexus.music.graph
import org.medianexus.music.signIn
import org.robolectric.Shadows.shadowOf

/**
 * A music server for the tests that run the playback service whole: it answers like
 * Navidrome just enough for someone to be signed in (every request is answered "ok", with
 * nothing in it, unless a test says otherwise), and remembers what it was asked.
 */
class StandInServer {
    private val server = MockWebServer()

    /** What was asked, as "endpoint id" ("star s3"), in order. */
    val asked = CopyOnWriteArrayList<String>()

    /** Set, a song asked for is not answered until the server stops: the player waits for
     *  it, making it ready, and nothing fails. */
    @Volatile var holdStreams = false
    private val streamsHeld = java.util.concurrent.CountDownLatch(1)

    /** Endpoints the server refuses, with its own words for why. */
    val refuses = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** What an endpoint answers with, inside the response, when it has something to say. */
    val answers = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The same for one id of an endpoint ("getPlaylist p1"), ahead of [answers]. */
    val answersById = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The next request for one id of an endpoint ("getPlaylist p1") waits until its latch is
     *  let go (once; ten seconds at most). */
    val holdOnce = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

    /** Set, the second ping (the app's first ask after the sign-in's own) is answered only
     *  after this many milliseconds: a slow first connection (P73). */
    @Volatile var secondPingAfterMillis = 0L

    /** Set, the second ping is never answered while the server runs: a link that swallows it,
     *  as a server truly out of reach does (P74 R16: an answer that comes after the ask was
     *  given up is now heard, and any answer is a reason to ask again). */
    @Volatile var secondPingUnanswered = false
    private val pingHeld = java.util.concurrent.CountDownLatch(1)

    /** Set, every ping from the second on waits until it is let go (a minute at most): the app's
     *  first look at the server, on a slow first connection, and any it takes meanwhile. */
    @Volatile var holdSecondPing: java.util.concurrent.CountDownLatch? = null

    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val endpoint = request.url.encodedPath.substringAfterLast('/').removeSuffix(".view")
                val named = listOfNotNull(endpoint, request.url.queryParameter("id")).joinToString(" ")
                asked += named
                holdOnce.remove(named)?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                if (named == "ping" && secondPingAfterMillis > 0 && asked.count { it == "ping" } == 2) Thread.sleep(secondPingAfterMillis)
                if (named == "ping" && secondPingUnanswered && asked.count { it == "ping" } == 2) pingHeld.await(60, java.util.concurrent.TimeUnit.SECONDS)
                if (named == "ping" && asked.count { it == "ping" } >= 2) holdSecondPing?.await(60, java.util.concurrent.TimeUnit.SECONDS)
                if (endpoint == "stream" && holdStreams) streamsHeld.await(60, java.util.concurrent.TimeUnit.SECONDS)
                val refusal = refuses[endpoint]
                val body = if (refusal != null) {
                    """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":0,"message":"$refusal"}}}"""
                } else {
                    val more = (answersById[named] ?: answers[endpoint])?.let { ",$it" }.orEmpty()
                    """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.58.0"$more}}"""
                }
                return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(body).build()
            }
        }
        server.start()
    }

    fun stop() {
        streamsHeld.countDown()
        pingHeld.countDown()
        server.close()
    }

    val address: String get() = server.url("/").toString()

    /**
     * Signs the app in to this server, and returns once the account's objects are there.
     * (Waited for here, before a test begins: it is other threads' work.) The objects of
     * this sign-in, not the last one's: signed out and in again as the same person, the
     * accounts may not yet have let the old ones go, and are briefly with nobody after.
     */
    fun signIn(app: Application, username: String = "tester") {
        // (After the machine's own start, which reads what is kept and publishes from it: a
        // sign-in written under it would be published twice, the second replacing the first.)
        checkNotNull(runBlocking { withTimeoutOrNull(30_000) { app.graph.session.restored() } }) {
            "timed out waiting for the stand-in's initial session restoration"
        }
        app.graph.session.signIn(address, username, "a password")
        var waitingFor = "the signed-in session for $username"
        val account = runBlocking {
            withTimeoutOrNull(30_000) {
                val signedIn = app.graph.session.state.first { it is org.medianexus.music.SessionState.SignedIn && it.account.username == username } as org.medianexus.music.SessionState.SignedIn
                waitingFor = "the account graph for $username"
                app.graph.accounts.state.first { it?.api === signedIn.api }
            }
        }
        checkNotNull(account) { "timed out waiting for $waitingFor" }
    }

    /**
     * Waits until the app has heard that this server is there, and has no look at it under way.
     * It gives its first look a few seconds of this machine's time (not of the clock a test
     * moves on), and with no answer by then takes the server to be out of reach until it answers:
     * a test about a server that is there begins after this, or how fast the machine is decides.
     */
    fun heard(app: Application) {
        val watch = app.graph.watch
        val limit = System.nanoTime() + 60_000_000_000L
        while (watch.lastAskForTests()?.isCompleted != true || watch.state.value != Reach()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < limit) { "the app has not heard from the server within a minute (${watch.state.value}, asked $asked)" }
            Thread.sleep(5)
        }
    }
}
