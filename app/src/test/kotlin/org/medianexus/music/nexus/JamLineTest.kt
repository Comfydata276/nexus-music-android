package org.medianexus.music.nexus

import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.jam.JamDo
import org.medianexus.music.jam.JamDoor
import org.medianexus.music.jam.JamHeard

/** A Jam's line, against a door on this machine (T-3): a test for each rule of it. */
class JamLineTest {
    private val door = JamDoor()
    private val heard = LinkedBlockingQueue<String>()
    private val http = door.trusting(jamHttp())
    private val lines = mutableListOf<JamLine>()

    @After
    fun stop() {
        lines.forEach { it.close() }
        door.close()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun tell(it: JamHeard) = when (it) {
        JamHeard.Opened -> "opened"
        is JamHeard.Refused -> "refused ${it.status}"
        is JamHeard.Message -> "message ${if (it.text.length > 40) it.text.length.toString() else "\"${it.text}\""}"
        JamHeard.Closed -> "closed"
    }

    private fun open(client: okhttp3.OkHttpClient = http, address: String = "${door.link}/live", origin: String = door.origin, to: LinkedBlockingQueue<String> = heard) =
        JamLine(client, JamDo.Open(1, origin, address, MOST)) { to += tell(it) }.also { lines += it }

    private fun event() = heard.poll(5, SECONDS)
    private fun nothingMore() = assertNull(heard.poll(300, MILLISECONDS))

    @Test
    fun theOpeningSaysTheLinksOriginAndNothingOfTheAccount() {
        open()
        val opening = door.guest().opening
        assertEquals("opened", event())
        assertEquals("GET /jam/${JamDoor.CODE}/live HTTP/1.1", opening.first())
        val headers = opening.drop(1).associate { it.substringBefore(": ") to it.substringAfter(": ") }
        // Exactly these, and no more: no Cookie, no Authorization, nothing of Nexus Music's, no
        // protocol asked for and no compression.
        assertEquals(
            setOf("Host", "Origin", "Upgrade", "Connection", "Sec-WebSocket-Key", "Sec-WebSocket-Version", "Accept-Encoding", "User-Agent"),
            headers.keys,
        )
        assertEquals(door.origin, headers["Origin"])
        assertEquals(door.origin.removePrefix("https://"), headers["Host"])
        assertEquals("okhttp/${okhttp3.OkHttp.VERSION}", headers["User-Agent"])
    }

    @Test
    fun onlyHttpsAndOnlyTheLinksOwnAddress() {
        for ((address, origin) in listOf(
            "${door.link}/live".replace("https:", "http:") to door.origin.replace("https:", "http:"),
            "https://elsewhere.example.test/jam/${JamDoor.CODE}/live" to door.origin,
            "${door.origin}1/jam/${JamDoor.CODE}/live" to door.origin,
        )) assertThrows(IllegalArgumentException::class.java) { open(address = address, origin = origin) }
        assertTrue(door.nobody())
        nothingMore()
    }

    @Test
    fun aRedirectIsAnAnswerAndIsFollowedNowhere() {
        JamDoor().use { second ->
            for (status in listOf(301, 302, 307, 308)) {
                door.refuses = "$status Moved\r\nLocation: ${second.link}/live"
                open()
                door.guest()
                assertEquals("refused $status", event())
            }
            assertTrue("the second address is never asked", second.nobody())
            assertTrue("nor the first again", door.nobody(1))
        }
        nothingMore()
    }

    @Test
    fun aRefusalIsSaidOnceAndAskedOnce() {
        // (OkHttp by itself asks again after a 408, a 503 that says "at once", and a 401 or 407 it
        // has something to answer with.)
        for (refusal in listOf("400 No", "401 No\r\nWWW-Authenticate: Basic realm=\"x\"", "403 No", "404 No", "408 No", "429 No", "503 No\r\nRetry-After: 0", "200 OK")) {
            door.refuses = refusal
            open()
            door.guest()
            assertEquals("refused ${refusal.take(3)}", event())
            assertTrue(refusal, door.nobody(100))
        }
        nothingMore()
    }

