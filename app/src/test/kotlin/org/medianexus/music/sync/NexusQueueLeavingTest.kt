package org.medianexus.music.sync

import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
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
import kotlinx.serialization.json.int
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.medianexus.music.core.Core
import org.medianexus.music.net.PlayQueue
import org.medianexus.music.net.Song
import org.medianexus.music.net.Timed
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.nexus.HostFence
import org.medianexus.music.nexus.KeptAccount
import org.medianexus.music.nexus.KeptMusic
import org.medianexus.music.nexus.LiveUse
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.NexusKept
import org.medianexus.music.nexus.SharingSession
import org.medianexus.music.playback.PlaybackPress
import org.medianexus.music.playback.QueueFiles
import org.medianexus.music.playback.QueueSaver
import org.medianexus.music.playback.SavedQueue
import org.medianexus.music.playback.SavedSharingClaim
import org.medianexus.music.store.Account
import org.medianexus.music.store.AccountDirs
import org.medianexus.music.store.Added
import org.medianexus.music.store.SecretBox
import org.medianexus.music.store.SettingsStore
import org.medianexus.music.store.writeAtomically

/**
 * JVM tests for LEFT-PLACE on [NexusQueue] against real native [Core], [PhoneRecord], [Nexus],
 * live line (`sharingPlace != null`), and [BackendStandIn] HTTP server.
 */
class NexusQueueLeavingTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)
    @get:Rule val folder = TemporaryFolder()

    private val backend = BackendStandIn(BackendStandIn.Broken.ABSENT)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val saves = LinkedBlockingQueue<JsonObject>()
    private val saveStarted = LinkedBlockingQueue<Unit>()
    private val standInErrors = CopyOnWriteArrayList<Throwable>()
    private val queueRevision = AtomicLong(0)
    private val nowSeconds = AtomicLong(0)
    private val elapsedMs = AtomicLong(10_000L)
    @Volatile private var holdSave: CountDownLatch? = null
    @Volatile private var liveSocket: WebSocket? = null
    private lateinit var driver: Nexus
    private lateinit var session: SharingSession
    private lateinit var profile: SharingProfile
    private lateinit var player: FakeSharingPlayer
    private lateinit var step: QueueStep
    private lateinit var files: QueueFiles
    private lateinit var saver: QueueSaver
    private lateinit var queue: NexusQueue

    private val trackA = Song(id = "song-a", title = "Harbour", duration = 200)
    private val trackB = Song(id = "song-b", title = "Lanterns", duration = 180)
    private val pausePress = PlaybackPress(PlaybackPress.Kind.Transport(1), PlaybackPress.Origin.APP)
    private val seekPress = PlaybackPress(PlaybackPress.Kind.Transport(5), PlaybackPress.Origin.APP)

    @Before
    fun setUp() = runBlocking {
        HostFence.chosen()
        BackendStandIn.trust()
        nowSeconds.set(System.currentTimeMillis() / 1000)

        backend.answer = { request ->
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
                        put("account", backend.account)
                        put("ids", JsonArray(emptyList()))
                        put("count", backend.musicCount)
                        put("life", 1)
                        put("kind", "requests_queue_empty")
                    })
                    val receipt = Json.parseToJsonElement(receiptSample.bytes.decodeToString())
                        .jsonObject.getValue("done").jsonObject.getValue("receipt")
                    saveStarted.add(Unit)
                    holdSave?.await(10, TimeUnit.SECONDS)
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
                    // Self-check that core accepts this exact SaveAnswer + Receipt before answering.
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
                else -> backend.there(request)
            }
            } catch (t: Throwable) {
                standInErrors.add(t)
                throw t
            }
        }
        backend.start()

        val box = object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray) = sealed
        }
        val nexusDir = folder.newFolder("nexus")
        driver = Nexus(
            kept = NexusKept(File(nexusDir, "signin"), File(nexusDir, "device"), box),
            side = object : Nexus.Side {
                override fun handLogin(music: KeptMusic, account: KeptAccount?, generation: String) {}
                override fun notKept() {}
                override fun refused(count: String, generation: String) {}
                override fun musicForgotten(account: KeptAccount?, leaveOffline: Boolean) {}
                override fun inside(host: String): Boolean? = null
                override val permission: Boolean? = null
            },
            userAgent = "nexus-queue-leaving-test",
            appVersion = "0.9.0",
            deviceName = "Test phone",
            offlineNow = { false },
            sharingUse = { true },
            liveUse = { LiveUse(foreground = true, playing = true, steering = false) },
            oneHostLine = true,
        )
        driver.start()
        driver.press(buildJsonObject {
            put("sign_in", buildJsonObject {
                put("address", backend.address)
                put("email", "tester@example.org")
                put("password", "a password long enough")
            })
        })
        withTimeout(10_000) { driver.shown.first { it?.notice != null } }
        driver.press(buildJsonObject { put("notice_seen", buildJsonObject {}) })
        session = withTimeout(10_000) {
            driver.sharingSession.first { it != null && it.capable && it.app.verified }!!
        }
        // Wait for the live line to be placed and clock observed so sharingPlace != null & clock != null.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (driver.sharingPlace(session.scope) == null || driver.sharingClockReport(session.scope) == null) {
            if (System.nanoTime() > deadline) {
                error("live line/clock never became ready: place=${driver.sharingPlace(session.scope)} clock=${driver.sharingClockReport(session.scope)}")
            }
            Thread.sleep(20)
        }

        val dataDir = folder.newFolder("account-data")
        val cacheDir = folder.newFolder("account-cache")
        val account = Account(
            server = backend.address,
            username = "tester",
            key = session.person,
            dirs = AccountDirs(dataDir, cacheDir),
            ownsSharedRecord = true,
            nexusPerson = session.person,
        )
        val settings = SettingsStore.open(File(folder.root, "settings.json"), scope, Dispatchers.Unconfined)
        Belongs.takeOn(settings, account.key, { dataDir })
        settings.update { it.copy(sync = true, linkMyDevices = true) }

        val recordFile = File(dataDir, "shared-record.json")
        seedProfile(recordFile, session.owner)
        profile = SharingProfile(recordFile)
        profile.open()
        assertTrue("profile must be cut over", profile.cutOver)
        val added = Added(File(dataDir, "added.json"), null, Dispatchers.Unconfined)
        val record = NexusRecord(account, profile, settings, added, driver, scope, current = { true }, note = {})

        files = QueueFiles(File(dataDir, "queue.json"), File(dataDir, "queue.place.json"))
        saver = QueueSaver(scope, Dispatchers.Unconfined)
        player = FakeSharingPlayer(listOf(trackA, trackB), files, saver)
        step = QueueStep(
            save = { _, _ -> },
            saved = { Timed(PlayQueue(), null) },
            deviceId = { "01020304" },
            account = account.key,
            may = { false },
            scope = scope,
            onMain = Dispatchers.Unconfined,
        )
        step.here = player
        queue = NexusQueue(
            record = record,
            profile = profile,
            step = step,
            nexus = driver,
            scope = scope,
            files = files,
            saver = saver,
            songs = { ids, _ -> listOf(trackA, trackB).filter { it.id in ids }.associateBy { it.id } },
            playable = { true },
            sharingGeneration = { 0L },
            enabled = { true },
            now = nowSeconds::get,
            elapsed = elapsedMs::get,
        )
    }

    @After
    fun tearDown() {
        try {
            holdSave?.countDown()
            liveSocket?.close(1000, "done")
            if (::driver.isInitialized) driver.stop()
            scope.cancel()
            backend.stop()
            BackendStandIn.untrust()
            HostFence.chosen()
        } finally {
            assertTrue(
                "stand-in threw unexpected exception(s): ${standInErrors.joinToString("\n") { it.stackTraceToString() }}",
                standInErrors.isEmpty(),
            )
        }
    }

    private fun awaitAcknowledged() = runBlocking {
        val claimChoice = checkNotNull(saver.snapshot(files)?.sharingClaim).choice
        val ackDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (profile.record.acknowledgedQueueChoice(session.owner) { true } != Nexus.number(claimChoice.toString())) {
            if (System.nanoTime() > ackDeadline) error("save acknowledgement did not settle in PhoneRecord")
            Thread.sleep(15)
        }
        Thread.sleep(50)
    }

    private fun startPlayingAndWaitForFirstSave(position: Double = 5.0): JsonObject {
        player.cursor = 0
        player.position = position
        player.sounding = true
        player.taken = null
        player.writeLocal()
        val press = checkNotNull(queue.atPress(PlaybackPress.AppStart))
        queue.claimed(press)
        advanceAndPulse(3_500L)
        return checkNotNull(saves.poll(5, TimeUnit.SECONDS)) { "initial playing save did not arrive" }
            .also { awaitAcknowledged() }
    }

    private fun advanceAndPulse(deltaMs: Long) {
        elapsedMs.addAndGet(deltaMs)
        nowSeconds.addAndGet(deltaMs / 1000L)
        queue.changed()
    }

    @Test
    fun a_pause_with_the_line_up_is_saved_not_sounding_and_without_a_place() {
        val first = startPlayingAndWaitForFirstSave(position = 5.0)
        assertTrue(first.getValue("sounding").let { (it as JsonPrimitive).boolean })
        assertTrue("line is up so playing save carries place", first["place"] != null && first["place"] != JsonNull)

        // Pause press with the live line still up.
        player.sounding = false
        player.position = 18.5
        player.revision++
        player.writeLocal()
        queue.claimed(checkNotNull(queue.atPress(pausePress)))
        advanceAndPulse(3_500L)

        val paused = saves.poll(3, TimeUnit.SECONDS)
        assertNotNull("Pause save with live line up must reach the server", paused)
        assertFalse((paused!!.getValue("sounding") as JsonPrimitive).boolean)
        assertEquals(JsonNull, paused["place"])
        assertEquals(18_500, (paused.getValue("queue").jsonObject.getValue("position_ms") as JsonPrimitive).int)
    }

    @Test
    fun a_final_save_goes_out_while_paused_with_no_new_press() = runBlocking {
        val first = startPlayingAndWaitForFirstSave(position = 5.0)
        val originalClaimedAt = (first.getValue("claimed_at") as JsonPrimitive).long

        // Play on for 35 s (still inside the 60 s cadence), then pause at swipe without a press.
        elapsedMs.addAndGet(35_000L)
        nowSeconds.addAndGet(35L)
        player.position = 42.0
        player.sounding = false
        player.writeLocal()

        val job = queue.saveAtLeaving(wasPlaying = true)
        assertNotNull("final save must be launched when leaving while playing", job)
        withTimeout(5_000) { job!!.join() }

        val finalSave = saves.poll(3, TimeUnit.SECONDS)
        assertNotNull("final save must reach the server", finalSave)
        assertFalse((finalSave!!.getValue("sounding") as JsonPrimitive).boolean)
        assertEquals(JsonNull, finalSave["place"])
        assertEquals(42_000, (finalSave.getValue("queue").jsonObject.getValue("position_ms") as JsonPrimitive).int)
        assertEquals(originalClaimedAt, (finalSave.getValue("claimed_at") as JsonPrimitive).long)
    }

    @Test
    fun a_final_save_within_the_settle_of_a_seek_carries_the_seeks_place() = runBlocking {
        startPlayingAndWaitForFirstSave(position = 50.0)

        // Seek back to 12.0 s, then leave 1 s later (still inside the 3 s settle).
        elapsedMs.addAndGet(10_000L)
        nowSeconds.addAndGet(10L)
        player.position = 12.0
        player.revision++
        player.writeLocal()
        queue.claimed(checkNotNull(queue.atPress(seekPress)))
        elapsedMs.addAndGet(1_000L)
        nowSeconds.addAndGet(1L)
        player.sounding = false
        player.writeLocal()

        val job = queue.saveAtLeaving(wasPlaying = true)
        assertNotNull("final save must run for a settling seek", job)
        withTimeout(5_000) { job!!.join() }

        val finalSave = saves.poll(3, TimeUnit.SECONDS)
        assertNotNull("seek's place must be saved at leaving", finalSave)
        assertFalse((finalSave!!.getValue("sounding") as JsonPrimitive).boolean)
        assertEquals(12_000, (finalSave.getValue("queue").jsonObject.getValue("position_ms") as JsonPrimitive).int)
    }

    @Test
    fun nothing_is_saved_at_leaving_without_a_held_claim_or_with_the_fence_closed() = runBlocking {
        // Case 1: follower / pickup with no local press.
        player.taken = "other-device-rev-1"
        player.sounding = false
        player.writeLocal()
        assertNull("no claim -> nothing to wait for", queue.saveAtLeaving(wasPlaying = false))
        assertNull("no claim -> nothing sent", saves.poll(300, TimeUnit.MILLISECONDS))

        // Case 2: active claim whose HostFence was retired (handed on / overtaken).
        startPlayingAndWaitForFirstSave(position = 10.0)
        HostFence.retire(1L)
        player.position = 25.0
        player.sounding = false
        player.writeLocal()
        assertNull("fenced claim -> nothing to wait for", queue.saveAtLeaving(wasPlaying = true))
        assertNull("fenced claim -> nothing sent", saves.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun a_paused_and_saved_queue_sends_nothing_at_leaving_and_waits_for_nothing() = runBlocking {
        startPlayingAndWaitForFirstSave(position = 10.0)

        // Pause and let the Pause save settle and be acknowledged.
        player.sounding = false
        player.position = 22.0
        player.revision++
        player.writeLocal()
        queue.claimed(checkNotNull(queue.atPress(pausePress)))
        advanceAndPulse(3_500L)
        assertNotNull("Pause save must be stored first", saves.poll(3, TimeUnit.SECONDS))
        awaitAcknowledged()

        // Leave 10 s later while paused and already saved: nothing owed, nothing waited for.
        elapsedMs.addAndGet(10_000L)
        nowSeconds.addAndGet(10L)
        assertNull("nothing owed -> saveAtLeaving must return null (no wait)", queue.saveAtLeaving(wasPlaying = false))
        assertNull("paused and already saved -> no new save at leaving", saves.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun nothing_is_saved_after_the_final_save_and_calling_twice_sends_once() = runBlocking {
        startPlayingAndWaitForFirstSave(position = 5.0)
        elapsedMs.addAndGet(20_000L)
        nowSeconds.addAndGet(20L)
        player.position = 25.0
        player.sounding = false
        player.writeLocal()

        val firstJob = queue.saveAtLeaving(wasPlaying = true)
        val secondJob = queue.saveAtLeaving(wasPlaying = true)
        assertNotNull("final save must be launched", firstJob)
        withTimeout(5_000) { firstJob!!.join() }
        secondJob?.let { withTimeout(5_000) { it.join() } }

        assertNotNull("one final save must arrive", saves.poll(3, TimeUnit.SECONDS))
        // Trailing pulses and minute ticks after leaving send nothing more.
        advanceAndPulse(120_000L)
        assertNull("no second save after final save", saves.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun an_automatic_song_change_while_sounding_saves_once_with_the_new_song() {
        startPlayingAndWaitForFirstSave(position = 5.0)

        // 15 s later (well inside the 60 s refresh cadence), song changes automatically to trackB.
        elapsedMs.addAndGet(15_000L)
        nowSeconds.addAndGet(15L)
        player.cursor = 1
        player.position = 0.5
        player.sounding = true
        player.writeLocal()
        queue.songMovedOn()

        // 1 s later (inside 3 s settle): still waiting.
        advanceAndPulse(1_000L)
        assertNull("must wait ~3 s settle after automatic song change", saves.poll(250, TimeUnit.MILLISECONDS))

        // 2.5 s more (3.5 s after song change, still only 18.5 s since last save): one save with song-b.
        player.position = 3.5
        player.writeLocal()
        advanceAndPulse(2_500L)
        val movedSave = saves.poll(3, TimeUnit.SECONDS)
        assertNotNull("automatic song change must save once inside the minute cadence", movedSave)
        val q = movedSave!!.getValue("queue").jsonObject
        assertEquals("song-b", (q.getValue("current") as JsonPrimitive).content)
        assertEquals(1, (q.getValue("index") as JsonPrimitive).int)
        assertTrue((movedSave.getValue("sounding") as JsonPrimitive).boolean)

        // No second save right after.
        advanceAndPulse(10_000L)
        assertNull("must save only once per song change", saves.poll(250, TimeUnit.MILLISECONDS))
    }

    @Test
    fun a_song_change_while_following_saves_nothing() {
        player.taken = "other-device-rev-1"
        player.sounding = false
        player.writeLocal()
        queue.songMovedOn()
        advanceAndPulse(5_000L)
        assertNull("following phone song change must send nothing", saves.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun a_slow_earlier_reply_across_a_swipe_and_new_play_does_not_save_the_new_song_as_silent() = runBlocking {
        startPlayingAndWaitForFirstSave(position = 5.0)
        // Drain any saveStarted from the initial save.
        saveStarted.clear()

        // Advance past the 60 s refresh cadence and hold the minute save's reply so `sending` is busy.
        val blocker = CountDownLatch(1)
        holdSave = blocker
        player.position = 66.0
        player.writeLocal()
        advanceAndPulse(61_000L)
        assertNotNull("minute save must be in flight holding the send lock", saveStarted.poll(5, TimeUnit.SECONDS))

        // Swipe while the minute save is still blocked on the wire.
        player.sounding = false
        player.writeLocal()
        val staleSwipeJob = queue.saveAtLeaving(wasPlaying = true)
        assertNotNull("swipe while playing queues a leaving job", staleSwipeJob)

        // Before the reply arrives, the user starts a NEW song (trackB) on the phone.
        elapsedMs.addAndGet(500L)
        nowSeconds.addAndGet(1L)
        player.cursor = 1
        player.position = 1.0
        player.sounding = true
        player.revision++
        player.writeLocal()
        val newPlayPress = checkNotNull(queue.atPress(PlaybackPress.AppStart))
        queue.claimed(newPlayPress)

        // Pass the 2,500 ms swipe deadline (still inside newPlayPress's 3,000 ms settle), then release the old reply.
        elapsedMs.addAndGet(2_600L)
        nowSeconds.addAndGet(2L)
        blocker.countDown()

        // Drain the earlier minute save (song-a) that just finished.
        val earlierMinuteSave = saves.poll(5, TimeUnit.SECONDS)
        assertNotNull("earlier minute save must finish", earlierMinuteSave)
        assertEquals("song-a", (earlierMinuteSave!!.getValue("queue").jsonObject.getValue("current") as JsonPrimitive).content)

        // Still inside trackB's 3 s settle (2,600 ms < 3,000 ms): the stale swipe job must NOT have saved trackB as silent!
        val stray = saves.poll(400, TimeUnit.MILLISECONDS)
        assertNull("old swipe job must not send the new Play as silent inside its settle", stray)

        // Now cross trackB's 3 s settle (total 3,600 ms since newPlayPress): trackB's own sounding save arrives.
        player.position = 4.6
        player.writeLocal()
        advanceAndPulse(1_000L)
        val newSongSave = saves.poll(5, TimeUnit.SECONDS)
        assertNotNull("new Play must still get its own sounding save after its settle", newSongSave)
        assertTrue("new Play's first save must be sounding", (newSongSave!!.getValue("sounding") as JsonPrimitive).boolean)
        assertTrue("sounding save carries live place", newSongSave["place"] != null && newSongSave["place"] != JsonNull)
        assertEquals("song-b", (newSongSave.getValue("queue").jsonObject.getValue("current") as JsonPrimitive).content)
        assertEquals(newPlayPress.at, (newSongSave.getValue("claimed_at") as JsonPrimitive).long)
    }

    @Test
    fun a_completed_leaving_attempt_releases_the_player_and_repeated_calls_return_same_job() = runBlocking {
        suspend fun runSwipeWithTransientPlayer(): Pair<kotlinx.coroutines.Job, WeakReference<QueueHere>> {
            val transientPlayer = FakeSharingPlayer(listOf(trackA, trackB), files, saver)
            val weak = WeakReference<QueueHere>(transientPlayer)
            step.here = transientPlayer
            transientPlayer.cursor = 0
            transientPlayer.position = 5.0
            transientPlayer.sounding = true
            transientPlayer.revision++
            transientPlayer.writeLocal()
            val press = checkNotNull(queue.atPress(PlaybackPress.AppStart))
            queue.claimed(press)
            advanceAndPulse(3_500L)
            assertNotNull("initial save must arrive", saves.poll(5, TimeUnit.SECONDS))
            awaitAcknowledged()

            // Play on inside the 60 s refresh window, then swipe away.
            elapsedMs.addAndGet(20_000L)
            nowSeconds.addAndGet(20L)
            transientPlayer.position = 25.0
            transientPlayer.sounding = false
            transientPlayer.writeLocal()
            val job = queue.saveAtLeaving(wasPlaying = true)
            assertNotNull("leaving save job must be returned", job)
            job!!.join()
            val leavingSave = saves.poll(5, TimeUnit.SECONDS)
            assertNotNull("leaving save payload must arrive", leavingSave)
            assertFalse("leaving save is silent", (leavingSave!!.getValue("sounding") as JsonPrimitive).boolean)

            // Detach the service's QueueHere (as onDestroy does).
            step.here = null
            return job to weak
        }

        val (firstJob, weakPlayer) = runSwipeWithTransientPlayer()
        val target = checkNotNull(weakPlayer.get())

        val activeLeaveField = NexusQueue::class.java.getDeclaredField("activeLeave").apply { isAccessible = true }
        assertNull("completed leaving attempt must clear activeLeave", activeLeaveField.get(queue))

        // Verify no object reachable from NexusQueue's own state retains the detached QueueHere.
        val path = findReferencePath(
            root = queue,
            target = target,
            skip = setOf(scope, driver, profile, files, saver, step),
        )
        assertNull("NexusQueue must not retain detached QueueHere after leaving completes (path=$path)", path)

        // Repeated saveAtLeaving after completion must keep returning the same job with no second write.
        val secondJob = queue.saveAtLeaving(wasPlaying = true)
        assertSame("repeated call after completion returns the same job", firstJob, secondJob)
        assertNull("repeated call after completion must send nothing", saves.poll(300, TimeUnit.MILLISECONDS))
    }

    private fun findReferencePath(root: Any, target: Any, skip: Set<Any>): String? {
        val visited = java.util.IdentityHashMap<Any, Boolean>()
        val skipped = java.util.IdentityHashMap<Any, Boolean>()
        for (s in skip) skipped[s] = true
        val frontier = ArrayDeque<Pair<Any, String>>()
        visited[root] = true
        frontier.add(root to root.javaClass.simpleName)
        while (frontier.isNotEmpty()) {
            val (cur, path) = frontier.removeFirst()
            if (cur === target) return path
            if (cur is Array<*>) {
                for (i in cur.indices) {
                    val v = cur[i] ?: continue
                    if (!skipped.containsKey(v) && visited.put(v, true) == null) {
                        frontier.add(v to "$path[$i]")
                    }
                }
                continue
            }
            var cls: Class<*>? = cur.javaClass
            while (cls != null && cls != Any::class.java) {
                if (cls.name.startsWith("java.lang.") && cls != java.lang.ref.Reference::class.java) break
                for (f in cls.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                    val v = runCatching {
                        f.isAccessible = true
                        f.get(cur)
                    }.getOrNull() ?: continue
                    if (!skipped.containsKey(v) && visited.put(v, true) == null) {
                        frontier.add(v to "$path.${f.name}")
                    }
                }
                cls = cls.superclass
            }
        }
        return null
    }

    private fun seedProfile(path: File, owner: JsonObject) {
        val work = buildJsonObject {
            put("kind", "seed")
            put("enabled", true)
            put("local", buildJsonObject {
                put("now", nowSeconds.get())
                put("choices_owned", true)
                put("added_owned", true)
                put("waiting_tag", "adopted")
                put("choices", JsonObject(emptyMap()))
                put("added", buildJsonObject { put("list", JsonObject(emptyMap())) })
            })
        }
        val state = Core.nexusSharing(buildJsonObject {
            put("step", "record_state")
            put("turn", buildJsonObject {
                put("owner", owner)
                put("state", JsonNull)
                put("work", work)
            })
        }).jsonObject.getValue("state").jsonObject
        writeAtomically(path, state.toString().toByteArray(), durable = true)
    }

    private class FakeSharingPlayer(
        val list: List<Song>,
        private val files: QueueFiles,
        private val saver: QueueSaver,
    ) : QueueHere by PretendPlayer() {
        @Volatile var revision = 1L
        @Volatile var cursor = 0
        @Volatile var position = 0.0
        @Volatile var sounding = false
        @Volatile var taken: String? = null
        @Volatile var claim: SavedSharingClaim? = null

        fun writeLocal() {
            val saved = SavedQueue(
                songs = list,
                order = list.indices.toList(),
                cursor = cursor,
                position = position,
                context = "Harbour",
                stamp = 1_800_000_000L,
                taken = taken,
                sharingClaim = claim,
            )
            saver.save(files, saved, token = revision)
        }

        override fun sharingState(): SharingPlayerState = SharingPlayerState(revision, cursor, sounding, position)
        override fun sharingStill(revision: Long, cursor: Int): Boolean = this.revision == revision && this.cursor == cursor
        override fun keepSharing(revision: Long, claim: SavedSharingClaim): Boolean {
            if (this.revision != revision) return false
            this.claim = claim
            writeLocal()
            return true
        }
    }

    private companion object {
        const val READY =
            """{"ready":{"place":"01010101010101010101010101010101","places":[{"place":"01010101010101010101010101010101","device":1,"name":"Test phone","kind":"phone","speaks":[1,1]}],"revisions":{"record":0,"queue":0,"recent":0}}}"""
    }
}
