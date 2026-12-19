package org.medianexus.music.playback

import android.os.Looper
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.BuildConfig
import org.medianexus.music.DatabasesClosed
import org.medianexus.music.core.Core
import org.medianexus.music.graph
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.nexus.HostFence
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.PhoneLink
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

/**
 * Service lifecycle tests for LEFT-PLACE: `PlaybackService.onTaskRemoved` (one-host branch),
 * silent-server stop bound, no-wait when nothing is owed, once-only across `onTaskRemoved` +
 * `onDestroy`, following-phone guard, and car / old-linking / `onMediaItemTransition` invariants.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class LeftPlaceServiceTest {
    @get:Rule val databasesClosed = DatabasesClosed()

    private val app = RuntimeEnvironment.getApplication()
    private val standIn = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val saves = LinkedBlockingQueue<JsonObject>()
    private val saveStarted = LinkedBlockingQueue<Unit>()
    private val standInErrors = CopyOnWriteArrayList<Throwable>()
    private val queueRevision = AtomicLong(0)
    @Volatile private var holdSave: CountDownLatch? = null
    @Volatile private var liveSocket: WebSocket? = null
    private var service: PlaybackService? = null

    private val songA = Song(id = "svc-a", title = "Harbour", duration = 200)
    private val songB = Song(id = "svc-b", title = "Lanterns", duration = 180)

    @Before
    fun startStandIn() {
        HostFence.chosen()
        BackendStandIn.trust()
        standIn.answer = { request ->
            try {
            val timeHeader = System.currentTimeMillis().toString()
            when (request.url.encodedPath) {
                "/nexus/api/hello" -> {
                    val hello = Core.nexusStandIn(buildJsonObject {
                        put("kind", "hello")
                        put("backend", BackendStandIn.BACKEND_ID)
                    })
                    val json = Json.parseToJsonElement(hello.bytes.decodeToString()).jsonObject
                    val capable = JsonObject(json + ("has" to buildJsonArray {
                        add(JsonPrimitive("accounts"))
                        add(JsonPrimitive("live"))
                        add(JsonPrimitive("plays"))
                    }))
                    MockResponse.Builder()
                        .code(hello.status)
                        .setHeader("X-Nexus-Time", timeHeader)
                        .body(capable.toString())
                        .build()
                }
                "/nexus/api/live" -> {
                    MockResponse.Builder()
                        .setHeader("X-Nexus-Time", timeHeader)
                        .webSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                liveSocket = webSocket
                                webSocket.send(READY)
                            }
                        })
                        .build()
                }
                "/nexus/api/queue-save" -> {
                    val raw = request.body?.utf8().orEmpty()
                    val body = Json.parseToJsonElement(raw).jsonObject
                    val write = body.getValue("write").jsonObject
                    val writeScope = write.getValue("scope").jsonObject
                    val number = write.getValue("number")
                    val payload = write.getValue("payload").jsonObject
                    val claimedAt = payload.getValue("claimed_at")
                    val sentAt = body.getValue("sent_at")
                    val savedAt = JsonPrimitive(maxOf((claimedAt as JsonPrimitive).long, (sentAt as JsonPrimitive).long))
                    val digest = MessageDigest.getInstance("SHA-256")
                        .digest(payload.toString().toByteArray(Charsets.UTF_8))
                        .map { JsonPrimitive(it.toInt() and 0xFF) }
                    val receiptSample = Core.nexusStandIn(buildJsonObject {
                        put("backend", BackendStandIn.BACKEND_ID)
                        put("account", standIn.account)
                        put("ids", JsonArray(emptyList()))
                        put("count", standIn.musicCount)
                        put("life", 1)
                        put("kind", "requests_queue_empty")
                    })
                    val receipt = Json.parseToJsonElement(receiptSample.bytes.decodeToString())
                        .jsonObject.getValue("done").jsonObject.getValue("receipt")
                    saveStarted.add(Unit)
                    holdSave?.await(15, TimeUnit.SECONDS)
                    saves.add(payload)
                    val rev = queueRevision.incrementAndGet()
                    val reply = buildJsonObject {
                        put("done", buildJsonObject {
                            put("result", buildJsonObject {
                                put("identity", buildJsonObject {
                                    put("scope", writeScope)
                                    put("number", number)
                                    put("operation", "queue")
                                    put("digest", JsonArray(digest))
                                })
                                put("floor", number)
                                put("revision", rev)
                                put("outcome", buildJsonObject {
                                    put("mine", buildJsonObject {
                                        put("claimed_at", buildJsonObject {
                                            put("earliest", claimedAt)
                                            put("latest", claimedAt)
                                        })
                                        put("saved_at", savedAt)
                                    })
                                })
                            })
                            put("receipt", receipt)
                        })
                    }
                    val checkScope = buildJsonObject {
                        put("backend", writeScope.getValue("backend"))
                        put("account", writeScope.getValue("account"))
                        put("restore", writeScope.getValue("restore"))
                        put("life", 1)
                    }
                    Core.nexusSharing(buildJsonObject {
                        put("step", "answer")
                        put("route", "queue_save")
                        put("scope", checkScope)
                        put("status", 200)
                        put("body", reply.toString())
                    })
                    MockResponse.Builder()
                        .code(200)
                        .setHeader("Content-Type", "application/json")
                        .setHeader("X-Nexus-Time", timeHeader)
                        .body(reply.toString())
                        .build()
                }
                "/nexus/api/queue-read", "/nexus/api/record-read", "/nexus/api/recent-starts" ->
                    MockResponse.Builder().code(503).body("{}").build()
                else -> standIn.there(request)
            }
            } catch (t: Throwable) {
                standInErrors.add(t)
                throw t
            }
        }
        standIn.start()
    }

    @After
    fun stopAll() {
        try {
            holdSave?.countDown()
            service?.let { runCatching { it.onDestroy() } }
            service = null
            app.graph.playing = false
            app.graph.liveUseState?.setForeground(false)
            liveSocket?.close(1000, "done")
            standIn.stop()
            BackendStandIn.untrust()
            HostFence.chosen()
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            assertTrue(
                "stand-in threw unexpected exception(s): ${standInErrors.joinToString("\n") { it.stackTraceToString() }}",
                standInErrors.isEmpty(),
            )
        }
    }

    private fun signedInServiceWithSharingReady(): PlaybackService {
        val graph = app.graph
        graph.resumed.value = true
        graph.settings.update { it.copy(sync = true, linkMyDevices = true) }
        standIn.signIn(app, "tester", advanceClock = { ShadowSystemClock.advanceBy(Duration.ofMillis(20)) })
        val nexus = checkNotNull(graph.nexus)
        runBlocking {
            withTimeout(10_000) { nexus.shown.first { it?.notice != null } }
            nexus.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
            val session = withTimeout(10_000) {
                nexus.sharingSession.first { it != null && it.capable && it.app.verified }!!
            }
            // Make the live line eligible after sign-in's clock steps stop, so SharingClock stays in sync.
            graph.liveUseState?.setForeground(true)
            nexus.liveUseChanged()
            val account = withTimeout(10_000) { graph.accounts.state.first { it != null }!! }
            // Wait for cutover, live line place, and clock report.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (
                nexus.sharingPlace(session.scope) == null ||
                nexus.sharingClockReport(session.scope) == null ||
                !account.sharingEnabled(session.scope)
            ) {
                if (System.nanoTime() > deadline) {
                    error(
                        "sharing not ready: place=${nexus.sharingPlace(session.scope)} " +
                            "clock=${nexus.sharingClockReport(session.scope)} enabled=${account.sharingEnabled(session.scope)}",
                    )
                }
                Thread.sleep(25)
            }
        }
        val created = Robolectric.buildService(PlaybackService::class.java).create().get().also { service = it }
        val account = checkNotNull(graph.accounts.state.value)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (account.queueStep?.here == null) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            if (System.nanoTime() > deadline) error("PlaybackService never attached era/queueStep.here")
        }
        return created
    }

    private fun startLocalPlayback(svc: PlaybackService) {
        val player = ReflectionHelpers.getField<QueuePlayer>(svc, "player")
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        player.play(listOf(songA, songB), 0, "Harbour", playNow = true)
        ReflectionHelpers.callInstanceMethod<Unit>(
            svc,
            "claimQueue",
            ReflectionHelpers.ClassParameter.from(PlaybackPress::class.java, PlaybackPress.AppStart),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertTrue("player must be playing/buffering before swipe", exo.playWhenReady)
    }

    private fun <T> awaitWhileIdlingMain(queue: LinkedBlockingQueue<T>, timeoutMs: Long): T? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            queue.poll()?.let { return it }
            shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        return queue.poll()
    }

    @Test
    fun swipe_away_asks_for_the_final_save_before_leaving_and_stops_within_the_bound() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)

        svc.onTaskRemoved(null)
        val finalSave = awaitWhileIdlingMain(saves, 4_000)
        assertNotNull("onTaskRemoved must send a final queue save when playing", finalSave)
        assertFalse((finalSave!!.getValue("sounding") as JsonPrimitive).boolean)
        assertEquals(JsonNull, finalSave["place"])

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        assertTrue("service must stop within the 2,500 ms bound", shadowOf(svc).isStoppedBySelf)
    }

    @Test
    fun swipe_away_stops_within_bound_with_a_silent_server() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("final save must be attempted before waiting on silent server", awaitWhileIdlingMain(saveStarted, 4_000))
        // Even with /nexus/api/queue-save hanging forever, the 2,500 ms bound still stops the service.
        shadowOf(Looper.getMainLooper()).idleFor(2_550, TimeUnit.MILLISECONDS)
        assertTrue("service must stop within 2,500 ms even with a silent server", shadowOf(svc).isStoppedBySelf)
        blocker.countDown()
    }

    @Test
    fun swipe_away_waits_for_nothing_new_when_nothing_is_owed() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        // Nothing played / no claim held -> nothing owed at leaving.
        svc.onTaskRemoved(null)
        // Wait only for leaveNow (well under 2,500 ms) and confirm zero queue saves.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue("service stops promptly without waiting for 2,500 ms timeout when nothing is owed", shadowOf(svc).isStoppedBySelf)
        assertNull("no queue save when nothing is owed", awaitWhileIdlingMain(saves, 200))
    }

    @Test
    fun final_save_is_sent_once_when_onTaskRemoved_and_onDestroy_both_run() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)

        svc.onTaskRemoved(null)
        assertNotNull("final save must arrive", awaitWhileIdlingMain(saves, 4_000))
        svc.onDestroy()
        service = null
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        assertNull("onDestroy must not send a second save", awaitWhileIdlingMain(saves, 300))
    }

    @Test
    fun following_phone_swipe_sends_nothing() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val originalLink = app.graph.phoneLink
        val linkScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val remote = Json.parseToJsonElement(
                """{"effects":[],"snapshot":{"steering":"Den","routing":{"steering":true},
                    "route_handle":3,"route_target":4,"route_actions":[[1,1],[0,0]],"controls_remote":true}}""",
            ).jsonObject
            val following = PhoneLink(
                linkScope, { true }, {}, { emptyMap() },
                dispatcher = Dispatchers.Default, oneHost = true,
                nativeTurn = { _, _ -> remote },
            )
            ReflectionHelpers.setField(app.graph, "phoneLink", following)
            following.open(1, {}, {})
            following.ingress(
                Json.parseToJsonElement(
                    """{"line":{"effects":[{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}]},"link_ready":true}""",
                ).jsonObject,
            )
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (svc.linkRouting?.steering != true) {
                shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.MILLISECONDS)
                Thread.sleep(10)
                if (System.nanoTime() > deadline) {
                    val r = svc.linkRouting
                    error("phone never became a follower: route=${r != null} steering=${r?.steering} target=${r?.target}")
                }
            }
            svc.onTaskRemoved(null)
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            assertNull("following phone's swipe must send no queue save", awaitWhileIdlingMain(saves, 400))
        } finally {
            ReflectionHelpers.setField(app.graph, "phoneLink", originalLink)
            linkScope.cancel()
        }
    }

    @Test
    fun onTaskRemoved_keeps_car_connected_check_first() {
        val source = File("src/main/kotlin/org/medianexus/music/playback/PlaybackService.kt").readText()
        val onTaskRemoved = source.substringAfter("override fun onTaskRemoved(").substringBefore("private fun pauseAndStop()")
        assertTrue(
            "car connected check stays first in onTaskRemoved",
            onTaskRemoved.indexOf("Recovery.carriesOnWhenSwipedAway") in 0..120,
        )
    }

    @Test
    fun onTaskRemoved_keeps_old_linking_branch_unchanged() {
        val source = File("src/main/kotlin/org/medianexus/music/playback/PlaybackService.kt").readText()
        val onTaskRemoved = source.substringAfter("override fun onTaskRemoved(").substringBefore("private fun pauseAndStop()")
        assertTrue(
            "old-linking branch (!BuildConfig.NEXUS_ONE_HOST) still returns pauseAndStop() untouched",
            onTaskRemoved.contains("if (!BuildConfig.NEXUS_ONE_HOST)") && onTaskRemoved.contains("return pauseAndStop()"),
        )
    }

    @Test
    fun onMediaItemTransition_notifies_songMovedOn_on_auto_transition() {
        val source = File("src/main/kotlin/org/medianexus/music/playback/PlaybackService.kt").readText()
        val transition = source.substringAfter("override fun onMediaItemTransition(").substringBefore("override fun onPositionDiscontinuity(")
        assertTrue(
            "onMediaItemTransition must notify sharingQueue.songMovedOn() on MEDIA_ITEM_TRANSITION_REASON_AUTO",
            transition.contains("MEDIA_ITEM_TRANSITION_REASON_AUTO") && transition.contains("songMovedOn()"),
        )
    }

    private companion object {
        const val READY =
            """{"ready":{"place":"01010101010101010101010101010101","places":[{"place":"01010101010101010101010101010101","device":1,"name":"Test phone","kind":"phone","speaks":[1,1]},{"place":"02020202020202020202020202020202","device":2,"name":"Den","kind":"pc","speaks":[1,1]}],"revisions":{"record":0,"queue":0,"recent":0}}}"""
    }
}
