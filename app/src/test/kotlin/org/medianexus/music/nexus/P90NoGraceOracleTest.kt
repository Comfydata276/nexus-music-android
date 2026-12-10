package org.medianexus.music.nexus

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Oracles for P90 step 2 (removing the one-host quiet grace and one-host sharing write refresh).
 * Written before product edits and proved red on f3cbc598 where the 30 s grace/refresh kept lines open.
 */
class P90NoGraceOracleTest : LiveDriverRig(warp = 1) {

    private fun report(act: Long, sounding: Boolean) = buildJsonObject {
        put("act", act)
        put("sounding", sounding)
        put("holding", false)
        put("car", false)
        put("deliberate", false)
        put("leaving", false)
        put("started_at_ms", 10L)
    }

    private fun awaitLeaving(timeoutMs: Long): JsonObject? {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < end) {
            val left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime()).coerceAtLeast(1)
            val (_, frame) = frames.poll(left, TimeUnit.MILLISECONDS) ?: return null
            val sound = frame["sound"]?.jsonObject ?: continue
            if (sound["leaving"] == JsonPrimitive(true)) return sound
        }
        return null
    }

    @Test
    fun oracle1_foregroundFalseIdleSendsLeavingAndClosesPromptlyWithNoRetry() {
        judging = true
        val liveState = LiveUseState()
        fun syncUse() {
            val s = liveState.current
            uses.set(LiveUse(s.foreground, s.playing, steering = false, oneHost = true, holding = s.holding))
        }
        liveState.setForeground(true)
        syncUse()
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        assertNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))

        // Lock idle phone: leaving must be written and line closed promptly, with zero retry armed.
        liveState.setForeground(false)
        syncUse()
        driver.liveUseChanged()

        val leaving = awaitLeaving(2_000)
        assertNotNull("idle foreground=false must send leaving promptly, not wait 30 s", leaving)
        assertEquals("closed", wire.poll(2_000, TimeUnit.MILLISECONDS))
        state("away")
        assertNull("no retry may be armed after leaving", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals(1, backend.asked.count { it == "GET /nexus/api/live" })
    }

    @Test
    fun oracle2_sharingWriteRefreshDoesNotKeepLockedOneHostLine() {
        judging = true
        sharingEnabled = true
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        assertNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))
        val scope = checkNotNull(driver.appSession.value).scope

        // Like/queue write finishes right as phone locks: sharing refresh must NOT keep the one-host line for 30 s.
        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
        driver.liveUseChanged()
        driver.refreshSharing(scope)

        val leaving = awaitLeaving(2_000)
        assertNotNull("sharing refresh must not suppress immediate one-host leave", leaving)
        assertEquals("closed", wire.poll(2_000, TimeUnit.MILLISECONDS))
        state("away")
        driver.refreshSharing(scope)
        assertNull("sharing refresh after leave must not reopen locked line", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals(1, backend.asked.count { it == "GET /nexus/api/live" })
    }

    @Test
    fun oracle3_steerModeKeepsSharingRefreshAndReplyHoldUnchanged() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        var now = 50_000L
        val session = AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true)
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected opening") },
            now = { now }, whenReadable = { it() }, event = { events.add(it) }, grant = { null }, oneHost = false,
        )
        fun lastUntil() = events.last().getValue("configure").jsonObject.getValue("eligible_until_ms")
        try {
            uses.set(LiveUse(foreground = false, playing = false, steering = true, oneHost = false))
            live.configure(session, null, sharing = true, refresh = true)
            assertEquals("steer mode sharing refresh must keep 30 s deadline", JsonPrimitive(now + 30_000L), lastUntil())
            now += 5_000L
            live.configure(session, null, sharing = true, refresh = false)
            assertEquals("steer mode must retain sharing deadline", JsonPrimitive(80_000L), lastUntil())
        } finally {
            live.stop()
            worker.shutdownNow()
        }

        // Also verify steer-mode reply hold (withSteeredReply) still holds an open steer line for 10 s after backgrounding.
        LiveDriverTest.ReplyWire(backend, oneHost = false).use { rig ->
            rig.open()
            rig.live.withSteeredReply(rig.line, { rig.configure() }) {
                rig.playing(false)
                1
            }
            assertEquals("steer mode reply hold must keep 10 s deadline", JsonPrimitive(rig.now + 10_000L), rig.deadline())
            rig.sendReply()
            assertEquals(rig.answer, rig.heard.poll(EVENT_SECONDS, TimeUnit.SECONDS))
        }
    }

    @Test
    fun oracle4_lockWhileReportWriteInFlightFinishesWriteCleanlyThenLeaves() {
        judging = true
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        assertNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))

        // Park a real report write before its receipt reaches core, then lock the phone while it is in flight.
        val gate = ReceiptGate()
        receiptGate.set(gate)
        driver.hostReport(report(77, sounding = false))
        val inFlightPermit = checkNotNull(gate.permits.poll(5, TimeUnit.SECONDS)) { "in-flight write did not reach receipt gate" }

        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        // Release the in-flight write: its receipt must reach core cleanly (never half-reported), THEN leaving closes the line.
        gate.release.countDown()
        var sawInFlightReceipt = false
        val receiptEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < receiptEnd) {
            val got = writtenToCore.poll(200, TimeUnit.MILLISECONDS) ?: continue
            if (got == inFlightPermit) {
                sawInFlightReceipt = true
                break
            }
        }
        assertTrue("in-flight report write receipt must reach core cleanly", sawInFlightReceipt)
        val leaving = awaitLeaving(2_500)
        assertNotNull("after in-flight write finishes, leaving must be sent promptly", leaving)
        assertEquals("closed", wire.poll(2_500, TimeUnit.MILLISECONDS))
        state("away")
        assertNull("no retry after post-write leave", wire.poll(2_000, TimeUnit.MILLISECONDS))
    }

    @Test
    fun oracle5_lockThenUnlock200msLaterLeavesExactlyOneReadyLine() {
        judging = true
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        assertNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))

        // Lock, wait 200 ms (line 1 leaves and closes), then unlock: must reopen to exactly one Ready line.
        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
        driver.liveUseChanged()
        assertNotNull("lock must send leaving before unlock at 200 ms", awaitLeaving(2_000))
        assertEquals("closed", wire.poll(2_000, TimeUnit.MILLISECONDS))
        Thread.sleep(200)

        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        driver.liveUseChanged()
        assertEquals("opened", wire.poll(3_000, TimeUnit.MILLISECONDS))
        state("ready")
        assertEquals("must have opened exactly one replacement line (1 closed + 1 open)", 2, sockets.get())
        assertNull("replacement line must stay stably open", wire.poll(1_500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun oracle6_unchanged_playingLockedPeerPausedLockedAndIdleCutNoReopen() {
        judging = true
        val fgProbe = AtomicBoolean(true)

        // (a) Playing -> lock -> line stays open.
        uses.set(LiveUse(foreground = true, playing = true, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        val firstLine = checkNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS)).getValue("line").jsonObject
        uses.set(LiveUse(foreground = false, playing = true, steering = false, oneHost = true))
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull("playing locked phone must stay open", wire.poll(1_500, TimeUnit.MILLISECONDS))
        assertEquals(1, sockets.get())

        // (b) Peer-paused with valid foreground hold -> lock -> line stays open.
        driver.peerPaused(firstLine, { fgProbe.get() }, { false })
        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull("valid peer-paused locked host must stay open", wire.poll(1_500, TimeUnit.MILLISECONDS))
        assertEquals(1, sockets.get())

        // (c) End peer pause while locked -> leaves and closes; no reopen.
        fgProbe.set(false)
        assertNotNull("ending peer pause while locked must send leaving", awaitLeaving(2_500))
        assertEquals("closed", wire.poll(2_500, TimeUnit.MILLISECONDS))
        state("away")
        assertNull("idle locked phone must not reopen", wire.poll(2_000, TimeUnit.MILLISECONDS))
        assertEquals(1, sockets.get())
    }

    @Test
    fun oracle7_httpWriteRightBeforeLockCompletesEvenAsLineLeaves() {
        // Start an ordinary HTTP write (password change) right before locking the phone.
        val park = parkFirstPasswordWrite()
        judging = true
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        assertNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))

        pressPasswordChange()
        assertTrue("HTTP write did not start before lock", park.entered.await(5, TimeUnit.SECONDS))

        // Lock phone: live line leaves & closes promptly while HTTP write is still parked.
        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
        driver.liveUseChanged()
        assertNotNull("live line must leave promptly even while an HTTP write is in flight", awaitLeaving(2_000))
        assertEquals("closed", wire.poll(2_000, TimeUnit.MILLISECONDS))
        state("away")

        // Release HTTP write: completes cleanly at server without reopening the live line.
        park.release.countDown()
        assertTrue("HTTP write did not finish after lock", park.writeFinished.await(5, TimeUnit.SECONDS))
        val reachEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < reachEnd && "POST /nexus/api/change-password" !in backend.asked) {
            Thread.sleep(25)
        }
        assertTrue("HTTP write must reach server", "POST /nexus/api/change-password" in backend.asked)
        assertNull("finished HTTP write must not reopen locked live line", wire.poll(2_000, TimeUnit.MILLISECONDS))
        assertEquals(1, backend.asked.count { it == "GET /nexus/api/live" })
    }

    @Test
    fun oracle8_incomingFrameRacingLockStillSendsLeavingBeforeClosing() {
        judging = true
        uses.set(LiveUse(foreground = true, playing = false, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        assertNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))

        // Force the exact interleaving hit under load: a server frame arrives and queues read("text")
        // on the worker AFTER foreground flips false and BEFORE liveUseChanged() runs configure().
        val workerHold = java.util.concurrent.CountDownLatch(1)
        val workerEntered = java.util.concurrent.CountDownLatch(1)
        driver.workers.first().submit {
            workerEntered.countDown()
            workerHold.await(5, TimeUnit.SECONDS)
        }
        assertTrue(workerEntered.await(5, TimeUnit.SECONDS))
        assertTrue(socket.get()!!.send(word(99, 1)))
        Thread.sleep(100)
        uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
        driver.liveUseChanged()
        workerHold.countDown()

        val leaving = awaitLeaving(2_000)
        assertNotNull("frame racing foreground=false before configure() must not silently cancel before leaving", leaving)
        assertEquals("closed", wire.poll(2_000, TimeUnit.MILLISECONDS))
        state("away")
        assertNull("no retry may be armed after leaving", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals(1, backend.asked.count { it == "GET /nexus/api/live" })
    }

    @Test
    fun oracle9_peerPauseRealOrderAndConcurrentConfigureNeverLeaves() {
        judging = true
        val fgProbe = AtomicBoolean(true)
        uses.set(LiveUse(foreground = false, playing = true, steering = false, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        state("ready")
        val firstLine = checkNotNull(writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS)).getValue("line").jsonObject

        // (a) Real production order inside withSteeredReply: playing goes false FIRST,
        // configure() runs between playing=false and peerPaused(), then peerPaused() runs.
        driver.withSteeredReply(firstLine) {
            uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
            driver.liveUseChanged()
            driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
            driver.peerPaused(firstLine, { fgProbe.get() }, { false })
            1
        }
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull("real-order peer pause must not leave", wire.poll(1_000, TimeUnit.MILLISECONDS))
        assertEquals(1, sockets.get())

        // (b) Concurrent straddle stress (Finding 1): race configure() against withSteeredReply's
        // peerPaused() -> applyingPeer.decrementAndGet() boundary without flooding worker.
        val stop = AtomicBoolean(false)
        val workerDriver = Executors.newSingleThreadExecutor()
        try {
            val hammer = workerDriver.submit {
                while (!stop.get()) {
                    driver.liveUseChanged()
                    driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
                }
            }
            repeat(150) {
                uses.set(LiveUse(foreground = false, playing = true, steering = false, oneHost = true))
                driver.forgetSteeredPause()
                driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
                driver.withSteeredReply(firstLine) {
                    uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
                    driver.peerPaused(firstLine, { fgProbe.get() }, { false })
                    1
                }
            }
            stop.set(true)
            hammer.get(5, TimeUnit.SECONDS)
        } finally {
            stop.set(true)
            workerDriver.shutdownNow()
        }
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull("concurrent configure during peer pause must never trigger a leave", wire.poll(1_500, TimeUnit.MILLISECONDS))
        assertEquals("line must stay open across all peer pauses", 1, sockets.get())
    }

    @Test
    fun oracle10_oneHostReadyTriggersOneCatchUpAllHintAndSteerUnchanged() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val oneHostLikes = mutableListOf<Pair<List<String>?, Boolean>>()
            val oneHostLists = mutableListOf<Pair<List<String>?, Boolean>>()
            val oneHostLost = java.util.concurrent.atomic.AtomicInteger()
            val oneHostLink = PhoneLink(
                scope, { true }, {}, { emptyMap() }, clock = ::elapsed, oneHost = true,
                onLikeHint = { ids, all -> oneHostLikes.add(ids to all) },
                onLikeLineLost = { oneHostLost.incrementAndGet() },
                onPlaylistHint = { ids, all -> oneHostLists.add(ids to all) },
            )
            fun readyOut(gen: Long) = buildJsonObject {
                put("line", buildJsonObject {
                    put("effects", kotlinx.serialization.json.buildJsonArray {
                        add(buildJsonObject {
                            put("ready", buildJsonObject {
                                put("line", buildJsonObject { put("account_generation", 1); put("line_generation", gen) })
                                put("ready", buildJsonObject { put("places", kotlinx.serialization.json.buildJsonArray {}) })
                            })
                        })
                    })
                })
            }
            fun placesOut(gen: Long) = buildJsonObject {
                put("line", buildJsonObject {
                    put("effects", kotlinx.serialization.json.buildJsonArray {
                        add(buildJsonObject {
                            put("places", buildJsonObject {
                                put("line", buildJsonObject { put("account_generation", 1); put("line_generation", gen) })
                                put("places", kotlinx.serialization.json.buildJsonArray {})
                            })
                        })
                    })
                })
            }
            fun cancelOut(gen: Long) = buildJsonObject {
                put("line", buildJsonObject {
                    put("effects", kotlinx.serialization.json.buildJsonArray {
                        add(buildJsonObject {
                            put("cancel", buildJsonObject {
                                put("line", buildJsonObject { put("account_generation", 1); put("line_generation", gen) })
                            })
                        })
                    })
                })
            }

            // First open -> Ready: exactly one "all" catch-up for likes and playlists.
            oneHostLink.ingress(readyOut(1))
            assertEquals("first Ready must emit one like all-hint", listOf(null to true), oneHostLikes)
            assertEquals("first Ready must emit one playlist all-hint", listOf(null to true), oneHostLists)

            // Next frame on same line: NO second catch-up.
            oneHostLink.ingress(placesOut(1))
            assertEquals(1, oneHostLikes.size)
            assertEquals(1, oneHostLists.size)

            // Away (cancel) then back (Ready on line 2): exactly one more catch-up.
            oneHostLink.ingress(cancelOut(1))
            assertEquals(1, oneHostLost.get())
            oneHostLink.ingress(readyOut(2))
            assertEquals(2, oneHostLikes.size)
            assertEquals(2, oneHostLists.size)
            assertEquals(null to true, oneHostLikes.last())
            assertEquals(null to true, oneHostLists.last())

            // Next frame after reconnect: still no extra catch-up.
            oneHostLink.ingress(placesOut(2))
            assertEquals(2, oneHostLikes.size)
            assertEquals(2, oneHostLists.size)

            // Steer mode unchanged: Ready must NOT emit synthetic catch-up hints.
            val steerLikes = mutableListOf<Pair<List<String>?, Boolean>>()
            val steerLists = mutableListOf<Pair<List<String>?, Boolean>>()
            val steerLink = PhoneLink(
                scope, { true }, {}, { emptyMap() }, clock = ::elapsed, oneHost = false,
                onLikeHint = { ids, all -> steerLikes.add(ids to all) },
                onPlaylistHint = { ids, all -> steerLists.add(ids to all) },
            )
            steerLink.ingress(readyOut(1))
            assertTrue("steer mode Ready must not trigger synthetic like hint", steerLikes.isEmpty())
            assertTrue("steer mode Ready must not trigger synthetic playlist hint", steerLists.isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
