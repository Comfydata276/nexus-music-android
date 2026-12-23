package org.medianexus.music.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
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
import org.medianexus.music.sync.QueueHere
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
    class TestAutoProvider : ContentProvider() {
        class QueryGate(val answer: Any?) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
        }

        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? {
            if (context?.applicationContext !== activeApp) {
                return MatrixCursor(arrayOf("CarConnectionState")).apply { addRow(arrayOf<Any>(CarPresence.NOT_CONNECTED)) }
            }
            val gate = queuedGates.poll()
            val resolved = if (gate != null) {
                gate.started.countDown()
                gate.release.await(15, TimeUnit.SECONDS)
                gate.answer
            } else {
                queryStarted?.add(Unit)
                holdQuery?.await(15, TimeUnit.SECONDS)
                answer
            }
            return when (resolved) {
                null -> null
                else -> MatrixCursor(arrayOf("CarConnectionState")).apply { addRow(arrayOf<Any>(resolved)) }
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

        companion object {
            @Volatile var activeApp: android.content.Context? = null
            @Volatile var answer: Any? = CarPresence.NOT_CONNECTED
            @Volatile var holdQuery: CountDownLatch? = null
            @Volatile var queryStarted: LinkedBlockingQueue<Unit>? = null
            val queuedGates = LinkedBlockingQueue<QueryGate>()
            val activeGates = CopyOnWriteArrayList<QueryGate>()

            fun enqueueGate(answer: Any?): QueryGate = QueryGate(answer).also {
                activeGates += it
                queuedGates.add(it)
            }

            fun reset() {
                activeApp = null
                holdQuery?.countDown()
                holdQuery = null
                queryStarted = null
                queuedGates.clear()
                activeGates.forEach { it.release.countDown() }
                activeGates.clear()
                answer = CarPresence.NOT_CONNECTED
            }
        }
    }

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
    private var lastWallMs = 0L

    /** Advances Robolectric's simulated elapsed clock 1:1 with real wall time and pumps main Looper,
     *  so SharingClock (which rejects > 1,000 ms drift between wall and elapsed) and LiveDriver timers stay live. */
    private fun syncClockAndIdle() {
        val nowWall = System.currentTimeMillis()
        if (lastWallMs > 0L) {
            val delta = (nowWall - lastWallMs).coerceAtLeast(0L)
            if (delta > 0L) shadowOf(Looper.getMainLooper()).idleFor(delta, TimeUnit.MILLISECONDS)
        }
        lastWallMs = nowWall
        shadowOf(Looper.getMainLooper()).idle()
    }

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
            TestAutoProvider.reset()
            app.graph.car.controllersGone()
            carThread()?.shutdownNow()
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

    private fun signedInServiceWithSharingReady(held: CompletableDeferred<Unit>? = null): PlaybackService {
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
            // Make the live line eligible after sign-in's clock steps stop, and lock simulated elapsed
            // time 1:1 to real wall time so SharingClock never drifts past its 1,000 ms check.
            lastWallMs = System.currentTimeMillis()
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
                syncClockAndIdle()
                if (System.nanoTime() > deadline) {
                    error(
                        "sharing not ready: place=${nexus.sharingPlace(session.scope)} " +
                            "clock=${nexus.sharingClockReport(session.scope)} enabled=${account.sharingEnabled(session.scope)}",
                    )
                }
                Thread.sleep(25)
            }
        }
        val controller = Robolectric.buildService(PlaybackService::class.java)
        controller.get().holdingRestore = held
        val created = controller.create().get().also { service = it }
        syncClockAndIdle()
        val account = checkNotNull(graph.accounts.state.value)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (account.queueStep?.here == null) {
            syncClockAndIdle()
            Thread.sleep(20)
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
        syncClockAndIdle()
        assertTrue("player must be playing/buffering before swipe", exo.playWhenReady)
    }

    /** Polls [queue] while advancing simulated elapsed time 1:1 with real wall time and pumping main. */
    private fun <T> awaitWhileSyncingMain(queue: LinkedBlockingQueue<T>, timeoutMs: Long): T? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            syncClockAndIdle()
            queue.poll()?.let { return it }
            Thread.sleep(10)
        }
        syncClockAndIdle()
        return queue.poll()
    }

    private fun attachCarController(
        svc: PlaybackService,
        callOnConnect: Boolean = false,
        packageName: String = CarPresence.ANDROID_AUTO,
        uid: Int = 10_125,
    ): MediaSession.ControllerInfo {
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val car = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            packageName,
            4_322,
            uid,
            MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
            0,
            true,
            Bundle.EMPTY,
            true,
        )
        shadowOf(app.packageManager).setPackagesForUid(uid, packageName)
        val impl = ReflectionHelpers.callInstanceMethod<Any>(session, "getImpl")
        val legacyStub = ReflectionHelpers.getField<Any>(impl, "sessionLegacyStub")
        val manager = ReflectionHelpers.callInstanceMethod<Any>(legacyStub, "getConnectedControllersManager")
        val addMethod = manager.javaClass.methods.first { it.name == "addController" && it.parameterCount == 4 }
        addMethod.isAccessible = true
        val remoteUserInfo = ReflectionHelpers.callInstanceMethod<Any>(car, "getRemoteUserInfo")
        addMethod.invoke(manager, remoteUserInfo, car, SessionCommands.EMPTY, Player.Commands.EMPTY)
        if (callOnConnect) {
            val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
            assertTrue("car controller must be accepted onConnect", callback.onConnect(session, car).isAccepted)
        }
        return car
    }

    private fun detachCarController(svc: PlaybackService, car: MediaSession.ControllerInfo) {
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val impl = ReflectionHelpers.callInstanceMethod<Any>(session, "getImpl")
        val legacyStub = ReflectionHelpers.getField<Any>(impl, "sessionLegacyStub")
        val manager = ReflectionHelpers.callInstanceMethod<Any>(legacyStub, "getConnectedControllersManager")
        val remoteUserInfo = ReflectionHelpers.callInstanceMethod<Any>(car, "getRemoteUserInfo")
        // createTestOnlyControllerInfo has a null controllerCb, which makes Media3's
        // removeController() NPE inside MediaLibrarySessionImpl.onDisconnectedOnHandler.
        // Invert addController() directly on the manager's two maps, then invoke onDisconnected.
        ReflectionHelpers.getField<MutableMap<Any, Any>>(manager, "controllerInfoMap").remove(remoteUserInfo)
        ReflectionHelpers.getField<MutableMap<Any, Any>>(manager, "controllerRecords").remove(car)
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        callback.onDisconnected(session, car)
        assertFalse("car controller must be disconnected", session.connectedControllers.contains(car))
    }

    private fun waitForCar(label: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("timed out waiting for $label", condition())
    }

    private fun installAutoProvider(initial: Any?) {
        TestAutoProvider.activeApp = app
        TestAutoProvider.answer = initial
        Robolectric.setupContentProvider(TestAutoProvider::class.java, "androidx.car.app.connection")
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            authority = "androidx.car.app.connection"
            packageName = CarPresence.ANDROID_AUTO
            name = TestAutoProvider::class.java.name
        })
        broadcastAutoState(initial)
    }

    private fun broadcastAutoState(next: Any?) {
        // A read asked for earlier (a controller coming or going asks too) must not pass for this one.
        carReadsFinished()
        TestAutoProvider.answer = next
        val beforeReads = app.graph.car.reads
        app.sendBroadcast(Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
        shadowOf(Looper.getMainLooper()).idle()
        carReadsFinished()
        waitForCar("CarPresence provider read ($next)") { app.graph.car.reads > beforeReads }
        if (next is Int) assertEquals("the car's state after reading $next", next == CarPresence.PROJECTION, app.graph.car.state.value.connected)
    }

    /** The car's one thread has finished every read asked of it so far: an empty task put behind
     *  them has run. In real time, and nothing is asked again. */
    private fun carReadsFinished() {
        val behind = checkNotNull(carThread()) { "CarPresence is not listening" }.submit {}
        waitForCar("car reads already asked for") { behind.isDone }
    }

    private fun carThread(): java.util.concurrent.ExecutorService? {
        val ask = ReflectionHelpers.getField<Any?>(app.graph.car, "ask") ?: return null
        return ask.javaClass.declaredFields
            .firstOrNull { java.util.concurrent.ExecutorService::class.java.isAssignableFrom(it.type) }
            ?.apply { isAccessible = true }
            ?.let { it.get(ask) as java.util.concurrent.ExecutorService }
    }

    @Test
    fun swipe_away_asks_for_the_final_save_before_leaving_and_stops_within_the_bound() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)

        svc.onTaskRemoved(null)
        val finalSave = awaitWhileSyncingMain(saves, 4_000)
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

        syncClockAndIdle()
        val startMs = SystemClock.elapsedRealtime()
        svc.onTaskRemoved(null)
        assertNotNull("final save must be attempted before waiting on silent server", awaitWhileSyncingMain(saveStarted, 4_000))
        // Let leaveNow finish (~50 ms) while /nexus/api/queue-save stays blocked.
        val settleLineUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
        while (System.nanoTime() < settleLineUntil) {
            syncClockAndIdle()
            Thread.sleep(10)
        }
        // Advance to exactly 2,450 ms from swipe entry: service must still be running just before the 2,500 ms deadline.
        val beforeDeadline = startMs + 2_450L - SystemClock.elapsedRealtime()
        assertTrue("clock must still be before 2,450 ms while waiting on silent server (remaining=$beforeDeadline ms)", beforeDeadline > 0L)
        shadowOf(Looper.getMainLooper()).idleFor(beforeDeadline, TimeUnit.MILLISECONDS)
        assertFalse("service must still be running just before the 2,500 ms deadline", shadowOf(svc).isStoppedBySelf)

        // Cross the 2,500 ms deadline: service stops at the deadline even with the HTTP save still hung.
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertTrue("service must stop at the 2,500 ms deadline with a silent server", shadowOf(svc).isStoppedBySelf)
        blocker.countDown()
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
    }

    @Test
    fun swipe_away_waits_for_nothing_new_when_nothing_is_owed() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        // Nothing played / no claim held -> nothing owed at leaving.
        syncClockAndIdle()
        val startMs = SystemClock.elapsedRealtime()
        svc.onTaskRemoved(null)
        // Wait only for leaveNow (LEAVE_WITHIN_MS = 2,000 ms + LEAVE_CHECK_MILLIS = 25 ms, same as 6e9fc982)
        // with 1:1 clock sync and confirm zero queue saves and stop strictly before the 2,500 ms fallback.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < deadline) {
            syncClockAndIdle()
            Thread.sleep(10)
        }
        assertTrue("service stops on leaveNow's own bound without waiting for 2,500 ms fallback when nothing is owed", shadowOf(svc).isStoppedBySelf)
        assertTrue(
            "service stopped before the 2,500 ms fallback (elapsed=${SystemClock.elapsedRealtime() - startMs} ms)",
            SystemClock.elapsedRealtime() - startMs < 2_500L,
        )
        assertNull("no queue save when nothing is owed", awaitWhileSyncingMain(saves, 200))
    }

    @Test
    fun final_save_is_sent_once_when_onTaskRemoved_and_onDestroy_both_run() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)

        svc.onTaskRemoved(null)
        assertNotNull("final save must arrive", awaitWhileSyncingMain(saves, 4_000))
        svc.onDestroy()
        service = null
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        assertNull("onDestroy must not send a second save", awaitWhileSyncingMain(saves, 300))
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
                syncClockAndIdle()
                Thread.sleep(10)
                if (System.nanoTime() > deadline) {
                    val r = svc.linkRouting
                    error("phone never became a follower: route=${r != null} steering=${r?.steering} target=${r?.target}")
                }
            }
            svc.onTaskRemoved(null)
            // Hold the following route past the 3 s settle timer with wall & elapsed synced 1:1
            // (so SharingClock stays valid the whole time) and past destruction; zero saves may arrive.
            val pastSettleWall = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4_000)
            while (System.nanoTime() < pastSettleWall) {
                syncClockAndIdle()
                Thread.sleep(25)
            }
            svc.onDestroy()
            service = null
            val pastDestroyWall = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            while (System.nanoTime() < pastDestroyWall) {
                syncClockAndIdle()
                Thread.sleep(20)
            }
            assertNull(
                "following phone's swipe must send zero queue saves even past the 3 s settle and destruction",
                saves.poll(),
            )
        } finally {
            ReflectionHelpers.setField(app.graph, "phoneLink", originalLink)
            linkScope.cancel()
        }
    }

    @Test
    fun a_late_reply_after_a_new_play_does_not_stop_restarted_playback() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("initial swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // Before the 2,500 ms deadline, the user starts a new song on the same bound service.
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        startLocalPlayback(svc)
        assertTrue("restarted playback must be playing", exo.playWhenReady)

        // Cross the earlier swipe's 2,500 ms deadline, then release the earlier swipe's held HTTP reply.
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertFalse(
            "restarted playback must not be stopped by the earlier swipe's deadline or late reply",
            shadowOf(svc).isStoppedBySelf,
        )
        assertTrue("restarted playback must still be playing", exo.playWhenReady)
    }

    @Test
    fun car_connecting_during_swipe_wait_cancels_pending_stop() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // Android Auto connects during the 2,500 ms swipe wait.
        attachCarController(svc, callOnConnect = true)

        // Pass the 2,500 ms deadline and release the held reply: the pending stop must be cancelled.
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertFalse(
            "a car connecting during the swipe wait must cancel the pending stop",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun swipe_with_car_controller_connected_does_nothing_at_all() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        startLocalPlayback(svc)
        attachCarController(svc, callOnConnect = true)

        svc.onTaskRemoved(null)
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)

        assertTrue("playback carries on when a car controller is connected", exo.playWhenReady)
        assertFalse("service does not stop when a car controller is connected", shadowOf(svc).isStoppedBySelf)
        assertNull("no final save is sent when a car controller is connected", saves.poll())
    }

    @Test
    fun error_skip_passTo_marks_song_moved_on_and_saves_new_song_on_paused_swipe() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val player = ReflectionHelpers.getField<QueuePlayer>(svc, "player")
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        val sharingQueue = checkNotNull(app.graph.accounts.state.value?.sharingQueue)

        // Do not hold the stream: let BackendStandIn serve audio normally and wait for songA's initial save.
        startLocalPlayback(svc)
        val initialSave = awaitWhileSyncingMain(saves, 7_000)
        assertNotNull("initial save for songA must arrive and settle", initialSave)
        assertEquals("initial save must be songA", "svc-a", (initialSave!!.getValue("queue").jsonObject.getValue("current") as JsonPrimitive).content)
        val ackUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < ackUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        assertEquals("cursor must still be on songA before passTo(1)", 0, player.queue.cursor)
        assertTrue("player must still intend to play before passTo(1)", exo.playWhenReady)
        assertNull("movedAt must be clear before passTo(1)", ReflectionHelpers.getField<Long?>(sharingQueue, "movedAt"))

        // Error-skip via PlaybackService.passTo(1): advances cursor from songA (0) to songB (1)
        // without a user press and without Media3 AUTO transition.
        ReflectionHelpers.callInstanceMethod<Unit>(
            svc,
            "passTo",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 1),
        )
        assertEquals("passTo(1) must advance cursor to songB", 1, player.queue.cursor)
        val movedAt = ReflectionHelpers.getField<Long?>(sharingQueue, "movedAt")
        val leaving = ReflectionHelpers.getField<Boolean>(sharingQueue, "leaving")
        val localChoice = ReflectionHelpers.getField<Any>(sharingQueue, "localChoice")
        val hasPress = ReflectionHelpers.getField<Any?>(localChoice, "press") != null
        val fence = ReflectionHelpers.getField<Long>(localChoice, "fence")
        assertNotNull(
            "passTo(1) must call songMovedOn() and record movedAt " +
                "(playWhenReady=${exo.playWhenReady} state=${exo.playbackState} playing=${exo.isPlaying} " +
                "steering=${svc.linkRouting?.steering} leaving=$leaving hasPress=$hasPress fenceAllows=${HostFence.allows(fence)})",
            movedAt,
        )

        // Non-press pause (as from sleep timer or audio focus loss) + swipe away:
        // a leaving save is owed only because passTo marked songMovedOn().
        exo.playWhenReady = false
        val settleExoUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
        while (System.nanoTime() < settleExoUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        svc.onTaskRemoved(null)
        val save = awaitWhileSyncingMain(saves, 4_000)
        assertNotNull("paused swipe after error-skip passTo must save the skipped-to song", save)
        assertEquals("svc-b", (save!!.getValue("queue").jsonObject.getValue("current") as JsonPrimitive).content)
    }

    @Test
    fun pause_during_swipe_wait_does_not_cancel_pending_stop() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))
        assertFalse("onTaskRemoved must pause playback immediately", exo.playWhenReady)

        // A Pause command arrives during the 2,500 ms wait (as in Walk 2b-3 with KEYCODE_MEDIA_PAUSE).
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        ReflectionHelpers.callInstanceMethod<Unit>(
            svc,
            "claimQueue",
            ReflectionHelpers.ClassParameter.from(
                PlaybackPress::class.java,
                PlaybackPress(PlaybackPress.Kind.Transport(Player.COMMAND_PLAY_PAUSE), PlaybackPress.Origin.MEDIA_KEY),
            ),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("player must remain paused", exo.playWhenReady)

        // Cross the 2,500 ms bound and release the held reply: the paused service must still stop.
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue(
            "a Pause arriving during the swipe wait must not cancel pending stopSelf and leave the paused notification pinned",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    private fun testHeadsetController(): MediaSession.ControllerInfo {
        shadowOf(app.packageManager).setPackagesForUid(10_124, "com.example.headset")
        return MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.example.headset",
            4_321,
            10_124,
            MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
            0,
            true,
            Bundle.EMPTY,
            true,
        )
    }

    private fun testOwnAppController(): MediaSession.ControllerInfo =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            app.packageName,
            android.os.Process.myPid(),
            android.os.Process.myUid(),
            1,
            0,
            true,
            Bundle.EMPTY,
            true,
        )

    @Test
    fun error_skip_passTo_with_end_of_song_timer_pauses_and_still_saves_new_song_on_swipe() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val player = ReflectionHelpers.getField<QueuePlayer>(svc, "player")
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        val sharingQueue = checkNotNull(app.graph.accounts.state.value?.sharingQueue)

        startLocalPlayback(svc)
        val initialSave = awaitWhileSyncingMain(saves, 7_000)
        assertNotNull("initial save for songA must arrive and settle", initialSave)
        assertEquals("svc-a", (initialSave!!.getValue("queue").jsonObject.getValue("current") as JsonPrimitive).content)
        val ackUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < ackUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        assertNull("movedAt must be clear before passTo(1)", ReflectionHelpers.getField<Long?>(sharingQueue, "movedAt"))

        // Set the exact "End of this song" sleep timer before song 1 errors and passes over.
        app.graph.sleep.endOfSong()
        assertEquals(SleepTimer.State.EndOfSong, app.graph.sleep.state.value)

        ReflectionHelpers.callInstanceMethod<Unit>(
            svc,
            "passTo",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 1),
        )
        assertEquals("passTo(1) must advance cursor to songB", 1, player.queue.cursor)
        assertEquals("End of this song timer must be consumed", SleepTimer.State.Off, app.graph.sleep.state.value)
        assertFalse("End of this song timer must keep playback paused on songB", exo.playWhenReady)
        assertNotNull(
            "passTo(1) with End of this song set must still call songMovedOn() so swipe saves songB",
            ReflectionHelpers.getField<Long?>(sharingQueue, "movedAt"),
        )

        val settleExoUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
        while (System.nanoTime() < settleExoUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        svc.onTaskRemoved(null)
        val save = awaitWhileSyncingMain(saves, 4_000)
        assertNotNull("swipe after End-of-song error skip must save songB", save)
        assertEquals("svc-b", (save!!.getValue("queue").jsonObject.getValue("current") as JsonPrimitive).content)
    }

    @Test
    fun held_restore_resumption_play_cancels_early_completion_stop() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val headset = testHeadsetController()
        val restoreGate = CompletableDeferred<Unit>()
        svc.resumptionWaited = { restoreGate.await() }

        // Swipe away with nothing playing/owed: leaveNow posts early completion stop well before 2.5 s.
        svc.onTaskRemoved(null)
        // Headset Play arrives while queue is still restoring (onPlayerCommandRequest + onPlaybackResumption).
        callback.onPlayerCommandRequest(session, headset, Player.COMMAND_PLAY_PAUSE)
        @Suppress("DEPRECATION")
        val resuming = callback.onPlaybackResumption(session, headset, true)

        // Pump with 1:1 clock sync across leaveNow's ~2,025 ms early completion AND past the 2,500 ms bound
        // while restore is still held.
        val waitUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_400)
        while (System.nanoTime() < waitUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        try {
            assertFalse(
                "accepted resumption Play waiting on restore must cancel pending swipe stop (early completion and timeout)",
                shadowOf(svc).isStoppedBySelf,
            )
        } finally {
            restoreGate.complete(Unit)
            val finishUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            while (!resuming.isDone && System.nanoTime() < finishUntil) {
                syncClockAndIdle()
                Thread.sleep(10)
            }
        }
    }

    @Test
    fun held_restore_resumption_play_cancels_timeout_stop() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val headset = testHeadsetController()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        val restoreGate = CompletableDeferred<Unit>()
        svc.resumptionWaited = { restoreGate.await() }
        callback.onPlayerCommandRequest(session, headset, Player.COMMAND_PLAY_PAUSE)
        @Suppress("DEPRECATION")
        val resuming = callback.onPlaybackResumption(session, headset, true)

        // Cross the 2,500 ms timeout while both save and restore are held, then release the save.
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val waitUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < waitUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        try {
            assertFalse(
                "accepted resumption Play waiting on restore must cancel the 2.5 s swipe timeout stop",
                shadowOf(svc).isStoppedBySelf,
            )
        } finally {
            restoreGate.complete(Unit)
            val finishUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            while (!resuming.isDone && System.nanoTime() < finishUntil) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
        }
    }

    @Test
    fun held_restore_resumption_probe_does_not_cancel_pending_stop() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val headset = testHeadsetController()
        val restoreGate = CompletableDeferred<Unit>()
        svc.resumptionWaited = { restoreGate.await() }

        // Swipe with nothing owed -> leaveNow early completion stop (~2,025 ms, strictly before 2,500 ms).
        syncClockAndIdle()
        val startMs = SystemClock.elapsedRealtime()
        svc.onTaskRemoved(null)
        // System resume-card probe (isForPlayback = false) must NOT cancel pending stop.
        @Suppress("DEPRECATION")
        val probe = callback.onPlaybackResumption(session, headset, false)

        val waitUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < waitUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        try {
            assertTrue(
                "a resumption probe (isForPlayback=false) must not cancel pending swipe stop",
                shadowOf(svc).isStoppedBySelf,
            )
            assertTrue(
                "probe must allow early completion stop before 2,500 ms bound (elapsed=${SystemClock.elapsedRealtime() - startMs} ms)",
                SystemClock.elapsedRealtime() - startMs < 2_500L,
            )
        } finally {
            restoreGate.complete(Unit)
            val finishUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
            while (!probe.isDone && System.nanoTime() < finishUntil) {
                syncClockAndIdle()
                Thread.sleep(10)
            }
        }
    }

    @Test
    fun pause_during_swipe_wait_does_not_cancel_early_completion_stop() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val headset = testHeadsetController()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        syncClockAndIdle()
        val startMs = SystemClock.elapsedRealtime()
        svc.onTaskRemoved(null)
        assertNotNull("leaving save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        @Suppress("DEPRECATION")
        val admitted = callback.onPlayerCommandRequest(session, headset, Player.COMMAND_PLAY_PAUSE)
        assertEquals("Pause command must be admitted", androidx.media3.session.SessionResult.RESULT_SUCCESS, admitted)
        blocker.countDown()

        val save = awaitWhileSyncingMain(saves, 2_000)
        assertNotNull("leaving save must finish", save)
        val stopUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < stopUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        assertTrue(
            "a paused Pause arriving during swipe wait must not cancel the early completion stop",
            shadowOf(svc).isStoppedBySelf,
        )
        assertTrue(
            "early completion stop must run before the 2,500 ms fallback (elapsed=${SystemClock.elapsedRealtime() - startMs} ms)",
            SystemClock.elapsedRealtime() - startMs < 2_500L,
        )
    }

    @Test
    fun accepted_app_list_play_with_own_ticket_cancels_pending_stop_while_preparing_off_thread() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val ownApp = testOwnAppController()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // App list Play arrives as QueueEdit with its own PLACE ticket (bypassing beginStart)
        // and prepares its page off the main thread.
        val prepStarted = CompletableDeferred<Unit>()
        val prepGate = CompletableDeferred<Unit>()
        svc.beforeNamedStart = {
            prepStarted.complete(Unit)
            prepGate.await()
        }
        val args = PlayerConnection.pageArgs("liked", 0, null, "Liked").apply {
            putLong(AppCommands.PLACE, Choices.take())
        }
        callback.onCustomCommand(session, ownApp, SessionCommand(AppActions.PLAY, Bundle.EMPTY), args)
        val startUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!prepStarted.isCompleted && System.nanoTime() < startUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("off-thread named start must have begun", prepStarted.isCompleted)

        // Cross 2.5 s timeout and release held save while preparation is still running off-thread.
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        try {
            assertFalse(
                "accepted AppActions.PLAY preparing off-thread must cancel pending swipe stop",
                shadowOf(svc).isStoppedBySelf,
            )
        } finally {
            prepGate.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun ordinary_queue_edit_during_swipe_wait_does_not_cancel_pending_stop() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val player = ReflectionHelpers.getField<QueuePlayer>(svc, "player")
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val ownApp = testOwnAppController()
        startLocalPlayback(svc)
        assertEquals("queue must start with two songs", 2, player.queue.playingUids().size)
        val secondUid = player.queue.playingUids()[1]
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // Ordinary QueueEdit (removing the second entry by uid while paused) must NOT cancel pending swipe stop.
        val removeArgs = Bundle().apply { putLong("uid", secondUid) }
        callback.onCustomCommand(session, ownApp, SessionCommand(AppActions.REMOVE, Bundle.EMPTY), removeArgs)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("REMOVE must actually shrink the queue", 1, player.queue.playingUids().size)

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue(
            "ordinary QueueEdit (REMOVE) while paused must not cancel pending swipe stop",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    // ---- Real CarPresence bridge swipe-stop tests (PHONE-LEFT-CAR) -------------------------

    @Test
    fun stale_legacy_car_controller_after_not_connected_still_stops_paused_service() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // Android Auto projects and attaches a legacy controller during the swipe wait.
        TestAutoProvider.answer = CarPresence.PROJECTION
        val car = attachCarController(svc, callOnConnect = true)
        waitForCar("PROJECTION") { app.graph.car.state.value.connected }

        // Phone is unplugged before the 2.5 s deadline, while the legacy controller lingers in Media3.
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        assertFalse("CarPresence must report NOT_CONNECTED", app.graph.car.state.value.connected)
        assertTrue("stale legacy controller remains listed in Media3", session.connectedControllers.contains(car))

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue(
            "a stale legacy AA controller left listed after NOT_CONNECTED must not pin the paused service",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun controller_gap_during_projection_at_early_completion_does_not_stop_service() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()

        // Swipe away with nothing owed -> leaveNow early completion stop at ~2,025 ms.
        syncClockAndIdle()
        svc.onTaskRemoved(null)

        // Android Auto projection becomes active while no Media3 controller is currently listed (controller gap).
        broadcastAutoState(CarPresence.PROJECTION)
        assertTrue("CarPresence must report PROJECTION", app.graph.car.state.value.connected)

        // Cross leaveNow's early completion (~2,025 ms) while controller is absent during PROJECTION.
        val waitUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_400)
        while (System.nanoTime() < waitUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        assertFalse(
            "active PROJECTION must protect across a controller gap at early completion",
            shadowOf(svc).isStoppedBySelf,
        )

        // Controller reconnects, then projection ends (leaving legacy controller lingering) -> stops now.
        attachCarController(svc, callOnConnect = true)
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        val stopUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < stopUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue(
            "once projection confirms NOT_CONNECTED while still paused, deferred swipe stop must fire",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun controller_gap_during_projection_at_timeout_does_not_stop_service() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // Projection is active, but Media3 controller is absent across the 2.5 s timeout boundary.
        broadcastAutoState(CarPresence.PROJECTION)
        assertTrue("CarPresence must report PROJECTION", app.graph.car.state.value.connected)

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertFalse(
            "active PROJECTION must protect across a controller gap at the 2.5 s deadline",
            shadowOf(svc).isStoppedBySelf,
        )

        // Controller reconnects, then projection ends -> deferred swipe stop fires cleanly.
        attachCarController(svc, callOnConnect = true)
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        val stopUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < stopUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue(
            "confirmed NOT_CONNECTED after 2.5 s timeout protection must stop the paused service",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun unreadable_provider_protects_bound_car_controller_and_stops_on_disconnect() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(null)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // AA controller connects while provider is unreadable: must stay protected while bound.
        val beforeReads = app.graph.car.reads
        val car = attachCarController(svc, callOnConnect = true)
        waitForCar("unreadable read after AA connect") { app.graph.car.reads > beforeReads }
        assertTrue("unreadable provider must fall back to bound AA controller", app.graph.car.state.value.connected)

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertFalse(
            "bound AA controller with unreadable provider must not stop while still bound",
            shadowOf(svc).isStoppedBySelf,
        )

        // Now the AA controller actually disconnects while still paused -> service must stop.
        detachCarController(svc, car)
        val stopUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < stopUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue(
            "once AA controller disconnects under an unreadable provider while paused, service must stop",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun last_browser_unbind_releases_unreadable_auto_after_a_negative_without_media3_disconnect() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker
        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        TestAutoProvider.answer = null
        val bind = Intent("android.media.browse.MediaBrowserService")
        val other = Intent(bind).setPackage(svc.packageName)
        assertNotNull(svc.onBind(bind))
        assertNotNull(svc.onBind(other))
        val browser = attachCarController(svc, callOnConnect = true)
        callback.onGetLibraryRoot(session, browser, null).get()
        waitForCar("unreadable Auto after NOT_CONNECTED") {
            val car = app.graph.car.protection.value
            !car.connected && !car.awaitingConnectRead && car.unreadableWithController
        }
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        assertFalse("still bound past the deadline", shadowOf(svc).isStoppedBySelf)

        svc.onUnbind(Intent(MediaLibraryService.SERVICE_INTERFACE))
        svc.onUnbind(other)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("one browser binding remains", shadowOf(svc).isStoppedBySelf)

        // Media3 keeps the browser listed and sends no onDisconnected when its process exits.
        svc.onUnbind(Intent(bind))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the last browser unbind must release the paused swipe stop", shadowOf(svc).isStoppedBySelf)
        assertTrue(session.connectedControllers.contains(browser))
        assertFalse(app.graph.car.protection.value.unreadableWithController)
    }

    @Test
    fun browser_rebind_with_reused_root_and_separate_auto_transport_preserves_each_owner() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val bind = Intent("android.media.browse.MediaBrowserService")
        assertNotNull(svc.onBind(bind))
        val browser = attachCarController(svc, callOnConnect = true)
        callback.onGetLibraryRoot(session, browser, null).get()
        waitForCar("initial read") { !app.graph.car.protection.value.awaitingConnectRead }
        assertTrue("ask Android to report browser rebinds", svc.onUnbind(bind))

        // The bridge may reuse the old root controller without another admission callback.
        broadcastAutoState(null)
        assertFalse(app.graph.car.protection.value.inCharge)
        svc.onRebind(bind)
        callback.onGetLibraryRoot(session, browser, null).get()
        waitForCar("reused browser counts again") { app.graph.car.protection.value.unreadableWithController }
        val transport = attachCarController(svc, callOnConnect = true, uid = 10_126)
        svc.onUnbind(bind)
        waitForCar("transport read") { !app.graph.car.protection.value.awaitingConnectRead }
        assertTrue("transport is independent of browser binding", app.graph.car.protection.value.unreadableWithController)
        detachCarController(svc, transport)
        assertFalse("no browser or transport remains", app.graph.car.protection.value.inCharge)
    }

    @Test
    fun automotive_controller_keeps_service_alive_even_when_car_presence_is_not_connected() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // Android Automotive connects while CarPresence reports NOT_CONNECTED.
        attachCarController(svc, callOnConnect = true, packageName = "com.android.car.media", uid = 10_126)
        assertFalse("CarPresence excludes Automotive", app.graph.car.state.value.connected)

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertFalse(
            "Android Automotive connecting during swipe wait must keep the service alive",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun play_arriving_while_waiting_on_car_departure_cancels_stop_even_after_unplug() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // AA projects during swipe wait and holds the service past the 2.5 s boundary.
        TestAutoProvider.answer = CarPresence.PROJECTION
        attachCarController(svc, callOnConnect = true)
        waitForCar("PROJECTION") { app.graph.car.state.value.connected }
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertFalse("service stays alive while projected", shadowOf(svc).isStoppedBySelf)

        // User starts playing while projected, then unplugs Android Auto: Play must cancel deferred stop.
        exo.playWhenReady = true
        shadowOf(Looper.getMainLooper()).idle()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        val afterUnplug = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < afterUnplug) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertFalse("Play during car wait must cancel deferred swipe stop even after unplug", shadowOf(svc).isStoppedBySelf)
        assertTrue("playback must stay playing after unplug", exo.playWhenReady)
    }

    @Test
    fun non_car_controller_connecting_during_swipe_wait_still_stops_paused_service() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        val headset = testHeadsetController()
        assertTrue("non-car controller accepted", callback.onConnect(session, headset).isAccepted)

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue(
            "a non-car controller connecting during the swipe wait must not prevent stopSelf",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    private fun playingInProjection(): PlaybackService {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.PROJECTION)
        return signedInServiceWithSharingReady().also {
            // Model an established Media3 foreground session. The stand-in has no audio
            // sink to complete startup, whose unrelated seven-second deadline stops it.
            it.foreground = object : PlaybackService.Foreground {
                override fun isIn() = true
                override fun enter(notification: android.app.Notification) = Unit
                override fun leave() = Unit
            }
            startLocalPlayback(it)
            assertTrue("projection confirmed before swipe", app.graph.car.state.value.connected)
        }
    }

    private fun PlaybackService.pauseAndSwipe() {
        inside().exo.pause()
        shadowOf(Looper.getMainLooper()).idle()
        onTaskRemoved(null)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("still in the car", shadowOf(this).isStoppedBySelf)
    }

    // A fresh paused swipe is a positive control after each cancellation.
    private fun PlaybackService.freshSwipeAndUnplug() {
        broadcastAutoState(CarPresence.PROJECTION)
        pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(5_100, TimeUnit.MILLISECONDS)
        assertTrue("fresh paused swipe must stop after confirmed departure", shadowOf(this).isStoppedBySelf)
    }

    @Test
    fun projectedSwipe_waits_for_zero_and_final_browser_unbind_then_clears() {
        val svc = playingInProjection()
        val session = svc.inside().session
        val callback = svc.inside().callback
        val bind = Intent("android.media.browse.MediaBrowserService")
        assertNotNull(svc.onBind(bind))
        val browser = attachCarController(svc, callOnConnect = true)
        callback.onGetLibraryRoot(session, browser, null).get()
        waitForCar("browser read") { !app.graph.car.protection.value.awaitingConnectRead }
        svc.pauseAndSwipe()
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("an hour connected cannot expire the swipe", shadowOf(svc).isStoppedBySelf)

        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("zero alone cannot retire a live browser", shadowOf(svc).isStoppedBySelf)
        svc.onUnbind(bind)
        shadowOf(Looper.getMainLooper()).idleFor(4_900, TimeUnit.MILLISECONDS)
        assertFalse("allow a quick replug after the final unbind", shadowOf(svc).isStoppedBySelf)
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertTrue("confirmed unplug must retire the paused service", shadowOf(svc).isStoppedBySelf)
    }

    /** The phone follows a PC and the car comes. From the moment the car is known the service
     *  follows nobody, whatever the link's last word still says; and the stop after a swipe and
     *  an unplug ends the phone's own player. (What the PC hears is not shown here: this
     *  stand-in core never has anything to send.) */
    @Test
    fun aPhoneFollowingAnotherDeviceFollowsNobodyInTheCar() {
        val svc = playingInProjection()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        svc.inside().exo.pause()
        shadowOf(Looper.getMainLooper()).idle()
        val originalLink = app.graph.phoneLink
        val linkScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val followingDen = Json.parseToJsonElement(
                """{"effects":[],"snapshot":{"steering":"Den","routing":{"steering":true},
                    "route_handle":3,"route_target":4,"route_actions":[[1,1],[0,0]],"controls_remote":true}}""",
            ).jsonObject
            val link = PhoneLink(
                linkScope, { true }, {}, { emptyMap() },
                dispatcher = Dispatchers.Default, oneHost = true, car = { app.graph.car.state.value },
                nativeTurn = { _, _ -> followingDen },
            )
            ReflectionHelpers.setField(app.graph, "phoneLink", link)
            link.open(1, {}, {})
            link.ingress(
                Json.parseToJsonElement(
                    """{"line":{"effects":[{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}]},"link_ready":true}""",
                ).jsonObject,
            )
            waitForCar("following Den") { svc.linkRouting?.steering == true }

            broadcastAutoState(CarPresence.PROJECTION)
            assertTrue("the link's last word is still that it follows Den", link.state.value?.route?.steering == true)
            assertNull("in the car the service follows nobody", svc.linkRouting)

            svc.pauseAndSwipe()
            broadcastAutoState(CarPresence.NOT_CONNECTED)
            shadowOf(Looper.getMainLooper()).idleFor(5_100, TimeUnit.MILLISECONDS)
            assertTrue("the phone's own player ends", shadowOf(svc).isStoppedBySelf)
        } finally {
            ReflectionHelpers.setField(app.graph, "phoneLink", originalLink)
            linkScope.cancel()
        }
    }

    @Test
    fun projectedSwipe_play_then_pause_cancels_the_swipe_permanently() {
        val svc = playingInProjection()
        val exo = svc.inside().exo
        svc.pauseAndSwipe()
        exo.play()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("resumed in the car", exo.playWhenReady)
        exo.pause()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("a later pause cannot revive the swipe", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projectedSwipe_active_at_swipe_or_on_automotive_never_arms() {
        val svc = playingInProjection()
        val exo = svc.inside().exo
        svc.onTaskRemoved(null)
        exo.pause()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("active at swipe even if paused later", shadowOf(svc).isStoppedBySelf)

        broadcastAutoState(CarPresence.PROJECTION)
        val car = attachCarController(svc, callOnConnect = true, packageName = "com.android.car.media")
        svc.pauseAndSwipe()
        detachCarController(svc, car)
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("Automotive retains its player", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projectedSwipe_quick_replug_cancels_even_if_a_second_unplug_precedes_main() {
        val svc = playingInProjection()
        svc.pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
        assertFalse("keep player during replug interval", shadowOf(svc).isStoppedBySelf)
        // Two provider answers between main turns. A conflated StateFlow can show only the last.
        app.graph.car.answered(CarPresence.PROJECTION)
        app.graph.car.answered(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("a reconnect permanently invalidates the first swipe", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    // One read that fails is not a return to the car. "Not connected" was read, and four seconds
    // on Android Auto can't be asked (its process went away): nothing is known at the mark.
    private fun swipedAndTheAnswerMissingAtTheMark(): PlaybackService {
        val svc = playingInProjection()
        svc.pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
        broadcastAutoState(null)
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertFalse("a missing answer proves no departure", shadowOf(svc).isStoppedBySelf)
        return svc
    }

    @Test
    fun projectedSwipe_one_failed_read_at_the_mark_delays_the_stop_and_does_not_lose_it() {
        val svc = swipedAndTheAnswerMissingAtTheMark()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(4_900, TimeUnit.MILLISECONDS)
        assertFalse("five seconds from the answer that could be read", shadowOf(svc).isStoppedBySelf)
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertTrue("the paused player goes once the departure can be read again", shadowOf(svc).isStoppedBySelf)
    }

    @Test
    fun projectedSwipe_a_return_to_the_car_after_a_failed_read_still_forgets_the_swipe() {
        val svc = swipedAndTheAnswerMissingAtTheMark()
        broadcastAutoState(CarPresence.PROJECTION)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("the swipe belonged to the drive before", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projectedSwipe_play_then_pause_after_a_failed_read_still_forgets_the_swipe() {
        val svc = swipedAndTheAnswerMissingAtTheMark()
        svc.inside().exo.play()
        shadowOf(Looper.getMainLooper()).idle()
        svc.inside().exo.pause()
        shadowOf(Looper.getMainLooper()).idle()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("a Play since the swipe keeps the player", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    // Android Auto connects to the app once more just after the car is left, and "not connected"
    // still stands: nothing says the person is back, so the stop waits until it has gone again.
    @Test
    fun projectedSwipe_a_controller_bound_at_the_mark_delays_the_stop_until_it_has_gone() {
        val svc = playingInProjection()
        svc.pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
        val car = attachCarController(svc, callOnConnect = true)
        waitForCar("the controller's read") { !app.graph.car.protection.value.awaitingConnectRead }
        assertFalse("the answer is still not connected", app.graph.car.state.value.connected)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("Android Auto is still bound to the player at the mark", shadowOf(svc).isStoppedBySelf)
        detachCarController(svc, car)
        carReadsFinished()
        shadowOf(Looper.getMainLooper()).idleFor(4_900, TimeUnit.MILLISECONDS)
        assertFalse("five seconds from when it has gone", shadowOf(svc).isStoppedBySelf)
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertTrue("the paused player goes once Android Auto has let go of it", shadowOf(svc).isStoppedBySelf)
    }

    /** The app's screen comes to the front, and is left again without a Play. (Away first, as a
     *  swipe leaves it: signing in put it in front.) */
    private fun openedAndLeft() {
        for (inFront in listOf(false, true, false)) {
            app.graph.resumed.value = inFront
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun projectedSwipe_opening_the_app_while_the_stop_waits_forgets_the_swipe() {
        val svc = playingInProjection()
        svc.pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
        openedAndLeft()
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("the person has opened the app again since the swipe", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projectedSwipe_opening_the_app_during_the_drive_forgets_the_swipe() {
        val svc = playingInProjection()
        svc.pauseAndSwipe()
        openedAndLeft()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("the person has opened the app again since the swipe", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projectedSwipe_opening_the_app_after_a_failed_read_forgets_the_swipe() {
        val svc = swipedAndTheAnswerMissingAtTheMark()
        openedAndLeft()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("the person has opened the app again since the swipe", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projectedSwipe_requires_readable_zero_even_after_the_last_controller_leaves() {
        val svc = playingInProjection()
        val car = attachCarController(svc, callOnConnect = true)
        waitForCar("controller read") { !app.graph.car.protection.value.awaitingConnectRead }
        svc.pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        broadcastAutoState(null)
        assertTrue(app.graph.car.protection.value.unreadableWithController)
        detachCarController(svc, car)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("a stale zero cannot prove departure while unreadable", shadowOf(svc).isStoppedBySelf)
        broadcastAutoState(CarPresence.NATIVE)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("native is not a zero", shadowOf(svc).isStoppedBySelf)
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertTrue("a readable zero after controller loss clears the player", shadowOf(svc).isStoppedBySelf)
    }

    // What a phone leaving a car can meet: the last controller goes, the read that asks for is
    // slow, and Android Auto says "not connected" meanwhile. The stop is late by that read, not lost.
    @Test
    fun projectedSwipe_not_connected_told_while_the_leaving_controllers_read_is_held_still_stops() {
        val svc = playingInProjection()
        val car = attachCarController(svc, callOnConnect = true)
        waitForCar("controller read") { !app.graph.car.protection.value.awaitingConnectRead }
        svc.pauseAndSwipe()
        carReadsFinished()
        val beforeReads = app.graph.car.reads
        val gate = TestAutoProvider.enqueueGate(CarPresence.PROJECTION)
        detachCarController(svc, car)
        assertTrue("the leaving controller's read is held", gate.started.await(4, TimeUnit.SECONDS))
        // Not broadcastAutoState: it would wait for the held read.
        TestAutoProvider.answer = CarPresence.NOT_CONNECTED
        app.sendBroadcast(Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("nothing has said yet that the car is gone", shadowOf(svc).isStoppedBySelf)
        gate.release.countDown()
        carReadsFinished()
        waitForCar("the held read and the broadcast's own") { app.graph.car.reads >= beforeReads + 2 }
        shadowOf(Looper.getMainLooper()).idleFor(4_900, TimeUnit.MILLISECONDS)
        assertFalse("five seconds for a quick replug, from the departure as read", shadowOf(svc).isStoppedBySelf)
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertTrue("a departure read late must still clear the player", shadowOf(svc).isStoppedBySelf)
    }

    @Test
    fun projectedSwipe_awaits_fresh_controller_read_through_a_binding_gap() {
        val svc = playingInProjection()
        svc.pauseAndSwipe()
        val car = attachCarController(svc, callOnConnect = true)
        waitForCar("initial controller read") { !app.graph.car.protection.value.awaitingConnectRead }
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        val gate = TestAutoProvider.enqueueGate(CarPresence.NOT_CONNECTED)
        val next = attachCarController(svc, callOnConnect = true, uid = 10_126)
        assertTrue("fresh query held", gate.started.await(4, TimeUnit.SECONDS))
        detachCarController(svc, car)
        detachCarController(svc, next)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("await the new connection's answer even across a gap", shadowOf(svc).isStoppedBySelf)
        gate.release.countDown()
        waitForCar("fresh zero") { !app.graph.car.protection.value.awaitingConnectRead }
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertTrue("fresh zero after the gap must release the stop", shadowOf(svc).isStoppedBySelf)
    }

    @Test
    fun projectedSwipe_rechecks_departure_after_a_held_headset_key() {
        val svc = playingInProjection()
        svc.pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        val interval = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
        shadowOf(Looper.getMainLooper()).idleFor(5_000 - interval / 2, TimeUnit.MILLISECONDS)
        val session = svc.inside().session
        val callback = svc.inside().callback
        val toggle = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        )
        callback.onMediaButtonEvent(session, testHeadsetController(), toggle)
        shadowOf(Looper.getMainLooper()).idleFor(interval / 2 + 1, TimeUnit.MILLISECONDS)
        assertFalse("key dispatch is still pending", shadowOf(svc).isStoppedBySelf)
        broadcastAutoState(null)
        shadowOf(Looper.getMainLooper()).idleFor(interval, TimeUnit.MILLISECONDS)
        assertFalse("no readable zero when the held key resolves", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projectedSwipe_controller_fallback_alone_is_not_a_confirmed_projection() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(null)
        val svc = signedInServiceWithSharingReady()
        val car = attachCarController(svc, callOnConnect = true)
        waitForCar("controller fallback") { app.graph.car.protection.value.unreadableWithController }
        assertTrue(app.graph.car.state.value.connected)
        svc.pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        detachCarController(svc, car)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("a controller by itself cannot supply the initial two", shadowOf(svc).isStoppedBySelf)
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projectedSwipe_does_not_arm_over_a_play_preparing_or_stop_over_a_new_one() {
        val svc = playingInProjection()
        val gate = org.medianexus.music.update.InstallGate.app
        val before = gate.playAsked()
        try {
            svc.pauseAndSwipe()
        } finally {
            gate.playSettled(before)
        }
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertFalse("Play in preparation at swipe", shadowOf(svc).isStoppedBySelf)

        broadcastAutoState(CarPresence.PROJECTION)
        svc.pauseAndSwipe()
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        val after = gate.playAsked()
        try {
            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            assertFalse("Play in preparation at stop", shadowOf(svc).isStoppedBySelf)
        } finally {
            gate.playSettled(after)
        }
        svc.freshSwipeAndUnplug()
    }

    @Test
    fun projection_with_controller_gap_at_onTaskRemoved_carries_on_without_pausing_or_stopping() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.PROJECTION)
        assertTrue("CarPresence must report PROJECTION before swipe", app.graph.car.state.value.connected)
        val svc = signedInServiceWithSharingReady()
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        startLocalPlayback(svc)
        assertTrue("no car controller listed during gap at swipe", session.connectedControllers.isEmpty())

        svc.onTaskRemoved(null)
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)

        assertTrue("active PROJECTION at onTaskRemoved must keep playback running across controller gap", exo.playWhenReady)
        assertFalse("active PROJECTION at onTaskRemoved must not stop service", shadowOf(svc).isStoppedBySelf)
        assertNull("no leaving save when carInCharge() at onTaskRemoved", saves.poll())
    }

    @Test
    fun aa_connect_with_in_flight_provider_read_holds_swipe_stop_until_answer_arrives() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // Hold the fresh CarPresence provider read triggered by AA connecting so CarPresence.state
        // is still NOT_CONNECTED when the 2.5 s swipe-stop boundary fires.
        val readStarted = LinkedBlockingQueue<Unit>()
        val readGate = CountDownLatch(1)
        TestAutoProvider.queryStarted = readStarted
        TestAutoProvider.holdQuery = readGate
        TestAutoProvider.answer = CarPresence.PROJECTION
        attachCarController(svc, callOnConnect = true)
        assertNotNull("fresh CarPresence read must be in flight", readStarted.poll(4, TimeUnit.SECONDS))
        assertFalse("CarPresence state is still NOT_CONNECTED while fresh read is held", app.graph.car.state.value.connected)

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        try {
            assertFalse(
                "pending swipe stop must wait for an in-flight fresh CarPresence read after AA connects",
                shadowOf(svc).isStoppedBySelf,
            )
        } finally {
            readGate.countDown()
            TestAutoProvider.holdQuery = null
            TestAutoProvider.queryStarted = null
        }

        // Fresh read resolves to PROJECTION -> still alive; unplugging to NOT_CONNECTED stops it.
        waitForCar("PROJECTION after fresh read completes") { app.graph.car.state.value.connected }
        assertFalse("service remains alive once fresh read confirms PROJECTION", shadowOf(svc).isStoppedBySelf)
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        val stopUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < stopUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue("confirmed NOT_CONNECTED after fresh read stops paused service", shadowOf(svc).isStoppedBySelf)
    }

    // ---- R-CAR round-1 MUST 1, MUST 2, MUST 3 deterministic timing tests -------------------

    @Test
    fun must1_aa_connect_before_swipe_with_held_read_keeps_playing_when_projection_confirms() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        startLocalPlayback(svc)

        // AA connects just before swipe while its fresh PROJECTION query is held.
        val gate = TestAutoProvider.enqueueGate(CarPresence.PROJECTION)
        attachCarController(svc, callOnConnect = true)
        assertTrue("fresh query must be in flight before swipe", gate.started.await(4, TimeUnit.SECONDS))
        assertFalse("provider has not answered PROJECTION yet", app.graph.car.state.value.connected)

        svc.onTaskRemoved(null)
        assertTrue("playback must stay uninterrupted while pre-swipe car read is held", exo.playWhenReady)

        // Fresh read confirms PROJECTION: playback keeps going, zero leaving save, zero stop.
        gate.release.countDown()
        waitForCar("PROJECTION confirmed") { app.graph.car.state.value.connected }
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)

        assertTrue("playback must remain playing after PROJECTION confirms", exo.playWhenReady)
        assertFalse("service must not stop after PROJECTION confirms", shadowOf(svc).isStoppedBySelf)
        assertNull("no leaving save may be sent when pre-swipe AA confirms PROJECTION", saves.poll())
    }

    @Test
    fun must1_aa_connect_before_swipe_while_paused_stops_when_held_read_returns_not_connected() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        assertFalse("player starts paused", exo.playWhenReady)

        // AA connects just before swipe while paused; its query is held and will answer NOT_CONNECTED.
        val gate = TestAutoProvider.enqueueGate(CarPresence.NOT_CONNECTED)
        attachCarController(svc, callOnConnect = true)
        assertTrue("fresh query must be in flight before swipe", gate.started.await(4, TimeUnit.SECONDS))

        syncClockAndIdle()
        svc.onTaskRemoved(null)
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertFalse("service must wait while pre-swipe car read is still held", shadowOf(svc).isStoppedBySelf)

        // Release to NOT_CONNECTED (stale controller still listed) -> swipe completes and stops cleanly.
        val beforeReads = app.graph.car.reads
        gate.release.countDown()
        waitForCar("NOT_CONNECTED read completed") { app.graph.car.reads > beforeReads }
        val stopUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_600)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < stopUntil) {
            syncClockAndIdle()
            Thread.sleep(15)
        }
        assertTrue(
            "paused service with pre-swipe AA connect resolving to NOT_CONNECTED must stop cleanly",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun must2_older_negative_query_cannot_clear_wait_for_newer_aa_connection() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // Start an older query (gate1 -> NOT_CONNECTED) BEFORE the new AA connection arrives.
        val gate1 = TestAutoProvider.enqueueGate(CarPresence.NOT_CONNECTED)
        app.sendBroadcast(Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("older query must be blocked in provider", gate1.started.await(4, TimeUnit.SECONDS))

        // Queue a newer query (gate2 -> PROJECTION) behind gate1 and connect AA during the swipe wait.
        val gate2 = TestAutoProvider.enqueueGate(CarPresence.PROJECTION)
        attachCarController(svc, callOnConnect = true)

        // Hit the 2.5 s swipe boundary while both queries are still held.
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse("service must wait while queries are held", shadowOf(svc).isStoppedBySelf)

        // Release ONLY the older negative query; wait until gate2 begins (proving gate1 finished).
        val readsBeforeGate1 = app.graph.car.reads
        gate1.release.countDown()
        assertTrue("newer query must start right after older query finishes", gate2.started.await(4, TimeUnit.SECONDS))
        waitForCar("older query counted") { app.graph.car.reads > readsBeforeGate1 }
        val afterGate1 = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
        while (System.nanoTime() < afterGate1) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse(
            "an older NOT_CONNECTED query started before a newer AA connection must NOT stop the service while the newer query is still held " +
                "(protection=${app.graph.car.protection.value} reads=${app.graph.car.reads})",
            shadowOf(svc).isStoppedBySelf,
        )

        // Release the newer PROJECTION query -> stays alive; later NOT_CONNECTED stops it.
        gate2.release.countDown()
        waitForCar("PROJECTION confirmed") { app.graph.car.state.value.connected }
        assertFalse("service stays alive once newer query confirms PROJECTION", shadowOf(svc).isStoppedBySelf)

        broadcastAutoState(CarPresence.NOT_CONNECTED)
        val stopUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < stopUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue("confirmed NOT_CONNECTED after PROJECTION stops the paused service", shadowOf(svc).isStoppedBySelf)
    }

    @Test
    fun must2_newer_connection_resolving_to_unchanged_not_connected_still_stops() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // AA connects; its fresh query is held and will answer unchanged NOT_CONNECTED.
        val gate = TestAutoProvider.enqueueGate(CarPresence.NOT_CONNECTED)
        attachCarController(svc, callOnConnect = true)
        assertTrue("fresh query must be held", gate.started.await(4, TimeUnit.SECONDS))

        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse("service must wait while fresh query is held", shadowOf(svc).isStoppedBySelf)

        val beforeReads = app.graph.car.reads
        gate.release.countDown()
        waitForCar("unchanged NOT_CONNECTED completed") { app.graph.car.reads > beforeReads }
        val stopUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (!shadowOf(svc).isStoppedBySelf && System.nanoTime() < stopUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        assertTrue(
            "when the newer connection's own query confirms unchanged NOT_CONNECTED, the deferred stop must proceed",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun must3_headset_play_in_double_tap_interval_survives_departure_until_play_dispatches() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val exo = ReflectionHelpers.getField<androidx.media3.exoplayer.ExoPlayer>(svc, "exo")
        val headset = testHeadsetController()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        // AA projects past the 2.5 s boundary so service is paused and awaiting departure.
        TestAutoProvider.answer = CarPresence.PROJECTION
        attachCarController(svc, callOnConnect = true)
        waitForCar("PROJECTION") { app.graph.car.state.value.connected }
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse("service stays alive while projected", shadowOf(svc).isStoppedBySelf)

        // Legacy headset Play/Pause key down arrives (Media3 holds dispatch for getDoubleTapTimeout()).
        val toggle = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        )
        callback.onMediaButtonEvent(session, headset, toggle)
        shadowOf(Looper.getMainLooper()).idle()

        // Car unplugs BEFORE the double-tap timeout elapses: stop must wait for key dispatch!
        val interval = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
        shadowOf(Looper.getMainLooper()).idleFor(interval / 2, TimeUnit.MILLISECONDS)
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(
            "car departure during Media3's headset double-tap interval must not stop the service before Play dispatches",
            shadowOf(svc).isStoppedBySelf,
        )

        // Media3 resolves the single tap to Play before the reservation settles.
        exo.playWhenReady = true
        shadowOf(Looper.getMainLooper()).idleFor(interval + 50, TimeUnit.MILLISECONDS)
        assertFalse("real Play resolving after double-tap interval must keep service alive", shadowOf(svc).isStoppedBySelf)
        assertTrue("playback must stay playing", exo.playWhenReady)
    }

    @Test
    fun must3_headset_key_yielding_no_play_still_stops_after_double_tap_interval() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        installAutoProvider(CarPresence.NOT_CONNECTED)
        val svc = signedInServiceWithSharingReady()
        val session = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession>(svc, "session")
        val callback = ReflectionHelpers.getField<MediaLibraryService.MediaLibrarySession.Callback>(svc, "callback")
        val headset = testHeadsetController()
        startLocalPlayback(svc)
        val blocker = CountDownLatch(1)
        holdSave = blocker

        svc.onTaskRemoved(null)
        assertNotNull("swipe save must be in flight", awaitWhileSyncingMain(saveStarted, 4_000))

        TestAutoProvider.answer = CarPresence.PROJECTION
        attachCarController(svc, callOnConnect = true)
        waitForCar("PROJECTION") { app.graph.car.state.value.connected }
        shadowOf(Looper.getMainLooper()).idleFor(2_600, TimeUnit.MILLISECONDS)
        blocker.countDown()
        val drainUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
        while (System.nanoTime() < drainUntil) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse("service stays alive while projected", shadowOf(svc).isStoppedBySelf)

        val toggle = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        )
        callback.onMediaButtonEvent(session, headset, toggle)
        shadowOf(Looper.getMainLooper()).idle()

        val interval = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
        shadowOf(Looper.getMainLooper()).idleFor(interval / 2, TimeUnit.MILLISECONDS)
        broadcastAutoState(CarPresence.NOT_CONNECTED)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("still held during double-tap interval", shadowOf(svc).isStoppedBySelf)

        // Interval finishes with NO Play dispatched (double-tap / ignored key / Pause) -> must stop now.
        shadowOf(Looper.getMainLooper()).idleFor(interval + 50, TimeUnit.MILLISECONDS)
        assertTrue(
            "once headset double-tap interval settles with no Play, deferred swipe stop must fire",
            shadowOf(svc).isStoppedBySelf,
        )
    }

    @Test
    fun delayed_autoplay_found_notifies_songMovedOn_when_resuming() {
        val source = File("src/main/kotlin/org/medianexus/music/playback/PlaybackService.kt").readText()
        val foundBlock = source.substringAfter("found = { seed, songs, resume ->").substringBefore("intent = { player.intent }")
        assertTrue(
            "delayed autoplay found block must call songMovedOn() when resume advances the cursor",
            foundBlock.contains("player.carriedOn(seed, songs, resume)") &&
                foundBlock.contains("resume") &&
                foundBlock.contains("songMovedOn()"),
        )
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

    private val headset = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
        "com.example.headset", 4_321, 10_124, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION, 0, true, Bundle.EMPTY, true,
    )
    private val account get() = checkNotNull(app.graph.accounts.state.value)
    private val data get() = account.account.dirs.data

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!done()) {
            syncClockAndIdle()
            check(System.nanoTime() < end) { what }
            Thread.sleep(10)
        }
    }

    private fun heldService(held: CompletableDeferred<Unit>, saved: Boolean = true): PlaybackService {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        shadowOf(app.packageManager).setPackagesForUid(10_124, headset.packageName)
        val svc = signedInServiceWithSharingReady(held)
        assertTrue(svc.inside().player.queue.isEmpty)
        if (saved) {
            val files = account.queueFiles
            app.graph.queueSaver.save(files, SavedQueue(listOf(songA, songB), listOf(0, 1), 1, 12.5), token = 71)
            runBlocking { checkNotNull(app.graph.queueSaver.markLink(files, 71, "move", "pc") { true }) }
        }
        return svc
    }

    @Suppress("DEPRECATION")
    private fun requestPlay(inside: PlaybackService.Inside) = with(inside) {
        assertEquals(0, callback.onPlayerCommandRequest(session, headset, Player.COMMAND_PLAY_PAUSE))
        callback.onPlaybackResumption(session, headset, true)
    }

    private fun checkpoint(svc: PlaybackService): SavedQueue {
        ReflectionHelpers.callInstanceMethod<Unit>(svc, "save")
        runBlocking { app.graph.queueSaver.flush() }
        return olderRead(data)
    }

    @Test
    fun coldPlayClaimsWhenCarriedAndPublishesTheOriginalPressTime() {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held)
        val inside = svc.inside()
        val before = System.currentTimeMillis() / 1000
        val request = requestPlay(inside)
        val after = System.currentTimeMillis() / 1000
        until("press and restore must be in different seconds") { System.currentTimeMillis() / 1000 > after }
        assertFalse(request.isDone)
        held.complete(Unit)
        until("resumption reply") { request.isDone }
        val answer = request.get()
        assertEquals("pc", checkpoint(svc).taken)
        assertNull(saveStarted.poll())
        inside.player.setMediaItems(answer.mediaItems, answer.startIndex, answer.startPositionMs)
        inside.player.prepare()
        inside.player.play()
        assertTrue(inside.exo.playWhenReady)
        assertNull(checkpoint(svc).taken)
        val payload = checkNotNull(awaitWhileSyncingMain(saves, 7_000))
        assertTrue((payload.getValue("claimed_at") as JsonPrimitive).long in before..after)
        assertEquals(JsonPrimitive(songB.id), payload.getValue("queue").jsonObject["current"])
        assertNotNull(olderRead(data).sharingClaim)
    }

    @Test
    fun probingAndOvertakenPlayLeaveTheRestoredQueueWithThePc() {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held)
        val inside = svc.inside()
        val probe = inside.callback.onPlaybackResumption(inside.session, headset, false)
        val request = requestPlay(inside)
        Choices.take()
        held.complete(Unit)
        until("both answers") { probe.isDone && request.isDone }
        assertTrue(probe.get().mediaItems.isNotEmpty())
        assertTrue(runCatching { request.get() }.exceptionOrNull()?.cause is UnsupportedOperationException)
        val later = inside.callback.onPlaybackResumption(inside.session, headset, true)
        until("second answer") { later.isDone }
        val answer = later.get()
        Choices.take() // even after staging, before Media3 hands the items back
        inside.player.setMediaItems(answer.mediaItems, answer.startIndex, answer.startPositionMs)
        assertEquals("pc", checkpoint(svc).taken)
        assertNull(ReflectionHelpers.getField<Any?>(svc, "queueSharingClaim"))
        assertNull(awaitWhileSyncingMain(saveStarted, 250))
    }

    @Test
    fun failedColdPlayMakesNoChoice() {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held, saved = false)
        val request = requestPlay(svc.inside())
        held.complete(Unit)
        until("empty queue reply") { request.isDone }
        assertTrue(runCatching { request.get() }.exceptionOrNull()?.cause is UnsupportedOperationException)
        assertNull(ReflectionHelpers.getField<Any?>(svc, "queueSharingClaim"))
        assertNull(awaitWhileSyncingMain(saveStarted, 250))
    }

    @Test
    fun aWorkerHeldUntilAfterHandOnCannotRestoreTheRetiredClaim() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val shared = checkNotNull(account.sharingQueue)
        val step = checkNotNull(account.queueStep)
        val here = checkNotNull(step.here)
        val sending = ReflectionHelpers.getField<Mutex>(shared, "sending")
        until("take the writer's turn") { sending.tryLock() }
        val ids = AtomicLong()
        ReflectionHelpers.setField(shared, "random", object : java.security.SecureRandom() {
            override fun nextLong() = ids.incrementAndGet()
        })
        var observations = 0
        try {
            svc.inside().player.play(listOf(songA, songB), 0, "Harbour", playNow = false)
            assertNull(checkpoint(svc).sharingClaim)
            HostFence.retire(71)
            ReflectionHelpers.callInstanceMethod<Unit>(
                svc, "handOnLinkQueue", ReflectionHelpers.ClassParameter.from(String::class.java, "pc"),
            )
            until("hand-on completed") { ReflectionHelpers.getField<Any?>(svc, "linkMark") == null }
            assertEquals("pc", olderRead(data).taken)
            step.here = object : QueueHere by here {
                override fun sharingState() = here.sharingState().also { observations++ }
            }
        } finally {
            sending.unlock()
        }
        until("queued worker observed marked player") { observations > 0 }
        shared.changed()
        until("next turn after queued save") { observations > 1 }
        val kept = checkpoint(svc)
        assertFalse("sharing_claim" in rawPlace(data))
        assertEquals("pc", kept.taken)
        assertNull(kept.sharingClaim)
        assertEquals("no new identity for a retired choice", 0L, ids.get())
        assertNull(saveStarted.poll())
        val stale = SavedSharingClaim(JsonObject(emptyMap()), 33uL, JsonObject(emptyMap()))
        assertFalse(here.keepSharing(checkNotNull(here.sharingState()).revision, stale))
        step.here = here
        val inside = svc.inside()
        assertEquals(0, inside.callback.onPlayerCommandRequest(inside.session, headset, Player.COMMAND_PLAY_PAUSE))
        inside.player.play()
        assertNotNull(awaitWhileSyncingMain(saves, 7_000))
        val fresh = olderRead(data)
        assertNull(fresh.taken)
        assertNotNull(fresh.sharingClaim)
    }

    @Test
    fun retirementWhileCreatingTheClaimStillStopsTheMainThreadWrite() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val shared = checkNotNull(account.sharingQueue)
        val step = checkNotNull(account.queueStep)
        val here = checkNotNull(step.here)
        val minted = AtomicLong()
        ReflectionHelpers.setField(shared, "random", object : java.security.SecureRandom() {
            override fun nextLong(): Long {
                HostFence.retire(72)
                return minted.incrementAndGet()
            }
        })
        var observedAfter = false
        step.here = object : QueueHere by here {
            override fun sharingState() = here.sharingState().also { observedAfter = minted.get() > 0 }
        }
        svc.inside().player.play(listOf(songA, songB), 0, "Harbour", playNow = false)
        until("choice made before retirement") { minted.get() > 0 }
        shared.changed()
        until("worker passed the main-thread check") { observedAfter }
        assertNull(checkpoint(svc).sharingClaim)
        assertNull(ReflectionHelpers.getField<Any?>(svc, "queueSharingClaim"))
    }

    @Test
    fun aRestartWithTheOldCheckpointDoesNotSendItBeforeThePcReconnects() {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held, saved = false)
        val owner = checkNotNull(app.graph.nexus?.sharingSession?.value).owner
        val pending = Core.nexusSharing(buildJsonObject {
            put("step", "saved_queue")
            put("work", buildJsonObject {
                put("kind", "chose")
                put("at", System.currentTimeMillis() / 1000 - 30)
                put("revision", 0)
            })
        }).jsonObject
        val claim = SavedSharingClaim(owner, 44uL, pending, app.graph.settings.value.syncOffs)
        val old = SavedQueue(listOf(songA, songB), listOf(0, 1), 1, 12.5, taken = "pc", sharingClaim = claim)
        app.graph.queueSaver.save(account.queueFiles, old)
        runBlocking { app.graph.queueSaver.flush() }
        assertEquals(claim, olderRead(data).sharingClaim)
        held.complete(Unit)
        until("restored taken queue") { !svc.inside().player.queue.isEmpty }
        assertNull(ReflectionHelpers.getField<Any?>(svc, "queueSharingClaim"))
        assertNull(awaitWhileSyncingMain(saveStarted, 1_000))
        assertEquals("pc", checkpoint(svc).taken)
        assertNull(olderRead(data).sharingClaim)
    }

    // The main looper only runs when the test turns it. Order comes from the gates below.
    private fun turnUntil(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!done()) {
            check(System.nanoTime() < deadline) { what }
            syncClockAndIdle()
            Thread.yield()
        }
    }

    private fun playAnswer(inside: PlaybackService.Inside, answer: MediaSession.MediaItemsWithStartPosition) {
        inside.player.setMediaItems(answer.mediaItems, answer.startIndex, answer.startPositionMs)
        androidx.media3.common.util.Util.handlePlayButtonAction(inside.player)
        assertTrue(inside.exo.playWhenReady)
    }

    private fun currentPress(): org.medianexus.music.sync.NexusQueue.Press? {
        val local = ReflectionHelpers.getField<Any>(account.sharingQueue, "localChoice")
        return ReflectionHelpers.getField(local, "press")
    }

    private fun assertPublished(svc: PlaybackService, elapsed: Long, expected: Song = songB) {
        val press = checkNotNull(currentPress())
        assertEquals(elapsed, press.elapsed)
        assertNull(checkpoint(svc).taken)
        val payload = checkNotNull(awaitWhileSyncingMain(saves, 7_000))
        assertEquals(press.at, (payload.getValue("claimed_at") as JsonPrimitive).long)
        assertEquals(JsonPrimitive(expected.id), payload.getValue("queue").jsonObject["current"])
        assertNotNull(olderRead(data).sharingClaim)
    }

    @Test fun roundTwoPlays() = failedPlayThenAnother(stop = false)
    @Test fun roundStopBeatsTheFailureHelper() = failedPlayThenAnother(stop = true)

    private fun failedPlayThenAnother(stop: Boolean) {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held)
        val inside = svc.inside()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        var arrived = 0
        val loser = requestPlay(inside)
        val firstTicket = Choices.latest
        svc.resumptionWaited = { ticket ->
            arrived++
            if (ticket == firstTicket) first.await() else second.await()
        }
        var fallback = false
        // MediaSessionImpl 1.11.1 runs this listener inline on the application looper.
        loser.addListener({
            if (runCatching { loser.get() }.isFailure) {
                androidx.media3.common.util.Util.handlePlayButtonAction(inside.player)
                fallback = true
            }
        }, { it.run() })
        syncClockAndIdle()
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        val at = SystemClock.elapsedRealtime()
        val winner = if (stop) null else requestPlay(inside)
        if (stop) inside.player.stop()
        held.complete(Unit)
        turnUntil("restore and waiters") { arrived == if (stop) 1 else 2 }
        assertEquals("pc", checkpoint(svc).taken)
        first.complete(Unit)
        turnUntil("losing Play fallback") { fallback }
        val playedOnFailure = inside.exo.playWhenReady
        assertNull(currentPress())
        if (winner != null) {
            second.complete(Unit)
            turnUntil("winning Play") { winner.isDone }
            playAnswer(inside, winner.get())
            assertNull("winner must own the restored queue", checkpoint(svc).taken)
            assertPublished(svc, at)
        } else {
            assertEquals("pc", checkpoint(svc).taken)
        }
        assertFalse("a failed request must not start the restored player", playedOnFailure)
    }

    @Test @Config(sdk = [31]) fun roundDirectPlay() = directAfterRestore(play = true)
    @Test @Config(sdk = [31]) fun roundDirectPause() = directAfterRestore(play = false)

    @Suppress("DEPRECATION")
    private fun directAfterRestore(play: Boolean) {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held)
        val inside = svc.inside()
        val at = SystemClock.elapsedRealtime()
        assertEquals(0, inside.callback.onPlayerCommandRequest(inside.session, headset, Player.COMMAND_PLAY_PAUSE))
        val link = ReflectionHelpers.getField<LinkSide>(svc, "linkSide")
        val observed = link.capture().gate.press
        // The foreground decision on 31/32 returns after restore, so no resumption is requested.
        held.complete(Unit)
        turnUntil("restored current item") { inside.player.currentMediaItem != null }
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        if (play) {
            androidx.media3.common.util.Util.handlePlayButtonAction(inside.player)
            assertTrue(inside.exo.playWhenReady)
            assertNull(checkpoint(svc).taken)
            assertEquals(observed, link.capture().gate.press)
            assertPublished(svc, at)
        } else {
            inside.player.pause()
            assertFalse(inside.exo.playWhenReady)
            assertEquals("pc", checkpoint(svc).taken)
            assertNull(currentPress())
        }
    }

    @Test fun roundProfileOpensBeforeHandback() = profileOpening(before = true)
    @Test fun roundProfileOpensAfterHandback() = profileOpening(before = false)
    @Test fun roundPlayBeforeAttachmentAndOpening() = profileOpening(before = false, unattached = true)

    private fun profileOpening(before: Boolean, unattached: Boolean = false) {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held)
        val inside = svc.inside()
        val profile = checkNotNull(account.sharingProfile)
        val lock = holdProfileOpening()
        val era = ReflectionHelpers.getField<Any>(svc, "era")
        val at = SystemClock.elapsedRealtime()
        var locked = true
        try {
            if (unattached) ReflectionHelpers.setField(svc, "era", null)
            val request = try { requestPlay(inside) } finally { ReflectionHelpers.setField(svc, "era", era) }
            held.complete(Unit)
            turnUntil("resumption staged") { request.isDone }
            assertFalse(profile.cutOver)
            ShadowSystemClock.advanceBy(Duration.ofMillis(100))
            if (!before) playAnswer(inside, request.get())
            lock.unlock()
            locked = false
            runBlocking { profile.open() }
            assertTrue(profile.cutOver)
            if (before) playAnswer(inside, request.get())
            checkNotNull(account.sharingQueue).changed() // AccountGraph.watchSharing after open
            assertNotNull("a startup press must survive profile opening", currentPress())
            assertPublished(svc, at)
        } finally {
            if (locked) lock.unlock()
        }
    }

    @Test
    fun roundDelayedHandOnCannotTakeANewerSong() {
        assumeTrue(BuildConfig.NEXUS_ONE_HOST)
        val svc = signedInServiceWithSharingReady()
        val inside = svc.inside()
        val side = ReflectionHelpers.getField<LinkSide>(svc, "linkSide")
        val sending = ReflectionHelpers.getField<Mutex>(account.sharingQueue, "sending")
        turnUntil("writer held") { sending.tryLock() }
        val at: Long
        try {
            inside.player.play(listOf(songA), 0, "First")
            HostFence.retire(81)
            inside.player.pause()
            assertFalse(inside.exo.playWhenReady)
            val posted = Runnable { side.handedOn("pc") }
            at = SystemClock.elapsedRealtime()
            inside.player.play(listOf(songB), 0, "Newer")
            assertTrue(inside.exo.playWhenReady)
            posted.run()
            turnUntil("mark settled") { ReflectionHelpers.getField<Any?>(svc, "linkMark") == null }
            val saved = checkpoint(svc)
            assertEquals(songB.id, saved.songs.single().id)
            assertNull("a late callback marked the newer song", saved.taken)
        } finally {
            sending.unlock()
        }
        assertPublished(svc, at)
    }

    @Test
    fun roundRefusedForegroundLeavesThePcInCharge() {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held)
        var refusals = 0
        svc.foreground = object : PlaybackService.Foreground {
            override fun isIn() = false
            override fun enter(notification: android.app.Notification) {
                refusals++
                throw IllegalStateException("no foreground")
            }
            override fun leave() = Unit
        }
        val inside = svc.inside()
        val request = requestPlay(inside)
        held.complete(Unit)
        turnUntil("resumption answer") { request.isDone }
        val answer = request.get()
        inside.player.setMediaItems(answer.mediaItems, answer.startIndex, answer.startPositionMs)
        val before = refusals
        androidx.media3.common.util.Util.handlePlayButtonAction(inside.player)
        assertTrue(refusals > before)
        assertFalse(inside.exo.playWhenReady)
        assertEquals("pc", checkpoint(svc).taken)
        assertNull(currentPress())
    }

    @Test
    fun roundHandbackCreditsOneLinkPressAndOneClaim() {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held)
        val inside = svc.inside()
        val link = ReflectionHelpers.getField<LinkSide>(svc, "linkSide")
        val minted = AtomicLong()
        ReflectionHelpers.setField(account.sharingQueue, "random", object : java.security.SecureRandom() {
            override fun nextLong() = minted.incrementAndGet()
        })
        val at = SystemClock.elapsedRealtime()
        val request = requestPlay(inside)
        val observed = checkNotNull(link.capture().gate.press)
        held.complete(Unit)
        turnUntil("resumption answer") { request.isDone }
        playAnswer(inside, request.get())
        assertEquals("one link press", observed, link.capture().gate.press)
        assertPublished(svc, at)
        assertEquals(1L, minted.get())
        assertEquals(1uL, olderRead(data).sharingClaim?.choice)
    }

    private fun holdProfileOpening(): Mutex {
        // Reopen the real, already-seeded account file. Hold the same lock as open().
        val profile = checkNotNull(account.sharingProfile)
        val lock = ReflectionHelpers.getField<Mutex>(profile, "transition")
        turnUntil("profile lock") { lock.tryLock() }
        val phase = ReflectionHelpers.getField<Any>(profile, "phase")
        ReflectionHelpers.setField(profile, "phase", checkNotNull(phase.javaClass.enumConstants).single { it.toString() == "UNOPENED" })
        return lock
    }

    @Test fun loadedPlayWhileProfileOpens() = loadedChoice(selectSong = false)
    @Test fun loadedSelectionWhileProfileOpens() = loadedChoice(selectSong = true)

    private fun loadedChoice(selectSong: Boolean) {
        val held = CompletableDeferred<Unit>()
        val svc = heldService(held)
        val inside = svc.inside()
        val profile = checkNotNull(account.sharingProfile)
        val lock = holdProfileOpening()
        val at: Long
        try {
            held.complete(Unit)
            turnUntil("marked queue restored") { account.queueStep?.here?.sharingState() != null }
            assertEquals("pc", checkpoint(svc).taken)
            val queue = inside.player.queue
            assertEquals(songB.id, queue.current()?.id)
            assertFalse(inside.exo.playWhenReady)
            at = SystemClock.elapsedRealtime()
            if (selectSong) {
                val ticket = inside.player.beginStart()
                ShadowSystemClock.advanceBy(Duration.ofMillis(100))
                val next = inside.player.prepare(listOf(songA), 0, "New choice", shuffle = false)
                assertTrue(inside.player.playFor(ticket, next))
            } else {
                val screens = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                    app.packageName, android.os.Process.myPid(), android.os.Process.myUid(),
                    androidx.media3.common.MediaLibraryInfo.VERSION_INT, 0, false, Bundle.EMPTY, true,
                )
                val args = Bundle().apply {
                    putString("control", AppCommands.Control.PLAY.name)
                    AppCommands.aim(this, UpNext(revision = queue.revision, currentEntry = checkNotNull(queue.currentUid())))
                }
                val answer = inside.callback.onCustomCommand(inside.session, screens, AppCommands.CONTROL_HERE, args)
                assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, answer.get().resultCode)
            }
            assertTrue(inside.exo.playWhenReady)
            assertTrue(profile.opening)
            assertNull(checkpoint(svc).taken)
            assertNull(saveStarted.poll())
            ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        } finally {
            lock.unlock()
        }
        runBlocking { profile.open() }
        assertTrue(profile.cutOver)
        checkNotNull(account.sharingQueue).changed()
        assertNotNull("a loaded choice must survive profile opening", currentPress())
        assertPublished(svc, at, if (selectSong) songA else songB)
    }

    private companion object {
        const val READY =
            """{"ready":{"place":"01010101010101010101010101010101","places":[{"place":"01010101010101010101010101010101","device":1,"name":"Test phone","kind":"phone","speaks":[1,1]},{"place":"02020202020202020202020202020202","device":2,"name":"Den","kind":"pc","speaks":[1,1]}],"revisions":{"record":0,"queue":0,"recent":0}}}"""
    }
}
