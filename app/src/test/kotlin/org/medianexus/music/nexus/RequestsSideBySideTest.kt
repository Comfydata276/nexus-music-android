package org.medianexus.music.nexus

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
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
 * A search's two Lidarr lookups go to the Nexus server together, as Windows' do, and the
 * reads that go to Lidarr go two at a time from this device (the server's `READS_AT_LIDARR`);
 * what does not go to Lidarr is never held behind them (P33).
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
    fun aSearchsTwoLookupsGoTogetherAndOnlyLidarrReadsWaitTheirTurn() {
        val graph = app.graph
        standIn.signIn(app)
        val person = until { graph.nexus?.appSession?.value?.takeIf { it.verified }?.scope?.person }
        val lookups = CopyOnWriteArrayList<String>()
        val others = CopyOnWriteArrayList<String>()
        val bothIn = CountDownLatch(2)
        val letGo = CountDownLatch(1)
        standIn.answer = { request ->
            if (request.url.encodedPath == "/nexus/api/requests") {
                when (val ask = ask(request)) {
                    "find_artists", "find_releases", "find_any" -> {
                        lookups += ask
                        bothIn.countDown()
                        // (Held: as Lidarr holds a term it has not looked up before.)
                        letGo.await(20, TimeUnit.SECONDS)
                        standIn.feature("requests_ready")
                    }
                    else -> {
                        others += ask.orEmpty()
                        standIn.feature("requests_ready")
                    }
                }
            } else standIn.there(request)
        }
        graph.resumed.value = true
        until { graph.requestsRouter.forPerson(person) }
        val pages = until { graph.accounts.state.value?.requestsPages }
        runBlocking {
            val first = async(Dispatchers.IO) { pages.search("iron kite") }
            // Both of the first search's lookups reach the server while the other is held.
            val both = bothIn.await(10, TimeUnit.SECONDS)
            assertTrue("the second lookup waited for the first: $lookups; others $others; " +
                "the search ${if (first.isCompleted) "ended: " + first.getCompleted() else "still going"}; asked ${standIn.asked.toList()}", both)
            // A second search's lookups wait: two at Lidarr is this device's share.
            val second = async(Dispatchers.IO) { pages.search("saltwater hours") }
            Thread.sleep(1_000)
            assertEquals("a third Lidarr read went out beside two held: $lookups", 2, lookups.size)
            // What doesn't go to Lidarr is not held behind them.
            val status = async(Dispatchers.IO) { Core.nexusRequestsStatus(graph.requestsRouter.forPerson(person)!!, "server") }
            withTimeout(10_000) { status.await() }
            assertTrue("the status check went out: $others", "status" in others)
            letGo.countDown()
            withTimeout(60_000) { first.await(); second.await() }
            assertTrue("the second search's lookups went out once there was room: $lookups", lookups.size >= 4)
        }
    }
}
