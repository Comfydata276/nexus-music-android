package org.medianexus.music.nexus

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.core.Core

/**
 * Oracles for P86b:
 * 1. Gate table (all 64 combinations + X23 Part 1 askers) across JNI and LiveDriver.configure.
 * 2. Screen-off race: synchronous LiveUseState + every ordering of stop / quiet / configure / cut.
 * 3. Socket cut and route change inside the 30 s quiet grace: zero retry, zero reopen, place gone.
 * 4. Must-not-change: playing locked (obeys PC), peer pause, immediate unlock relist, prompt PC
 *    answer inside the first 30 s after locking.
 */
class LiveGateOracleTest : LiveDriverRig(warp = 1) {

    @Test
    fun oracle1_gateTableAndX23AskersAcrossJniAndLiveDriver() {
        val at = 100_000L
        val quietEnd = at + 25_000L
        var cases = 0
        for (foreground in listOf(false, true)) {
            for (playing in listOf(false, true)) {
                for (holding in listOf(false, true)) {
                    for (pausedService in listOf(false, true)) {
                        val mayOpenExpected = foreground || playing || holding || pausedService
                        for (quietRunning in listOf(false, true)) {
                            for (hasOpenLine in listOf(false, true)) {
                                val decision = Core.nexusLiveGate(Core.LiveGateInput(
                                    foreground = foreground, playing = playing, holding = holding,
                                    pausedService = pausedService, oneHost = true, stayAway = false,
                                    hasOpenLine = hasOpenLine, atMs = at, leaveByMs = 0L,
                                    quietDeadlineMs = if (quietRunning) quietEnd else null,
                                    replyUntilMs = null, sharing = false, refresh = false, retainedUntilMs = null,
                                ))
                                assertEquals(mayOpenExpected, decision.mayOpen)
                                assertEquals(mayOpenExpected, decision.unlimited)
                                val expectedKeep = when {
                                    mayOpenExpected -> null
                                    hasOpenLine && quietRunning -> quietEnd
                                    else -> null
                                }
                                assertEquals(expectedKeep, decision.keepUntilMs)
                                cases++
                            }
                        }
                    }
                }
            }
        }
        assertEquals(64, cases)

        // X23 askers through LiveDriver.configure with no open line: quiet grace & one-host write refresh never open.
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        val session = AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true)
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") },
            now = { at }, whenReadable = { it() }, event = { events.add(it) }, grant = { null }, oneHost = true,
        )
        fun lastUntil() = events.last().getValue("host").jsonObject.getValue("configure").jsonObject.getValue("eligible_until_ms")
        try {
            // Cold headless start: all false, no quiet, no open line -> null.
            uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = null, oneHost = true))
            live.configure(session, null)
            assertEquals(JsonNull, lastUntil())

            // Quiet grace running, NO open line -> null (never authorizes open).
            uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = at - 1_000, oneHost = true))
            live.configure(session, null)
            assertEquals("quiet grace with no open line must not authorize open", JsonNull, lastUntil())

            // One-host sharing write-refresh, NO open line -> null.
            uses.set(LiveUse(foreground = false, playing = false, steering = false, quietSince = null, oneHost = true))
            live.configure(session, null, sharing = true, refresh = true)
            assertEquals("one-host write refresh with no open line must not authorize open", JsonNull, lastUntil())

            // Placeholder `holding` (B1r) authorizes open when true.
            uses.set(LiveUse(foreground = false, playing = false, steering = false, holding = true, oneHost = true))
            live.configure(session, null)
            assertEquals("18446744073709551615", lastUntil().toString())
        } finally {
            live.stop()
            worker.shutdownNow()
        }
    }

    @Test
    fun oracle2_screenOffRaceIsImpossibleAcrossEveryOrderOfStopQuietConfigureAndCut() {
        // (2a) Cold headless LiveUseState never arms quietSince without first being eligible.
        val clock = AtomicLong(10_000L)
        val state = LiveUseState { clock.get() }
        assertNull(state.current.quietSince)
        state.setForeground(false)
        state.setPlaying(false)
        assertNull("cold headless start must not arm quietSince", state.current.quietSince)

        // (2b) Atomic transition: foreground true -> false sets quietSince in the exact same snapshot.
        state.setForeground(true)
        assertNull(state.current.quietSince)
        clock.set(50_000L)
        val afterStop = state.setForeground(false)
        assertFalse(afterStop.eligible)
        assertEquals(50_000L, afterStop.quietSince)

        // (2c) Concurrent stress: reader threads NEVER observe (!eligible && quietSince == null) after eligibility.
        val stop = AtomicBoolean(false)
        val violations = java.util.concurrent.atomic.AtomicInteger()
        val reader = Thread {
            while (!stop.get()) {
                val snap = state.current
                if (!snap.eligible && snap.quietSince == null) violations.incrementAndGet()
            }
        }
        reader.start()
        try {
            repeat(10_000) { i ->
                clock.set(50_000L + i)
                state.setForeground(true)
                state.setForeground(false)
                state.setPlaying(true)
                state.setPlaying(false)
            }
        } finally {
            stop.set(true)
            reader.join(5_000)
        }
        assertEquals("observed ineligible snapshot without quietSince!", 0, violations.get())

        // (2d) Real LiveDriver orderings with LiveUseState wired directly as liveUse:
        // Order A: open line -> stop activity -> configure -> NO close, NO reopen, line stays open for quiet grace.
        judging = true
        val liveState = LiveUseState { elapsed() }
        liveState.setForeground(true)
        fun syncUse() {
            val s = liveState.current
            uses.set(LiveUse(s.foreground, s.playing, steering = false, quietSince = s.quietSince, oneHost = true, holding = s.holding))
        }
        syncUse()
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        sound { it["sounding"] == JsonPrimitive(false) }

        liveState.setForeground(false)
        syncUse()
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertNull("synchronous stop must keep the open line without close/reopen", wire.poll(800, TimeUnit.MILLISECONDS))
        assertEquals(1, sockets.get())

        // Order B: open line -> stop + cut before configure runs -> zero reopen.
        liveState.setForeground(true)
        syncUse()
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        liveState.setForeground(false)
        syncUse()
        assertTrue(socket.get()!!.close(1001, "cut right at stop"))
        driver.liveUseChanged()
        assertEquals("closed", next())
        assertNull("stop + cut must never reopen", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals(1, sockets.get())

        // Order C: open line -> cut first -> stop before retry fires -> zero reopen.
        liveState.setForeground(true)
        syncUse()
        driver.liveUseChanged()
        assertEquals("opened", next())
        assertEquals(2, sockets.get())
        assertTrue(socket.get()!!.close(1001, "cut before stop"))
        liveState.setForeground(false)
        syncUse()
        driver.liveUseChanged()
        assertEquals("closed", next())
        assertNull("cut + stop must never reopen", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals(2, sockets.get())
    }

    @Test
    fun oracle3_socketCutAndRouteChangeInsideQuietGraceNeverReopen() {
        judging = true
        val liveState = LiveUseState { elapsed() }
        liveState.setForeground(true)
        fun syncUse(route: Long = 1L) {
            val s = liveState.current
            uses.set(LiveUse(s.foreground, s.playing, steering = false, route = route, quietSince = s.quietSince, oneHost = true))
        }
        syncUse(route = 1L)
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        sound { it["sounding"] == JsonPrimitive(false) }

        // Lock the phone (quiet grace armed, 30 s remaining).
        liveState.setForeground(false)
        syncUse(route = 1L)
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        // (3a) Cut the socket inside the 30 s grace -> zero reopen.
        assertTrue(socket.get()!!.close(1001, "cut inside quiet grace"))
        assertEquals("closed", next())
        assertNull("locked phone reopened after socket cut inside quiet grace!", wire.poll(3_000, TimeUnit.MILLISECONDS))
        assertEquals("only the initial socket should have opened", 1, sockets.get())

        // (3b) Unlock -> relist -> lock -> route change inside 30 s grace -> closed immediately, zero reopen.
        liveState.setForeground(true)
        syncUse(route = 1L)
        driver.liveUseChanged()
        assertEquals("opened", next())
        assertEquals(2, sockets.get())

        liveState.setForeground(false)
        syncUse(route = 1L)
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        syncUse(route = 2L)
        driver.liveRouteChanged()
        assertEquals("closed", next())
        assertNull("locked phone reopened after route change inside quiet grace!", wire.poll(3_000, TimeUnit.MILLISECONDS))
        assertEquals(2, sockets.get())
    }

    @Test
    fun oracle4_mustNotChange_playingLockedPeerPauseUnlockRelistAndPromptPcPress() {
        manualWords = true
        judging = true
        readyFrame = READY.replace("}],", """},{"place":"$DEN_PLACE","device":2,"name":"Den","kind":"pc","speaks":[1,1]}],""")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val player = NextPlayer()
        val link = PhoneLink(
            scope, { true }, {}, { emptyMap() }, clock = ::elapsed, oneHost = true,
            nativeTurn = { input, _ -> Core.nexusLink(JsonObject(input + ("player" to player.capture)), player) },
        )
        try {
            // (4a) Playing while locked keeps its line, obeys a PC Next command, and reconnects on cut.
            uses.set(LiveUse(foreground = false, playing = true, steering = true, oneHost = true))
            begin(enabled = true, oneHost = true, link = link)
            assertEquals("opened", next())
            val firstLine = awaitLineText(readyFrame)
            awaitLineText(word(1, 0))
            val (_, report) = sound { it["sounding"] == JsonPrimitive(true) }
            val phoneHost = """{"host":{"n":2,"device":1,"act":${report["act"]},"away":false,"car":false,"seen":${report["seq"]}}}"""
            assertTrue(socket.get()!!.send(phoneHost))
            awaitLineText(phoneHost)

            val briefNonce = askDen(1, Json.parseToJsonElement("""{"t":"look","want":"brief","speaks":2}""").jsonObject)
            val before = checkNotNull(answerFor(briefNonce, 5_000)) { "PC could not see playing locked phone" }
            assertEquals(JsonPrimitive("North Arcade"), before["title"])
            val nextNonce = askDen(2, buildJsonObject {
                put("t", "do"); put("do", "next")
                put("speaks", before.getValue("speaks"))
                put("at", before.getValue("at"))
                put("queue_number", before.getValue("queue_number"))
            })
            val nextAnswer = answerFor(nextNonce, 4_500)
            assertEquals("playing locked phone must obey PC Next (got $nextAnswer)", JsonPrimitive(true), nextAnswer?.get("done"))
            assertEquals("South Arcade", player.title)

            assertTrue(socket.get()!!.close(1001, "cut while playing locked"))
            assertEquals("closed", next())
            awaitClosedText()
            assertEquals("opened", next())
            val secondLine = awaitLineText(readyFrame)
            awaitLineText(word(1, 0))
            assertTrue(firstLine != secondLine)

            // (4b) Peer pause with foreground service alive keeps eligibility and reconnects on cut past 30 s quiet.
            uses.set(LiveUse(foreground = false, playing = false, steering = true, quietSince = elapsed(), oneHost = true))
            driver.peerPaused(secondLine, { true }, { false })
            driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
            uses.set(uses.get().copy(quietSince = elapsed() - 65_000))
            driver.liveUseChanged()
            driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(socket.get()!!.close(1001, "cut while peer paused"))
            assertEquals("closed", next())
            awaitClosedText()
            assertEquals("opened", next())
            awaitLineText(readyFrame)
            awaitLineText(word(1, 0))

            // (4d) Idle locked phone inside first 30 s keeps existing open line and answers PC promptly (no 30 s wait).
            driver.forgetSteeredPause(serviceEnding = false)
            uses.set(LiveUse(foreground = false, playing = false, steering = true, quietSince = elapsed(), oneHost = true))
            driver.liveUseChanged()
            driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
            val probeAt = elapsed()
            val probeNonce = askDen(3, Json.parseToJsonElement("""{"t":"look","want":"brief","speaks":2}""").jsonObject)
            val probeAnswer = answerFor(probeNonce, 4_500)
            assertNotNull("locked phone inside 30 s grace must answer PC promptly", probeAnswer)
            assertTrue("answer took too long: ${elapsed() - probeAt} ms", elapsed() - probeAt < 4_500)

            // (4c) After a cut while locked, unlocking relists AT ONCE (no leftover backoff!).
            assertTrue(socket.get()!!.close(1001, "cut before unlock"))
            assertEquals("closed", next())
            awaitClosedText()
            driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

            uses.set(LiveUse(foreground = true, playing = false, steering = true, quietSince = null, oneHost = true))
            val back = elapsed()
            driver.liveUseChanged()
            assertEquals("opened", next())
            assertTrue("unlock relist too slow: ${elapsed() - back} ms", elapsed() - back < 2_500)
        } finally {
            scope.cancel()
        }
    }

    private fun awaitClosedText() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
            val item = lineTexts.poll(left, TimeUnit.MILLISECONDS) ?: break
            if (item.first == "closed") return
        }
        error("Expected 'closed' line event within 5 s")
    }

    @Test
    fun oracle5_late101AfterLockNeverBecomesLineAndSchedulesNoRetry() {
        judging = true
        val liveState = LiveUseState { elapsed() }
        fun syncUse() {
            val s = liveState.current
            uses.set(LiveUse(s.foreground, s.playing, steering = false, quietSince = s.quietSince, oneHost = true))
        }

        // (5a) Foreground true at GET, locked before 101 arrives (without waiting for worker reconfigure):
        // no line is ever reported open to core, the socket is closed, and no retry is scheduled.
        val holdLock = HeldHello()
        heldUpgrade.set(holdLock)
        liveState.setForeground(true)
        syncUse()
        begin(enabled = true, oneHost = true)
        assertTrue("upgrade GET did not reach TLS stand-in", holdLock.entered.await(5, TimeUnit.SECONDS))

        // Lock while the 101 answer is still held by the server; release the 101 before liveUseChanged runs.
        liveState.setForeground(false)
        syncUse()
        holdLock.release.countDown()

        // The late 101 must be rejected before becoming an open line: server sees close, core sees 0 upgrades, 0 retries.
        val firstEvent = next()
        if (firstEvent == "opened") assertEquals("closed", next())
        else assertEquals("closed", firstEvent)
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        assertEquals("late 101 after lock must never be reported upgraded to core", 0, upgradedToCore.get())
        assertNull("late 101 rejection must not schedule a retry", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals("only the initial GET should have been sent", 1, backend.asked.count { it == "GET /nexus/api/live" })

        // (5b) Control: same held 101 with playing = true -> the line MUST open.
        val holdPlay = HeldHello()
        heldUpgrade.set(holdPlay)
        liveState.setPlaying(true)
        syncUse()
        driver.liveUseChanged()
        assertTrue("playing upgrade GET did not reach TLS stand-in", holdPlay.entered.await(5, TimeUnit.SECONDS))
        holdPlay.release.countDown()
        assertEquals("opened", next())
        state("ready")
        assertEquals("playing line must report upgraded to core", 1, upgradedToCore.get())
    }

    @Test
    fun oracle6_stalePeerPauseAfterForegroundLossNeverReopensAfterCut() {
        manualWords = true
        judging = true
        val fgProbe = AtomicBoolean(true)
        uses.set(LiveUse(foreground = false, playing = true, steering = true, oneHost = true))
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        val firstLine = awaitLineText(READY)
        awaitLineText(word(1, 0))
        assertNotNull("initial sound report receipt did not arrive", writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        // Install peer-paused host hold, then expire quiet grace so only pausedService holds the line.
        uses.set(LiveUse(foreground = false, playing = false, steering = true, quietSince = elapsed(), oneHost = true))
        driver.peerPaused(firstLine, { fgProbe.get() }, { false })
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        uses.set(uses.get().copy(quietSince = elapsed() - 65_000))
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        // (6a) Foreground probe turns false, then socket is cut BEFORE the next 1 s poll -> NO upgrade attempted!
        fgProbe.set(false)
        assertTrue(socket.get()!!.close(1001, "cut right after service left foreground"))
        assertEquals("closed", next())
        state("away")
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        lineTexts.clear()
        assertNull("ended peer-pause service must not attempt an upgrade", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals("no retry GET /nexus/api/live may be attempted", 1, backend.asked.count { it == "GET /nexus/api/live" })

        // (6b) Control: with foreground probe still true, cutting the socket MUST reconnect.
        fgProbe.set(true)
        uses.set(LiveUse(foreground = false, playing = true, steering = true, quietSince = null, oneHost = true))
        driver.liveUseChanged()
        assertEquals("opened", next())
        val secondLine = awaitLineText(READY)
        awaitLineText(word(1, 0))
        assertNotNull("control sound report receipt did not arrive", writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        uses.set(LiveUse(foreground = false, playing = false, steering = true, quietSince = elapsed(), oneHost = true))
        driver.peerPaused(secondLine, { fgProbe.get() }, { false })
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        uses.set(uses.get().copy(quietSince = elapsed() - 65_000))
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        assertTrue(socket.get()!!.close(1001, "cut while service still foreground"))
        assertEquals("closed", next())
        awaitClosedText()
        assertEquals("opened", next())
    }
}
