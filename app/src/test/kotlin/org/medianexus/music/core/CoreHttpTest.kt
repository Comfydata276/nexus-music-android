package org.medianexus.music.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.medianexus.music.BuildConfig

/**
 * The phone's side of the library's requests (`CoreHttp`, and `native/src/wire.rs` below it),
 * through the real library and the real client, against a stand-in server on this machine:
 * what goes out, how an answer is read, what stopping does, and what an answer that means
 * harm can and cannot do.
 */
class CoreHttpTest {
    private val closing = mutableListOf<StandIn>()

    /** No test here waits for long; one that does has met something that never ends, and
     *  fails for it rather than holding up every build on the machine. */
    @get:Rule
    val noLongerThan: Timeout = Timeout.builder().withTimeout(120, TimeUnit.SECONDS).build()

    private fun standIn(answer: (StandIn.Asked, StandIn.Reply) -> Unit) = StandIn(answer).also { closing += it }

    /** (The stand-ins for MusicBrainz and ListenBrainz are on this machine: the rule that
     *  those two are reached only at public addresses is off but where it is what is tested.) */
    @org.junit.Before
    fun standInsAreHere() {
        CoreHttp.publicOnly = false
    }

    @After
    fun tidy() {
        CoreHttp.publicOnly = true
        closing.forEach { it.close() }
        CoreHttp.dress = {}
        CoreHttp.afterStopMillis = 10_000
        CoreHttp.graceMillis = 30_000
        CoreHttp.nobodysMillis = 60_000
        CoreHttp.changeMillis = 120_000
    }

    private fun probe(probe: Core.Probe, changing: Boolean = false): Outcome<Core.Probed> = runBlocking { withTimeout(60_000) { Core.wireProbe(probe, changing) } }

    private fun <T> Outcome<T>.got(): T = (this as? Outcome.Got<T>)?.value ?: throw AssertionError("expected an answer, got $this")

    private fun elapsed(act: () -> Unit): Long {
        val started = System.nanoTime()
        act()
        return (System.nanoTime() - started) / 1_000_000
    }

    // ---- what goes out ------------------------------------------------------------------------

    @Test
    fun `a request goes out as the library wrote it, under the phone's own name and with nothing of the music server's`() {
        val server = standIn { _, reply -> reply.json("{}") }
        probe(Core.Probe(url = "${server.address}/api/v1/album/lookup?term=lidarr%3Aabc%20def", headers = listOf(listOf("X-Api-Key", "the-key")))).got()
        probe(
            Core.Probe(
                method = "PUT", url = "${server.address}/api/v1/artist/7", body = """{"monitored":true,"name":"Été 🎶"}""",
                headers = listOf(listOf("X-Api-Key", "the-key"), listOf("Content-Type", "application/json"), listOf("Authorization", "Bearer a-pass")),
            ),
        ).got()

        val (get, put) = server.asked
        assertEquals("GET /api/v1/album/lookup?term=lidarr%3Aabc%20def", get.line)
        assertEquals("NexusMusic/${BuildConfig.VERSION_NAME} (Android)", get.header("User-Agent"))
        assertEquals("the-key", get.header("X-Api-Key"))
        assertEquals("*/*", get.header("Accept"))
        assertEquals("gzip", get.header("Accept-Encoding"))
        assertEquals("PUT /api/v1/artist/7", put.line)
        assertEquals("""{"monitored":true,"name":"Été 🎶"}""", put.body)
        // The kind of text is what the library said and nothing added to it.
        assertEquals("application/json", put.header("Content-Type"))
        assertEquals("Bearer a-pass", put.header("Authorization"))
        for (request in server.asked) {
            val names = request.headers.map { it.first.lowercase() }.toSet()
            assertEquals(null, request.header("Cookie"))
            // Nothing but what the library sent and what any client must.
            assertTrue("$names", (names - setOf("x-api-key", "content-type", "authorization", "user-agent", "accept", "accept-encoding", "host", "connection", "content-length")).isEmpty())
            assertFalse(request.target, "u=" in request.target || "t=" in request.target || "s=" in request.target)
        }
    }

    @Test
    fun `the library's own Accept stands, and a request for another service names the same app`() {
        val server = standIn { _, reply -> reply.json("{}") }
        probe(Core.Probe(line = "musicbrainz", url = "${server.address}/ws/2/release?fmt=json", headers = listOf(listOf("Accept", "application/json")))).got()
        assertEquals(listOf("application/json"), server.asked.single().headers.filter { it.first.equals("Accept", true) }.map { it.second })
        assertEquals(CoreHttp.NAME, server.asked.single().header("User-Agent"))
    }

    // ---- how an answer is read ----------------------------------------------------------------

