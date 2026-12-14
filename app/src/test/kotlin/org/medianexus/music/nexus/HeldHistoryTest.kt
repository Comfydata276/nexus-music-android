package org.medianexus.music.nexus

import java.io.File
import java.time.Duration
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.DatabasesClosed
import org.medianexus.music.Graph
import org.medianexus.music.graph
import org.medianexus.music.store.SecretBox
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * **A listening history the server holds** (H1), as the app's own driver of the shared core meets
 * it, over HTTPS to the stand-in backend: what is asked of the server and when.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class HeldHistoryTest {
    @get:Rule val databasesClosed = DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()

        /** What a server of the line says it can do that the phone makes no use of (Jams in the
         *  word of today's core, and in the one before it). */
        private val NEW = listOf("held_history_1", "jams2", "jams", "lyrics_search")
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)

    @Before
    fun start() {
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        try {
            retire(app.graph)
        } finally {
            standIn.stop()
            File(app.noBackupFilesDir, "nexus-signin.sealed").delete()
        }
    }

    private fun retire(graph: Graph) {
        graph.nexus?.stop()
        graph.http.dispatcher.cancelAll()
        val closing = graph.accounts.state.value?.close()
        runBlocking {
            withTimeout(30_000) {
                graph.scope.coroutineContext[Job]?.cancelAndJoin()
                closing?.join()
            }
        }
        graph.http.connectionPool.evictAll()
    }

    /** The app's objects made again, sealing with a box the test runner can open. */
    private fun plainGraph(): Graph {
        retire(app.graph)
        return Graph(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }).also { App::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(app, it) }
    }

    /** Looks until it is so, the app's clock going on meanwhile. */
    private fun <T : Any> found(what: String, seconds: Long = 15, look: () -> T?): T = runBlocking {
        withTimeoutOrNull(seconds * 1_000) {
            var found = look()
            while (found == null) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                delay(20)
                found = look()
            }
            found
        } ?: throw AssertionError("not found: $what; asked ${standIn.asked.toList()}")
    }

    private fun hello(has: List<String>): MockResponse {
        val plain = standIn.feature("hello_recap")
        val body = Json.parseToJsonElement(okio.Buffer().also { plain.body!!.writeTo(it) }.readUtf8()).jsonObject
        val more = JsonObject(body + ("has" to JsonArray(body.getValue("has").jsonArray + has.map(::JsonPrimitive))))
        return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(more.toString()).build()
    }

    /** The server's answers, but for what a test gives itself. */
    private fun answers(has: List<String>, own: (RecordedRequest) -> MockResponse? = { null }) {
        standIn.answer = { request ->
            own(request) ?: when (request.url.encodedPath) {
                "/nexus/api/hello" -> hello(has)
                "/nexus/api/events/recap/notice" -> standIn.feature("recap_notice")
                // (A server that can't take them now: what a held history or an outage looks like.)
                "/nexus/api/events/send" -> MockResponse.Builder().code(503).build()
                else -> standIn.there(request)
            }
        }
    }

    private fun signedIn(): Nexus {
        val graph = plainGraph()
        graph.resumed.value = true
        standIn.signIn(app, advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(100)) })
        val nexus = graph.nexus!!
        found("the notice") { nexus.shown.value?.notice }
        nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        found("signed in") { nexus.appSession.value?.takeIf { it.verified } }
        found("the journal's account") { graph.recording.scope() }
        return nexus
    }

    private fun askedOf(words: Regex) = standIn.asked.filter { words.containsMatchIn(it) }

    /** Against a server of the line, the phone makes no call it did not make before: nothing of
     *  a held history, of Jams or of lyrics, with plays waiting and the connection made anew. */
    @Test
    fun h1pNothingNewIsAskedOfAServerThatCanDoMore() {
        answers(NEW)
        val nexus = signedIn()
        app.graph.recording.capture(Listening.Start("s1", "Song 1", "Paper Lanterns", "First Light",
            PlayOrigin.from("album:al-1"), PlayBegan.HERE, PlaySound.STREAM, 0))
        found("the plays tried") { askedOf(Regex("events/send")).firstOrNull() }
        nexus.network(false)
        nexus.network(true)
        val before = askedOf(Regex("/hello")).size
        found("the server met again") { Unit.takeIf { askedOf(Regex("/hello")).size > before } }
        runBlocking { repeat(50) { ShadowSystemClock.advanceBy(Duration.ofSeconds(2)); delay(20) } }
        assertTrue(standIn.asked.isNotEmpty())
        assertEquals("new calls", emptyList<String>(), askedOf(Regex("held|jam|lyric", RegexOption.IGNORE_CASE)))
    }
}
