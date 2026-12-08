package org.medianexus.music.playback

import java.io.File
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.net.Handed
import org.medianexus.music.net.Http
import org.medianexus.music.net.MusicCalls
import org.medianexus.music.net.MusicLogin
import org.medianexus.music.net.md5Hex

/**
 * **What the car's folders and artwork waited on** (P81), in the car record: each one's call to
 * the music server, how long it was queued, connecting, held at the music-login Gate (and behind
 * what kind of request) and waiting for the server, and what came of it; and whether the login
 * was proven when the car first asked. Measured only, and nothing private in any line.
 */
class CarWaitsTest {
    @get:Rule val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val streamHeld = CountDownLatch(1)
    private val http = Http.client("test")

    private var wall = 1_800_000_000_000L
    private var since = 100_000L
    private var awake = 100_000L

    private fun log() = CarLog(File(folder.root, "car-record.json"), wall = { wall }, since = { since }, awake = { awake }, run = { it.run() }, every = { _, _ -> null })
    private fun text(log: CarLog) = CarRecord.section(log.book(), ZoneOffset.UTC)

    @Before
    fun start() {
        MusicCalls.forget()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath.endsWith("/stream")) {
                    streamHeld.await(20, TimeUnit.SECONDS)
                    return MockResponse.Builder().setHeader("Content-Type", "audio/mpeg").body("ID3 made-up audio").build()
                }
                return MockResponse.Builder().setHeader("Content-Type", "application/json").body("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}""").build()
            }
        }
        server.start()
    }

    @After
    fun stop() {
        streamHeld.countDown()
        server.close()
        MusicCalls.onFirstProof = null
        MusicCalls.forget()
    }

    private fun login(proven: Boolean) = MusicLogin(Handed(SALT, md5Hex("sesame$SALT"), "1"), generation = "5", proven = proven)

    private fun url(login: MusicLogin, endpoint: String, id: String? = null): HttpUrl = server.url("/rest/$endpoint").newBuilder()
        .addQueryParameter("u", USER).addQueryParameter("t", login.now.token).addQueryParameter("s", login.now.salt)
        .apply { if (id != null) addQueryParameter("id", id) }.build()

    private fun send(url: HttpUrl) = Thread { runCatching { http.newCall(Request.Builder().url(url).build()).execute().use { it.body.bytes() } } }.apply { start() }

    private fun until(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + 10_000_000_000L
        while (!done()) {
            check(System.nanoTime() < limit) { "$what: not within ten seconds" }
            Thread.sleep(5)
        }
    }

    private fun number(said: String, pattern: String): Long {
        val found = Regex(pattern).find(said)
        assertNotNull("no line like /$pattern/ in:\n$said", found)
        return found!!.groupValues[1].toLong()
    }

    @Test
    fun aHeldProverKeepsTheCarsFolderAndArtworkAtTheGateAndTheRecordSaysBehindWhat() {
        val log = log()
        log.processBegan(since)
        log.car(true)
        MusicCalls.onFirstProof = { log.proof(it) }
        val login = login(proven = false)
        // A song asked for first: the one request let on the wire while the login is unproven.
        val stream = send(url(login, "stream", SONG))
        until("the stream on the wire") { server.requestCount == 1 }
        log.firstAsk(login.isProven, MusicCalls.firstProof)
        // The car opens a folder, and its artwork is asked for, behind it.
        val from = MusicCalls.clock()
        val list = send(url(login, "getAlbumList2"))
        val cover = send(url(login, "getCoverArt", COVER))
        Thread.sleep(1_500)
        assertEquals("only the prover was on the wire", 1, server.requestCount)
        streamHeld.countDown()
        listOf(stream, list, cover).forEach { it.join(10_000) }
        val at = MusicCalls.clock()
        log.folder(CAR, "albums in the server's order", at - from, 12, null, car = true) { CarRecordWords.waits(MusicCalls.since(from, "a list"), at) }
        log.artwork(CAR, at - from, given = true) { CarRecordWords.waits(MusicCalls.coverFetches(COVER, from), at) }

        val said = text(log)
        assertTrue(said, said.contains("at the car's first ask in this process the music login was NOT yet proven: requests to the music server go one at a time until it is"))
        val proof = number(said, "the music login proven in this process by its first proving request: a stream, (\\d+) ms from its start")
        assertTrue(said, proof >= 1_400)
        val folderGate = number(said, "its slowest call: a list: queued \\d+ ms, connecting \\d+ ms, at the login Gate (\\d+) ms behind a stream; server answered in \\d+ ms")
        assertTrue(said, folderGate in 1_300..9_000)
        val coverGate = number(said, "its fetch: a cover: queued \\d+ ms, connecting \\d+ ms, at the login Gate (\\d+) ms behind a stream; server answered in \\d+ ms")
        assertTrue(said, coverGate in 1_300..9_000)
        assertTrue(said, said.contains("artwork asked for by $CAR: given in "))
        noPrivateWords(said, login)
    }

    @Test
    fun aLoginAlreadyProvenWaitsAtTheGateForNothing() {
        val log = log()
        log.processBegan(since)
        log.car(true)
        val login = login(proven = true)
        log.firstAsk(login.isProven, MusicCalls.firstProof)
        // A song held on the wire changes nothing for a proven login: the folder goes beside it.
        val stream = send(url(login, "stream", SONG))
        val from = MusicCalls.clock()
        val list = send(url(login, "getAlbumList2"))
        list.join(10_000)
        assertFalse("the folder waited for the song", list.isAlive)
        val at = MusicCalls.clock()
        log.folder(CAR, "albums in the server's order", at - from, 12, null, car = true) { CarRecordWords.waits(MusicCalls.since(from, "a list"), at) }
        streamHeld.countDown()
        stream.join(10_000)

        val said = text(log)
        assertTrue(said, said.contains("at the car's first ask in this process the music login was already proven"))
        val gate = number(said, "its slowest call: a list: queued \\d+ ms, connecting \\d+ ms, at the login Gate (\\d+) ms; server answered in \\d+ ms")
        assertTrue(said, gate < 50)
        assertFalse(said, said.contains("behind"))
        noPrivateWords(said, login)
    }

    @Test
    fun theCarsSevenSecondsGivenUpIsSaidSoWithWhatItsCallWasWaitingOn() {
        // What the service sees: the car's 7 s passed, and the answer is a lone "Tap to try again".
        val tryAgain = CarIds.retryFolder(CarIds.format(CarNode.AlbumsBy("newest")), 1)
        assertTrue(CarRecordWords.gaveUp(7_004, 7_000, tryAgain))
        assertFalse(CarRecordWords.gaveUp(6_990, 7_000, tryAgain))
        assertFalse(CarRecordWords.gaveUp(7_004, 7_000, CarIds.format(CarNode.Albums)))
        assertFalse(CarRecordWords.gaveUp(7_004, 7_000, null))

        val log = log()
        log.processBegan(since)
        log.car(true)
        val login = login(proven = false)
        val stream = send(url(login, "stream", SONG))
        until("the stream on the wire") { server.requestCount == 1 }
        val from = MusicCalls.clock()
        val list = send(url(login, "getAlbumList2"))
        Thread.sleep(300)
        // Given up while its call is still held at the Gate.
        val at = MusicCalls.clock()
        log.folder(CAR, "albums in the server's order", 7_004, 1, null, car = true, gaveUp = CarRecordWords.gaveUp(7_004, 7_000, tryAgain)) {
            CarRecordWords.waits(MusicCalls.since(from, "a list"), at)
        }
        streamHeld.countDown()
        listOf(stream, list).forEach { it.join(10_000) }
        // Outside a car session, a give-up is kept as an error is.
        log.car(false)
        log.folder(CAR, "Home", 7_010, 1, null, car = true, gaveUp = true) { null }

        val said = text(log)
        assertTrue(said, said.contains("folder albums in the server's order asked for by $CAR: given up at the car's 7 s (shown as Tap to try again), after 7004 ms"))
        val gate = number(said, "its slowest call: a list: queued \\d+ ms, connecting \\d+ ms, at the login Gate (\\d+) ms behind a stream; still before the wire")
        assertTrue(said, gate >= 200)
        assertTrue(said, said.contains("folder Home asked for by $CAR: given up at the car's 7 s (shown as Tap to try again)"))
        noPrivateWords(said, login)
    }

    @Test
    fun aCallGivenUpAtTheGatesTwentySecondsIsSaidUnsent() {
        // (Measured as the listener measures one: on the wire never, ended by NotSentYet.)
        val call = MusicCalls.Call("a list", null)
        call.acquired = call.began + 2
        call.behind = "a stream"
        call.unsent = true
        call.ended = call.began + 20_002
        assertEquals("a list: queued 0 ms, connecting 2 ms, at the login Gate 20000 ms behind a stream; not sent: given up at the Gate's 20 s", call.words(call.began + 20_002))
    }

    @Test
    fun whatACallDidAfterTheFolderWasAnsweredIsNotCounted() {
        // (Seen on the rig: a folder answered from the kept copy at once, its refresh put on the
        // wire a moment later, said as "server had not answered after -1 ms".)
        val call = MusicCalls.Call("a list", null)
        call.acquired = call.began + 1
        call.wire = call.began + 3
        call.answered = call.began + 6
        call.ended = call.began + 7
        assertEquals("a list: queued 0 ms, connecting 1 ms, at the login Gate 1 ms; still before the wire", call.words(call.began + 2))
        assertEquals("a list: queued 0 ms, connecting 1 ms, at the login Gate 2 ms; server answered in 3 ms", call.words(call.began + 9))
        assertEquals("no call to the music server", CarRecordWords.waits(listOf(MusicCalls.Call("a list", null)), call.began - 1))
    }

    /** Nothing in the record from the requests themselves: no id, user, token, salt or address. */
    private fun noPrivateWords(said: String, login: MusicLogin) {
        for (secret in listOf(SONG, COVER, USER, login.now.token, login.now.salt, server.hostName, "127.0.0.1", "localhost", "/rest", "?", "&", "http")) {
            assertFalse("'$secret' is in the car record:\n$said", said.contains(secret))
        }
    }

    private companion object {
        const val CAR = "com.google.android.projection.gearhead"
        const val SALT = "pepper-made-up-salt-0123456789abcdef"
        const val USER = "maple-tester"
        const val SONG = "song-lanterns-17"
        const val COVER = "al-paper-boats-4"
    }
}