    @Test
    fun `a body nobody asks for is never waited for`() {
        // An error's headers, promising a body that never comes.
        val server = standIn { _, reply ->
            reply.raw("HTTP/1.1 500 Internal Server Error\r\nContent-Type: text/html\r\nContent-Length: 1000\r\nConnection: close\r\n\r\n")
            reply.hungUpWithin(20_000)
        }
        val took = elapsed { assertEquals(500, probe(Core.Probe(url = server.address, then = "drop")).got().status) }
        assertTrue("waited $took ms for a body nothing was going to read", took < 5_000)
        // And through the library, which judges this one by its status alone.
        rerouteMusicBrainz(server)
        val asked = elapsed { assertEquals(Outcome.Failed("MusicBrainz answered with an error (500)."), runBlocking { Core.albumTracks("an-album") }) }
        assertTrue("waited $asked ms", asked < 5_000)
    }

    @Test
    fun `text is read whole and as the Windows app reads it`() {
        val bodies = mapOf(
            "/plain" to "plain".encodeToByteArray(),
            "/accents" to "Été 🎶 夜".encodeToByteArray(),
            // Bytes that aren't text become the mark for that, as on Windows; nothing fails.
            "/not-text" to byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 'b'.code.toByte()),
            "/empty" to ByteArray(0),
        )
        val server = standIn { asked, reply -> reply.send(200, bodies.getValue(asked.target)) }
        assertEquals("plain", probe(Core.Probe(url = "${server.address}/plain")).got().body)
        assertEquals("Été 🎶 夜", probe(Core.Probe(url = "${server.address}/accents")).got().body)
        assertEquals("a�b", probe(Core.Probe(url = "${server.address}/not-text")).got().body)
        assertEquals("", probe(Core.Probe(url = "${server.address}/empty")).got().body)
    }

    @Test
    fun `an answer sent in pieces, and one sent squeezed, are read the same`() {
        val squeezed = java.io.ByteArrayOutputStream().also { out -> java.util.zip.GZIPOutputStream(out).use { it.write("""{"version":"2.9.6"}""".encodeToByteArray()) } }.toByteArray()
        val server = standIn { asked, reply ->
            when (asked.target) {
                "/pieces" -> reply.raw("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n8\r\n{\"name\":\r\n5\r\n\"me\"}\r\n0\r\n\r\n")
                else -> reply.send(200, squeezed, "Content-Encoding" to "gzip")
            }
        }
        assertEquals("""{"name":"me"}""", probe(Core.Probe(url = "${server.address}/pieces", then = "json")).got().body)
        assertEquals("""{"version":"2.9.6"}""", probe(Core.Probe(url = "${server.address}/squeezed", then = "text")).got().body)
        assertEquals("""{"version":"2.9.6"}""", probe(Core.Probe(url = "${server.address}/squeezed", then = "json")).got().body)
    }

    private val limit = 10 * 1024 * 1024

    @Test
    fun `a body is read up to ten megabytes and no further`() {
        val server = standIn { asked, reply ->
            val size = asked.target.substringAfter("/").toInt()
            reply.send(200, ByteArray(size) { 'a'.code.toByte() })
        }
        // Exactly the limit is read; one more is not.
        assertEquals(limit, probe(Core.Probe(url = "${server.address}/$limit")).got().body!!.length)
        val over = probe(Core.Probe(url = "${server.address}/${limit + 1}")).got()
        assertNull(over.body)
        assertEquals("The answer was larger than 10 MB.", over.unread)
    }

    @Test
    fun `a body that never ends is given up at the limit, as text and as it arrives`() {
        // Hostile: an answer that goes on for ever. As text the app stops at ten megabytes;
        // read as it arrives, JSON that never closes stops there too.
        val server = standIn { asked, reply ->
            reply.raw("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n")
            val piece = ByteArray(64 * 1024) { 'a'.code.toByte() }
            if (asked.target == "/json") reply.raw("[\"")
            while (true) reply.raw(piece)
        }
        val text = probe(Core.Probe(url = "${server.address}/text")).got()
        assertEquals("The answer was larger than 10 MB.", text.unread)
        val json = probe(Core.Probe(url = "${server.address}/json", then = "json")).got()
        assertNull(json.body)
        assertTrue(json.unread, json.unread!!.contains("The answer was larger than 10 MB."))
    }

    @Test
    fun `a page that isn't JSON is given up at its first letter, however long it goes on`() {
        // The stream's own test: the sign-in's "who is this" answered with a page of HTML
        // that never ends. Nothing waits for its end.
        val server = standIn { _, reply ->
            reply.raw("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n<html>")
            while (true) {
                reply.raw("<p>and more</p>")
                Thread.sleep(20)
            }
        }
        val took = elapsed {
            val answer = probe(Core.Probe(url = server.address, then = "json")).got()
            assertNull(answer.body)
            assertTrue(answer.unread, answer.unread!!.isNotEmpty())
        }
        assertTrue("took $took ms", took < 5_000)
    }

    @Test
    fun `a header that isn't text is there and unreadable, and the first of a name still counts`() {
        val server = standIn { _, reply ->
            reply.raw("HTTP/1.1 503 Service Unavailable\r\nRetry-After: ".encodeToByteArray() + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                "\r\nRetry-After: 3\r\nX-Note: café\r\nX-Plain: fine\tand tabbed\r\nContent-Length: 4\r\nConnection: close\r\n\r\nbusy".encodeToByteArray())
        }
        val answer = probe(Core.Probe(url = server.address)).got()
        val named = answer.headers.map { it[0] to it[1] }
        assertEquals(listOf(null, "3"), named.filter { it.first.equals("Retry-After", true) }.map { it.second })
        assertEquals(listOf<String?>(null), named.filter { it.first.equals("X-Note", true) }.map { it.second })
        assertEquals(listOf<String?>("fine\tand tabbed"), named.filter { it.first.equals("X-Plain", true) }.map { it.second })
        assertEquals("busy", answer.body)
    }

    @Test
    fun `a busy answer whose first Retry-After can't be read is waited out as a second, not as the later one says`() {
        // Through the library's own rule for it (MusicBrainz's "come back in a moment").
        val count = java.util.concurrent.atomic.AtomicInteger(0)
        val server = standIn { asked, reply ->
            if ("an-album" in asked.target && count.getAndIncrement() == 0) {
                reply.raw("HTTP/1.1 503 Service Unavailable\r\nRetry-After: ".encodeToByteArray() + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                    "\r\nRetry-After: 3\r\nContent-Length: 4\r\nConnection: close\r\n\r\nbusy".encodeToByteArray())
            } else {
                reply.json("{}")
            }
        }
        rerouteMusicBrainz(server)
        runBlocking { Core.albumTracks("warm-up") }
        val took = elapsed { assertEquals(Outcome.Got(emptyList<TrackName>()), runBlocking { Core.albumTracks("an-album") }) }
        assertEquals(3, server.asked.size)
        // (The gap it keeps between any two requests, then a second for the busy answer:
        // three would be the later header's, and four seconds in all.)
        assertTrue("took $took ms", took in 1_900..3_400)
    }

    /** Sends what the library asks of MusicBrainz, whose address it fixes, to a stand-in. */
    private fun rerouteMusicBrainz(to: StandIn) {
        CoreHttp.dress = { client ->
            client.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.host != "musicbrainz.org") return@addInterceptor chain.proceed(request)
                chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("http").host("127.0.0.1").port(to.port).build()).build())
            }
        }
    }

    // ---- redirects ------------------------------------------------------------------------------

    /** Every address but this machine's own turned to `server`: so that a test can ask for
     *  `https://musicbrainz.example/…` and be answered by a stand-in. */
    private fun everythingGoesTo(server: StandIn) {
        CoreHttp.dress = { client ->
            client.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.host == "127.0.0.1") return@addInterceptor chain.proceed(request)
                chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build()).header("X-Was", request.url.toString()).build())
            }
        }
    }

    @Test
    fun `MusicBrainz is followed from https to https, a few times, carrying nothing but the app's name`() {
        val server = standIn { asked, reply ->
            val was = asked.header("X-Was").orEmpty()
            val step = was.substringAfterLast("/step/", "").toIntOrNull()
            when {
                was == "https://musicbrainz.example/ws/2/release" -> reply.send(302, "", "Location" to "https://mirror.example/moved", "Set-Cookie" to "session=abc; Path=/")
                was == "https://mirror.example/moved" -> reply.json("""{"moved":true}""")
                step != null -> reply.send(307, "", "Location" to "/step/${step + 1}")
                else -> reply.send(404)
            }
        }
        everythingGoesTo(server)
        val answer = probe(Core.Probe(line = "musicbrainz", url = "https://musicbrainz.example/ws/2/release", headers = listOf(listOf("Accept", "application/json")))).got()
        assertEquals(200, answer.status)
        assertEquals("""{"moved":true}""", answer.body)
        val followed = server.asked.last()
        assertEquals("https://mirror.example/moved", followed.header("X-Was"))
        assertNull(followed.header("Cookie"))
        assertNull(followed.header("Authorization"))
        assertEquals(CoreHttp.NAME, followed.header("User-Agent"))
        assertEquals("application/json", followed.header("Accept"))

        // Sent round and round, it is followed five times and then the answer stands.
        val before = server.asked.size
        val round = probe(Core.Probe(line = "listenbrainz", url = "https://listenbrainz.example/step/0")).got()
        assertEquals(307, round.status)
        assertEquals((0..5).map { "https://listenbrainz.example/step/$it" }, server.asked.drop(before).map { it.header("X-Was") })
    }

    @Test
    fun `a public service's answer cannot send a request off https, into a private network or to the music server, and a POST is never sent on`() {
        var location = ""
        var status = 302
        val server = standIn { asked, reply -> if ("/start" in asked.target) reply.send(status, "", "Location" to location) else reply.json("""{"reached":true}""") }
        everythingGoesTo(server)
        CoreHttp.publicOnly = true
        fun asked(line: String = "musicbrainz", method: String = "GET", from: String = "https://musicbrainz.example/start"): Core.Probed {
            val before = server.asked.size
            val answer = probe(Core.Probe(line = line, method = method, url = from, body = if (method == "GET") null else "ids=1", home = "https://music.example:443")).got()
            assertEquals("$method $from sent on to $location: ${server.asked.drop(before).map { it.header("X-Was") }}", 1, server.asked.size - before)
            return answer
        }
        for (to in listOf(
            "http://musicbrainz.example/plain",
            "http://127.0.0.1:${server.port}/rest/ping",
            "https://127.0.0.1/",
            "https://localhost/",
            "https://[::1]/",
            "https://10.0.0.7/",
            "https://192.168.1.10:4533/rest/ping",
            "https://172.16.5.5/",
            "https://169.254.169.254/latest/meta-data/",
            "https://100.64.0.1/",
            "https://[fd00::1]/",
            "https://music.example/rest/ping?u=someone",
            "ftp://musicbrainz.example/",
        )) {
            location = to
            assertEquals(to, 302, asked().status)
        }
        // From plain http nothing is followed at all, wherever it points.
        location = "https://mirror.example/fine"
        assertEquals(302, asked(from = "http://musicbrainz.example/start").status)
        // A POST is never sent on, whatever the answer's number (ListenBrainz is asked by POST).
        for (number in listOf(301, 302, 303, 307, 308)) {
            status = number
            assertEquals(number, asked(line = "listenbrainz", method = "POST", from = "https://listenbrainz.example/start").status)
        }
        // (And what may be followed still is.)
        status = 302
        val before = server.asked.size
        assertEquals(200, probe(Core.Probe(line = "musicbrainz", url = "https://musicbrainz.example/start")).got().status)
        assertEquals(2, server.asked.size - before)
    }

    @Test
    fun `with a proxy set on the phone the proxy looks the name up, and only an address written as inside a network is refused`() {
        val proxy = standIn { _, reply -> reply.json("""{"through":"the proxy"}""") }
        CoreHttp.publicOnly = true
        // (As the phone's own setting gives one: a host and a port. Written as numbers it
        // is connected to without being looked up.)
        CoreHttp.dress = { it.proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress.createUnresolved("127.0.0.1", proxy.port))) }
        // A name is handed to the proxy as it stands. The phone never looks it up (this
        // one could not be), so where it leads is the proxy's to say, not the app's.
        assertEquals("""{"through":"the proxy"}""", probe(Core.Probe(line = "musicbrainz", url = "http://musicbrainz.invalid/ws/2/release")).got().body)
        assertEquals(listOf("GET http://musicbrainz.invalid/ws/2/release"), proxy.asked.map { it.line })
        // An address written as one inside a network is still refused, before anything is sent.
        assertEquals(Outcome.Failed("It pointed at an address inside a private network."), probe(Core.Probe(line = "listenbrainz", url = "http://192.168.0.2/1/popularity")))
        assertEquals(1, proxy.asked.size)
        // Lidarr's line goes by the proxy too, as any request of the phone's does.
        probe(Core.Probe(url = "http://lidarr.invalid/api/v1/system/status")).got()
        assertEquals("GET http://lidarr.invalid/api/v1/system/status", proxy.asked.last().line)
    }

    @Test
    fun `a name a public service is asked at that turns out to be inside a network is refused as it is looked up`() {
        // (A name this machine has for itself that is not "localhost", which is refused as
        // written. Where it has none, there is nothing here to ask.)
        val name = runCatching { java.net.InetAddress.getLocalHost() }.getOrNull()
            ?.takeIf { it.isLoopbackAddress || it.isSiteLocalAddress || it.isLinkLocalAddress }?.hostName
            ?.takeIf { it != "localhost" && it.any(Char::isLetter) }
        org.junit.Assume.assumeTrue("this machine has no name of its own that leads inside", name != null)
        val server = standIn { _, reply -> reply.json("{}") }
        CoreHttp.publicOnly = true
        assertEquals(Outcome.Failed("It pointed at an address inside a private network."), probe(Core.Probe(line = "musicbrainz", url = "http://$name:${server.port}/ws/2/release")))
        assertTrue(server.asked.isEmpty())
        // (Lidarr is wherever the person says it is.)
        CoreHttp.publicOnly = true
        probe(Core.Probe(url = "http://$name:${server.port}/api/v1/system/status"))
    }

    @Test
    fun `an operation whose whole time is spent is allowed no further request`() {
        // (Each of its requests may take a second; the whole of it sixty milliseconds.)
        val doing = CoreHttp.Doing(1, changing = true, callMillis = 1_000, wholeMillis = 60)
        val first = doing.allowance()!!
        assertTrue("$first", first in 1..60)
        Thread.sleep(90)
        // Its time is spent: not one more request with a moment to live, none at all.
        val after = doing.allowance()!!
        assertTrue("allowed $after ms", after < 0)
    }

    @Test
    fun `once the whole time of finishing a sign-in is spent, a further request is not sent, and ends as one not answered in time`() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val service = standIn { request, reply ->
            asked += request.line
            reply.json("{}")
        }
        CoreHttp.signInWholeMillis = 400
        try {
            // (As the library does it: one request after another, each under the operation.)
            val (first, second) = runBlocking {
                withTimeout(30_000) {
                    CoreHttp.finishing { operation ->
                        fun ask(what: String) = CoreHttp.send("""{"operation":$operation,"line":"lidarr","method":"GET","url":"${service.address}/$what"}""".encodeToByteArray())
                        val first = ask("token")
                        Thread.sleep(600)
                        first to ask("userinfo")
                    }
                }
            }
            assertEquals("the first was not answered: ${first.drop(1).toByteArray().decodeToString()}", 0, first[0].toInt())
            assertEquals(1, second[0].toInt())
            assertEquals("It didn't answer in time.", second.drop(1).toByteArray().decodeToString())
            Thread.sleep(200)
            assertEquals(listOf("GET /token"), asked.toList())
        } finally {
            CoreHttp.signInWholeMillis = 12_000
        }
    }

    @Test
    fun `a proxy known by a name is looked up as itself, wherever it is, and the services are still reached through it`() {
        val proxy = standIn { _, reply -> reply.json("""{"through":"the proxy"}""") }
        CoreHttp.publicOnly = true
        // (A proxy inside the network the phone is on, by name: the usual kind.)
        CoreHttp.dress = { it.proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress.createUnresolved("localhost", proxy.port))) }
        assertEquals("""{"through":"the proxy"}""", probe(Core.Probe(line = "musicbrainz", url = "http://musicbrainz.invalid/ws/2/release")).got().body)
    }

    // ---- limits ---------------------------------------------------------------------------------

    @Test
    fun `the library's own limit on a call is honoured, the body included`() {
        // Slow and hostile: the answer begins at once and then comes a letter at a time.
        val server = standIn { _, reply ->
            reply.raw("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\nConnection: close\r\n\r\n")
            while (true) {
                reply.raw("a")
                Thread.sleep(50)
            }
        }
        val took = elapsed {
            val answer = probe(Core.Probe(line = "listenbrainz", url = server.address, patience = 700)).got()
            assertEquals("It didn't answer in time.", answer.unread)
        }
        assertTrue("took $took ms", took in 600..5_000)
    }

    @Test
    fun `a change is sent once, whatever answer would have a client send it again`() {
        // Each of these answers lets an HTTP client repeat the request by itself: "busy, come
        // back at once", "this was sent to the wrong place", "you took too long to send it".
        // A change to Lidarr repeated may be a change made twice.
        for ((status, header) in listOf(503 to ("Retry-After" to "0"), 421 to null, 408 to null)) {
            for (method in listOf("POST", "PUT")) {
                val server = standIn { _, reply -> if (header != null) reply.send(status, "", header) else reply.send(status) }
                val answered = probe(Core.Probe(method = method, url = server.address, body = """{"wanted":true}"""), changing = true).got()
                assertEquals(status, answered.status)
                Thread.sleep(300)
                assertEquals("a $method answered $status was sent ${server.asked.size} times", 1, server.asked.size)
                assertEquals("""{"wanted":true}""", server.asked.single().body)
            }
        }
        // (And as part of something the library sees through.)
        val busy = standIn { _, reply -> reply.send(503, "", "Retry-After" to "0") }
        val begun = Core.wireProbeSeenThrough(Core.Probe(method = "POST", url = busy.address, body = "{}", keepGoing = "first"))
        assertEquals(503, runBlocking { withTimeout(30_000) { begun.done.await() } }.got().status)
        Thread.sleep(300)
        assertEquals(1, busy.asked.size)
    }

    @Test
    fun `a refusal and a timeout on the public lookup line use words without the address`() {
        val gone = StandIn { _, _ -> }.also { it.close() }
        assertEquals(Outcome.Failed("The connection was refused."),
            probe(Core.Probe(line = "musicbrainz", url = gone.address)))
        val stalls = standIn { _, reply -> reply.hungUpWithin(5_000) }
        assertEquals(Outcome.Failed("It didn't answer in time."),
            probe(Core.Probe(line = "musicbrainz", url = stalls.address, patience = 400)))
    }

    @Test
    fun `a public lookup with an unusable address or header never sends`() {
        val server = standIn { _, reply -> reply.json("{}") }
        assertEquals(Outcome.Failed("That address isn't one the app can use."),
            probe(Core.Probe(line = "musicbrainz", url = "music.example:8686/api")))
        assertEquals(Outcome.Failed("The app couldn't make the request."),
            probe(Core.Probe(line = "musicbrainz", url = server.address, headers = listOf(listOf("X-Example", "é")))))
        assertTrue(server.asked.isEmpty())
    }

    @Test
    fun `cancelling a public lookup cuts its request without another send`() = runBlocking {
        val cut = AtomicReference<Boolean?>(null)
        val server = standIn { _, reply -> cut.set(reply.hungUpWithin(10_000)) }
        val lookup = launch(Dispatchers.Default) {
            Core.wireProbe(Core.Probe(line = "musicbrainz", url = "${server.address}/lookup"))
        }
        assertTrue(server.awaitAsked { it.target == "/lookup" })
        val took = elapsed { runBlocking { lookup.cancelAndJoin() } }
        assertTrue("took $took ms", took < 2_000)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (cut.get() == null && System.nanoTime() < until) Thread.sleep(10)
        assertEquals(true, cut.get())
        assertEquals(listOf("/lookup"), server.asked.map { it.target })
    }

    @Test
    fun `an unexpected phone transport error is the library's failure and the next lookup works`() {
        val server = standIn { _, reply -> reply.json("{}") }
        val request = Core.Probe(line = "musicbrainz", url = server.address)
        CoreHttp.dress = { builder ->
            builder.addInterceptor { throw AssertionError("unexpected test transport failure") }
        }
        assertEquals(Outcome.Failed("The app couldn't make the request."), probe(request))
        assertTrue(server.asked.isEmpty())
        CoreHttp.dress = {}
        assertEquals(200, probe(request).got().status)
        assertEquals("still here", Core.echo("still here"))
    }

    // ---- stopping -------------------------------------------------------------------------------

    @Test
    fun `a wait is ended by a stop, and says so`() = runBlocking {
        val server = standIn { _, reply -> reply.json("{}") }
        // Not stopped: waited out.
        val waited = elapsed { assertEquals(true, probe(Core.Probe(url = server.address, pause = 300)).got().waited) }
        assertTrue("$waited ms", waited >= 300)
        // Stopped part-way through a long one: over at once, and the request after it is never made.
        val before = server.asked.size
        val waiting = async(Dispatchers.Default) { Core.wireProbe(Core.Probe(url = server.address, pause = 30_000)) }
        Thread.sleep(300)
        val took = elapsed { runBlocking { waiting.cancelAndJoin() } }
        assertTrue("took $took ms", took < 2_000)
        Thread.sleep(300)
        assertEquals(before, server.asked.size)
    }

    @Test
    fun `once the library has said to keep going, a stop ends no wait and refuses no request`() = runBlocking {
        val server = standIn { _, reply -> reply.json("{}") }
        val begun = Core.wireProbeSeenThrough(Core.Probe(method = "PUT", url = server.address, body = "{}", pause = 1_200, keepGoing = "first"))
        Thread.sleep(300)
        begun.stop()
        val done = withTimeout(20_000) { begun.done.await() }.got()
        assertEquals("the wait was cut short", true, done.waited)
        assertEquals(200, done.status)
        assertEquals(1, server.asked.size)
    }

    @Test
    fun `what nobody can stop still ends, each request of a change has a limit of its own`() = runBlocking {
        // (Lidarr answers the change a letter at a time, or not at all: there are two
        // threads for changes, and after "keep going" no stop reaches this one.)
        val hungUp = CopyOnWriteArrayList<Boolean>()
        val server = standIn { _, reply ->
            reply.raw("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 4000\r\n\r\n")
            hungUp += runCatching {
                repeat(40) {
                    reply.raw("{")
                    Thread.sleep(150)
                }
                false
            }.getOrDefault(true)
        }
        CoreHttp.changeMillis = 700
        var began = System.nanoTime()
        val seen = Core.wireProbeSeenThrough(Core.Probe(method = "PUT", url = server.address, body = "{}", keepGoing = "first", then = "text"))
        assertTrue(server.awaitAsked { it.method == "PUT" })
        seen.stop()
        val ended = withTimeout(20_000) { seen.done.await() }
        var took = (System.nanoTime() - began) / 1_000_000
        assertTrue("$ended after $took ms", took in 600..3_000)
        assertEquals("It didn't answer in time.", (ended as? Outcome.Got)?.value?.unread ?: (ended as? Outcome.Failed)?.why)
        // The same for a change in one step that nobody has stopped at all.
        began = System.nanoTime()
        val one = probe(Core.Probe(method = "PUT", url = server.address, body = "{}", then = "text"), changing = true)
        took = (System.nanoTime() - began) / 1_000_000
        assertTrue("$one after $took ms", took in 600..3_000)
        assertEquals("It didn't answer in time.", (one as? Outcome.Got)?.value?.unread ?: (one as? Outcome.Failed)?.why)
        // A look has no such limit: it has a screen that can be left.
        CoreHttp.changeMillis = 120_000
        withTimeout(10_000) { while (hungUp.size < 2) delay(50) }
        assertEquals(listOf(true, true), hungUp.toList())
    }

    @Test
    fun `a stop that came before the library said to keep going is still honoured`() = runBlocking {
        val server = standIn { _, reply -> reply.json("{}") }
        // Stopped during the wait; only then does the library say "keep going", too late:
        // the change it was about to make is never sent.
        val begun = Core.wireProbeSeenThrough(Core.Probe(method = "PUT", url = server.address, body = "{}", pause = 30_000, keepGoing = "after the wait"))
        Thread.sleep(300)
        begun.stop()
        assertEquals(Outcome.Stopped, withTimeout(20_000) { begun.done.await() })
        Thread.sleep(300)
        assertEquals(0, server.asked.size)
    }

    @Test
    fun `something that changes in one step and never says to keep going is let finish under a short limit, and after a while nothing is`() = runBlocking {
        // (Taking an album off Lidarr's list; finishing a sign-in, whose second request reads
        // the name the first one's token belongs to.) Stopped during a wait, the request
        // that follows is still let through...
        val server = standIn { _, reply -> reply.json("{}") }
        CoreHttp.afterStopMillis = 400
        CoreHttp.graceMillis = 1_000
        val changing = launch(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "PUT", url = server.address, body = "{}", pause = 800), changing = true) }
        Thread.sleep(200)
        changing.cancelAndJoin()
        assertTrue(server.awaitAsked(5_000) { it.method == "PUT" })
        // ...and one that would come after the grace is over is not.
        // (The library busy for three seconds, in a way no stop can cut short, before it asks.)
        val late = launch(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "PUT", url = server.address, body = "{}", sleep = 3_000), changing = true) }
        Thread.sleep(200)
        late.cancelAndJoin()
        Thread.sleep(4_000)
        assertEquals(1, server.asked.size)

        // And the one that is let through has only the short while: not answered in it, it
        // is cut off.
        val cut = CopyOnWriteArrayList<Boolean>()
        val slow = standIn { _, reply ->
            cut += reply.hungUpWithin(3_000)
            runCatching { reply.json("{}") }
        }
        val held = launch(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "PUT", url = slow.address, body = "{}", pause = 800), changing = true) }
        Thread.sleep(200)
        held.cancelAndJoin()
        assertTrue(slow.awaitAsked(5_000) { it.method == "PUT" })
        withTimeout(6_000) { while (cut.isEmpty()) delay(50) }
        assertEquals(listOf(true), cut.toList())
    }

    @Test
    fun `a request that changes something is not cut off at the stop, only given a short while`() = runBlocking {
        val cut = CopyOnWriteArrayList<Boolean>()
        val arrived = CountDownLatch(1)
        val server = standIn { _, reply ->
            arrived.countDown()
            // Still there 700 ms on? Then answer.
            cut += reply.hungUpWithin(700)
            runCatching { reply.json("{}") }
        }
        val changing = launch(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "PUT", url = server.address, body = "{}"), changing = true) }
        assertTrue(arrived.await(10, TimeUnit.SECONDS))
        changing.cancelAndJoin()
        Thread.sleep(1_200)
        assertEquals(listOf(false), cut.toList())

        // With the short while shorter than the answer takes, it is cut off then.
        CoreHttp.afterStopMillis = 200
        val again = launch(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "PUT", url = server.address, body = "{}"), changing = true) }
        assertTrue(server.awaitAsked { server.asked.size == 2 })
        Thread.sleep(50)
        again.cancelAndJoin()
        Thread.sleep(1_200)
        assertEquals(listOf(false, true), cut.toList())
    }

    @Test
    fun `a request that is nobody's is never cut off by a stop, and has a limit of its own`() = runBlocking {
        val cut = CopyOnWriteArrayList<Boolean>()
        val server = standIn { _, reply ->
            cut += reply.hungUpWithin(600)
            runCatching { reply.json("{}") }
        }
        val asking = launch(Dispatchers.Default) { Core.wireProbe(Core.Probe(nobodys = true, method = "POST", url = server.address, body = "a=b")) }
        assertTrue(server.awaitAsked { true })
        asking.cancelAndJoin()
        Thread.sleep(1_000)
        assertEquals(listOf(false), cut.toList())

        CoreHttp.nobodysMillis = 300
        assertEquals(Outcome.Failed("It didn't answer in time."), Core.wireProbe(Core.Probe(nobodys = true, method = "POST", url = server.address, body = "a=b")))
    }

    // ---- a sign-in kept open ----------------------------------------------------------------------

    // ---- threads, and what going wrong looks like ---------------------------------------------------

    @Test
    fun `the library's calls run on threads kept for them, four at once for looking and two for changing`() = runBlocking {
        val threads = CopyOnWriteArrayList<String>()
        CoreHttp.dress = { builder ->
            builder.addInterceptor { chain ->
                threads += Thread.currentThread().name
                chain.proceed(chain.request())
            }
        }
        val looks = standIn { _, reply ->
            Thread.sleep(400)
            reply.json("{}")
        }
        (1..10).map { async(Dispatchers.Default) { Core.wireProbe(Core.Probe(url = looks.address)) } }.awaitAll()
        // (The numbers themselves, as the design has them: a change to either is a decision.)
        assertEquals(4, CoreHttp.LOOKING)
        assertEquals(2, CoreHttp.CHANGING)
        assertEquals(CoreHttp.LOOKING, looks.mostAtOnce.get())
        val changes = standIn { _, reply ->
            Thread.sleep(400)
            reply.json("{}")
        }
        (1..6).map { async(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "POST", url = changes.address, body = "{}"), changing = true) } }.awaitAll()
        assertEquals(CoreHttp.CHANGING, changes.mostAtOnce.get())
        assertEquals(16, threads.size)
        assertTrue("$threads", threads.all { it.startsWith("requests-look-") || it.startsWith("requests-change-") })
    }

    @Test
    fun `more at once than there are threads and places in the queue is told the app is busy, at once`() = runBlocking {
        val go = java.util.concurrent.CountDownLatch(1)
        val server = standIn { _, reply ->
            go.await(30, TimeUnit.SECONDS)
            reply.json("""{"version":"2.9.6"}""")
        }
        val busy = Outcome.Failed("The app is busy with other requests. Try again in a moment.")
        fun look() = async(Dispatchers.Default) { Core.wireProbe(Core.Probe(url = server.address)) }
        fun change() = async(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "PUT", url = server.address, body = "{}"), changing = true) }
        // Four are being answered...
        val looking = (1..CoreHttp.LOOKING).map { look() }
        assertTrue(server.awaitAsked { server.asked.size == 4 })
        // ...thirty-two more wait their turn: that is all there is room for.
        val waiting = (1..CoreHttp.LOOKING_WAITING).map { look() }
        delay(500)
        val began = System.nanoTime()
        assertEquals(busy, withTimeout(5_000) { Core.wireProbe(Core.Probe(url = server.address)) })
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1_000)
        // The same for changes: two under way, eight waiting.
        val changing = (1..CoreHttp.CHANGING).map { change() }
        assertTrue(server.awaitAsked { server.asked.size == 6 })
        val changes = (1..CoreHttp.CHANGING_WAITING).map { change() }
        delay(500)
        assertEquals(busy, withTimeout(5_000) { Core.wireProbe(Core.Probe(method = "PUT", url = server.address, body = "{}"), changing = true) })
        // Something begun and not waited for says so too, when its end is asked for.
        val begun = Core.wireProbeSeenThrough(Core.Probe(method = "PUT", url = server.address, body = "{}"))
        assertTrue(withTimeout(5_000) { runCatching { begun.done.await() }.exceptionOrNull() } is CoreHttp.Busy)
        // What had room is answered once there is someone to answer it.
        go.countDown()
        assertTrue((looking + waiting).awaitAll().all {
            (it as? Outcome.Got)?.value?.body == """{"version":"2.9.6"}"""
        })
        assertEquals(10, (changing + changes).awaitAll().count { it is Outcome.Got })
        // And then there is room again.
        assertTrue(Core.wireProbe(Core.Probe(url = server.address)) is Outcome.Got)
    }

    @Test
    fun `a panic in the library while it holds an answer is the one exception, and the answer is let go`() {
        val hungUp = AtomicReference<Boolean?>(null)
        val server = standIn { _, reply ->
            reply.raw("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\nConnection: close\r\n\r\npart")
            hungUp.set(reply.hungUpWithin(5_000))
        }
        val thrown = assertThrows(CoreException::class.java) { probe(Core.Probe(url = server.address, then = "panic")) }
        assertEquals("The shared library stopped.", thrown.message)
        val until = System.nanoTime() + 5_000_000_000
        while (hungUp.get() == null && System.nanoTime() < until) Thread.sleep(10)
        assertEquals(true, hungUp.get())
        assertEquals("still here", Core.echo("still here"))
    }

    @Test
    fun `a caller cancelled before its turn comes never starts`() = runBlocking {
        val server = standIn { _, reply ->
            Thread.sleep(500)
            reply.json("{}")
        }
        // Both changing threads busy, and a third call waiting its turn.
        val busy = (1..2).map { async(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "POST", url = "${server.address}/busy", body = "{}"), changing = true) } }
        assertTrue(server.awaitAsked { server.asked.size == 2 })
        val third = async(Dispatchers.Default) { Core.wireProbe(Core.Probe(method = "POST", url = "${server.address}/third", body = "{}"), changing = true) }
        Thread.sleep(100)
        third.cancel()
        busy.awaitAll()
        assertThrows(CancellationException::class.java) { runBlocking { third.await() } }
        Thread.sleep(300)
        assertTrue(server.asked.none { it.target == "/third" })
    }
}
