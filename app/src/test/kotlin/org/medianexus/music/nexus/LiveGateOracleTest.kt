package org.medianexus.music.nexus

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
 * Oracles for P86b & P90:
 * 1. Gate table (all 64 combinations + X23 Part 1 askers) across JNI and LiveDriver.configure.
 * 2. Screen-off race: synchronous LiveUseState + every ordering of stop / configure / cut.
 * 3. Socket cut and route change while locked: zero retry, zero reopen, place gone.
 * 4. Must-not-change: playing locked (obeys PC), peer pause, immediate unlock relist.
 * 5. Late-101 rejection after lock.
 * 6. Stale peer-pause after foreground loss never reopens after cut.
 */
class LiveGateOracleTest : LiveDriverRig(warp = 1) {

    @Test
    fun oracle1_gateTableAndX23AskersAcrossJniAndLiveDriver() {
        val at = 100_000L
        var cases = 0
        for (foreground in listOf(false, true)) {
            for (playing in listOf(false, true)) {
                for (holding in listOf(false, true)) {
                    for (pausedService in listOf(false, true)) {
                        val mayOpenExpected = foreground || playing || holding || pausedService
                        for (sharingRefresh in listOf(false, true)) {
                            for (hasOpenLine in listOf(false, true)) {
                                val decision = Core.nexusLiveGate(Core.LiveGateInput(
                                    foreground = foreground, playing = playing, holding = holding,
                                    pausedService = pausedService, oneHost = true, stayAway = false,
                                    hasOpenLine = hasOpenLine, atMs = at, leaveByMs = 0L,
                                    replyUntilMs = null, sharing = sharingRefresh, refresh = sharingRefresh,
                                    retainedUntilMs = if (sharingRefresh) at + 20_000L else null,
                                ))
                                assertEquals(mayOpenExpected, decision.mayOpen)
                                assertEquals(mayOpenExpected, decision.unlimited)
                                assertNull(decision.keepUntilMs)
                                cases++
                            }
                        }
                    }
                }
            }
        }
        assertEquals(64, cases)

        // X23 askers through LiveDriver.configure with no open line: never authorizes open.
        val worker = Executors.newSingleThreadScheduledExecutor()
        val events = mutableListOf<JsonObject>()
        val session = AppSession(AppScope(buildJsonObject { put("generation", 1) }), false, true)
        val live = LiveDriver(
            worker, uses::get, online = { true }, http = { error("Unexpected live opening") },
            now = { at }, whenReadable = { it() }, event = { events.add(it) }, grant = { null }, oneHost = true,
        )
        fun lastUntil() = events.last().getValue("host").jsonObject.getValue("configure").jsonObject.getValue("eligible_until_ms")
        try {
            // Cold headless start: all false, no open line -> null.
            uses.set(LiveUse(foreground = false, playing = false, steering = false, oneHost = true))
            live.configure(session, null)
            assertEquals(JsonNull, lastUntil())

            // One-host sharing write-refresh, NO open line -> null.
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
    fun oracle2_screenOffRaceIsImpossibleAcrossEveryOrderOfStopConfigureAndCut() {
        // (2a) Synchronous LiveUseState updates are atomic and immediately visible across threads.
        val state = LiveUseState()
        assertFalse(state.current.eligible)
        state.setForeground(true)
        assertTrue(state.current.eligible)
        val afterStop = state.setForeground(false)
        assertFalse(afterStop.eligible)

        // (2b) Real LiveDriver orderings with LiveUseState wired directly as liveUse:
        // Order A: open line -> stop activity -> configure -> writes leaving and closes with zero reopen.
        judging = true
        val liveState = LiveUseState()
        liveState.setForeground(true)
        fun syncUse() {
            val s = liveState.current
            uses.set(LiveUse(s.foreground, s.playing, steering = false, oneHost = true, holding = s.holding))
        }
        syncUse()
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        sound { it["sounding"] == JsonPrimitive(false) }

        liveState.setForeground(false)
        syncUse()
        driver.liveUseChanged()
        sound { it["leaving"] == JsonPrimitive(true) }
        assertEquals("closed", next())
        assertNull("stop must close and never reopen", wire.poll(1_500, TimeUnit.MILLISECONDS))
        assertEquals(1, sockets.get())

        // Order B: open line -> stop + cut before configure runs -> zero reopen.
        liveState.setForeground(true)
        syncUse()
        driver.liveUseChanged()
        assertEquals("opened", next())
        assertEquals(2, sockets.get())
        // Open on the phone's side too: "opened" is the server's word, and a stop that lands before
        // the phone has taken the 101 in makes it close the line itself (that order is oracle5's).
        sound { it["sounding"] == JsonPrimitive(false) }
        liveState.setForeground(false)
        syncUse()
        assertTrue(socket.get()!!.close(1001, "cut right at stop"))
        driver.liveUseChanged()
        assertEquals("closed", next())
        assertNull("stop + cut must never reopen", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals(2, sockets.get())

        // Order C: open line -> cut first -> stop before retry fires -> zero reopen.
        liveState.setForeground(true)
        syncUse()
        driver.liveUseChanged()
        assertEquals("opened", next())
        assertEquals(3, sockets.get())
        assertTrue(socket.get()!!.close(1001, "cut before stop"))
        liveState.setForeground(false)
        syncUse()
        driver.liveUseChanged()
        assertEquals("closed", next())
        assertNull("cut + stop must never reopen", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals(3, sockets.get())
    }

    @Test
    fun oracle3_socketCutAndRouteChangeWhileLockedNeverReopen() {
        judging = true
        val liveState = LiveUseState()
        liveState.setForeground(true)
        fun syncUse(route: Long = 1L) {
            val s = liveState.current
            uses.set(LiveUse(s.foreground, s.playing, steering = false, route = route, oneHost = true))
        }
        syncUse(route = 1L)
        begin(enabled = true, oneHost = true)
        assertEquals("opened", next())
        sound { it["sounding"] == JsonPrimitive(false) }

        // (3a) Lock -> configure (entering the 2 s leave) -> socket cut mid-leave -> zero reopen.
        val gate = ReceiptGate()
        receiptGate.set(gate)
        liveState.setForeground(false)
        syncUse(route = 1L)
        driver.liveUseChanged()
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
        // Cut the socket while the 2 s leave is still in progress (receipt parked before finish_leave).
        assertTrue(socket.get()!!.close(1001, "cut mid-leave"))
        gate.release.countDown()
        assertEquals("closed", next())
        assertNull("locked phone reopened after mid-leave socket cut!", wire.poll(2_500, TimeUnit.MILLISECONDS))
        assertEquals("only the initial socket should have opened", 1, sockets.get())

        // (3b) Unlock -> relist -> lock + route change -> closed immediately, zero reopen.
        liveState.setForeground(true)
        syncUse(route = 1L)
        driver.liveUseChanged()
        assertEquals("opened", next())
        assertEquals(2, sockets.get())

        liveState.setForeground(false)
        syncUse(route = 2L)
        driver.liveRouteChanged()
        driver.liveUseChanged()
        assertEquals("closed", next())
        assertNull("locked phone reopened after route change!", wire.poll(2_500, TimeUnit.MILLISECONDS))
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

            // (4b) Peer pause with foreground service alive keeps eligibility and reconnects on cut.
            driver.peerPaused(secondLine, { true }, { false })
            uses.set(LiveUse(foreground = false, playing = false, steering = true, oneHost = true))
            driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(socket.get()!!.close(1001, "cut while peer paused"))
            assertEquals("closed", next())
            awaitClosedText()
            assertEquals("opened", next())
            awaitLineText(readyFrame)
            awaitLineText(word(1, 0))

            // (4c) Ending peer pause while locked leaves immediately; unlocking relists AT ONCE (no leftover backoff!).
            driver.forgetSteeredPause(serviceEnding = false)
            sound { it["leaving"] == JsonPrimitive(true) }
            assertEquals("closed", next())
            driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

            uses.set(LiveUse(foreground = true, playing = false, steering = true, oneHost = true))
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
        val liveState = LiveUseState()
        fun syncUse() {
            val s = liveState.current
            uses.set(LiveUse(s.foreground, s.playing, steering = false, oneHost = true))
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

        // Install peer-paused host hold so only pausedService holds the line.
        driver.peerPaused(firstLine, { fgProbe.get() }, { false })
        uses.set(LiveUse(foreground = false, playing = false, steering = true, oneHost = true))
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
        uses.set(LiveUse(foreground = false, playing = true, steering = true, oneHost = true))
        driver.liveUseChanged()
        assertEquals("opened", next())
        val secondLine = awaitLineText(READY)
        awaitLineText(word(1, 0))
        assertNotNull("control sound report receipt did not arrive", writtenToCore.poll(EVENT_SECONDS, TimeUnit.SECONDS))
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        driver.peerPaused(secondLine, { fgProbe.get() }, { false })
        uses.set(LiveUse(foreground = false, playing = false, steering = true, oneHost = true))
        driver.workers.first().submit {}.get(5, TimeUnit.SECONDS)

        assertTrue(socket.get()!!.close(1001, "cut while service still foreground"))
        assertEquals("closed", next())
        awaitClosedText()
        assertEquals("opened", next())
    }
}
