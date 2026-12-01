package org.medianexus.music.nexus

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.core.Core
import org.medianexus.music.graph
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Requests through the real bridge and driver, against the stand-in backend: a search's two
 * lookups go to the server together; requests never hold more than two of core's app calls
 * in flight, so with two lookups held and two other app calls out (as sharing's posts), a
 * Request waits at the door and goes, never refused on the phone (P33, review MUST).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class RequestsSideBySideTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)

    @Before
    fun start() {
        // (No public service is asked from here: MusicBrainz's part of a search fails at once.)
        org.medianexus.music.core.CoreHttp.dress = { it.addInterceptor { throw java.io.IOException("no public services in this test") } }
        standIn.start()
        runBlocking { app.graph.session.restored() }
    }

    @After
    fun stop() {
        org.medianexus.music.core.CoreHttp.dress = {}
        runCatching { app.graph.nexus?.stop() }
        standIn.stop()
    }

    private fun <T : Any> until(what: () -> T?): T = runBlocking {
        withTimeout(30_000) {
            while (true) {
                what()?.let { return@withTimeout it }
                kotlinx.coroutines.delay(10)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }

    private fun ask(request: RecordedRequest): String? =
        Regex("\"ask\"\\s*:\\s*\"([a-z_]+)\"").find(request.body?.utf8().orEmpty())?.groupValues?.get(1)

    @Test
    fun aSearchsTwoLookupsGoTogetherARequestWaitsItsTurnAndNothingIsRefusedOnThePhone() {
        val graph = app.graph
        standIn.signIn(app)
        val person = until { graph.nexus?.appSession?.value?.takeIf { it.verified }?.scope?.person }
        val lookups = CopyOnWriteArrayList<String>()
        val begins = CopyOnWriteArrayList<String>()
        val statusBody = AtomicReference<String>()
        val holdStatus = AtomicBoolean()
        val heldStatus = CountDownLatch(2)
        val bothIn = CountDownLatch(2)
        val letLookupsGo = CountDownLatch(1)
        val letOthersGo = CountDownLatch(1)
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/requests") {
                when (val ask = ask(request)) {
                    "find_artists", "find_releases", "find_any" -> {
                        lookups += ask
                        bothIn.countDown()
                        // (Held: as Lidarr holds a term it has not looked up before.)
                        letLookupsGo.await(20, TimeUnit.SECONDS)
                        standIn.feature("requests_ready")
                    }
                    "status" -> {
                        statusBody.compareAndSet(null, request.body?.utf8())
                        if (holdStatus.get()) {
                            heldStatus.countDown()
                            letOthersGo.await(20, TimeUnit.SECONDS)
                        }
                        standIn.feature("requests_ready")
                    }
                    "begin" -> {
                        begins += ask
                        standIn.feature("batch_begun")
                    }
                    else -> standIn.feature("requests_ready")
                }
            } else standIn.there(request)
        }
        graph.resumed.value = true
        val endpoint = until { graph.requestsRouter.forPerson(person) }
        val pages = until { graph.accounts.state.value?.requestsPages }
        val nexus = graph.nexus!!
        val door = nexus.requestsDoor
        // A requests call as the phone writes it, to hold two of core's app calls with (they go
        // past the door, as sharing's posts do).
        runBlocking { Core.nexusRequestsStatus(endpoint, "server") }
        val body = until { statusBody.get() }
        runBlocking {
            val first = async(Dispatchers.IO) { pages.search("iron kite") }
            // Both of the search's lookups reach the server while the other is held.
            assertTrue("the second lookup waited for the first: $lookups", bothIn.await(10, TimeUnit.SECONDS))
            // Two more app calls out, past the door: all four of core's places taken.
            holdStatus.set(true)
            val others = List(2) { async(Dispatchers.IO) { nexus.postFeature(endpoint.scope, FeaturePost("/nexus/api/requests", body), endpoint::active) } }
            assertTrue("the two other calls are out", heldStatus.await(10, TimeUnit.SECONDS))
            // A Request now waits at the door: it is not sent as a fifth, which core refuses.
            val request = async(Dispatchers.IO) {
                Core.nexusRequest(endpoint, "batch_begin") {
                    put("request", 5L)
                    put("singles", false)
                    put("lines", JsonArray(listOf(buildJsonObject { put("artist", "Marrow Lake"); put("album", "Iron Kite"); put("song", "Tin Lantern") })))
                }
            }
            until { door.waiting().takeIf { it == 1 } }
            // A second search's lookups wait behind it.
            val second = async(Dispatchers.IO) { pages.search("saltwater hours") }
            until { door.waiting().takeIf { it == 3 } }
            assertEquals("no third lookup went out beside two held: $lookups", 2, lookups.size)
            assertTrue("the Request waits, unsent: $begins", begins.isEmpty())
            assertFalse(request.isCompleted)
            // A lookup ends: the Request goes first, and is begun.
            letLookupsGo.countDown()
            val answer = withTimeout(30_000) { request.await() }
            assertEquals("the Request was begun, not refused on the phone: $answer", JsonPrimitive(9), answer["job"])
            assertEquals(1, begins.size)
            letOthersGo.countDown()
            others.forEach { assertTrue("an app call out beside them went through: ${it.await()}", withTimeout(30_000) { it.await() } is FeatureResult.Checked) }
            withTimeout(60_000) { first.await(); second.await() }
            assertTrue("the second search's lookups went out once there was room: $lookups", lookups.size >= 4)
        }
    }
}
