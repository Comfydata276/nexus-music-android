package org.medianexus.music.net

import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The client against a stand-in server: what it sends, and how it reads what comes back. */
class SubsonicTest {
    private val loopback = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    private fun testHttp(): OkHttpClient = OkHttpClient.Builder()
        // Pin directly to the server's IPv4 loopback address with Happy Eyeballs off, so
        // dual-stack "localhost" ([127.0.0.1, ::1]) cannot race IPv6 under load, and match the
        // app's bounded 30 s read/write limits (Http.kt) instead of OkHttp's bare 10 s default.
        .dns { listOf(loopback) }
        .fastFallback(false)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun closeHttp(client: OkHttpClient) {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Before
    fun start() {
        server = MockWebServer()
        server.start(loopback, 0)
        http = testHttp()
    }

    @After
    fun stop() {
        server.close()
        closeHttp(http)
        // (A login one test's server refused is not another test's.)
        MusicLogin.Gate.forgetForTests()
    }

    private fun client(password: String = "sesame", salt: String = "abcdefghijklmnop", offline: OfflineSwitch = OfflineSwitch()) =
        Subsonic(server.url("/").toString(), "Ada Lovelace", password, http, offline, salt)

    private fun answer(body: String, code: Int = 200, type: String = "application/json") =
        server.enqueue(MockResponse.Builder().code(code).setHeader("Content-Type", type).body(body).build())

    private fun ok(fields: String = "") =
        answer("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.58.0"${if (fields.isEmpty()) "" else ",$fields"}}}""")

    private fun failed(code: Int, message: String) =
        answer("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":$code,"message":"$message"}}}""")

    private inline fun <reified E : ApiError> expect(block: () -> Unit): E {
        try {
            block()
        } catch (e: ApiError) {
            if (e is E) return e
            fail("expected ${E::class.simpleName}, got $e")
        }
        fail("expected ${E::class.simpleName}, got nothing")
        throw AssertionError()
    }

    @Test
    fun signsEveryRequestWithASaltedToken() = runBlocking {
        ok()
        assertEquals("0.58.0", client().ping().version)
        val sent = server.takeRequest()
        assertEquals("GET", sent.method)
        assertEquals("/rest/ping", sent.url.encodedPath)
        val query = sent.url
        assertEquals("Ada Lovelace", query.queryParameter("u"))
        assertEquals("abcdefghijklmnop", query.queryParameter("s"))
        // md5("sesame" + "abcdefghijklmnop"), worked out apart from the app.
        assertEquals(md5Hex("sesameabcdefghijklmnop"), query.queryParameter("t"))
        assertEquals("1.16.1", query.queryParameter("v"))
        assertEquals("NexusMusic", query.queryParameter("c"))
        assertEquals("json", query.queryParameter("f"))
        // The password itself never goes.
        assertFalse("sesame" in sent.target.substringAfter("t="))
        assertNull(query.queryParameter("p"))
        // The username is encoded as the Windows app encodes it.
        assertTrue(sent.target, "u=Ada%20Lovelace&" in sent.target)
    }

    @Test
    fun theTokenIsMd5OfPasswordAndSalt() {
        // The example from the Subsonic API's own documentation (the tests' own maker of a
        // token: the app is handed its salt and token by the Nexus server).
        assertEquals("26719a1196d2a940705a59634eb18eab", md5Hex("sesamec19b2d"))
    }

    /** **A refused music login is never sent again as it was** (the backend design's 6.3):
     *  the one refusal is told once, with its number, and every request after fails unsent,
     *  a stream's address included, until a new login is put in place. */
    @Test
    fun aRefusedLoginIsNeverSentAgain() = runBlocking {
        MusicLogin.Gate.forgetForTests()
        failed(40, "Wrong username or password")
        val api = client()
        val told = java.util.concurrent.CopyOnWriteArrayList<String>()
        api.login.onRefused = { told += it.handed.count }
        expect<ApiError.Server> { api.ping() }
        val sentBefore = server.requestCount
        expect<ApiError.Server> { api.ping() }
        expect<ApiError.Server> { api.ping() }
        assertEquals("sent again with the refused login", sentBefore, server.requestCount)
        assertEquals(listOf("1"), told.toList())
        assertTrue(MusicLogin.Gate.refused(api.login.now.token))
        // A new pair: sent from now on, by the same client.
        assertTrue(api.login.renew(Handed("zyxwvutsrqponmlk", md5Hex("sesame" + "zyxwvutsrqponmlk"), "2")))
        assertTrue(!api.login.isRefused)
        MusicLogin.Gate.forgetForTests()
    }

    @Test
    fun mapsTheServersRefusalsToTheWindowsWording() = runBlocking {
        failed(40, "Wrong username or password")
        val wrong = expect<ApiError.Server> { client().ping() }
        assertEquals("Wrong username or password.", wrong.message)
        assertTrue(wrong.signInRefused)
        // (That login is now set aside, and never sent again: see aRefusedLoginIsNeverSentAgain.
        // The others are asked with it put back.)
        MusicLogin.Gate.forgetForTests()

        failed(41, "Token authentication not supported for LDAP users")
        val ldap = expect<ApiError.Server> { client().ping() }
        assertEquals("The server reported: Token authentication not supported for LDAP users", ldap.message)
        assertTrue(ldap.signInRefused)

        failed(50, "Not authorized")
        val notAllowed = expect<ApiError.Server> { client().deletePlaylist("1") }
        assertEquals("This account isn't allowed to do that.", notAllowed.message)
        assertFalse(notAllowed.signInRefused)

        failed(70, "Album not found")
        assertEquals("The server couldn't find that item.", expect<ApiError.Server> { client().album("x") }.message)

        // An error with nothing in it still says something.
        answer("""{"subsonic-response":{"status":"failed"}}""")
        val bare = expect<ApiError.Server> { client().ping() }
        assertEquals(0L, bare.code)
        assertEquals("The server reported: unknown error", bare.message)
    }

    @Test
    fun aProxysErrorPageIsNotTakenForTheServer() = runBlocking {
        answer("<html><body><h1>502 Bad Gateway</h1></body></html>", code = 502, type = "text/html")
        val page = expect<ApiError.NotSubsonic> { client().ping() }
        assertEquals("That address didn't answer like a Navidrome server. Check the address (HTTP status 502).", page.message)
        // JSON, but not the server's.
        answer("""{"message":"Unauthorized"}""", code = 401)
        assertEquals(
            "That address didn't answer like a Navidrome server. Check the address (HTTP status 401).",
            expect<ApiError.NotSubsonic> { client().ping() }.message,
        )
        // A field of the wrong kind says which call it was.
        ok(""""album":{"id":"1","songCount":"many"}""")
        val odd = expect<ApiError.NotSubsonic> { client().album("1") }
        assertEquals("That address didn't answer like a Navidrome server. Unexpected response from getAlbum (at $.songCount).", odd.message)
    }

    @Test
    fun anAlbumLoadsWhenSongGenresAreNull() = assertAlbumGenres("null")

    @Test
    fun anAlbumLoadsWhenSongGenresAreAString() = assertAlbumGenres(""""Rock"""")

    @Test
    fun anAlbumLoadsWhenSongGenresAreStringsInAnArray() = assertAlbumGenres("""["Rock","Jazz"]""")

    @Test
    fun anAlbumLoadsWhenASongGenreHasANullName() = assertAlbumGenres("""[{"name":null}]""")

    @Test
    fun anAlbumKeepsWellFormedSongGenresInOrderAmongMalformedItems() =
        assertAlbumGenres("""[{"name":"Rock","extra":1},"ignore",{"name":null},{"name":1},{},{"name":"Jazz"}]""",
            listOf(ItemGenre("Rock"), ItemGenre("Jazz")))

    private fun assertAlbumGenres(field: String, genres: List<ItemGenre> = emptyList()) = runBlocking {
        ok(""""album":{"id":"album","song":[{"id":"first","genres":$field,"genre":"Old; label"},{"id":"second"}]}""")
        val songs = client().album("album").songs
        assertEquals(listOf("first", "second"), songs.map(Song::id))
        assertEquals(genres, songs.first().genres)
        assertEquals("Old; label", songs.first().genre)
    }

    @Test
    fun longRequestsGoAsAFormPost() = runBlocking {
        ok()
        client().addToPlaylist("p1", listOf("a", "b"))
        val short = server.takeRequest()
        assertEquals("GET", short.method)
        assertEquals(listOf("a", "b"), short.url.queryParameterValues("songIdToAdd"))

        val ids = (1..200).map { "song-id-%04d".format(it) }
        ok()
        client().addToPlaylist("p1", ids)
        val long = server.takeRequest()
        assertEquals("POST", long.method)
        assertEquals("/rest/updatePlaylist", long.target)
        assertEquals("application/x-www-form-urlencoded", long.headers["Content-Type"])
        val form = long.body!!.utf8()
        assertTrue(form.startsWith("u=Ada%20Lovelace&t="))
        assertTrue("&c=NexusMusic&f=json&playlistId=p1&songIdToAdd=song-id-0001&" in form)
        assertEquals(200, form.split('&').count { it.startsWith("songIdToAdd=") })
    }

    @Test
    fun offlineModeSendsNothing() = runBlocking {
        val switch = OfflineSwitch()
        val api = client(offline = switch)
        api.setOffline(true)
        val error = expect<ApiError.Network> { api.ping() }
        assertEquals("Can't reach the server. Offline mode is on.", error.message)
        expect<ApiError.Network> { api.fetchBytes(api.coverUrl("c1", 300), 1024) }
        assertEquals(0, server.requestCount)
        // Another client sharing the switch is offline too, and both come back together.
        assertFalse(client(offline = switch).answersWithin(1000))
        switch.on = false
        ok()
        api.ping()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aServerThatIsntThereSaysSo() = runBlocking {
        val gone = client()
        server.close()
        val error = expect<ApiError.Network> { gone.ping() }
        assertEquals("Can't reach the server. The connection was refused. Check the port and that Navidrome is running.", error.message)
        assertFalse(gone.answersWithin(1000))
    }

    @Test
    fun readsWhatTheServerSendsAndToleratesWhatItLeavesOut() = runBlocking {
        ok(
            """"album":{"id":"al-1","name":"Field Notes","artist":"Marrow & Pine","songCount":2,"year":2021,
              "someFieldFromTheFuture":{"x":1},
              "song":[{"id":"s1","title":"One","track":1,"duration":200,"size":12345678901,
                       "replayGain":{"trackGain":-7.5,"albumPeak":0.98},"starred":"2025-01-01T00:00:00Z"},
                      {"id":"s2","title":"Two","displayArtist":"Marrow & Pine feat. Elm"}]}""",
        )
        val album = client().album("al-1")
        assertEquals("Field Notes", album.name)
        assertEquals(2, album.songs.size)
        assertEquals(12345678901L, album.songs[0].size)
        assertEquals(-7.5f, album.songs[0].replayGain!!.trackGain)
        assertNull(album.songs[0].replayGain!!.albumGain)
        assertEquals("2025-01-01T00:00:00Z", album.songs[0].starred)
        assertNull(album.songs[1].starred)
        assertEquals("Marrow & Pine feat. Elm", album.songs[1].artistLabel)
        assertEquals("", album.songs[1].album)

        // An empty library section is left out altogether.
        ok()
        assertTrue(client().playlists().isEmpty())
        ok(""""artists":{"index":[{"name":"A","artist":[{"id":"1","name":"Ash"}]},{"name":"B","artist":[{"id":"2","name":"Birch"}]}]}""")
        assertEquals(listOf("Ash", "Birch"), client().artists().map { it.name })
    }

    /**
     * A playlist holding a song gone from the library, answered as Navidrome 0.64.2 answered it
     * (docs/TESTING.md, "Songs missing from the library"): its own answer lists three songs and
     * counts three; the list of playlists counts the four it holds. Only the two together say
     * that a song is hidden.
     */
    @Test
    fun aPlaylistsHiddenSongsAreToldByTheListsCount() = runBlocking {
        fun ok(fields: String) = MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
            .body("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome","serverVersion":"0.64.2",$fields}}""").build()
        val listed = mutableMapOf("pl-1" to 4, "pl-2" to 2)
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/rest/getPlaylists" -> ok(""""playlists":{"playlist":[${listed.entries.joinToString(",") { (id, n) -> """{"id":"$id","name":"$id","songCount":$n,"duration":215,"owner":"tester"}""" }}]}""")
                else -> {
                    val id = request.url.queryParameter("id")
                    if (id == "pl-1") ok(""""playlist":{"id":"pl-1","name":"pl-1","songCount":3,"duration":155,"owner":"tester","entry":[{"id":"a"},{"id":"b"},{"id":"c"}]}""")
                    else ok(""""playlist":{"id":"$id","name":"$id","songCount":2,"duration":100,"owner":"tester","entry":[{"id":"a"},{"id":"b"}]}""")
                }
            }
        }
        val hiding = client().playlistCounted("pl-1")
        assertEquals(3, hiding.songs.size)
        assertEquals(4, hiding.held)
        assertTrue(hiding.hidesSongs)
        assertFalse(client().playlistCounted("pl-2").hidesSongs)
        // Not in the list at all: it can't be told, so it is taken to hide some.
        assertTrue(client().playlistCounted("pl-3").hidesSongs)
        // Read only by itself, nothing is known (and nothing is claimed).
        assertFalse(client().playlist("pl-1").hidesSongs)
    }

    @Test
    fun theSavedQueueCurrentSongMayBeANumber() = runBlocking {
        ok(""""playQueue":{"entry":[{"id":"7"}],"current":7,"position":81234,"changedBy":"NexusMusic"}""")
        val queue = client().playQueue()
        assertEquals("7", queue.current)
        assertEquals(81234L, queue.position)
        ok(""""playQueue":{"current":"s-9"}""")
        assertEquals("s-9", client().playQueue().current)
        ok(""""playQueue":{"current":{"odd":true}}""")
        assertEquals("", client().playQueue().current)
    }

    @Test
    fun theQueueIsSavedUnderTheDevicesName() = runBlocking {
        ok()
        client().savePlayQueue("Nexus Music on Pixel", listOf("a", "b"), "b", 1500)
        val sent = server.takeRequest().url
        assertEquals("Nexus Music on Pixel", sent.queryParameter("c"))
        assertEquals(listOf("a", "b"), sent.queryParameterValues("id"))
        assertEquals("1500", sent.queryParameter("position"))
    }

    @Test
    fun lyricsPreferASyncedSetAndTakeItsOffsetOff() = runBlocking {
        ok(
            """"lyricsList":{"structuredLyrics":[
                 {"synced":false,"line":[{"value":"plain"}]},
                 {"synced":true,"offset":100,"line":[{"start":1000,"value":"timed"}]}]}""",
        )
        val lyrics = client().lyrics("s1")!!
        assertTrue(lyrics.synced)
        assertEquals(900L, lyrics.line[0].start)
        ok(""""lyricsList":{}""")
        assertNull(client().lyrics("s1"))
    }

    @Test
    fun radioStationsBecomePlayableEntries() = runBlocking {
        ok(
            """"internetRadioStations":{"internetRadioStation":[
                 {"id":"1","name":"Night Air","streamUrl":"https://radio.example.org/live","homePageUrl":"https://www.example.org/"},
                 {"id":"2","name":"No stream"},
                 {"id":"3","name":"Bare","streamUrl":"http://x/y"}]}""",
        )
        val stations = client().radioStations()
        assertEquals(listOf("radio:1", "radio:3"), stations.map { it.id })
        assertEquals("example.org", stations[0].artist)
        assertEquals("Internet radio", stations[1].artist)
        assertEquals("https://radio.example.org/live", stations[0].radioUrl)
    }

    @Test
    fun asksForTheRightAlbumListsAndStreams() = runBlocking {
        ok()
        client().albumList(AlbumList.ByYearDescending, 40, 80)
        val byYear = server.takeRequest().url
        assertEquals("byYear", byYear.queryParameter("type"))
        assertEquals("9999", byYear.queryParameter("fromYear"))
        assertEquals("80", byYear.queryParameter("offset"))
        ok()
        client().albumList(AlbumList.ByGenre("Folk & Roots"), 10, 0)
        assertTrue(server.takeRequest().target.contains("&genre=Folk%20%26%20Roots&type=byGenre"))

        val api = client()
        assertTrue(api.streamUrl("s1", 0).endsWith("&id=s1&format=raw"))
        assertTrue(api.streamUrl("s1", 160, 30).endsWith("&id=s1&format=mp3&maxBitRate=160&timeOffset=30"))
        assertTrue(api.streamUrl("s1", 160).endsWith("&id=s1&format=mp3&maxBitRate=160"))
    }

    /** A long answer that arrives a little at a time: reading it all would take a minute. */
    private fun slowAnswer(start: String = "", type: String = "application/json") = server.enqueue(
        MockResponse.Builder()
            .setHeader("Content-Type", type)
            .body(Buffer().writeUtf8(start).writeUtf8("x".repeat(1_000_000)))
            .throttleBody(1024, 60, TimeUnit.MILLISECONDS)
            .build(),
    )

    /** Starts `request`, cancels it part-way through reading the answer, and checks that it
     *  stopped at once and gave its connection back. */
    private fun cancelsMidBody(http: OkHttpClient, request: suspend () -> Unit) = runBlocking {
        val job = launch(Dispatchers.Default) { request() }
        server.takeRequest()
        // Well into the body by now.
        delay(400)
        assertFalse(job.isCompleted)
        val started = System.nanoTime()
        withTimeout(5_000) { job.cancelAndJoin() }
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $took ms", took < 3_000)
        assertTrue(job.isCancelled)
        // No call still running, and no connection kept: it was closed, not left half-read.
        assertEquals(0, http.dispatcher.runningCallsCount())
        withTimeout(5_000) { while (http.connectionPool.connectionCount() > 0) delay(20) }
    }

    @Test(timeout = 30_000)
    fun aRequestCancelledMidAnswerLetsGoOfItsConnection() {
        val http = testHttp()
        try {
            val api = Subsonic(server.url("/").toString(), "ada", "sesame", http)
            slowAnswer("{\"subsonic-response\":{\"status\":\"ok\",\"padding\":\"")
            cancelsMidBody(http) { api.ping() }
            slowAnswer(type = "image/jpeg")
            cancelsMidBody(http) { api.fetchBytes(api.coverUrl("c1", 300), 10_000_000) }
        } finally {
            closeHttp(http)
        }
    }

    /** Nothing private in an error's words: not the host, the token, its salt, or `also`. */
    private fun assertNothingPrivate(error: Throwable, vararg also: String) {
        val text = error.toString()
        val token = md5Hex("sesame" + "abcdefghijklmnop")
        for (secret in listOf(server.hostName, "abcdefghijklmnop", token) + also) {
            assertFalse("\"$secret\" in: $text", text.contains(secret, ignoreCase = true))
        }
        assertNull(error.cause)
    }

    @Test
    fun errorsSayNothingPrivate() = runBlocking {
        val token = md5Hex("sesame" + "abcdefghijklmnop")
        // The decoder's own message would quote the answer.
        ok(""""album":{"id":"1","songCount":"secret-payload"}""")
        val odd = expect<ApiError.NotSubsonic> { client().album("1") }
        assertNothingPrivate(odd, "secret-payload", "{")
        // A server that echoes the request back in its error.
        failed(10, "Required parameter is missing: u=Ada&t=$token&s=abcdefghijklmnop")
        val echoed = expect<ApiError.Server> { client().ping() }
        assertEquals("The server reported an error (code 10).", echoed.message)
        assertEquals("", echoed.serverMessage)
        assertNothingPrivate(echoed)
        failed(0, "Couldn't reach ${server.hostName} for this")
        assertNothingPrivate(expect<ApiError.Server> { client().ping() })
        failed(0, "bad request: {\\\"id\\\":\\\"x\\\"}")
        assertEquals("The server reported an error (code 0).", expect<ApiError.Server> { client().ping() }.message)
        // The username is half of the sign-in: a message that names it isn't shown either.
        failed(40, "Wrong username or password for user Ada Lovelace")
        val named = expect<ApiError.Server> { client().ping() }
        assertEquals("", named.serverMessage)
        assertFalse(named.toString(), named.toString().contains("Lovelace"))
        // (That login is set aside now; the rest are asked with it put back.)
        MusicLogin.Gate.forgetForTests()
        // An ordinary message still comes through.
        failed(10, "Required parameter is missing")
        assertEquals("The server reported: Required parameter is missing", expect<ApiError.Server> { client().ping() }.message)
        // An address OkHttp can't use: its complaint would quote the whole signed address.
        val bad = Subsonic("http://bad host:4533", "Ada Lovelace", "sesame", http, salt = "abcdefghijklmnop")
        val unusable = expect<ApiError.Network> { bad.ping() }
        assertEquals("Can't reach the server. The server's address isn't one the app can use. Check it.", unusable.message)
        assertNothingPrivate(unusable, "bad host")
    }

    @Test
    fun aDroppedConnectionIsReportedWithoutTheAddress() {
        val dropped = java.io.IOException("unexpected end of stream on http://music.example.org:4533/...")
        val hint = networkHint(dropped)
        assertEquals("The connection dropped.", hint)
        // No class names, ever, and never the address, whatever the system says.
        val cases = mapOf(
            java.net.ConnectException("Failed to connect to music.example.org/203.0.113.9:4533") to "Couldn't connect. Check the address and your network.",
            java.net.ConnectException("failed to connect to /10.0.2.2 (port 4533): connect failed: ENETUNREACH (Network is unreachable)") to "There's no way to the server from this network. Check your network.",
            java.net.SocketException("connect failed: EPERM (Operation not permitted)") to "The phone didn't allow the connection.",
            java.net.SocketException("Connection reset") to "The connection dropped.",
            java.io.IOException("something nobody planned for, music.example.org") to "The connection failed.",
        )
        for ((error, words) in cases) {
            val said = networkHint(error)
            assertEquals(error.toString(), words, said)
            assertFalse(said, said.contains("Exception") || said.contains("example") || said.contains("203.0") || said.contains("10.0.2.2"))
        }
        val unverified = javax.net.ssl.SSLPeerUnverifiedException(
            "Hostname music.example.org not verified: certificate: sha256/AAAA DN: CN=music.example.org",
        )
        assertEquals("The server's certificate is for a different address. Check the address.", networkHint(unverified))
        val handshake = javax.net.ssl.SSLHandshakeException("Received fatal alert for music.example.org")
        assertEquals("The secure connection failed.", networkHint(handshake))
        // Those two had an answer from the server; none of the others did.
        assertTrue(answeredOverTls(unverified) && answeredOverTls(handshake))
        assertTrue(cases.keys.none { answeredOverTls(it) })
    }

    @Test
    fun fetchesSmallFilesWithinALimit() = runBlocking {
        server.enqueue(MockResponse.Builder().body("12345").build())
        val api = client()
        assertEquals("12345", api.fetchBytes(api.coverUrl("c1", 300), 5).decodeToString())
        server.enqueue(MockResponse.Builder().body("123456").build())
        expect<ApiError.Network> { api.fetchBytes(api.coverUrl("c1", 300), 5) }
        server.enqueue(MockResponse.Builder().code(404).build())
        assertEquals("Can't reach the server. HTTP status 404.", expect<ApiError.Network> { api.fetchBytes(api.coverUrl("c1", 300), 5) }.message)
    }

    /** P76 F4: an own list looked at again whose answer is byte for byte the one kept is not
     *  decoded; one that differs is, and its hash is what is kept next. */
    @Test
    fun anAnswerTheSameAsTheOneKeptIsNotDecoded() = runBlocking {
        val starred = """"starred2":{"song":[{"id":"s1","title":"One"}]}"""
        ok(starred)
        val first = SameBody(kept = null)
        assertEquals(listOf("s1"), withContext(first) { client().starred() }.songs.map { it.id })
        ok(starred)
        val second = SameBody(kept = first.seen)
        try {
            withContext(second) { client().starred() }
            fail("decoded an answer the same as the one kept")
        } catch (_: SameBody.Same) {
        }
        assertEquals(first.seen, second.seen)
        ok(""""starred2":{"song":[{"id":"s2","title":"Two"}]}""")
        val third = SameBody(kept = first.seen)
        assertEquals(listOf("s2"), withContext(third) { client().starred() }.songs.map { it.id })
        assertFalse(third.seen == first.seen)
    }

    /** S4: HTTP 5xx, non-Subsonic <400/5xx answers, and cover 5xx/HTML invoke onUnsound while
     *  onReached stays true on HTTP answers (LocalAccess unchanged from the line). Plain 4xx
     *  does not invoke onUnsound. */
    @Test
    fun http5xxAndNotSubsonicSignalUnsoundWithoutChangingOnReached() = runBlocking {
        val reached = mutableListOf<Boolean>()
        var unsound = 0
        val api = client().also {
            it.onReached = { ok -> reached += ok }
            it.onUnsound = { unsound++ }
        }

        // 502 HTML page on API call -> reached true (HTTP answered), unsound 1.
        answer("<html><body>502 Bad Gateway</body></html>", code = 502, type = "text/html")
        expect<ApiError.NotSubsonic> { api.album("a1") }
        assertEquals(1, unsound)
        // 503 with structured Subsonic error envelope carries httpStatus = 503 -> unsound 2.
        answer("""{"subsonic-response":{"status":"failed","error":{"code":0,"message":"down"}}}""", code = 503)
        val structured503 = expect<ApiError.Server> { api.album("a1") }
        assertEquals(503, structured503.httpStatus)
        assertEquals(2, unsound)
        // 200 non-Subsonic JSON -> unsound 3.
        answer("""{"message":"not subsonic"}""", code = 200)
        expect<ApiError.NotSubsonic> { api.album("a1") }
        assertEquals(3, unsound)
        // 500 with status ok -> unsound 4.
        answer("""{"subsonic-response":{"status":"ok"}}""", code = 500)
        expect<ApiError.NotSubsonic> { api.ping() }
        assertEquals(4, unsound)
        // Cover 502 and 200 HTML -> unsound 5, 6 (fetchBytes never fires onReached(false)).
        answer("<html>502</html>", code = 502, type = "text/html")
        expect<ApiError.Network> { api.fetchBytes(api.coverUrl("c1", 256), 1024) }
        assertEquals(5, unsound)
        answer("<html>login</html>", code = 200, type = "text/html")
        expect<ApiError.NotSubsonic> { api.fetchBytes(api.coverUrl("c1", 256), 1024) }
        assertEquals(6, unsound)

        // Plain 4xx (404, 429, 401): keeps line's meaning (reached true, NOT unsound).
        for (code in listOf(404, 429, 401)) {
            answer("plain $code", code = code, type = "text/plain")
            expect<ApiError.NotSubsonic> { api.album("a1") }
        }
        assertEquals("plain 4xx must not invoke onUnsound", 6, unsound)

        // Normal 200 Subsonic ok: reached true, NOT unsound.
        ok()
        api.ping()
        assertEquals(6, unsound)
        assertTrue("HTTP answers never report onReached(false)", reached.all { it })
        assertEquals(8, reached.size) // 4 API unsound + 3 plain 4xx + 1 ping ok
    }

    /** S6: certificate failures stay SECURE_CONNECTION even with "closed"/"reset" words;
     *  NOT_ALLOWED and NO_WAY keep precedence over DROPPED; TLS reset/close/EOFException in cause
     *  chain is DROPPED (answered = false). */
    @Test
    fun netTroubleKeepsCertAndPermissionPrecedenceWhileTlsDropsAreDropped() {
        // 1. TLS reset, close, end-of-stream, and typed EOFException anywhere in cause chain -> DROPPED.
        for (e in listOf(
            javax.net.ssl.SSLException("Read error: ssl=0x1: I/O error during system call, Connection reset by peer"),
            javax.net.ssl.SSLException("Connection closed by peer"),
            javax.net.ssl.SSLException("Unexpected end of stream"),
            javax.net.ssl.SSLException("I/O error during system call", java.io.EOFException()),
        )) {
            assertEquals(NetTrouble.DROPPED, netTrouble(e))
            assertFalse("TLS drop must not count as answered: ${e.message}", answeredOverTls(e))
            assertEquals("The connection dropped.", networkHint(e))
        }

        // 2. Certificate failure stays SECURE_CONNECTION even when its message says "closed" or "reset".
        for (e in listOf(
            javax.net.ssl.SSLException("Bad certificate: connection closed"),
            java.io.IOException("certificate reset by peer"),
        )) {
            assertEquals(NetTrouble.SECURE_CONNECTION, netTrouble(e))
            assertTrue("certificate failure must stay answered", answeredOverTls(e))
            assertEquals("The secure connection failed.", networkHint(e))
        }
        val wrongHost = javax.net.ssl.SSLPeerUnverifiedException("Hostname wrong.example not verified")
        assertEquals(NetTrouble.CERTIFICATE_FOR_ANOTHER, netTrouble(wrongHost))
        assertTrue(answeredOverTls(wrongHost))
        assertEquals("The server's certificate is for a different address. Check the address.", networkHint(wrongHost))

        val untrusted = javax.net.ssl.SSLHandshakeException("Trust anchor for certification path not found")
        assertEquals(NetTrouble.CERTIFICATE_NOT_TRUSTED, netTrouble(untrusted))
        assertTrue(answeredOverTls(untrusted))
        assertEquals("The server's certificate isn't one this phone trusts.", networkHint(untrusted))

        val proto = javax.net.ssl.SSLHandshakeException("Handshake failed")
        assertEquals(NetTrouble.SECURE_CONNECTION, netTrouble(proto))
        assertTrue(answeredOverTls(proto))
        assertEquals("The secure connection failed.", networkHint(proto))

        // 3. NOT_ALLOWED and NO_WAY keep precedence over DROPPED even with "closed"/"reset".
        val denied = java.io.IOException("Permission denied: connection closed")
        assertEquals(NetTrouble.NOT_ALLOWED, netTrouble(denied))
        assertFalse(answeredOverTls(denied))
        val noWay = java.io.IOException("Network is unreachable: connection reset")
        assertEquals(NetTrouble.NO_WAY, netTrouble(noWay))
        assertFalse(answeredOverTls(noWay))
    }

    /** P75r ordering (e): wrong password (code 40) at cold start, while running, and inside a
     *  structured HTTP 503 envelope keeps the line's requests, words, and auth handling. */
    @Test
    fun wrongPasswordAtColdStartRunningAndStructured503KeepsLineAuthHandling() = runBlocking {
        val gateHttp = Http.client("test", dns = { listOf(loopback) })
        try {
            // 1. Cold start: one request on the wire, refused once, exact words, never unsound.
            var refusedCold = 0
            var unsoundCold = 0
            val reachedCold = mutableListOf<Boolean>()
            val coldLogin = MusicLogin(Handed("salt", "bad")).also { it.onRefused = { refusedCold++ } }
            val coldApi = Subsonic(server.url("").toString().trimEnd('/'), "alice", coldLogin, gateHttp, OfflineSwitch(), Dispatchers.IO).also {
                it.onReached = { ok -> reachedCold += ok }
                it.onUnsound = { unsoundCold++ }
            }
            val beforeCold = server.requestCount
            answer("""{"subsonic-response":{"status":"failed","error":{"code":40,"message":"Wrong username or password"}}}""", code = 200)
            val e1 = expect<ApiError.Server> { coldApi.ping() }
            assertEquals(40L, e1.code)
            assertEquals("Wrong username or password.", e1.message)
            assertTrue(e1.signInRefused)
            assertEquals(1, refusedCold)
            assertEquals(1, server.requestCount - beforeCold)
            val e2 = expect<ApiError.Server> { coldApi.album("a1") }
            assertEquals(40L, e2.code)
            assertEquals(1, server.requestCount - beforeCold)
            assertEquals(0, unsoundCold)
            assertFalse("code 40 must never report unreachable", false in reachedCold)

            // 2. While running, a 503 carrying a Subsonic code-40 envelope keeps the line's auth handling.
            var refusedRun = 0
            var unsoundRun = 0
            val reachedRun = mutableListOf<Boolean>()
            val runLogin = MusicLogin(Handed("salt", "ok")).also { it.onRefused = { refusedRun++ } }
            val runApi = Subsonic(server.url("").toString().trimEnd('/'), "alice", runLogin, gateHttp, OfflineSwitch(), Dispatchers.IO).also {
                it.onReached = { ok -> reachedRun += ok }
                it.onUnsound = { unsoundRun++ }
            }
            ok()
            runApi.ping()
            answer("""{"subsonic-response":{"status":"failed","error":{"code":40,"message":"Wrong username or password"}}}""", code = 503)
            val e3 = expect<ApiError.Server> { runApi.album("a1") }
            assertEquals(40L, e3.code)
            assertTrue(e3.signInRefused)
            assertEquals("Wrong username or password.", e3.message)
            assertEquals(1, refusedRun)
            assertEquals(0, unsoundRun)
            assertFalse("503 with auth refusal must not report unreachable", false in reachedRun)

            // 3. A 503 carrying another auth-refusal code (41, not intercepted by Gate) reaches
            //    Subsonic directly, keeps httpStatus = 503 and signInRefused = true, and is not unsound.
            var unsound41 = 0
            val reached41 = mutableListOf<Boolean>()
            val api41 = client().also {
                it.onReached = { ok -> reached41 += ok }
                it.onUnsound = { unsound41++ }
            }
            answer("""{"subsonic-response":{"status":"failed","error":{"code":41,"message":"Token auth not supported"}}}""", code = 503)
            val e4 = expect<ApiError.Server> { api41.album("a1") }
            assertEquals(41L, e4.code)
            assertEquals(503, e4.httpStatus)
            assertTrue(e4.signInRefused)
            assertEquals(0, unsound41)
            assertEquals(listOf(true), reached41)
        } finally {
            closeHttp(gateHttp)
        }
    }

    /** P75r ordering (h): cover or lyrics answered with 404 or HTML at 200 never sends a working
     *  app out of reach when the server's ping is healthy (and plain 404 asks 0 pings). */
    @Test
    fun coverAndLyrics404OrHtml200NeverFlipWorkingAppOffline() = runBlocking {
        val reached = mutableListOf<Boolean>()
        var pings = 0
        val api = client()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val watch = org.medianexus.music.ServerWatch(
            scope,
            ping = {
                pings++
                api.ping()
            },
            cameOnline = {},
            signInGone = {},
        )
        api.onReached = { ok ->
            reached += ok
            watch.reached(ok)
        }
        api.onUnsound = { watch.reached(false) }
        try {
            // 1. Cover 404: asks 0 pings, stays online.
            answer("not found", code = 404, type = "text/plain")
            expect<ApiError.Network> { api.fetchBytes(api.coverUrl("c1", 256), 1024) }
            assertEquals(0, pings)
            assertFalse(watch.state.value.unreachable)

            // 2. Cover 200 HTML: asks 1 ping; healthy ping keeps the app online.
            answer("<html>proxy</html>", code = 200, type = "text/html")
            ok()
            expect<ApiError.NotSubsonic> { api.fetchBytes(api.coverUrl("c1", 256), 1024) }
            kotlinx.coroutines.withTimeout(3_000) {
                while (pings < 1 || reached.isEmpty()) kotlinx.coroutines.delay(10)
            }
            assertEquals(1, pings)
            assertFalse(watch.state.value.unreachable)

            // 3. Lyrics 404 (Subsonic code 70 AND plain 404): 0 extra pings, stays online.
            answer("""{"subsonic-response":{"status":"failed","error":{"code":70,"message":"not found"}}}""", code = 404)
            expect<ApiError.Server> { api.lyrics("s1") }
            answer("404 Not Found", code = 404, type = "text/plain")
            expect<ApiError.NotSubsonic> { api.lyrics("s1") }
            assertEquals(1, pings)
            assertFalse(watch.state.value.unreachable)

            // 4. Lyrics 200 HTML: asks 1 ping, healthy ping keeps app online.
            val beforeHtml200 = reached.size
            answer("<html>hello</html>", code = 200, type = "text/html")
            ok()
            expect<ApiError.NotSubsonic> { api.lyrics("s1") }
            kotlinx.coroutines.withTimeout(3_000) {
                while (pings < 2 || reached.size < beforeHtml200 + 2) kotlinx.coroutines.delay(10)
            }
            assertFalse(watch.state.value.unreachable)
            assertTrue("HTTP answers never tell LocalAccess false", reached.all { it })
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        }
    }
}