    @Test
    fun noServerIsClosedOnce() {
        // (A port held and never listened on: one let go may be another test's door a moment later.)
        java.net.Socket().use { held ->
            held.bind(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0))
            val nobody = "https://localhost:${held.localPort}"
            open(address = "$nobody/jam/${JamDoor.CODE}/live", origin = nobody)
            assertEquals("closed", event())
            nothingMore()
        }
    }

    @Test
    fun anAnswerThatTakesCompressionOrAProtocolIsNoLine() {
        for (adds in listOf("Sec-WebSocket-Extensions: permessage-deflate\r\n", "Sec-WebSocket-Protocol: nexus\r\n")) {
            door.adds = adds
            open()
            door.guest()
            assertEquals(adds, "closed", event())
        }
        nothingMore()
    }

    @Test
    fun aMessageOfTheMostThereMayBeIsReadAndOneLongerIsRefusedBeforeItIsRead() {
        open()
        val guest = door.guest()
        assertEquals("opened", event())
        guest.says("x".repeat(MOST.toInt()))
        assertEquals("message $MOST", event())
        // Only its length is said, and nothing of it sent: it is refused already.
        guest.frame(0x81, ByteArray(0), declared = MOST + 1)
        assertEquals("message \"\"", event())
        assertEquals("closed", event())
        nothingMore()
    }

    @Test
    fun aMessageInPiecesIsCountedAsOne() {
        open()
        val guest = door.guest()
        assertEquals("opened", event())
        guest.frame(0x01, "one ".encodeToByteArray())
        guest.frame(0x80, "two".encodeToByteArray())
        assertEquals("message \"one two\"", event())
        guest.frame(0x01, ByteArray(MOST.toInt()) { 'x'.code.toByte() })
        guest.frame(0x80, ByteArray(0), declared = 1)
        assertEquals("message \"\"", event())
        assertEquals("closed", event())
        nothingMore()
    }

    @Test
    fun whatIsNoTextIsSaidAsAnEmptyMessage() {
        open()
        val guest = door.guest()
        assertEquals("opened", event())
        guest.frame(0x82, "bytes".encodeToByteArray())
        assertEquals("message \"\"", event())
        guest.frame(0x81, byteArrayOf(0xc3.toByte(), 0x28))
        assertEquals("message \"\"", event())
        guest.says("{\"beat\":{}}")
        assertEquals("message \"{\"beat\":{}}\"", event())
    }

    @Test
    fun itAnswersAPingAndSendsNoneOfItsOwn() {
        assertEquals(0, http.pingIntervalMillis)
        open()
        val guest = door.guest()
        assertEquals("opened", event())
        guest.frame(0x89, "?".encodeToByteArray())
        assertEquals("pong", guest.hears())
        guest.says("still here")
        assertEquals("message \"still here\"", event())
    }

    @Test
    fun aLineIsKeptOpenPastTheTimeAnOpeningMayTake() {
        open(door.trusting(jamHttp(opensWithin = Duration.ofMillis(700))))
        val guest = door.guest()
        assertEquals("opened", event())
        assertNull(heard.poll(1_500, MILLISECONDS))
        guest.says("late")
        assertEquals("message \"late\"", event())
    }

    @Test
    fun whatItWasGivenToSayGoesBeforeItCloses() {
        val line = open()
        val guest = door.guest()
        assertEquals("opened", event())
        line.say("one")
        line.say("goodbye")
        line.close()
        assertEquals(listOf("one", "goodbye", JamDoor.CLOSE), List(3) { guest.hears() })
        // (The server's half never comes: it is let go all the same.)
        assertEquals("closed", event())
        nothingMore()
    }

    @Test
    fun theServersCloseAndACutAreClosedOnce() {
        open()
        door.guest().let { guest ->
            assertEquals("opened", event())
            guest.frame(0x88, byteArrayOf(3, 0xe8.toByte()))
            assertEquals("closed", event())
        }
        open()
        door.guest().let { guest ->
            assertEquals("opened", event())
            guest.cut()
            assertEquals("closed", event())
        }
        nothingMore()
    }

    @Test
    fun oneClosedBeforeItOpenedIsClosedAndSaysNothing() {
        val line = open()
        line.close()
        assertEquals("closed", generateSequence { event() }.first { it != "opened" })
        nothingMore()
    }

    @Test
    fun twoLinesAreOpenAtOnceAndNeitherHearsTheOther() {
        val first = open()
        val old = door.guest()
        assertEquals("opened", event())
        val second = LinkedBlockingQueue<String>()
        open(to = second)
        val new = door.guest()
        assertEquals("opened", second.poll(5, SECONDS))
        old.says("old")
        new.says("new")
        assertEquals("message \"old\"", event())
        assertEquals("message \"new\"", second.poll(5, SECONDS))
        first.close()
        assertEquals(JamDoor.CLOSE, old.hears())
        new.says("still")
        assertEquals("message \"still\"", second.poll(5, SECONDS))
    }

    private companion object {
        const val MOST = 40 * 1024L
    }
}
