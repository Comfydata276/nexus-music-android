package org.medianexus.music

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.ApiError

/**
 * Noticing that the server has gone and that it is back (Windows' `set_unreachable`,
 * `check_connection`, `check_server`). The clock is the test's own: nothing waits in real
 * time, and every ping answers as the test has set it to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerWatchTest {
    private var answer: suspend () -> Unit = {}
    private var pings = 0
    private var online = 0
    private var caughtUp = 0
    private var signedOut = 0
    private var mayAsk = true

    private fun TestScope.watch() = ServerWatch(
        backgroundScope,
        ping = { pings++; answer() },
        cameOnline = { online++ },
        signInGone = { signedOut++ },
        mayAsk = { mayAsk },
        caughtUp = { caughtUp++ },
    )

    @Test
    fun aFailedRequestIsAReasonToAskNotProof() = runTest {
        val watch = watch()
        // One request fails, but the server answers the ping: nothing changes.
        watch.reached(false)
        runCurrent()
        assertEquals(1, pings)
        assertFalse(watch.state.value.unreachable)
        // It fails, and so does the ping: out of reach.
        answer = { throw ApiError.Network("gone") }
        watch.reached(false)
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        assertTrue(watch.offline)
    }

    @Test
    fun askedEveryFifteenSecondsUntilItIsBack() = runTest {
        val watch = watch()
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        val asked = pings
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        assertEquals(asked + 1, pings)
        advanceTimeBy(ServerWatch.AGAIN_MILLIS)
        assertEquals(asked + 2, pings)
        // Back: it says so once, and the asking stops.
        answer = {}
        advanceTimeBy(ServerWatch.AGAIN_MILLIS)
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, online)
        val after = pings
        advanceTimeBy(ServerWatch.AGAIN_MILLIS * 4)
        assertEquals(after, pings)
    }

    // ---- Knowing the server is back (offline review 8) ----------------------------------------

    @Test
    fun anAnswerOfSomeKindIsAReasonToAskNotTheServerBack() = runTest {
        val watch = watch()
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        // A request gets an answer: a proxy's error page, with the server behind it still
        // down. The server is asked, at once, and it is the proxy that answers again.
        answer = { throw ApiError.NotSubsonic("502") }
        val asked = pings
        watch.reached(true)
        runCurrent()
        assertEquals(asked + 1, pings)
        // Nothing was announced, nothing started: it never was back.
        assertTrue(watch.state.value.unreachable)
        assertEquals(0, online)
        // The server really answers: now it is back, once.
        answer = {}
        watch.reached(true)
        runCurrent()
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, online)
    }

    @Test
    fun anErrorFromTheCheckIsNotTheServerBackAndSignsNobodyOut() = runTest {
        val watch = watch()
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        // The check comes back as an error of the server's own: as Windows has it, any
        // error but a refused sign-in leaves it out of reach.
        answer = { throw ApiError.Server(0, "something broke") }
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        assertTrue(watch.state.value.unreachable)
        assertEquals(0, online)
        assertEquals(0, signedOut)
        // A proxy's error page in the server's place: the same.
        answer = { throw ApiError.NotSubsonic("502") }
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        assertTrue(watch.state.value.unreachable)
        assertEquals(0, signedOut)
        // And a server found erroring when it was thought to be there is out of reach too.
        val other = watch()
        answer = { throw ApiError.Server(0, "something broke") }
        other.check()
        runCurrent()
        assertTrue(other.state.value.unreachable)
    }

    @Test
    fun askedLessOftenTheLongerItHasBeenGone() = runTest {
        val watch = ServerWatch(
            backgroundScope, ping = { pings++; answer() }, cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
        )
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        fun asksIn(millis: Long): Int {
            val before = pings
            advanceTimeBy(millis)
            return pings - before
        }
        // The first two minutes: every fifteen seconds.
        assertEquals(8, asksIn(2 * 60_000L + 1))
        // Up to ten minutes: every half minute.
        assertEquals(16, asksIn(8 * 60_000L))
        // Up to an hour: every minute.
        assertEquals(50, asksIn(50 * 60_000L))
        // After that: every five minutes.
        assertEquals(12, asksIn(60 * 60_000L))
        assertEquals(15_000L, ServerWatch.againAfter(0))
        assertEquals(300_000L, ServerWatch.againAfter(3 * 3_600_000L))
    }

    @Test
    fun notAskedAfterWhileNothingWantsToKnow() = runTest {
        var wanted = true
        val watch = ServerWatch(
            backgroundScope, ping = { pings++; answer() }, cameOnline = { online++ }, signInGone = { signedOut++ },
            wanted = { wanted },
        )
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        // The app goes out of sight with nothing playing and nothing waiting.
        wanted = false
        val asked = pings
        advanceTimeBy(ServerWatch.AGAIN_MILLIS * 20 + 1)
        assertEquals(asked, pings)
        // It comes to the front again: asked at once, not at the next turn.
        wanted = true
        answer = {}
        watch.nudge()
        runCurrent()
        assertEquals(asked + 1, pings)
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, online)
    }

    @Test
    fun aLateAnswerForAnAccountThatHasGoneChangesNothing() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val watch = ServerWatch(
            backgroundScope,
            // A check that is on its way and can't be called back.
            ping = {
                pings++
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
                throw ApiError.Network("gone")
            },
            cameOnline = { online++ }, signInGone = { signedOut++ },
        )
        watch.check()
        runCurrent()
        assertEquals(1, pings)
        // That account signs out, and another signs in, while the check is out.
        watch.reset()
        // Its answer arrives: the first account's server is gone. That is nothing to do
        // with the account signed in now.
        gate.complete(Unit)
        runCurrent()
        assertFalse(watch.state.value.unreachable)
        assertTrue(watch.state.value.sure)
    }

    @Test
    fun onlyARefusedSignInSignsOut() = runTest {
        val watch = watch()
        answer = { throw ApiError.Server(40, "Wrong username or password") }
        watch.check()
        runCurrent()
        assertEquals(1, signedOut)
    }

    @Test
    fun offlineByHandAsksNothingAndSwitchedOffChecks() = runTest {
        val watch = watch()
        watch.manual(true)
        assertTrue(watch.offline)
        watch.reached(false)
        watch.check()
        runCurrent()
        assertEquals(0, pings)
        // Switched off: the server is asked whether it is really there before it is assumed.
        answer = { throw ApiError.Network("gone") }
        watch.manual(false)
        runCurrent()
        assertEquals(1, pings)
        assertTrue(watch.state.value.unreachable)
    }

    @Test
    fun notAskedWhileAskingCanDoNoGood() = runTest {
        // Android 17, a server on the home network and no permission to reach it.
        mayAsk = false
        val watch = watch()
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        advanceTimeBy(ServerWatch.AGAIN_MILLIS * 3)
        assertEquals(0, pings)
        // Allowed: asked at once.
        mayAsk = true
        answer = {}
        watch.networkBack()
        runCurrent()
        assertFalse(watch.state.value.unreachable)
    }

    @Test
    fun anotherAccountStartsWithTheServerThere() = runTest {
        val watch = watch()
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        watch.reset()
        assertFalse(watch.state.value.unreachable)
        val asked = pings
        advanceTimeBy(ServerWatch.AGAIN_MILLIS * 3)
        assertEquals(asked, pings)
    }

    @Test
    fun offlineModeSwitchedOffCatchesUpWithTheServerWithoutSayingItIsBack() = runTest {
        val watch = watch()
        watch.manual(true)
        runCurrent()
        assertEquals(0, pings)
        // Switched off by hand: the server is asked whether it is there, and it is. What was
        // held while offline goes to it now (Windows' check_connection catches up after any
        // check that finds the server), where it used to wait for the next start of the app.
        // Nothing is said: the switch was in the person's own hand.
        watch.manual(false)
        runCurrent()
        assertEquals(1, pings)
        assertEquals(1, caughtUp)
        assertEquals(0, online)
        // A later ordinary check that finds it there is not a catching up.
        watch.check()
        runCurrent()
        assertEquals(1, caughtUp)
    }

    @Test
    fun offlineModeSwitchedOffWithTheServerGoneCatchesUpWhenItIsBack() = runTest {
        val watch = watch()
        watch.manual(true)
        answer = { throw ApiError.Network("gone") }
        watch.manual(false)
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        assertEquals(0, caughtUp)
        answer = {}
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        // Back from being out of reach: that is the usual coming back, said as such.
        assertEquals(1, online)
        assertEquals(0, caughtUp)
    }

    // ---- From the first instant (offline review 7) --------------------------------------------

    @Test
    fun withNoNetworkAtStartUpItIsOfflineFromTheFirstInstantAndSaysNothingWhenItAnswers() = runTest {
        val watch = watch()
        // The phone has no network: out of reach, now, with nothing asked and waited for.
        answer = { throw ApiError.Network("no network") }
        watch.begin(networkThere = false)
        assertTrue(watch.state.value.unreachable)
        assertTrue(watch.state.value.sure)
        runCurrent()
        assertTrue(watch.offline)
        // A server that answers all the same (on the phone itself, say): caught up with, and
        // not announced as a return.
        answer = {}
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        runCurrent()
        assertFalse(watch.state.value.unreachable)
        assertEquals(0, online)
        assertEquals(1, caughtUp)
    }

    @Test
    fun withANetworkItIsNotSureUntilTheServerHasAnsweredOrFailedTo() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var first = 0
        val watch = ServerWatch(
            backgroundScope,
            ping = { pings++; answer() },
            cameOnline = { online++ }, signInGone = { signedOut++ }, mayAsk = { mayAsk }, caughtUp = { caughtUp++ },
            // The first ask: held here until the test lets it fail.
            firstPing = { first++; gate.await(); throw ApiError.Network("too slow") },
        )
        watch.begin(networkThere = true)
        runCurrent()
        // Asked, and not answered: neither online nor offline is known.
        assertEquals(1, first)
        assertFalse(watch.state.value.sure)
        assertFalse(watch.offline)
        // It fails: out of reach, and that is known.
        gate.complete(Unit)
        runCurrent()
        assertTrue(watch.state.value.sure)
        assertTrue(watch.state.value.unreachable)
        // A later account starts unsure again.
        watch.reset()
        assertTrue(watch.state.value.sure)
        assertFalse(watch.state.value.unreachable)
    }

    // ---- P74 R16: the first ask given up, and its answer late -----------------------------------

    /** A watch whose first ask gives up after four seconds, as the app's does. */
    private fun TestScope.givingUp() = ServerWatch(
        backgroundScope,
        ping = { pings++; answer() },
        cameOnline = { online++ }, signInGone = { signedOut++ }, caughtUp = { caughtUp++ },
        firstGivesUpAfter = 4_000,
    )

    /** The ordinary case: the first ask answered inside its four seconds is the server there,
     *  asked once and at once, with nothing more asked after. */
    @Test
    fun aFirstAskAnsweredInTimeIsTheServerThereWithNothingMoreAsked() = runTest {
        answer = { kotlinx.coroutines.delay(3_000) }
        val watch = givingUp()
        watch.begin(networkThere = true)
        runCurrent()
        assertFalse(watch.state.value.sure)
        advanceTimeBy(3_001)
        runCurrent()
        assertTrue(watch.state.value.sure)
        assertFalse(watch.offline)
        assertEquals(1, pings)
        advanceTimeBy(ServerWatch.AGAIN_MILLIS * 2)
        runCurrent()
        assertEquals("nothing asked once the server is there", 1, pings)
    }

    /** A slow first connection: the first ask is given up at four seconds (out of reach, and
     *  sure of it), and its answer two seconds later brings the app online at once with no
     *  second ping (P75 O1). */
    @Test
    fun aFirstAskGivenUpAndAnsweredLateIsAskedAgainAtOnce() = runTest {
        var asked = 0
        answer = { if (++asked == 1) kotlinx.coroutines.delay(6_000) }
        val watch = givingUp()
        watch.begin(networkThere = true)
        advanceTimeBy(4_001)
        runCurrent()
        assertTrue("given up: out of reach", watch.state.value.unreachable)
        assertTrue(watch.state.value.sure)
        assertEquals(1, pings)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("its answer came: online at once with no second ping", 1, pings)
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, online)
        assertEquals(0, signedOut)
    }

    /** Its late answer with nothing wanting to know (app out of sight, nothing playing or
     *  waiting): nothing asked for it, as for every other ask (second closing round, S-D). */
    @Test
    fun aFirstAskGivenUpAndAnsweredLateAsksNothingWhenNothingWantsToKnow() = runTest {
        var asked = 0
        var wanted = true
        answer = { if (++asked == 1) kotlinx.coroutines.delay(6_000) }
        val watch = ServerWatch(
            backgroundScope,
            ping = { pings++; answer() },
            cameOnline = { online++ }, signInGone = { signedOut++ }, caughtUp = { caughtUp++ },
            wanted = { wanted },
            firstGivesUpAfter = 4_000,
        )
        watch.begin(networkThere = true)
        advanceTimeBy(4_001)
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        wanted = false
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("its answer came, nothing wants to know: nothing asked", 1, pings)
    }

    /** Its late answer an error: nothing is asked before the watch's own turn. */
    @Test
    fun aFirstAskGivenUpThatFailsLateAsksNothingBeforeTheWatchsTurn() = runTest {
        var asked = 0
        answer = { if (++asked == 1) { kotlinx.coroutines.delay(6_000); throw ApiError.Network("gone") } }
        val watch = givingUp()
        watch.begin(networkThere = true)
        advanceTimeBy(4_001 + 3_000)
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        assertEquals(1, pings)
        advanceTimeBy(ServerWatch.AGAIN_MILLIS)
        runCurrent()
        assertEquals("the watch's turn", 2, pings)
        assertFalse(watch.state.value.unreachable)
    }

    /** Its late answer for an account that has gone meanwhile: nothing is asked for it. */
    @Test
    fun aLateAnswerToAGivenUpFirstAskForAnAccountThatHasGoneAsksNothing() = runTest {
        var asked = 0
        answer = { if (++asked == 1) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { kotlinx.coroutines.delay(6_000) } }
        val watch = givingUp()
        watch.begin(networkThere = true)
        advanceTimeBy(4_001)
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        watch.reset()
        advanceTimeBy(ServerWatch.AGAIN_MILLIS * 2)
        runCurrent()
        assertEquals(1, pings)
        assertFalse(watch.state.value.unreachable)
        assertEquals(0, online)
    }

    @Test
    fun losingTheNetworkIsOutOfReachAtOnce() = runTest {
        val watch = watch()
        answer = { throw ApiError.Network("gone") }
        watch.noNetwork()
        assertTrue(watch.state.value.unreachable)
        // And its return is the usual one.
        answer = {}
        watch.networkBack()
        runCurrent()
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, online)
    }

    // ---- Offline mode switched off (offline hardening 2, item 6) ------------------------------

    @Test
    fun offlineModeSwitchedOffIsStillOfflineUntilACheckOfTheServerHasSucceeded() = runTest {
        val watch = watch()
        watch.manual(true)
        // The server is slow to answer the check.
        val heard = kotlinx.coroutines.CompletableDeferred<Unit>()
        answer = { heard.await() }
        watch.manual(false)
        runCurrent()
        assertEquals(1, pings)
        // The switch has moved and nothing has been heard from the server: the app is not
        // online on the strength of that. (It was, at once: the sender of held changes and
        // the downloads started against a server nobody had heard from.)
        assertTrue(watch.offline)
        assertFalse(watch.state.value.manual)
        assertFalse(watch.state.value.sure)
        assertEquals(0, caughtUp)
        // It answers: online, caught up with, and nothing said.
        heard.complete(Unit)
        runCurrent()
        assertFalse(watch.offline)
        assertTrue(watch.state.value.sure)
        assertEquals(1, caughtUp)
        assertEquals(0, online)
    }

    @Test
    fun offlineModeSwitchedOffAndStraightBackOnIsOfflineByHand() = runTest {
        val watch = watch()
        watch.manual(true)
        val heard = kotlinx.coroutines.CompletableDeferred<Unit>()
        answer = { heard.await() }
        watch.manual(false)
        runCurrent()
        watch.manual(true)
        heard.complete(Unit)
        runCurrent()
        // The check's answer changes nothing about a switch that is on again.
        assertTrue(watch.state.value.manual)
        assertTrue(watch.offline)
        assertEquals(0, caughtUp)
        assertEquals(0, online)
    }

    // ---- One ask at a time, the newest answer wins (offline hardening 2, item 8) ---------------

    @Test
    fun aSlowAskThatFailsAfterANewerOneSucceededChangesNothing() = runTest {
        var time = 0L
        val watch = ServerWatch(
            backgroundScope, ping = { pings++; answer() }, cameOnline = { online++ }, signInGone = { signedOut++ },
            mayAsk = { mayAsk }, caughtUp = { caughtUp++ }, clock = { time },
        )
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        // The loop's next ask goes out, and hangs: a connection that will never answer. (It
        // is not let go when its coroutine is, as a blocked read isn't.)
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        answer = { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { slow.await() }; throw ApiError.Network("gone") }
        advanceTimeBy(ServerWatch.AGAIN_MILLIS + 1)
        time += ServerWatch.AGAIN_MILLIS + 1
        val asked = pings
        // An ask in flight is not doubled by a request that failed meanwhile.
        watch.reached(false)
        watch.check()
        runCurrent()
        assertEquals(asked, pings)
        // The app comes to the front a few seconds later: the hanging ask is given up for a
        // new one, which the server answers.
        time += ServerWatch.STALE_ASK_MILLIS + 1
        answer = {}
        watch.nudge()
        runCurrent()
        assertEquals(asked + 1, pings)
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, online)
        // The old ask now fails. It is the older news: the server is still there.
        slow.complete(Unit)
        runCurrent()
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, online)
    }

    // ---- Asking whether it is the newest, and acting on it, are one step (offline hardening 3, item 7)

    @Test
    fun anAskGivenUpForANewerOneCannotPutItsAnswerOverTheNewerOnes() = kotlinx.coroutines.runBlocking {
        // On real threads: the ask that is given up is held at a gate inside it, which is
        // opened only once the newer ask has been answered and acted on. Nothing waits on
        // time; the limit is only so that a test gone wrong at the gate fails.
        kotlinx.coroutines.withTimeout(60_000) {
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
            try {
                val time = java.util.concurrent.atomic.AtomicLong()
                val reply = java.util.concurrent.atomic.AtomicReference<() -> Unit> { throw ApiError.Network("gone") }
                val came = java.util.concurrent.atomic.AtomicInteger()
                // The app is told it is back (`cameOnline`) after the state has said so, once the
                // watch's lock is let go, on the ask's own thread: the test waits for that telling
                // itself, not for the state (PL4: it counted before the telling had run, once, in
                // a full gate on a busy machine).
                val told = java.util.concurrent.CountDownLatch(1)
                // Whether the server may be asked (the permission to reach the home network):
                // the next ask's question about it stands at the gate, and is then answered no.
                val armed = java.util.concurrent.atomic.AtomicBoolean()
                val atGate = java.util.concurrent.CountDownLatch(1)
                val gate = java.util.concurrent.CountDownLatch(1)
                val watch = ServerWatch(
                    scope, ping = { reply.get()() }, cameOnline = { came.incrementAndGet(); told.countDown() }, signInGone = {},
                    mayAsk = {
                        if (armed.compareAndSet(true, false)) {
                            atGate.countDown()
                            gate.await()
                            false
                        } else {
                            true
                        }
                    },
                    clock = { time.get() },
                )
                try {
                    // Out of reach.
                    watch.check()
                    watch.state.first { it.unreachable }
                    // An ask goes out, and stands at the gate.
                    armed.set(true)
                    watch.check()
                    atGate.await()
                    val old = scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList()
                    // A few seconds on the app comes to the front: that ask is given up for a
                    // new one, which the server answers. It is back.
                    time.addAndGet(ServerWatch.STALE_ASK_MILLIS + 1)
                    reply.set {}
                    watch.nudge()
                    watch.state.first { !it.unreachable }
                    told.await()
                    // The old ask now comes to its end: it may not ask, which is "no answer".
                    // It is the older news. (It used to act on that without asking whether it
                    // was the newest, and put the app out of reach of a server it had just
                    // heard from.)
                    gate.countDown()
                    old.forEach { it.join() }
                    assertFalse(watch.state.value.unreachable)
                    assertEquals(1, came.get())
                } finally {
                    gate.countDown()
                }
            } finally {
                scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            }
        }
    }

    // ---- P75 O1, O2, O6 & hostile orderings (a, b, g, h, i) ------------------------------------

    /** Ordering (a): a non-first ping gives up at 5 s; a late yes at 8 s brings it online at once
     *  with no second ping; a late no changes nothing and leaves it offline. */
    @Test
    fun pingGivesUpAtFiveSecondsAndLateYesBringsItOnlineWithNoSecondPing() = runTest {
        answer = { kotlinx.coroutines.delay(8_000) }
        val watch = watch()
        watch.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue("given up at 5 s", watch.state.value.unreachable)
        assertEquals(1, pings)
        advanceTimeBy(3_000)
        runCurrent()
        assertFalse("late yes at 8 s brings it online", watch.state.value.unreachable)
        assertEquals("no second ping", 1, pings)
        assertEquals(1, online)

        // Late no: stays offline, no extra ping before AGAIN_MILLIS.
        pings = 0
        online = 0
        answer = { kotlinx.coroutines.delay(8_000); throw ApiError.Network("gone") }
        val watch2 = watch()
        watch2.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(watch2.state.value.unreachable)
        assertEquals(1, pings)
        advanceTimeBy(3_000)
        runCurrent()
        assertTrue("late no leaves it offline", watch2.state.value.unreachable)
        assertEquals(1, pings)
        assertEquals(0, online)
    }

    /** Ordering (b): a ping that gave up, a newer ping started later; the older one's yes arrives
     *  after the newer one's give-up or failure (or while the newer one is still out and later
     *  fails). Rule: a yes that arrives is the freshest fact and is believed. */
    @Test
    fun olderLateYesIsBelievedAfterNewerGiveUpOrFailure() = runTest {
        // Order 1: ping 1 gives up at 5 s; ping 2 starts at 6 s and gives up at 11 s; ping 1's yes arrives at 12 s.
        val firstGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var n = 0
        val watch = ServerWatch(
            backgroundScope,
            ping = {
                pings++
                if (++n == 1) firstGate.await() else kotlinx.coroutines.delay(30_000)
            },
            cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
        )
        watch.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        advanceTimeBy(1_000)
        watch.browseCheck()
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(2, pings)
        assertTrue(watch.state.value.unreachable)
        firstGate.complete(Unit)
        runCurrent()
        assertFalse("older yes after newer give-up is believed", watch.state.value.unreachable)
        assertEquals(1, online)

        // Order 2 (M2): ping 1 gives up at 5 s; ping 2 starts at 6 s and fails with a REAL refusal;
        // ping 1's older yes arrives at 8 s -> MUST be ignored (still out of reach, no online callback).
        pings = 0
        online = 0
        n = 0
        val firstGate2 = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reached2 = mutableListOf<Boolean>()
        val watch2 = ServerWatch(
            backgroundScope,
            ping = {
                pings++
                if (++n == 1) firstGate2.await() else throw ApiError.Network("The connection was refused.")
            },
            cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
            onPingReached = { reached2 += it },
        )
        watch2.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(watch2.state.value.unreachable)
        assertFalse("5 s give-up alone is unsure, not confirmed", watch2.state.value.confirmed)
        advanceTimeBy(1_000)
        watch2.browseCheck()
        runCurrent()
        assertEquals(2, pings)
        assertTrue(watch2.state.value.confirmedUnreachable)
        assertEquals(listOf(false), reached2)
        firstGate2.complete(Unit)
        runCurrent()
        assertTrue("older yes after newer real refusal must stay offline", watch2.state.value.unreachable)
        assertEquals(0, online)
        assertEquals("old yes did not signal LocalAccess", listOf(false), reached2)

        // Order 3: ping 1 gives up at 5 s; ping 2 starts at 6 s and is in flight when ping 1's yes arrives at 8 s;
        // ping 2 later fails (NonCancellable) at 9 s and must NOT knock it back offline.
        pings = 0
        online = 0
        n = 0
        val firstGate3 = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondFail = kotlinx.coroutines.CompletableDeferred<Unit>()
        val watch3 = ServerWatch(
            backgroundScope,
            ping = {
                pings++
                if (++n == 1) firstGate3.await()
                else {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { secondFail.await() }
                    throw ApiError.Network("gone")
                }
            },
            cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
        )
        watch3.check()
        advanceTimeBy(5_001)
        runCurrent()
        advanceTimeBy(1_000)
        watch3.browseCheck()
        runCurrent()
        assertEquals(2, pings)
        firstGate3.complete(Unit)
        runCurrent()
        assertFalse(watch3.state.value.unreachable)
        secondFail.complete(Unit)
        runCurrent()
        assertFalse("stale in-flight failure after late yes changes nothing", watch3.state.value.unreachable)
    }

    /** Ordering (g): losing the network flips offline immediately and networkBack recovers on first ping. */
    @Test
    fun networkLostIsOfflineAtOnceAndNetworkBackRecoversOnFirstPing() = runTest {
        val watch = ServerWatch(
            backgroundScope, ping = { pings++; answer() }, cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
        )
        watch.noNetwork()
        assertTrue(watch.state.value.unreachable)
        assertEquals(0, pings)
        answer = {}
        watch.networkBack()
        runCurrent()
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, pings)
        assertEquals(1, online)
    }

    /** Ordering (h): manual offline mode never pings or probes from a browse, ever. */
    @Test
    fun manualOfflineModeNeverPingsOrProbesFromBrowse() = runTest {
        val watch = ServerWatch(
            backgroundScope, ping = { pings++; answer() }, cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
        )
        watch.manual(true)
        watch.begin(networkThere = true)
        watch.check()
        watch.reached(false)
        watch.nudge()
        watch.networkBack()
        watch.browseCheck()
        advanceTimeBy(60_000)
        watch.browseCheck()
        runCurrent()
        assertEquals(0, pings)
        assertTrue(watch.offline)
    }

    /** Ordering (i): sign-out or account switch while a ping is out ignores its late yes on the next account. */
    @Test
    fun signOutOrAccountSwitchWhilePingIsOutIgnoresLateYes() = runTest {
        val account1Reply = kotlinx.coroutines.CompletableDeferred<Unit>()
        var call = 0
        val watch = ServerWatch(
            backgroundScope,
            ping = {
                pings++
                if (++call == 1) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { account1Reply.await() }
                else throw ApiError.Network("account 2 server down")
            },
            cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
        )
        // Account 1 ping gives up at 5 s.
        watch.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        // Account switch to Account 2 whose server is down.
        watch.reset()
        watch.begin(networkThere = true)
        runCurrent()
        assertTrue(watch.state.value.unreachable)
        // Account 1's late yes arrives: must NOT flip Account 2 online.
        account1Reply.complete(Unit)
        runCurrent()
        assertTrue("account 1 late yes changed account 2", watch.state.value.unreachable)
        assertEquals(0, online)
    }

    /** O6: while out of reach, a car browse probes only when the last ping began > 5 s ago. */
    @Test
    fun browseCheckWhileUnreachableProbesOnlyWhenLastPingBeganOverFiveSecondsAgo() = runTest {
        val watch = ServerWatch(
            backgroundScope, ping = { pings++; answer() }, cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
        )
        // Online: browseCheck does nothing.
        watch.browseCheck()
        runCurrent()
        assertEquals(0, pings)
        // Go offline at t=0.
        answer = { throw ApiError.Network("gone") }
        watch.check()
        runCurrent()
        assertEquals(1, pings)
        assertTrue(watch.state.value.unreachable)
        // At t=3 s and t=5 s (<= 5 s since last ping began): browseCheck does nothing.
        advanceTimeBy(3_000)
        watch.browseCheck()
        advanceTimeBy(2_000)
        watch.browseCheck()
        runCurrent()
        assertEquals(1, pings)
        // At t=5.001 s (> 5 s) and server back: browseCheck probes once and recovers!
        answer = {}
        advanceTimeBy(1)
        repeat(5) { watch.browseCheck() }
        runCurrent()
        assertEquals("five rapid browseChecks sent one ping", 2, pings)
        assertFalse(watch.state.value.unreachable)
        assertEquals(1, online)
    }

    // ---- P75 step 3: M1 (unsure vs confirmed), M2 (world fence), M4 (LocalAccess ping signal) ---

    /** M1: a later ping's 5 s give-up sets browsing offline (unsure) without setting confirmedOffline
     *  (playback/downloads keep running); real failure promotes to confirmed; first-ask 4 s give-up
     *  is confirmed immediately as on the line. */
    @Test
    fun laterPingGiveUpIsUnsureUntilRealFailureAndConfirmedOnFirstAskOrRealFailure() = runTest {
        // 1. Later ping gives up at 5 s -> browsing offline, playback/downloads NOT offline; late yes at 8 s -> online.
        val lateYesGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val watch = ServerWatch(
            backgroundScope,
            ping = { pings++; lateYesGate.await() },
            cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
        )
        watch.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue("browsing offline at 5 s", watch.offline)
        assertFalse("playback/downloads NOT offline on 5 s wait", watch.state.value.confirmedOffline)
        assertFalse(watch.state.value.confirmedUnreachable)
        lateYesGate.complete(Unit)
        runCurrent()
        assertFalse(watch.offline)
        assertFalse(watch.state.value.confirmedOffline)
        assertEquals(1, online)

        // 2. Later ping gives up at 5 s (unsure), then really fails on the wire -> promoted to confirmed.
        val lateFailGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reached = mutableListOf<Boolean>()
        val watch2 = ServerWatch(
            backgroundScope,
            ping = { lateFailGate.await(); throw ApiError.Network("timed out") },
            cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
            onPingReached = { reached += it },
        )
        watch2.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(watch2.offline)
        assertFalse(watch2.state.value.confirmedOffline)
        assertEquals("no LocalAccess signal on 5 s wait alone", emptyList<Boolean>(), reached)
        lateFailGate.complete(Unit)
        runCurrent()
        assertTrue("promoted to confirmed on real wire failure", watch2.state.value.confirmedOffline)
        assertTrue(watch2.state.value.confirmedUnreachable)
        assertEquals(listOf(false), reached)

        // 3. First ask 4 s give-up is confirmed immediately (unchanged from line).
        val watch3 = ServerWatch(
            backgroundScope,
            ping = { kotlinx.coroutines.delay(10_000) },
            cameOnline = {}, signInGone = {},
            firstGivesUpAfter = 4_000,
            clock = { testScheduler.currentTime },
        )
        watch3.begin(networkThere = true)
        advanceTimeBy(4_001)
        runCurrent()
        assertTrue(watch3.offline)
        assertTrue("first ask 4 s give-up is confirmed as on the line", watch3.state.value.confirmedOffline)
    }

    /** M2: a slow check gives up, then network is lost (tunnel) -> old yes must NOT bring it online
     *  or trigger Back online or LocalAccess. */
    @Test
    fun lateYesAfterNetworkLostChangesNothingAndFiresNoSideEffects() = runTest {
        val oldReply = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reached = mutableListOf<Boolean>()
        val watch = ServerWatch(
            backgroundScope,
            ping = { pings++; kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { oldReply.await() } },
            cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
            onPingReached = { reached += it },
        )
        watch.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(watch.offline)
        assertFalse(watch.state.value.confirmedOffline)
        // Enter tunnel: network lost promotes to confirmed and fences the old ping.
        watch.noNetwork()
        assertTrue(watch.state.value.confirmedOffline)
        // Buffered response from before the tunnel finishes decoding.
        oldReply.complete(Unit)
        runCurrent()
        assertTrue("must stay offline after network loss", watch.state.value.confirmedOffline)
        assertEquals(0, online)
        assertEquals(emptyList<Boolean>(), reached)
    }

    /** M2: Offline mode toggled on and off while an old ping reply is pending -> old reply changes nothing. */
    @Test
    fun lateYesAfterOfflineModeToggledOnAndOffChangesNothing() = runTest {
        val oldReply = kotlinx.coroutines.CompletableDeferred<Unit>()
        val newReply = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reached = mutableListOf<Boolean>()
        var n = 0
        val watch = ServerWatch(
            backgroundScope,
            ping = {
                pings++
                if (++n == 1) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { oldReply.await() }
                else newReply.await()
            },
            cameOnline = { online++ }, signInGone = { signedOut++ }, caughtUp = { caughtUp++ },
            clock = { testScheduler.currentTime },
            onPingReached = { reached += it },
        )
        watch.check()
        advanceTimeBy(5_001)
        runCurrent()
        watch.manual(true)
        watch.manual(false)
        runCurrent()
        assertTrue("still offline until new check answers", watch.offline)
        assertFalse(watch.state.value.sure)
        // Old reply from before Offline toggle arrives: ignored completely.
        oldReply.complete(Unit)
        runCurrent()
        assertTrue(watch.offline)
        assertFalse(watch.state.value.sure)
        assertEquals(0, online)
        assertEquals(0, caughtUp)
        assertEquals(emptyList<Boolean>(), reached)
        // Current check answers: now online quietly (caughtUp).
        newReply.complete(Unit)
        runCurrent()
        assertFalse(watch.offline)
        assertEquals(1, caughtUp)
        assertEquals(0, online)
        assertEquals(listOf(true), reached)
    }

    /** M2: password changed on server (code 40 invalidates pass / worldToken) or sign-out fence
     *  while old ping reply is pending -> no Back online, no catch-up, no LocalAccess side effect. */
    @Test
    fun lateYesAfterPasswordRefusedOrFenceChangesNothing() = runTest {
        var token: Any? = Any()
        val oldReply = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reached = mutableListOf<Boolean>()
        val watch = ServerWatch(
            backgroundScope,
            ping = { pings++; kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { oldReply.await() } },
            cameOnline = { online++ }, signInGone = { signedOut++ }, caughtUp = { caughtUp++ },
            clock = { testScheduler.currentTime },
            worldToken = { token },
            onPingReached = { reached += it },
        )
        watch.check()
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(watch.offline)
        // Password changed on server -> another request received code 40 -> pass refused -> worldToken is null.
        token = null
        oldReply.complete(Unit)
        runCurrent()
        assertTrue("refused pass blocks old yes", watch.offline)
        assertEquals(0, online)
        assertEquals(0, caughtUp)
        assertEquals(emptyList<Boolean>(), reached)

        // Fence (sign-out pressed before reset) blocks old yes and its side effects too.
        val token2 = Any()
        val oldReply2 = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reached2 = mutableListOf<Boolean>()
        val watch2 = ServerWatch(
            backgroundScope,
            ping = { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { oldReply2.await() } },
            cameOnline = { online++ }, signInGone = {},
            clock = { testScheduler.currentTime },
            worldToken = { token2 },
            onPingReached = { reached2 += it },
        )
        watch2.check()
        advanceTimeBy(5_001)
        runCurrent()
        watch2.fence()
        oldReply2.complete(Unit)
        runCurrent()
        assertTrue(watch2.offline)
        assertEquals(0, online)
        assertEquals(emptyList<Boolean>(), reached2)
    }

    /** M4: watch's own ping tells LocalAccess what it observed (blocked -> false, cert error -> true,
     *  ok -> true) without re-entering ServerWatch, and respects the M2 world fence. */
    @Test
    fun watchPingReportsReachabilityToLocalAccessWithoutReenteringWatch() = runTest {
        val reached = mutableListOf<Boolean>()
        val watch = ServerWatch(
            backgroundScope,
            ping = { pings++; answer() },
            cameOnline = { online++ }, signInGone = { signedOut++ },
            clock = { testScheduler.currentTime },
            onPingReached = { reached += it },
        )
        // 1. LocalNetworkBlocked / unanswered network error -> LocalAccess hears false.
        answer = { throw ApiError.Network("Nexus Music isn't allowed to reach devices on your home network.", answered = false, unsent = true) }
        watch.check()
        runCurrent()
        assertEquals(1, pings)
        assertTrue(watch.state.value.confirmedUnreachable)
        assertEquals(listOf(false), reached)

        // 2. Certificate error (answered = true) -> LocalAccess hears true (cert distinction preserved).
        answer = { throw ApiError.Network("The server's certificate isn't one this phone trusts.", answered = true) }
        watch.networkBack()
        runCurrent()
        assertEquals(2, pings)
        assertEquals(listOf(false, true), reached)

        // 3. Server answers OK -> LocalAccess hears true, online once.
        answer = {}
        watch.networkBack()
        runCurrent()
        assertEquals(3, pings)
        assertFalse(watch.offline)
        assertEquals(listOf(false, true, true), reached)
    }
}
