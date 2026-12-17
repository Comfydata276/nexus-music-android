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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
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
        val externalRelease = "5e1f0000-0000-4000-8000-000000002101"
        val historyOnlyRelease = "5e1f0000-0000-4000-8000-000000002102"
        val artistId = "5e1f0000-0000-4000-8000-000000000021"
        val beginCount = AtomicInteger(0)
        val queueBody = AtomicReference(queueReply(buildJsonArray {
            add(albumItem(41, externalRelease, "Briar Orchard", "Briar Vane", working()))
        }))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray {
                        add(albumViewJson(externalRelease, artistId, "Briar Orchard", "Briar Vane", requested = false))
                        add(albumViewJson(historyOnlyRelease, artistId, "Thorn Orchard", "Briar Vane", requested = false))
                    })
                    put("next", JsonNull)
                })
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

        // Search returns ONLY song offers (no cached album offers in core's place).
        val externalSong = org.medianexus.music.core.SongOffer(
            title = "Briar Song", artist = "Briar Vane", album = externalRelease, albumTitle = "Briar Orchard", year = "2024",
        )
        val historySong = org.medianexus.music.core.SongOffer(
            title = "Thorn Song", artist = "Briar Vane", album = historyOnlyRelease, albumTitle = "Thorn Orchard", year = "2024",
        )
        val songOnlyOutside = Outside(songs = listOf(externalSong to false, historySong to true), marksReady = true)
        val search = OutsideSearch(find = { _, _ -> Found.Got(songOnlyOutside, endpoint.identity) })
        val searchScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val confirmOpened = AtomicInteger(0)
        try {
            changes.addSearch(search, endpoint.identity)
            searchScope.launch { search.run() }
            search.type("briar song")
            until { Unit.takeIf { search.state.value.whole } }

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

            // Part A: historySong has requested = true from initial search with NO cached album offer AND NOT in acceptedAlbums.
            // Without passing already = true from OfferRow, acceptedAlbums alone cannot guard this press.
            assertEquals(null, pages.alreadyRequested(historyOnlyRelease, endpoint.identity))
            asker.album(historySong.album, historySong.albumTitle, historySong.artist, historySong.title, historySong.kind, under = endpoint.identity, already = true)
            until { said.firstOrNull() ?: Unit.takeIf { confirmOpened.get() > 0 } }
            assertEquals("tick on history-marked song with no cached album offer must not open confirm", 0, confirmOpened.get())
            assertEquals("must not send Begin", 0, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
            said.clear()

            // Part B: externalSong gets its tick when another device's job 41 finishes accepted.
            until { externalRelease.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until {
                Unit.takeIf {
                    search.state.value.found?.songs?.first { it.first.album == externalRelease }?.second == true &&
                        externalRelease !in pages.queue.state.value.liveAlbums(endpoint.identity)
                }
            }

            asker.album(externalSong.album, externalSong.albumTitle, externalSong.artist, externalSong.title, externalSong.kind, under = endpoint.identity, already = false)
            until { said.firstOrNull() ?: Unit.takeIf { confirmOpened.get() > 0 } }
            assertEquals("tick after external completion with no cached album offer must not open confirm", 0, confirmOpened.get())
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
        val artistId = "5e1f0000-0000-4000-8000-000000000022"
        val beginCount = AtomicInteger(0)
        val queueBody = AtomicReference(standIn.feature("requests_queue_empty"))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Clover Orchard", "Clover Vane", requested = false)) })
                    put("next", JsonNull)
                })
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
            val askedBefore = changes.asked.value
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            // Wait on the acceptance signal itself AND unlocked queue state (not just disappearance).
            until {
                Unit.takeIf {
                    changes.asked.value > askedBefore &&
                        pages.alreadyRequested(release, endpoint.identity) != null &&
                        release !in pages.queue.state.value.liveAlbums(endpoint.identity)
                }
            }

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
            until { Unit.takeIf { search.state.value.found?.albums?.first { it.album == ownRelease }?.requested == true && expectedToast in toasts && UnderWay.of(account).going.value.isEmpty() } }
            // Run a follow-up queue read and wait until RequestsQueue actually publishes its processed result.
            queueBody.set(queueReply(buildJsonArray {
                add(buildJsonObject {
                    put("job", 99)
                    put("kind", "batch")
                    put("release", JsonNull)
                    put("artist_id", JsonNull)
                    put("title", "Follow-up marker")
                    put("artist", "")
                    put("cover", "")
                    put("state", buildJsonObject {
                        put("state", "batch_working")
                        put("added", 0)
                        put("total", 2)
                    })
                })
            }))
            pages.queue.refresh()
            until { Unit.takeIf { pages.queue.state.value.inProgress.any { it.job == 99L } } }
            assertEquals("Asker must speak the own-request success toast exactly once: $toasts", 1, toasts.count { it == expectedToast })
        } finally {
            toastJob.cancel()
            searchScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun closedRequestsPagesSuppressesCallbacksAndNonAlbumJobsNeverMarkAlbums() {
        val release = "5e1f0000-0000-4000-8000-000000002401"
        val queueReads = AtomicInteger(0)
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
                "queue" -> {
                    queueReads.incrementAndGet()
                    queueBody.get()
                }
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
        val readsBeforeClear = queueReads.get()
        queueBody.set(standIn.feature("requests_queue_empty"))
        pages.queue.refresh()
        until { Unit.takeIf { queueReads.get() > readsBeforeClear && pages.queue.state.value.inProgress.isEmpty() } }
        assertEquals("non-album batch completion must not fire album-requested callback", askedBefore, changes.asked.value)
        assertEquals(null, pages.alreadyRequested(release, endpoint.identity))

        // Seed a live album job, close pages (as during sign-out), then let the queue reply finish:
        // the closed pages must ignore the late completion and never invoke onAlbumRequested.
        queueBody.set(queueReply(buildJsonArray { add(albumItem(71, release, "Pine Orchard", "Pine Vane", working())) }))
        pages.queue.refresh()
        until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }
        pages.close()
        val readsAfterClose = queueReads.get()
        queueBody.set(standIn.feature("requests_queue_empty"))
        pages.queue.refresh()
        until { Unit.takeIf { queueReads.get() > readsAfterClose && pages.queue.state.value.inProgress.isEmpty() } }
        assertEquals("closed pages must suppress late album-requested callback", askedBefore, changes.asked.value)
        assertEquals(null, pages.alreadyRequested(release, endpoint.identity))
    }

    private fun albumViewJson(release: String, artistId: String, title: String, artist: String, requested: Boolean): JsonObject =
        buildJsonObject {
            put("album", release)
            put("title", title)
            put("artist_id", artistId)
            put("artist", artist)
            put("year", "2024")
            put("cover", "")
            put("requested", requested)
            put("kind", "album")
            put("soundtrack", false)
        }

    @Test
    fun askOnPhoneThenRemoveOnOtherDeviceAndSearchAgainAllowsReAsk() {
        val release = "5e1f0000-0000-4000-8000-000000000101"
        val artistId = "5e1f0000-0000-4000-8000-000000000001"
        val requestedOnServer = java.util.concurrent.atomic.AtomicBoolean(false)
        val beginCount = AtomicInteger(0)
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_releases" -> replyWith(buildJsonObject {
                    put("answer", "found_releases")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Orchard", "Finch", requestedOnServer.get())) })
                    put("singles", buildJsonArray {})
                    put("next", JsonNull)
                })
                "find_artists" -> replyWith(buildJsonObject {
                    put("answer", "found_artists")
                    put("artists", buildJsonArray {})
                    put("next", JsonNull)
                })
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Orchard", "Finch", requestedOnServer.get())) })
                    put("next", JsonNull)
                })
                "asked_history" -> replyWith(buildJsonObject {
                    put("answer", "asked_history")
                    put("rows", if (requestedOnServer.get()) buildJsonArray {
                        add(buildJsonObject {
                            put("release", release)
                            put("artist_id", artistId)
                            put("title", "Orchard")
                            put("artist", "Finch")
                            put("cover", "")
                            put("asked_ms", 1_700_000_000_001L)
                        })
                    } else buildJsonArray {})
                    put("next", JsonNull)
                })
                "begin" -> {
                    val n = beginCount.incrementAndGet()
                    requestedOnServer.set(true)
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 80L + n) })
                }
                "after" -> replyWith(buildJsonObject {
                    put("answer", "done")
                    put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                })
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        val changes = AskedChanges.of(account)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val asker = org.medianexus.music.ui.requests.Asker(
            page = scope,
            account = scope,
            ops = org.medianexus.music.ui.requests.askOps(pages),
            show = object : org.medianexus.music.ui.requests.AskShow {
                override fun asking(words: String) = ({})
                override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) { onYes() }
                override fun changed() = changes.changed()
                override fun requested(album: String, connection: Long) = changes.requested(album, connection)
            },
            underWay = UnderWay.of(account),
            queue = pages.queue.state,
        )
        try {
            // 1. Ask on the phone -> accepted and recorded in acceptedAlbums.
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            until { Unit.takeIf { beginCount.get() == 1 && said.any { it.first == Words.askedFor("Orchard") } && UnderWay.of(account).going.value.isEmpty() } }

            // 2. Removed on the PC (or by admin) -> server now reports requested = false.
            requestedOnServer.set(false)
            said.clear()

            // 3. Fresh search on the phone sees + (requested = false).
            val fresh = runBlocking { withTimeout(30_000) { pages.search("orchard") } } as Found.Got
            assertFalse("fresh search must show +", fresh.value.albums.single().requested)

            // 4. Pressing + must ask again and succeed (NOT refuse with "already been asked for").
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            until { said.firstOrNull() }
            assertEquals("fresh unrequested search must allow a second Begin", 2, beginCount.get())
            assertEquals(Words.askedFor("Orchard"), said.single().first)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun artistPageOpenConfirmationWhenOtherDeviceFinishesWhileAwaySaysAlreadyAndSendsNoBegin() {
        val release = "5e1f0000-0000-4000-8000-000000000101"
        val artistId = "5e1f0000-0000-4000-8000-000000000001"
        val requestedOnServer = java.util.concurrent.atomic.AtomicBoolean(false)
        val beginCount = AtomicInteger(0)
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "known_artist" -> replyWith(buildJsonObject {
                    put("answer", "known_artist")
                    put("artist", buildJsonArray { add(JsonPrimitive(7)); add(JsonPrimitive("Finch")) })
                })
                "albums_of" -> replyWith(buildJsonObject {
                    put("answer", "albums_of")
                    put("albums", buildJsonArray {
                        add(buildJsonObject {
                            put("album", albumViewJson(release, artistId, "Orchard", "Finch", requestedOnServer.get()))
                            put("have", false)
                        })
                    })
                    put("next", JsonNull)
                })
                "releases_of" -> replyWith(buildJsonObject {
                    put("answer", "releases_of")
                    put("releases", buildJsonArray {
                        add(buildJsonObject {
                            put("album", albumViewJson(release, artistId, "Orchard", "Finch", requestedOnServer.get()))
                            put("have", false)
                        })
                    })
                    put("next", JsonNull)
                })
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Orchard", "Finch", requestedOnServer.get())) })
                    put("next", JsonNull)
                })
                "begin" -> {
                    beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 91L) })
                }
                "after" -> replyWith(buildJsonObject {
                    put("answer", "done")
                    put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                })
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        val changes = AskedChanges.of(account)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val openConfirm = AtomicReference<(() -> Unit)?>(null)
        val asker = org.medianexus.music.ui.requests.Asker(
            page = scope,
            account = scope,
            ops = org.medianexus.music.ui.requests.askOps(pages),
            show = object : org.medianexus.music.ui.requests.AskShow {
                override fun asking(words: String) = ({})
                override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) { openConfirm.set(onYes) }
                override fun changed() = changes.changed()
                override fun requested(album: String, connection: Long) = changes.requested(album, connection)
            },
            underWay = UnderWay.of(account),
            queue = pages.queue.state,
        )
        try {
            // 1. Open artist page: release is unrequested (+).
            val before = runBlocking { withTimeout(30_000) { pages.artist(artistId) } } as Found.Got
            assertFalse(before.value.albums.single().offer.requested)

            // 2. Tap + on artist page and leave confirmation sheet open.
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            val confirm = until { openConfirm.get() }

            // 3. Switch away; PC starts AND finishes the request while away (both queue reads empty).
            graph.resumed.value = false
            until { Unit.takeIf { graph.requestsRouter.liveEndpoint.value == null } }
            requestedOnServer.set(true)
            graph.resumed.value = true
            until { graph.requestsRouter.liveEndpoint.value }

            // 4. Artist page behind sheet refreshes and updates core's offer to requested = true.
            val refreshed = runBlocking { withTimeout(30_000) { pages.artist(artistId) } } as Found.Got
            assertTrue("refreshed artist page must show Requested", refreshed.value.albums.single().offer.requested)

            // 5. Confirm on the still-open sheet: must ask core afresh, say Already, and send ZERO Begin.
            confirm()
            until { said.firstOrNull() ?: Unit.takeIf { beginCount.get() > 0 } }
            assertEquals("open artist-page confirmation after refresh must not send Begin", 0, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun evictionOfAcceptedReleaseStillGuardsSongTickAndCachedCoreOffer() {
        val targetRelease = "5e1f0000-0000-4000-8000-000000000101"
        val artistId = "5e1f0000-0000-4000-8000-000000000001"
        val uncachedRelease = "5e1f0000-0000-4000-8000-000000002501"
        val beginCount = AtomicInteger(0)
        val queueBody = AtomicReference(standIn.feature("requests_queue_empty"))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_releases" -> replyWith(buildJsonObject {
                    put("answer", "found_releases")
                    put("albums", buildJsonArray { add(albumViewJson(targetRelease, artistId, "Orchard", "Finch", requested = false)) })
                    put("singles", buildJsonArray {})
                    put("next", JsonNull)
                })
                "find_artists" -> replyWith(buildJsonObject {
                    put("answer", "found_artists")
                    put("artists", buildJsonArray {})
                    put("next", JsonNull)
                })
                "asked_history" -> replyWith(buildJsonObject {
                    put("answer", "asked_history")
                    put("rows", buildJsonArray {})
                    put("next", JsonNull)
                })
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(targetRelease, artistId, "Orchard", "Finch", requested = false)) })
                    put("next", JsonNull)
                })
                "begin" -> {
                    beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 99L) })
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
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val asker = org.medianexus.music.ui.requests.Asker(
            page = scope,
            account = scope,
            ops = org.medianexus.music.ui.requests.askOps(pages),
            show = object : org.medianexus.music.ui.requests.AskShow {
                override fun asking(words: String) = ({})
                override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) { onYes() }
                override fun changed() = changes.changed()
                override fun requested(album: String, connection: Long) = changes.requested(album, connection)
            },
            underWay = UnderWay.of(account),
            queue = pages.queue.state,
        )
        try {
            // Load targetRelease into core's place, then complete both targetRelease and uncachedRelease externally.
            runBlocking { withTimeout(30_000) { pages.search("orchard") } }
            queueBody.set(queueReply(buildJsonArray {
                add(albumItem(100, targetRelease, "Orchard", "Finch", working()))
                add(albumItem(101, uncachedRelease, "Maple Orchard", "Maple Vane", working()))
            }))
            pages.queue.refresh()
            until { Unit.takeIf { targetRelease in pages.queue.state.value.liveAlbums(endpoint.identity) } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until { Unit.takeIf { pages.alreadyRequested(uncachedRelease, endpoint.identity) != null } }

            // Push 260 distinct acceptances through the queue to evict both targetRelease and uncachedRelease from acceptedAlbums.
            val batchItems = buildJsonArray {
                for (i in 1..260) {
                    val id = "5e1f0000-0000-4000-8000-%012d".format(3000 + i)
                    add(albumItem(200L + i, id, "Extra $i", "Artist $i", working()))
                }
            }
            queueBody.set(queueReply(batchItems))
            pages.queue.refresh()
            until { Unit.takeIf { pages.queue.state.value.inProgress.size == 260 } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until { Unit.takeIf { pages.queue.state.value.inProgress.isEmpty() && pages.alreadyRequested("5e1f0000-0000-4000-8000-000000003260", endpoint.identity) != null } }

            // Evicted uncached release is gone from acceptedAlbums, but a drawn song tick (already = true) still guards it.
            assertEquals(null, pages.alreadyRequested(uncachedRelease, endpoint.identity))
            asker.album(uncachedRelease, "Maple Orchard", "Maple Vane", song = "Maple Song", under = endpoint.identity, already = true)
            until { said.firstOrNull() }
            assertEquals(0, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
            said.clear()

            // Evicted cached release is still marked in core's place, so a real press (already = false) still says Already and sends no Begin.
            asker.album(targetRelease, "Orchard", "Finch", under = endpoint.identity, already = false)
            until { said.firstOrNull() }
            assertEquals("evicted cached core offer must not send Begin", 0, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun acceptanceAcrossEndpointReplacementIsIsolated() {
        val release = "5e1f0000-0000-4000-8000-000000002601"
        val artistId = "5e1f0000-0000-4000-8000-000000000026"
        val statusReply = AtomicReference(standIn.feature("requests_ready"))
        val beginCount = AtomicInteger(0)
        val queueBody = AtomicReference(queueReply(buildJsonArray {
            add(albumItem(120, release, "Willow Orchard", "Willow Vane", working()))
        }))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "status" -> statusReply.get()
                "queue" -> queueBody.get()
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Willow Orchard", "Willow Vane", requested = false)) })
                    put("next", JsonNull)
                })
                "begin" -> {
                    beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 125) })
                }
                "after" -> replyWith(buildJsonObject {
                    put("answer", "done")
                    put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                })
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint1 = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        val changes = AskedChanges.of(account)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val asker = org.medianexus.music.ui.requests.Asker(
            page = scope,
            account = scope,
            ops = org.medianexus.music.ui.requests.askOps(pages),
            show = object : org.medianexus.music.ui.requests.AskShow {
                override fun asking(words: String) = ({})
                override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) { onYes() }
                override fun changed() = changes.changed()
                override fun requested(album: String, connection: Long) = changes.requested(album, connection)
            },
            underWay = UnderWay.of(account),
            queue = pages.queue.state,
        )
        try {
            // 1. Complete release under endpoint1.
            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint1.identity) } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until { Unit.takeIf { pages.alreadyRequested(release, endpoint1.identity) != null && release !in pages.queue.state.value.liveAlbums(endpoint1.identity) } }

            // 2. Truly replace the live endpoint through RequestsRouter (switched off -> ready again).
            statusReply.set(standIn.feature("requests_off"))
            graph.requestsRouter.refresh()
            until { Unit.takeIf { graph.requestsRouter.liveEndpoint.value == null } }
            statusReply.set(standIn.feature("requests_ready"))
            graph.requestsRouter.refresh()
            val endpoint2 = until { graph.requestsRouter.liveEndpoint.value?.takeIf { it.identity != endpoint1.identity } }

            // 3. Pressing + under the genuinely replaced endpoint2 must NOT inherit endpoint1's acceptance.
            val offer = Offer(album = release, artistId = artistId, title = "Willow Orchard", artist = "Willow Vane", year = "2024", requested = false)
            val otherSearch = OutsideSearch(
                find = { _, _ -> Found.Got(Outside(albums = listOf(offer), marksReady = true), endpoint2.identity) },
                kept = OutsideSearch.State(query = "willow", found = Outside(albums = listOf(offer), marksReady = true), done = true, connection = endpoint2.identity),
            )
            changes.addSearch(otherSearch, endpoint2.identity)
            assertFalse("endpoint1 acceptance must not leak onto replacement endpoint2",
                otherSearch.state.value.found!!.albums.single().requested)
            changes.removeSearch(otherSearch)

            asker.album(release, "Willow Orchard", "Willow Vane", under = endpoint2.identity)
            until { Unit.takeIf { said.any { it.first == Words.askedFor("Willow Orchard") } } }
            assertEquals("press under genuinely replaced endpoint must send Begin", 1, beginCount.get())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    private fun jsonHttpResponse(request: okhttp3.Request, body: String): okhttp3.Response =
        okhttp3.Response.Builder()
            .request(request)
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    @Test
    fun artistPageCatalogueFallbackDoesNotForgetAcceptedAlbum() {
        val release = "5e1f0000-0000-4000-8000-000000002701"
        val artistId = "5e1f0000-0000-4000-8000-000000000027"
        val beginCount = AtomicInteger(0)
        val mbReleaseGroups = buildJsonObject {
            put("release-groups", buildJsonArray {
                add(buildJsonObject {
                    put("id", release)
                    put("title", "Orchard")
                    put("primary-type", "Album")
                    put("secondary-types", buildJsonArray {})
                    put("first-release-date", "2021-01-01")
                    put("artist-credit", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "Finch")
                            put("artist", buildJsonObject {
                                put("id", artistId)
                                put("name", "Finch")
                            })
                        })
                    })
                })
            })
            put("release-group-count", 1)
        }.toString()
        org.medianexus.music.core.CoreHttp.dress = { builder ->
            builder.addInterceptor { chain ->
                val req = chain.request()
                if (req.url.host == "musicbrainz.org" && req.url.encodedPath.endsWith("/release-group")) {
                    jsonHttpResponse(req, mbReleaseGroups)
                } else {
                    throw java.io.IOException("no other public services in this test: ${req.url}")
                }
            }
        }
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Orchard", "Finch", requested = false)) })
                    put("next", JsonNull)
                })
                "known_artist" -> replyWith(buildJsonObject {
                    put("answer", "refused")
                    put("reason", "lidarr_refused")
                })
                "begin" -> {
                    val n = beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 140L + n) })
                }
                "after" -> replyWith(buildJsonObject {
                    put("answer", "done")
                    put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                })
                "queue" -> standIn.feature("requests_queue_empty")
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        val changes = AskedChanges.of(account)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val asker = org.medianexus.music.ui.requests.Asker(
            page = scope,
            account = scope,
            ops = org.medianexus.music.ui.requests.askOps(pages),
            show = object : org.medianexus.music.ui.requests.AskShow {
                override fun asking(words: String) = ({})
                override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) { onYes() }
                override fun changed() = changes.changed()
                override fun requested(album: String, connection: Long) = changes.requested(album, connection)
            },
            underWay = UnderWay.of(account),
            queue = pages.queue.state,
        )
        try {
            // 1. Ask on the phone -> accepted.
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            until { Unit.takeIf { beginCount.get() == 1 && said.any { it.first == Words.askedFor("Orchard") } && UnderWay.of(account).going.value.isEmpty() } }
            said.clear()

            // 2. Open the artist page while Lidarr artist lookup fails -> MusicBrainz catalogue fallback returns unmarked row.
            val artist = runBlocking { withTimeout(30_000) { pages.artist(artistId) } } as Found.Got
            assertFalse("catalogue fallback yields unmarked release", artist.value.albums.single().offer.requested)

            // 3. Pressing + must still see the acceptance and send NO second Begin.
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            until { said.firstOrNull() }
            assertEquals("catalogue fallback on artist page must NOT forget acceptance", 1, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun failedHistoryReadOnPopularAndSearchDoesNotForgetAcceptedAlbum() {
        val release = "5e1f0000-0000-4000-8000-000000002801"
        val artistId = "5e1f0000-0000-4000-8000-000000000028"
        val beginCount = AtomicInteger(0)
        val queueBody = AtomicReference(queueReply(buildJsonArray {
            add(albumItem(149, release, "Orchard", "Finch", working()))
        }))
        val mbReleaseGroups = buildJsonObject {
            put("release-groups", buildJsonArray {
                add(buildJsonObject {
                    put("id", release)
                    put("title", "Orchard")
                    put("primary-type", "Album")
                    put("secondary-types", buildJsonArray {})
                    put("first-release-date", "2021-01-01")
                    put("artist-credit", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "Finch")
                            put("artist", buildJsonObject {
                                put("id", artistId)
                                put("name", "Finch")
                            })
                        })
                    })
                })
            })
            put("release-group-count", 1)
        }.toString()
        val lbTopSongs = buildJsonArray {
            add(buildJsonObject {
                put("recording_name", "Finch Song")
                put("release_name", "Orchard")
                put("length", 182000)
                put("total_listen_count", 11000)
            })
        }.toString()
        org.medianexus.music.core.CoreHttp.dress = { builder ->
            builder.addInterceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val path = req.url.encodedPath
                when {
                    host == "musicbrainz.org" && path.endsWith("/release-group") -> jsonHttpResponse(req, mbReleaseGroups)
                    host == "api.listenbrainz.org" && path.contains("top-recordings-for-artist") -> jsonHttpResponse(req, lbTopSongs)
                    else -> throw java.io.IOException("no other public services in this test: ${req.url}")
                }
            }
        }
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_releases" -> replyWith(buildJsonObject {
                    put("answer", "found_releases")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Orchard", "Finch", requested = false)) })
                    put("singles", buildJsonArray {})
                    put("next", JsonNull)
                })
                "find_artists" -> replyWith(buildJsonObject {
                    put("answer", "found_artists")
                    put("artists", buildJsonArray {})
                    put("next", JsonNull)
                })
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Orchard", "Finch", requested = false)) })
                    put("next", JsonNull)
                })
                "asked_history" -> replyWith(buildJsonObject {
                    put("answer", "refused")
                    put("reason", "lidarr_refused")
                })
                "begin" -> {
                    val n = beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 150L + n) })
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
        val changes = AskedChanges.of(account)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val asker = org.medianexus.music.ui.requests.Asker(
            page = scope,
            account = scope,
            ops = org.medianexus.music.ui.requests.askOps(pages),
            show = object : org.medianexus.music.ui.requests.AskShow {
                override fun asking(words: String) = ({})
                override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) { onYes() }
                override fun changed() = changes.changed()
                override fun requested(album: String, connection: Long) = changes.requested(album, connection)
            },
            underWay = UnderWay.of(account),
            queue = pages.queue.state,
        )
        try {
            // 1. Another device's request finishes while core has NO cached offer for release -> recorded in acceptedAlbums only.
            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until { Unit.takeIf { pages.alreadyRequested(release, endpoint.identity) != null && release !in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            // 2. Popular with failed asked_history (empty history fallback -> unmarked song) AND Search with failed asked_history (marksReady = false).
            val pop = runBlocking { withTimeout(30_000) { pages.popular(artistId, "Finch") } } as Found.Got
            assertTrue("popular returned an unmarked song for release when history failed",
                pop.value.songs.any { (song, requested) -> song.album == release && !requested })
            val searched = runBlocking { withTimeout(30_000) { pages.search("orchard") } } as Found.Got
            assertFalse("failed history read leaves marksReady false", searched.value.marksReady)

            // 3. Pressing + must NOT forget the acceptance or send a second Begin.
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            until { said.firstOrNull() }
            assertEquals("failed history read on Popular/Search must NOT forget acceptance", 0, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun albumPageCachedUnrequestedOfferDoesNotForgetAcceptedAlbum() {
        val release = "5e1f0000-0000-4000-8000-000000002901"
        val artistId = "5e1f0000-0000-4000-8000-000000000029"
        val beginCount = AtomicInteger(0)
        val queueBody = AtomicReference(queueReply(buildJsonArray {
            add(albumItem(160, release, "Orchard", "Finch", working()))
        }))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Orchard", "Finch", requested = false)) })
                    put("next", JsonNull)
                })
                "begin" -> {
                    beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 161) })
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
        val changes = AskedChanges.of(account)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val asker = org.medianexus.music.ui.requests.Asker(
            page = scope,
            account = scope,
            ops = org.medianexus.music.ui.requests.askOps(pages),
            show = object : org.medianexus.music.ui.requests.AskShow {
                override fun asking(words: String) = ({})
                override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) { onYes() }
                override fun changed() = changes.changed()
                override fun requested(album: String, connection: Long) = changes.requested(album, connection)
            },
            underWay = UnderWay.of(account),
            queue = pages.queue.state,
        )
        try {
            // 1. Another device's request finishes while core has NO cached offer for release -> recorded in acceptedAlbums.
            until { release.takeIf { it in pages.queue.state.value.liveAlbums(endpoint.identity) } }
            queueBody.set(standIn.feature("requests_queue_empty"))
            pages.queue.refresh()
            until { Unit.takeIf { pages.alreadyRequested(release, endpoint.identity) != null && release !in pages.queue.state.value.liveAlbums(endpoint.identity) } }

            // 2. Open the album page, which gets an unrequested offer (requested = false).
            val page = runBlocking { withTimeout(30_000) { pages.album(release) } } as Found.Got
            val found = page.value as org.medianexus.music.core.AlbumPage.Found
            assertFalse("album page offer has requested = false", found.album.offer.requested)

            // 3. Pressing Request album must NOT forget the acceptance or send Begin.
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            until { said.firstOrNull() }
            assertEquals("album page cached/unrequested offer must NOT forget acceptance", 0, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun staleQueueFailureReplyFromBeforeSuccessfulRetryDoesNotForgetAcceptance() {
        val release = "5e1f0000-0000-4000-8000-000000002951"
        val artistId = "5e1f0000-0000-4000-8000-000000000029"
        val beginCount = AtomicInteger(0)
        val holdNextQueue = java.util.concurrent.atomic.AtomicBoolean(false)
        val queueReadStarted = CountDownLatch(1)
        val releaseHeldQueue = CountDownLatch(1)
        val queueBody = AtomicReference(standIn.feature("requests_queue_empty"))
        val graph = app.graph
        standIn.signIn(app)
        standIn.answer = { request ->
            if (request.url.encodedPath != "/nexus/api/requests") standIn.there(request)
            else when (ask(request)) {
                "find_any" -> replyWith(buildJsonObject {
                    put("answer", "found_any")
                    put("albums", buildJsonArray { add(albumViewJson(release, artistId, "Orchard", "Finch", requested = false)) })
                    put("next", JsonNull)
                })
                "begin" -> {
                    val n = beginCount.incrementAndGet()
                    replyWith(buildJsonObject { put("answer", "begun"); put("job", 170L + n) })
                }
                "after" -> replyWith(buildJsonObject {
                    put("answer", "done")
                    put("result", buildJsonObject { put("done", "requested"); put("placed", true) })
                })
                "queue" -> {
                    if (holdNextQueue.compareAndSet(true, false)) {
                        queueReadStarted.countDown()
                        releaseHeldQueue.await(15, TimeUnit.SECONDS)
                        queueReply(buildJsonArray {
                            add(albumItem(71, release, "Orchard", "Finch", failed("lidarr_refused")))
                        })
                    } else {
                        queueBody.get()
                    }
                }
                else -> standIn.feature("requests_ready")
            }
        }
        graph.resumed.value = true
        val account = until { graph.accounts.state.value }
        val endpoint = until { graph.requestsRouter.liveEndpoint.value }
        val pages = checkNotNull(account.requestsPages)
        val changes = AskedChanges.of(account)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val said = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val asker = org.medianexus.music.ui.requests.Asker(
            page = scope,
            account = scope,
            ops = org.medianexus.music.ui.requests.askOps(pages),
            show = object : org.medianexus.music.ui.requests.AskShow {
                override fun asking(words: String) = ({})
                override fun say(words: String, wayIn: Boolean) { said += words to wayIn }
                override fun confirm(heading: String, text: String, button: org.medianexus.music.ui.requests.AskShow.Button, onYes: () -> Unit) { onYes() }
                override fun changed() = changes.changed()
                override fun requested(album: String, connection: Long) = changes.requested(album, connection)
            },
            underWay = UnderWay.of(account),
            queue = pages.queue.state,
        )
        try {
            // Wait for initial empty queue read to settle.
            until { Unit.takeIf { pages.queue.state.value.connection == endpoint.identity } }

            // 1. Start a slow queue read that will carry an older failure (job 71) for release.
            holdNextQueue.set(true)
            pages.queue.refresh()
            assertTrue("held queue read must start", queueReadStarted.await(15, TimeUnit.SECONDS))

            // 2. While that stale queue read is in flight, a retry succeeds on the phone!
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            until { Unit.takeIf { beginCount.get() == 1 && said.any { it.first == Words.askedFor("Orchard") } && UnderWay.of(account).going.value.isEmpty() } }
            said.clear()

            // 3. Now release the stale queue read carrying old failed job 71; wait until RequestsQueue publishes it.
            releaseHeldQueue.countDown()
            until { Unit.takeIf { pages.queue.state.value.failed.any { it.job == 71L } } }

            // 4. Pressing + must STILL remember the newer acceptance and send NO second Begin!
            asker.album(release, "Orchard", "Finch", under = endpoint.identity)
            until { said.firstOrNull() }
            assertEquals("stale failure reply from before retry must NOT forget acceptance", 1, beginCount.get())
            assertEquals(listOf("That one has already been asked for." to true), said.toList())
        } finally {
            releaseHeldQueue.countDown()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }
}
