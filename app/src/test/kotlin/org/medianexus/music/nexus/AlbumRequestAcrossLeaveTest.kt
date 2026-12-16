package org.medianexus.music.nexus

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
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
import org.medianexus.music.core.Offer
import org.medianexus.music.core.Outside
import org.medianexus.music.core.Words
import org.medianexus.music.graph
import org.medianexus.music.requests.Found
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.ui.requests.AskedChanges
import org.medianexus.music.ui.requests.OutsideSearch
import org.medianexus.music.ui.requests.SendingAlbum
import org.medianexus.music.ui.requests.UnderWay
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Fault 1 end-to-end through the real bridge, RequestsQueue, RequestsPages, AskedChanges,
 * OutsideSearch and Toasts against the stand-in Nexus backend:
 * - process killed and restarted while a server job is still live (finishes requested or failed);
 * - the same album requested from another device while Search is open;
 * - a live album job finishing across a temporary server outage;
 * - locking before Begin leaves the phone (never a silent drop on return);
 * - lock/unlock and another-app/back collecting accepted, refused, temporary-outage, and pruned
 *   (`JobNotFound`) outcomes on return without background polling or duplicate toasts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class AlbumRequestAcrossLeaveTest {
    @get:org.junit.Rule val composeAwake = ComposeAwake()
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()

    companion object {
        @JvmStatic @BeforeClass fun trust() = BackendStandIn.trust()
        @JvmStatic @AfterClass fun untrust() = BackendStandIn.untrust()
    }

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)

    @Before
    fun start() {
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
                kotlinx.coroutines.delay(15)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }

    private fun ask(request: RecordedRequest): String? =
        Regex("\"ask\"\\s*:\\s*\"([a-z_]+)\"").find(request.body?.utf8().orEmpty())?.groupValues?.get(1)

    /** Builds a valid core-receipted Nexus Requests reply from the stand-in's own receipt stamp. */
    private fun replyWith(result: JsonObject): MockResponse {
        val sample = Core.nexusStandIn(buildJsonObject {
            put("backend", BackendStandIn.BACKEND_ID)
            put("account", 7)
            put("ids", JsonArray(emptyList()))
            put("count", 1)
            put("life", 1)
            put("kind", "requests_queue_empty")
        })
        val receipt = Json.parseToJsonElement(sample.bytes.decodeToString()).jsonObject.getValue("done").jsonObject.getValue("receipt")
        val body = buildJsonObject {
            put("done", buildJsonObject {
                put("result", result)
                put("receipt", receipt)
            })
        }.toString()
        return MockResponse.Builder().code(200).setHeader("Content-Type", "application/json").body(body).build()
    }

    private fun queueReply(items: JsonArray): MockResponse = replyWith(buildJsonObject {
        put("answer", "queue")
        put("items", items)
        put("next", JsonNull)
    })

    private fun albumItem(job: Long, release: String, title: String, artist: String, state: JsonObject): JsonObject = buildJsonObject {
        put("job", job)
        put("kind", "album")
        put("release", release)
        put("artist_id", "5e1f0000-0000-4000-8000-000000000010")
        put("title", title)
        put("artist", artist)
        put("cover", "")
        put("state", state)
    }

    private fun working() = buildJsonObject { put("state", "working") }
    private fun failed(reason: String) = buildJsonObject { put("state", "failed"); put("reason", reason) }

    private fun registerSearch(
        changes: AskedChanges,
        connection: Long,
        release: String,
        title: String,
        artist: String,
    ): OutsideSearch {
        val offer = Offer(album = release, artistId = "artist-1", title = title, artist = artist, year = "2024", requested = false)
        val initial = OutsideSearch.State(
            query = title,
            found = Outside(albums = listOf(offer), marksReady = true),
            done = true,
            connection = connection,
        )
        val search = OutsideSearch(find = { _, _ -> Found.Got(initial.found!!, connection) }, kept = initial)
        changes.outsideKept = connection to initial
        changes.addSearch(search)
        return search
    }

    @Test
    fun processKilledWhileLiveFinishesRequestedMarksSearchSilently() {
        val release = "5e1f0000-0000-4000-8000-000000001301"
        val queueBody = AtomicReference(queueReply(buildJsonArray { add(albumItem(3, release, "Silver Orchard", "Silver Vane", working())) }))
        val toasts = CopyOnWriteArrayList<String>()
        val graph = app.graph
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            graph.toasts.shown.collect { toasts += it }
        }
        try {
            standIn.signIn(app)
            standIn.answer = { request ->
                if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
                else when (ask(request)) {
                    "queue" -> queueBody.get()
                    else -> standIn.feature("requests_ready")
                }
            }
            graph.resumed.value = true
            val account = until { graph.accounts.state.value }
            val endpoint = until { graph.requestsRouter.liveEndpoint.value }
            val pages = checkNotNull(account.requestsPages)
            val changes = AskedChanges.of(account)
            val search = registerSearch(changes, endpoint.identity, release, "Silver Orchard", "Silver Vane")
            val askedBefore = changes.asked.value

            // Fresh process (UnderWay empty) sees the server's live album row -> card shows "Asking…".
            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }
            assertFalse(search.state.value.found!!.albums.single().requested)

            // Server finishes job 3 (accepted) -> next queue read marks Requested silently (no toast).
            queueBody.set(queueReply(buildJsonArray {}))
            pages.queue.refresh()

            until { Unit.takeIf { pages.queue.state.value.inProgress.isEmpty() } }
            until { Unit.takeIf { search.state.value.found!!.albums.single().requested } }
            assertTrue("kept search also updated to Requested", changes.outsideKept?.second?.found?.albums?.single()?.requested == true)
            assertTrue("other outside pages notified to refresh", changes.asked.value > askedBefore)
            runBlocking { kotlinx.coroutines.delay(150) }
            assertTrue("non-own finished album must not show a toast: $toasts", toasts.isEmpty())
            assertEquals(null, graph.toasts.presentation.value)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun processKilledWhileLiveFinishesFailedRestoresPlusSilently() {
        val release = "5e1f0000-0000-4000-8000-000000001201"
        val queueBody = AtomicReference(queueReply(buildJsonArray { add(albumItem(6, release, "Indigo Orchard", "Indigo Vane", working())) }))
        val toasts = CopyOnWriteArrayList<String>()
        val graph = app.graph
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            graph.toasts.shown.collect { toasts += it }
        }
        try {
            standIn.signIn(app)
            standIn.answer = { request ->
                if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
                else when (ask(request)) {
                    "queue" -> queueBody.get()
                    else -> standIn.feature("requests_ready")
                }
            }
            graph.resumed.value = true
            val account = until { graph.accounts.state.value }
            val endpoint = until { graph.requestsRouter.liveEndpoint.value }
            val pages = checkNotNull(account.requestsPages)
            val changes = AskedChanges.of(account)
            val search = registerSearch(changes, endpoint.identity, release, "Indigo Orchard", "Indigo Vane")

            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            // Server moves job 6 to failed -> "+" returns truthfully, Requests shows the failure, no phone toast.
            queueBody.set(queueReply(buildJsonArray { add(albumItem(6, release, "Indigo Orchard", "Indigo Vane", failed("lidarr_refused"))) }))
            pages.queue.refresh()

            until { Unit.takeIf { pages.queue.state.value.inProgress.isEmpty() && pages.queue.state.value.failed.any { it.job == 6L } } }
            runBlocking { kotlinx.coroutines.delay(150) }
            assertFalse("failed album must not be marked Requested", search.state.value.found!!.albums.single().requested)
            assertFalse(release in pages.queue.state.value.liveAlbums(endpoint.identity))
            assertTrue("non-own failed album must not show a toast: $toasts", toasts.isEmpty())
            assertEquals(null, graph.toasts.presentation.value)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun otherDeviceRequestsSameAlbumWhileSearchOpenMarksRequestedSilently() {
        val release = "5e1f0000-0000-4000-8000-000000001001"
        val queueBody = AtomicReference(queueReply(buildJsonArray {}))
        val toasts = CopyOnWriteArrayList<String>()
        val graph = app.graph
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            graph.toasts.shown.collect { toasts += it }
        }
        try {
            standIn.signIn(app)
            standIn.answer = { request ->
                if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
                else when (ask(request)) {
                    "queue" -> queueBody.get()
                    else -> standIn.feature("requests_ready")
                }
            }
            graph.resumed.value = true
            val account = until { graph.accounts.state.value }
            val endpoint = until { graph.requestsRouter.liveEndpoint.value }
            val pages = checkNotNull(account.requestsPages)
            val changes = AskedChanges.of(account)
            val search = registerSearch(changes, endpoint.identity, release, "Amber Orchard", "Amber Vane")

            // Initially idle with empty queue; another device starts requesting Amber Orchard while away.
            until { Unit.takeIf { pages.queue.state.value.scope != null } }
            graph.resumed.value = false
            until { Unit.takeIf { graph.requestsRouter.liveEndpoint.value == null } }
            runBlocking { kotlinx.coroutines.delay(50) }
            queueBody.set(queueReply(buildJsonArray { add(albumItem(4, release, "Amber Orchard", "Amber Vane", working())) }))
            graph.resumed.value = true

            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            // Other device's job finishes on the server -> Search switches from "Asking…" to "Requested" with no toast.
            queueBody.set(queueReply(buildJsonArray {}))
            pages.queue.refresh()

            until { Unit.takeIf { search.state.value.found!!.albums.single().requested } }
            assertTrue(changes.outsideKept?.second?.found?.albums?.single()?.requested == true)
            runBlocking { kotlinx.coroutines.delay(150) }
            assertTrue("other device request must not toast on phone: $toasts", toasts.isEmpty())
            assertEquals(null, graph.toasts.presentation.value)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun otherDeviceRequestsAlbumWithSearchClosedSaysNothingAnywhere() {
        val releaseOk = "5e1f0000-0000-4000-8000-000000001501"
        val releaseFail = "5e1f0000-0000-4000-8000-000000001601"
        val queueBody = AtomicReference(queueReply(buildJsonArray {
            add(albumItem(14, releaseOk, "Bronze Orchard", "Bronze Vane", working()))
            add(albumItem(15, releaseFail, "Cedar Orchard", "Cedar Vane", working()))
        }))
        val toasts = CopyOnWriteArrayList<String>()
        val graph = app.graph
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            graph.toasts.shown.collect { toasts += it }
        }
        try {
            standIn.signIn(app)
            standIn.answer = { request ->
                if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
                else when (ask(request)) {
                    "queue" -> queueBody.get()
                    else -> standIn.feature("requests_ready")
                }
            }
            graph.resumed.value = true
            val account = until { graph.accounts.state.value }
            val endpoint = until { graph.requestsRouter.liveEndpoint.value }
            val pages = checkNotNull(account.requestsPages)
            val changes = AskedChanges.of(account)
            val askedBefore = changes.asked.value

            // Search is closed (no active OutsideSearch and no outsideKept).
            assertEquals(null, changes.outsideKept)
            until { Unit.takeIf { releaseOk in pages.queue.state.value.liveAlbums(endpoint.identity) && releaseFail in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            // One finishes accepted, one finishes failed on the PC -> nothing said anywhere on the phone.
            queueBody.set(queueReply(buildJsonArray {
                add(albumItem(15, releaseFail, "Cedar Orchard", "Cedar Vane", failed("lidarr_refused")))
            }))
            pages.queue.refresh()

            until { Unit.takeIf { pages.queue.state.value.inProgress.isEmpty() && pages.queue.state.value.failed.any { it.job == 15L } } }
            until { Unit.takeIf { changes.asked.value > askedBefore } }
            runBlocking { kotlinx.coroutines.delay(150) }
            assertTrue("nothing must be said on the phone for another device's requests: $toasts", toasts.isEmpty())
            assertEquals(null, graph.toasts.presentation.value)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun liveAlbumSurvivesServerOutageThenFinishesOnRecoverySilently() {
        val release = "5e1f0000-0000-4000-8000-000000001401"
        val queueResponse = AtomicReference<MockResponse>(
            queueReply(buildJsonArray { add(albumItem(5, release, "Olive Orchard", "Olive Vane", working())) }),
        )
        val toasts = CopyOnWriteArrayList<String>()
        val graph = app.graph
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            graph.toasts.shown.collect { toasts += it }
        }
        try {
            standIn.signIn(app)
            standIn.answer = { request ->
                if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
                else when (ask(request)) {
                    "queue" -> queueResponse.get()
                    else -> standIn.feature("requests_ready")
                }
            }
            graph.resumed.value = true
            val account = until { graph.accounts.state.value }
            val endpoint = until { graph.requestsRouter.liveEndpoint.value }
            val pages = checkNotNull(account.requestsPages)
            val changes = AskedChanges.of(account)
            val search = registerSearch(changes, endpoint.identity, release, "Olive Orchard", "Olive Vane")

            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            // Server becomes temporarily unreachable while the job is live.
            queueResponse.set(replyWith(buildJsonObject { put("answer", "refused"); put("reason", "lidarr_unavailable") }))
            pages.queue.refresh()
            until { Unit.takeIf { pages.queue.state.value.error != null } }
            assertTrue("live row kept across transient outage", release in pages.queue.state.value.liveAlbums(endpoint.identity))

            // Server recovers after the album finished -> marked Requested silently.
            queueResponse.set(queueReply(buildJsonArray {}))
            pages.queue.refresh()

            until { Unit.takeIf { search.state.value.found!!.albums.single().requested } }
            runBlocking { kotlinx.coroutines.delay(150) }
            assertTrue("no toast for non-own album finishing across outage: $toasts", toasts.isEmpty())
            assertEquals(null, graph.toasts.presentation.value)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun lockAndAnotherAppCollectAcceptedRefusedAndPrunedWithoutBackgroundPollsOrDoubleToast() {
        val release = "5e1f0000-0000-4000-8000-000000000101"
        val afterCalls = AtomicInteger(0)
        val afterReply = AtomicReference<() -> MockResponse>({
            replyWith(buildJsonObject {
                put("answer", "done")
                put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
            })
        })
        val queueBody = AtomicReference(queueReply(buildJsonArray {}))
        val toasts = CopyOnWriteArrayList<String>()
        val graph = app.graph
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            graph.toasts.shown.collect { toasts += it }
        }
        try {
            standIn.signIn(app)
            standIn.answer = { request ->
                if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
                else when (ask(request)) {
                    "find_any" -> standIn.feature("album_offer")
                    "begin" -> {
                        // Lock/leave immediately as Begin's receipt returns.
                        graph.resumed.value = false
                        standIn.feature("batch_begun")
                    }
                    "after" -> {
                        afterCalls.incrementAndGet()
                        afterReply.get().invoke()
                    }
                    "queue" -> queueBody.get()
                    else -> standIn.feature("requests_ready")
                }
            }
            graph.resumed.value = true
            val account = until { graph.accounts.state.value }
            val endpoint = until { graph.requestsRouter.liveEndpoint.value }
            val pages = checkNotNull(account.requestsPages)
            val underWay = UnderWay.of(account)
            val conn = endpoint.identity

            // 1) Accepted while locked (with one temporary unreachable reply on return); also verifies
            //    RequestsQueue does not double-toast when this phone's own request already handled job 9.
            queueBody.set(queueReply(buildJsonArray { add(albumItem(9, release, "Orchard", "Finch", working())) }))
            val firstAfter = AtomicInteger(0)
            afterReply.set {
                if (firstAfter.getAndIncrement() == 0) replyWith(buildJsonObject { put("answer", "refused"); put("reason", "lidarr_unavailable") })
                else replyWith(buildJsonObject {
                    put("answer", "done")
                    put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                })
            }
            val key = UnderWay.album(release, conn)
            assertTrue(underWay.begin(key))
            underWay.showAlbum(key, SendingAlbum(release, "Orchard", "Finch", conn))
            val accepted = runBlocking {
                val call = async(Dispatchers.Default) { pages.request(release, "Orchard", conn) }
                until { Unit.takeIf { !graph.resumed.value && graph.requestsRouter.liveEndpoint.value == null } }
                kotlinx.coroutines.delay(250)
                assertEquals("zero After polls while locked", 0, afterCalls.get())
                graph.resumed.value = true
                // Let RequestsQueue observe job 9 while UnderWay still owns it, then let followAlbum finish.
                withTimeout(30_000) { call.await() }
            }
            underWay.end(key)
            assertTrue("accepted on unlock: $accepted", accepted.done)
            assertEquals(Words.askedFor("Orchard"), accepted.words)
            // Server queue now drops job 9: must not emit a second toast for this phone's own request.
            queueBody.set(queueReply(buildJsonArray {}))
            pages.queue.refresh()
            until { Unit.takeIf { pages.queue.state.value.inProgress.isEmpty() } }
            runBlocking { kotlinx.coroutines.delay(150) }
            assertEquals("no duplicate queue toast for own request", 0, toasts.count { it == Words.askedFor("Orchard") })

            // 2) Refused while behind another app.
            afterCalls.set(0)
            afterReply.set { replyWith(buildJsonObject { put("answer", "failed"); put("reason", "lidarr_refused") }) }
            val refused = runBlocking {
                val call = async(Dispatchers.Default) { pages.request(release, "Orchard", conn) }
                until { Unit.takeIf { !graph.resumed.value && graph.requestsRouter.liveEndpoint.value == null } }
                kotlinx.coroutines.delay(200)
                assertEquals("zero After polls while behind another app", 0, afterCalls.get())
                graph.resumed.value = true
                withTimeout(30_000) { call.await() }
            }
            assertFalse(refused.done)
            assertEquals("The request could not be completed. Try again in a moment.", refused.words)

            // 3) Job pruned from server memory after a very long lock -> returns stale=true so Search refreshes.
            afterCalls.set(0)
            afterReply.set { replyWith(buildJsonObject { put("answer", "refused"); put("reason", "job_not_found") }) }
            val pruned = runBlocking {
                val call = async(Dispatchers.Default) { pages.request(release, "Orchard", conn) }
                until { Unit.takeIf { !graph.resumed.value && graph.requestsRouter.liveEndpoint.value == null } }
                kotlinx.coroutines.delay(200)
                assertEquals("zero After polls while locked before JobNotFound", 0, afterCalls.get())
                graph.resumed.value = true
                withTimeout(30_000) { call.await() }
            }
            assertFalse(pruned.done)
            assertTrue("missing job must mark pages stale so asked_history refreshes", pruned.stale)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun lockBeforeBeginLeavesWaitsForReturnAndSaysOutcomeInsteadOfSilentDrop() {
        val release = "5e1f0000-0000-4000-8000-000000000101"
        val findEntered = CountDownLatch(1)
        val beginCount = AtomicInteger(0)
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> {
                    // Phone locks before Begin is ever sent -> Core.request ends with Outcome.Stopped.
                    graph.resumed.value = false
                    findEntered.countDown()
                    standIn.feature("album_offer")
                }
                "begin" -> {
                    beginCount.incrementAndGet()
                    standIn.feature("batch_begun")
                }
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)

        val outcome = runBlocking {
            val call = async(Dispatchers.Default) {
                try {
                    pages.request(release, "Orchard", endpoint.identity)
                } catch (e: CancellationException) {
                    null
                }
            }
            assertTrue(findEntered.await(15, TimeUnit.SECONDS))
            until { Unit.takeIf { graph.requestsRouter.liveEndpoint.value == null } }
            kotlinx.coroutines.delay(300)
            assertTrue("request call must still be pending before unlock", call.isActive)
            assertEquals("Begin must not be sent while locked", 0, beginCount.get())
            graph.resumed.value = true
            withTimeout(30_000) { call.await() }
        }
        assertTrue("must wait for return and say how it went instead of silently cancelling", outcome != null)
        assertFalse(outcome!!.done)
        assertEquals("That request was interrupted. Ask again.", outcome.words)
    }

    @Test
    fun lockBeforeBeginLeavesFollowsExistingLiveQueueJobWithoutFalseInterruptedWords() {
        val release = "5e1f0000-0000-4000-8000-000000000101"
        val findEntered = CountDownLatch(1)
        val queueBody = AtomicReference(queueReply(buildJsonArray { add(albumItem(19, release, "Orchard", "Finch", working())) }))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> {
                    graph.resumed.value = false
                    findEntered.countDown()
                    standIn.feature("album_offer")
                }
                "after" -> replyWith(buildJsonObject {
                    put("answer", "done")
                    put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                })
                "queue" -> queueBody.get()
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }

        val outcome = runBlocking {
            val call = async(Dispatchers.Default) { pages.request(release, "Orchard", endpoint.identity) }
            assertTrue(findEntered.await(15, TimeUnit.SECONDS))
            until { Unit.takeIf { graph.requestsRouter.liveEndpoint.value == null } }
            kotlinx.coroutines.delay(250)
            assertTrue("request call must stay pending before unlock", call.isActive)
            graph.resumed.value = true
            withTimeout(30_000) { call.await() }
        }
        assertTrue("must follow live queue job instead of saying interrupted: $outcome", outcome.done)
        assertEquals(Words.askedFor("Orchard"), outcome.words)
    }

    @Test
    fun vanishedJobReplacedByNewerFailureForSameReleaseKeepsPlusAndDoesNotMarkRequested() {
        val release = "5e1f0000-0000-4000-8000-000000001701"
        val queueBody = AtomicReference(queueReply(buildJsonArray {
            add(albumItem(21, release, "Hazel Orchard", "Hazel Vane", working()))
        }))
        val toasts = CopyOnWriteArrayList<String>()
        val graph = app.graph
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            graph.toasts.shown.collect { toasts += it }
        }
        try {
            standIn.signIn(app)
            standIn.answer = { request ->
                if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
                else when (ask(request)) {
                    "queue" -> queueBody.get()
                    else -> standIn.feature("requests_ready")
                }
            }
            graph.resumed.value = true
            val account = until { graph.accounts.state.value }
            val endpoint = until { graph.requestsRouter.liveEndpoint.value }
            val pages = checkNotNull(account.requestsPages)
            val changes = AskedChanges.of(account)
            val search = registerSearch(changes, endpoint.identity, release, "Hazel Orchard", "Hazel Vane")
            val askedBefore = changes.asked.value

            // Job A (21) is live and seen by the phone.
            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            // Phone locks; A fails, PC retries as B (22) for the same release, and B also fails.
            // Server lists only the newer failure B (22) and drops A (21).
            graph.resumed.value = false
            until { Unit.takeIf { graph.requestsRouter.liveEndpoint.value == null } }
            runBlocking { kotlinx.coroutines.delay(50) }
            queueBody.set(queueReply(buildJsonArray {
                add(albumItem(22, release, "Hazel Orchard", "Hazel Vane", failed("lidarr_refused")))
            }))
            graph.resumed.value = true

            until { Unit.takeIf { pages.queue.state.value.inProgress.isEmpty() && pages.queue.state.value.failed.any { it.job == 22L } } }
            runBlocking { kotlinx.coroutines.delay(150) }
            assertFalse("must not mark Requested when newer job B failed for same release", search.state.value.found!!.albums.single().requested)
            assertFalse("kept search must keep plus", changes.outsideKept?.second?.found?.albums?.single()?.requested == true)
            assertEquals("no external Requested refresh should fire", askedBefore, changes.asked.value)
            assertFalse(release in pages.queue.state.value.liveAlbums(endpoint.identity))
            assertTrue("no toast for non-own failure: $toasts", toasts.isEmpty())
            assertEquals(null, graph.toasts.presentation.value)
        } finally {
            job.cancel()
        }
    }

    /** Standalone real Nexus + RequestsRouter + RequestsPages harness exposing `afterHttpPreparedForTests` and `offlineNow`. */
    private fun withPreHeaderHarness(
        onPrepared: (String) -> Unit = {},
        block: (
            nexus: Nexus,
            front: kotlinx.coroutines.flow.MutableStateFlow<Boolean>,
            offline: java.util.concurrent.atomic.AtomicBoolean,
            router: org.medianexus.music.requests.RequestsRouter,
            pages: org.medianexus.music.requests.RequestsPages,
            endpoint: FeatureEndpoint,
            scope: AppScope,
        ) -> Unit,
    ) {
        val dir = java.nio.file.Files.createTempDirectory("n2-preheader").toFile()
        val offline = java.util.concurrent.atomic.AtomicBoolean(false)
        val front = kotlinx.coroutines.flow.MutableStateFlow(true)
        val box = object : org.medianexus.music.store.SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray) = sealed
        }
        val nexus = Nexus(
            kept = NexusKept(java.io.File(dir, "signin"), java.io.File(dir, "device"), box),
            side = object : Nexus.Side {
                override fun handLogin(music: KeptMusic, account: KeptAccount?, generation: String) {}
                override fun notKept() {}
                override fun refused(count: String, generation: String) {}
                override fun musicForgotten(account: KeptAccount?, leaveOffline: Boolean) {}
                override fun inside(host: String): Boolean? = null
                override val permission: Boolean? = null
            },
            userAgent = "nexus-test",
            appVersion = "0.9.0",
            deviceName = "Test phone",
            offlineNow = { offline.get() },
            afterHttpPreparedForTests = onPrepared,
        )
        val testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val router = org.medianexus.music.requests.RequestsRouter(front, interactive = { true })
        var pages: org.medianexus.music.requests.RequestsPages? = null
        try {
            standIn.backendThere = true
            nexus.start()
            nexus.press(buildJsonObject {
                put("sign_in", buildJsonObject {
                    put("address", standIn.address)
                    put("email", "tester@example.org")
                    put("password", "a password long enough")
                })
            })
            val session = until { nexus.appSession.value?.takeIf { it.verified } }
            testScope.launch { router.follow(nexus) }
            val endpoint = until { router.liveEndpoint.value }
            pages = org.medianexus.music.requests.RequestsPages(
                router = router,
                person = checkNotNull(session.scope.person),
                home = null,
                scope = testScope,
                dir = java.io.File(dir, "requests").apply { mkdirs() },
                library = kotlinx.coroutines.flow.MutableStateFlow(org.medianexus.music.core.LibraryLists(emptyList(), emptyList(), emptyList())),
                played = { emptyList() },
                similar = { emptyList() },
            )
            block(nexus, front, offline, router, pages, endpoint, session.scope)
        } finally {
            pages?.close()
            testScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            nexus.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun beginDroppedBeforeHeadersOnLockSaysInterruptedAndPlusWorks() {
        val release = "5e1f0000-0000-4000-8000-000000000101"
        val armPark = java.util.concurrent.atomic.AtomicBoolean(false)
        val beginParked = CountDownLatch(1)
        val releaseBegin = CountDownLatch(1)
        val beginCount = AtomicInteger(0)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> {
                    armPark.set(true)
                    standIn.feature("album_offer")
                }
                "begin" -> {
                    beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 31) })
                }
                "after" -> replyWith(buildJsonObject {
                    put("answer", "done")
                    put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                })
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        withPreHeaderHarness(
            onPrepared = { path ->
                if (path == "/nexus/api/requests" && armPark.compareAndSet(true, false)) {
                    beginParked.countDown()
                    check(releaseBegin.await(15, TimeUnit.SECONDS)) { "test did not release Begin" }
                }
            },
        ) { nexus, front, _, router, pages, endpoint, scope ->
            val outcome = runBlocking {
                val call = async(Dispatchers.Default) { pages.request(release, "Orchard", endpoint.identity) }
                assertTrue("Begin did not park before headers", beginParked.await(15, TimeUnit.SECONDS))
                front.value = false
                until { Unit.takeIf { router.liveEndpoint.value == null } }
                assertTrue("server line must still be online on plain lock", nexus.featureOnline(scope))
                assertFalse("endpoint must be inactive while locked", endpoint.active())
                releaseBegin.countDown()
                kotlinx.coroutines.delay(250)
                assertTrue("request call must wait for unlock instead of finishing while locked", call.isActive)
                assertEquals("zero Begin bytes must reach server", 0, beginCount.get())
                front.value = true
                withTimeout(30_000) { call.await() }
            }
            assertFalse(outcome.done)
            assertEquals("That request was interrupted. Ask again.", outcome.words)
            assertEquals("still zero Begin calls before retry", 0, beginCount.get())

            // Pressing the plus again while unlocked must succeed.
            val retry = runBlocking { withTimeout(30_000) { pages.request(release, "Orchard", endpoint.identity) } }
            assertTrue("retrying the plus after interrupted must succeed: $retry", retry.done)
            assertEquals(Words.askedFor("Orchard"), retry.words)
            assertEquals(1, beginCount.get())
        }
    }

    @Test
    fun trueUnreachableInFrontSaysCouldNotReachNexusServer() {
        val release = "5e1f0000-0000-4000-8000-000000000101"
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> standIn.feature("album_offer")
                "begin" -> MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        withPreHeaderHarness { nexus, _, _, _, pages, endpoint, scope ->
            assertTrue(nexus.featureOnline(scope))
            assertTrue(endpoint.active())
            val outcome = runBlocking { withTimeout(30_000) { pages.request(release, "Orchard", endpoint.identity) } }
            assertFalse(outcome.done)
            assertEquals("Couldn't reach the Nexus server.", outcome.words)
        }
    }

    @Test
    fun serverLineGoneAndAppNotInFrontSaysCouldNotReachNotInterrupted() {
        val release = "5e1f0000-0000-4000-8000-000000000101"
        val armPark = java.util.concurrent.atomic.AtomicBoolean(false)
        val beginParked = CountDownLatch(1)
        val releaseBegin = CountDownLatch(1)
        val beginCount = AtomicInteger(0)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> {
                    armPark.set(true)
                    standIn.feature("album_offer")
                }
                "begin" -> {
                    beginCount.incrementAndGet()
                    standIn.feature("batch_begun")
                }
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        withPreHeaderHarness(
            onPrepared = { path ->
                if (path == "/nexus/api/requests" && armPark.compareAndSet(true, false)) {
                    beginParked.countDown()
                    check(releaseBegin.await(15, TimeUnit.SECONDS)) { "test did not release Begin" }
                }
            },
        ) { nexus, front, offline, router, pages, endpoint, scope ->
            val outcome = runBlocking {
                val call = async(Dispatchers.Default) { pages.request(release, "Orchard", endpoint.identity) }
                assertTrue("Begin did not park before headers", beginParked.await(15, TimeUnit.SECONDS))
                offline.set(true)
                front.value = false
                until { Unit.takeIf { router.liveEndpoint.value == null } }
                assertFalse("server line must be offline", nexus.featureOnline(scope))
                assertFalse("endpoint must be inactive", endpoint.active())
                releaseBegin.countDown()
                kotlinx.coroutines.delay(250)
                assertTrue("request call must stay pending until return", call.isActive)
                assertEquals("zero Begin bytes must reach server", 0, beginCount.get())
                offline.set(false)
                front.value = true
                withTimeout(30_000) { call.await() }
            }
            assertFalse(outcome.done)
            assertEquals("Couldn't reach the Nexus server.", outcome.words)
        }
    }

    @Test
    fun songRowTickWithNoCachedAlbumOfferSaysAlreadyAndNeverSendsSecondBegin() {
        val release = "5e1f0000-0000-4000-8000-000000002101"
        val beginCount = AtomicInteger(0)
        val queueBody = AtomicReference(queueReply(buildJsonArray {
            add(albumItem(41, release, "Briar Orchard", "Briar Vane", working()))
        }))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "begin" -> {
                    beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 42) })
                }
                "queue" -> queueBody.get()
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        val changes = AskedChanges.of(account)

        // Search returns ONLY a song offer (no cached album offer in core's place).
        val song = org.medianexus.music.core.SongOffer(
            title = "Briar Song", artist = "Briar Vane", album = release, albumTitle = "Briar Orchard", year = "2024",
        )
        val songOnlyOutside = Outside(songs = listOf(song to false), marksReady = true)
        val search = OutsideSearch(find = { _, _ -> Found.Got(songOnlyOutside, endpoint.identity) })
        val searchScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val confirmOpened = AtomicInteger(0)
        try {
            changes.addSearch(search)
            searchScope.launch { search.run() }
            search.type("briar song")
            until { Unit.takeIf { search.state.value.whole } }

            // Wait for other device's job 41 to be seen live, then finish accepted.
            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until { Unit.takeIf { search.state.value.found?.songs?.single()?.second == true } }

            // Press the tick through Asker (the exact path OfferRow.onAsk uses).
            val asker = org.medianexus.music.ui.requests.Asker(
                page = searchScope,
                account = searchScope,
                ops = org.medianexus.music.ui.requests.askOps(pages),
                show = object : org.medianexus.music.ui.requests.AskShow {
                    override fun asking(words: String) = ({})
                    override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                    override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) {
                        confirmOpened.incrementAndGet()
                        onYes()
                    }
                    override fun changed() = changes.changed()
                    override fun requested(album: String, connection: Long) = changes.requested(album, connection)
                },
                underWay = UnderWay.of(account),
                queue = pages.queue.state,
            )
            asker.album(song.album, song.albumTitle, song.artist, song.title, song.kind, under = endpoint.identity)
            until { said.firstOrNull() ?: Unit.takeIf { confirmOpened.get() > 0 } }
            assertEquals("tick on song with no cached album offer must not open a confirmation", 0, confirmOpened.get())
            assertEquals("must not send a second Begin", 0, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
        } finally {
            changes.removeSearch(search)
            searchScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun openConfirmationWhenOtherDeviceFinishesSaysAlreadyAndSendsNoSecondBegin() {
        val release = "5e1f0000-0000-4000-8000-000000002201"
        val beginCount = AtomicInteger(0)
        val queueBody = AtomicReference(standIn.feature("requests_queue_empty"))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "begin" -> {
                    beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 52) })
                }
                "queue" -> queueBody.get()
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        val changes = AskedChanges.of(account)
        val searchScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val openConfirm = AtomicReference<(() -> Unit)?>(null)
        try {
            val asker = org.medianexus.music.ui.requests.Asker(
                page = searchScope,
                account = searchScope,
                ops = org.medianexus.music.ui.requests.askOps(pages),
                show = object : org.medianexus.music.ui.requests.AskShow {
                    override fun asking(words: String) = ({})
                    override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                    override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) {
                        openConfirm.set(onYes)
                    }
                    override fun changed() = changes.changed()
                    override fun requested(album: String, connection: Long) = changes.requested(album, connection)
                },
                underWay = UnderWay.of(account),
                queue = pages.queue.state,
            )
            // Person taps + and leaves the confirmation sheet open.
            asker.album(release, "Clover Orchard", "Clover Vane", under = endpoint.identity)
            val confirm = until { openConfirm.get() }

            // Meanwhile another device requests the album and its job finishes accepted.
            queueBody.set(queueReply(buildJsonArray {
                add(albumItem(51, release, "Clover Orchard", "Clover Vane", working()))
            }))
            pages.queue.refresh()
            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until { Unit.takeIf { release !in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            // Person taps Request on the still-open confirmation sheet.
            confirm()
            until { said.firstOrNull() ?: Unit.takeIf { beginCount.get() > 0 } }
            assertEquals("open confirmation after other device acceptance must not send Begin", 0, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
        } finally {
            searchScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun pressPathThroughAskerAndRealSearchSpeaksOnceOnOwnRequestAndStaysSilentOnOtherDevice() {
        val ownRelease = "5e1f0000-0000-4000-8000-000000000101"
        val pcRelease = "5e1f0000-0000-4000-8000-000000002301"
        val afterCalls = AtomicInteger(0)
        val ownDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val queueBody = AtomicReference(standIn.feature("requests_queue_empty"))
        val toasts = CopyOnWriteArrayList<String>()
        val graph = app.graph
        val toastJob = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            graph.toasts.shown.collect { toasts += it }
        }
        val searchScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        try {
            standIn.signIn(app)
            standIn.answer = { request ->
                if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
                else when (ask(request)) {
                    "find_any" -> standIn.feature("album_offer")
                    "begin" -> {
                        queueBody.set(queueReply(buildJsonArray {
                            add(albumItem(61, ownRelease, "Orchard", "Finch", working()))
                        }))
                        replyWith(buildJsonObject { put("answer", "begun"); put("job", 61) })
                    }
                    "after" -> {
                        afterCalls.incrementAndGet()
                        if (!ownDone.get()) replyWith(buildJsonObject { put("answer", "working") })
                        else replyWith(buildJsonObject {
                            put("answer", "done")
                            put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                        })
                    }
                    "queue" -> queueBody.get()
                    else -> standIn.feature("requests_ready")
                }
            }
            graph.resumed.value = true
            val account = until { graph.accounts.state.value }
            val endpoint = until { graph.requestsRouter.liveEndpoint.value }
            val pages = checkNotNull(account.requestsPages)
            val changes = AskedChanges.of(account)

            // Real OutsideSearch.run() (not a pre-seeded finished state).
            val searchOutside = Outside(
                albums = listOf(
                    Offer(album = ownRelease, artistId = "ar-1", title = "Orchard", artist = "Finch", year = "2024", requested = false),
                    Offer(album = pcRelease, artistId = "ar-2", title = "Linden Orchard", artist = "Linden Vane", year = "2024", requested = false),
                ),
                marksReady = true,
            )
            val snap = changes.snapshotKept(endpoint.identity)
            val search = OutsideSearch(find = { _, _ -> Found.Got(searchOutside, endpoint.identity) }, kept = snap.state)
            changes.addSearch(search, endpoint.identity, snap.revision)
            searchScope.launch { search.run() }
            search.type("orchard")
            until { Unit.takeIf { search.state.value.whole } }

            // 1. PC requests pcRelease while Search is open -> marked silently, zero toasts.
            queueBody.set(queueReply(buildJsonArray {
                add(albumItem(60, pcRelease, "Linden Orchard", "Linden Vane", working()))
            }))
            pages.queue.refresh()
            until { pcRelease.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until { Unit.takeIf { search.state.value.found?.albums?.first { it.album == pcRelease }?.requested == true } }
            assertTrue("other-device acceptance must emit zero toasts: $toasts", toasts.isEmpty())

            // 2. Person presses + on ownRelease through Asker -> confirms -> locks while job 61 is live -> unlocks -> finishes.
            val asker = org.medianexus.music.ui.requests.Asker(
                page = searchScope,
                account = searchScope,
                ops = org.medianexus.music.ui.requests.askOps(pages),
                show = object : org.medianexus.music.ui.requests.AskShow {
                    override fun asking(words: String) = graph.toasts.whileAsking(words)
                    override fun say(words: String, wayIn: Boolean) { graph.toasts.show(words) }
                    override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) {
                        onYes()
                    }
                    override fun changed() = changes.changed()
                    override fun requested(album: String, connection: Long) = changes.requested(album, connection)
                },
                underWay = UnderWay.of(account),
                queue = pages.queue.state,
            )
            asker.album(ownRelease, "Orchard", "Finch", under = endpoint.identity)
            // Verify the queue actually saw job 61 live before locking.
            pages.queue.refresh()
            until { ownRelease.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            graph.resumed.value = false
            until { Unit.takeIf { graph.requestsRouter.liveEndpoint.value == null } }
            ownDone.set(true)
            queueBody.set(standIn.feature("requests_queue_empty"))
            graph.resumed.value = true

            val expectedToast = Words.askedFor("Orchard")
            until { Unit.takeIf { search.state.value.found?.albums?.first { it.album == ownRelease }?.requested == true && expectedToast in toasts } }
            runBlocking { kotlinx.coroutines.delay(200) }
            assertEquals("Asker must speak the own-request success toast exactly once: $toasts", 1, toasts.count { it == expectedToast })
        } finally {
            toastJob.cancel()
            searchScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun closedRequestsPagesSuppressesCallbacksAndNonAlbumJobsNeverMarkAlbums() {
        val release = "5e1f0000-0000-4000-8000-000000002401"
        val queueBody = AtomicReference(queueReply(buildJsonArray {
            add(buildJsonObject {
                put("job", 70)
                put("kind", "batch")
                put("release", JsonNull)
                put("artist_id", JsonNull)
                put("title", "Batch of 2")
                put("artist", "")
                put("cover", "")
                put("state", buildJsonObject {
                    put("state", "batch_working")
                    put("added", 0)
                    put("total", 2)
                })
            })
        }))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "queue" -> queueBody.get()
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        val changes = AskedChanges.of(account)
        val askedBefore = changes.asked.value

        // Batch job 70 appears live, then vanishes: must never mark album offers or bump asked.
        until { Unit.takeIf { pages.queue.state.value.inProgress.any { it.job == 70L } } }
        queueBody.set(standIn.feature("requests_queue_empty"))
        pages.queue.refresh()
        until { Unit.takeIf { pages.queue.state.value.inProgress.isEmpty() } }
        runBlocking { kotlinx.coroutines.delay(150) }
        assertEquals("non-album batch completion must not fire album-requested callback", askedBefore, changes.asked.value)
        assertEquals(null, pages.alreadyRequested(release, endpoint.identity))

        // Close pages (as during sign-out) and ensure alreadyRequested clears and late queue completion is ignored.
        pages.close()
        assertEquals(null, pages.alreadyRequested(release, endpoint.identity))
    }
}
