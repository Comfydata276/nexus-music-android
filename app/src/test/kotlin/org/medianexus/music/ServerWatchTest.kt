package org.medianexus.music

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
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
 * `check_connection`, `check_server`). Most tests use a virtual clock. One short recovery
 * also runs the periodic delay on the real dispatcher.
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

        // Also exercise the real delay and dispatcher. No nudge or second check from
        // the test: only the watch's timer can bring this server back.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            kotlinx.coroutines.withTimeout(5_000) {
                val back = kotlinx.coroutines.CompletableDeferred<Unit>()
                var asks = 0
                val real = ServerWatch(
                    this,
                    ping = { if (++asks == 1) throw ApiError.Network("gone") },
                    cameOnline = { back.complete(Unit) },
                    signInGone = {},
                    againMillis = 100,
                )
                val started = System.nanoTime()
                real.check()
                back.await()
                assertTrue("the timer waited a full turn", System.nanoTime() - started >= 100_000_000L)
                assertEquals(2, asks)
                assertFalse(real.offline)
            }
        }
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
     *  sure of it), and its answer two seconds later is the server there: asked again at once,
     *  not at the watch's turn fifteen seconds on. It used to be thrown away with the ask. */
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
        assertTrue("its answer may still come", watch.state.value.late)
        assertEquals(1, pings)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("its answer came: asked again at once", 2, pings)
        assertEquals(Reach(), watch.state.value)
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
        advanceTimeBy(4_001)
        runCurrent()
        assertTrue(watch.state.value.late)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals("out of reach, and nothing more to come", Reach(unreachable = true), watch.state.value)
        assertEquals(1, pings)
        advanceTimeBy(ServerWatch.AGAIN_MILLIS)
        runCurrent()
        assertEquals("the watch's turn", 2, pings)
        assertFalse(watch.state.value.unreachable)
    }

    /** Its late answer a refusal of the login: the server is there. (It was taken as no answer, and
     *  a song waiting for it was stopped as "not downloaded".) */
    @Test
    fun aFirstAskGivenUpAndRefusedLateIsTheServerThere() = runTest {
        var asked = 0
        answer = { if (++asked == 1) kotlinx.coroutines.delay(6_000); throw ApiError.Server(40, "wrong") }
        val watch = givingUp()
        watch.begin(networkThere = true)
        advanceTimeBy(4_001)
        runCurrent()
        assertTrue(watch.state.value.late)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals("asked again at once", 2, pings)
        assertEquals(Reach(), watch.state.value)
    }

    /** The same with the login set aside by then, so that nothing more is sent with it: the answer
     *  still counts as on its way until the login's own check has said that the server is there. */
    @Test
    fun aFirstAskRefusedLateIsStillAwaitedWhileTheLoginIsSetAside() = runTest {
        var aside = false
        val watch = ServerWatch(
            backgroundScope,
            ping = { pings++; if (!aside) kotlinx.coroutines.delay(6_000); aside = true; throw ApiError.Server(40, "wrong") },
            cameOnline = { online++ }, signInGone = { signedOut++ }, caughtUp = { caughtUp++ },
            firstGivesUpAfter = 4_000,
            setAside = { aside },
        )
        watch.begin(networkThere = true)
        advanceTimeBy(6_001)
        runCurrent()
        assertEquals(Reach(unreachable = true, late = true), watch.state.value)
        watch.musicChecked(ServerWatch.Heard.THERE)
        assertEquals(Reach(), watch.state.value)
    }

    /** The network lost while its answer is awaited: nothing more is to come. */
    @Test
    fun aFirstAskGivenUpIsNoLongerLateOnceTheNetworkIsLost() = runTest {
        answer = { kotlinx.coroutines.delay(60_000) }
        val watch = givingUp()
        watch.begin(networkThere = true)
        advanceTimeBy(4_001)
        runCurrent()
        assertTrue(watch.state.value.late)
        watch.noNetwork()
        assertEquals(Reach(unreachable = true), watch.state.value)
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

    // ---- P75r step 2: S4 (ping 502 coalescing + LocalAccess true), manual offline, sign-out ----

    /** P75r S4: a 502 on the ping itself flips out of reach once, coalesces its own onUnsound
     *  callback without starting a second ping, and tells LocalAccess true (an HTTP answer arrived,
     *  matching the line). */
    @Test
    fun http502OnPingMarksOutOfReachOnceWithNoSecondPingAndTellsLocalAccessTrue() = kotlinx.coroutines.runBlocking {
        val loopback = java.net.InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))
        val server = mockwebserver3.MockWebServer()
        server.start(loopback, 0)
        val client = org.medianexus.music.net.Http.client("test", dns = { listOf(loopback) })
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val api = org.medianexus.music.net.Subsonic(
                server.url("").toString().trimEnd('/'),
                "alice",
                org.medianexus.music.net.MusicLogin(org.medianexus.music.net.Handed("salt", "tok")),
                client,
                org.medianexus.music.net.OfflineSwitch(),
                kotlinx.coroutines.Dispatchers.IO,
            )
            val localAccess = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
            val pings = java.util.concurrent.atomic.AtomicInteger()
            val unsound = java.util.concurrent.atomic.AtomicInteger()
            lateinit var watch: ServerWatch
            watch = ServerWatch(
                scope,
                ping = {
                    pings.incrementAndGet()
                    api.ping(quiet = true)
                },
                cameOnline = {},
                signInGone = {},
                againMillis = 60_000L,
            )
            // Exact wiring of Graph.kt: onReached -> LocalAccess + watch, onUnsound -> watch only.
            api.onReached = { ok ->
                localAccess += ok
                watch.reached(ok)
            }
            api.onUnsound = {
                unsound.incrementAndGet()
                watch.reached(false)
            }

            server.enqueue(mockwebserver3.MockResponse(code = 502, headers = okhttp3.Headers.headersOf("Content-Type", "text/html"), body = "<html>502</html>"))
            watch.check()
            watch.state.first { it.unreachable }
            kotlinx.coroutines.delay(50)
            assertEquals("ping 502 must not trigger a second ping", 1, pings.get())
            assertEquals(1, server.requestCount)
            assertEquals("watch's own ping must never invoke onUnsound", 0, unsound.get())
            assertEquals("LocalAccess must hear true on HTTP answer as on the line", listOf(true), localAccess.toList())

            // Recovery ping succeeds: LocalAccess told true, no extra ping.
            server.enqueue(mockwebserver3.MockResponse(code = 200, headers = okhttp3.Headers.headersOf("Content-Type", "application/json"), body = """{"subsonic-response":{"status":"ok","serverVersion":"0.55"}}"""))
            watch.nudge()
            watch.state.first { !it.unreachable }
            kotlinx.coroutines.delay(50)
            assertEquals("recovery ping must not trigger an extra ping", 2, pings.get())
            assertEquals(2, server.requestCount)
            assertEquals(0, unsound.get())
            assertEquals(listOf(true, true), localAccess.toList())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            server.close()
        }
    }

    /** P75r step 3 F2: first ping's 502 arriving AFTER the 4 s give-up and AFTER a later check
     *  has brought the watch back in reach starts no further ping and keeps the watch online. */
    @Test
    fun staleFirstPing502AfterRecoveryStartsNoFurtherPing() = kotlinx.coroutines.runBlocking {
        val loopback = java.net.InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))
        val firstPingArrived = java.util.concurrent.CountDownLatch(1)
        val releaseFirst502 = java.util.concurrent.CountDownLatch(1)
        val reqNum = java.util.concurrent.atomic.AtomicInteger()
        val server = mockwebserver3.MockWebServer()
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse {
                return if (reqNum.incrementAndGet() == 1) {
                    firstPingArrived.countDown()
                    releaseFirst502.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    mockwebserver3.MockResponse(code = 502, headers = okhttp3.Headers.headersOf("Content-Type", "text/html"), body = "<html>502</html>")
                } else {
                    mockwebserver3.MockResponse(code = 200, headers = okhttp3.Headers.headersOf("Content-Type", "application/json"), body = """{"subsonic-response":{"status":"ok","serverVersion":"0.55"}}""")
                }
            }
        }
        server.start(loopback, 0)
        val client = org.medianexus.music.net.Http.client("test", dns = { listOf(loopback) })
        // The watch's own work on one thread, so that the test can let a step of it finish before
        // it does the next thing (see step 1).
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val watchThread = worker.asCoroutineDispatcher()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + watchThread)
        try {
            // Proven login so the second ping is not held behind the first at MusicLogin.Gate.
            val api = org.medianexus.music.net.Subsonic(
                server.url("").toString().trimEnd('/'),
                "alice",
                org.medianexus.music.net.MusicLogin(org.medianexus.music.net.Handed("salt", "tok"), proven = true),
                client,
                org.medianexus.music.net.OfflineSwitch(),
                kotlinx.coroutines.Dispatchers.IO,
            )
            val pings = java.util.concurrent.atomic.AtomicInteger()
            val unsound = java.util.concurrent.atomic.AtomicInteger()
            val firstPingEnded = kotlinx.coroutines.CompletableDeferred<Unit>()
            lateinit var watch: ServerWatch
            watch = ServerWatch(
                scope,
                ping = {
                    val n = pings.incrementAndGet()
                    try {
                        api.ping(quiet = true)
                    } finally {
                        if (n == 1) firstPingEnded.complete(Unit)
                    }
                },
                cameOnline = {},
                signInGone = {},
                firstGivesUpAfter = 100L,
                againMillis = 60_000L,
            )
            api.onReached = { ok -> watch.reached(ok) }
            api.onUnsound = {
                unsound.incrementAndGet()
                watch.reached(false)
            }

            // 1. Cold start: first ping held on the server; gives up after 100 ms -> offline.
            watch.begin(networkThere = true)
            assertTrue(firstPingArrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
            kotlinx.coroutines.withTimeout(3_000) { watch.state.first { it.unreachable } }
            assertEquals(1, pings.get())
            // The give-up marks the watch out of reach and then ends the first ask, in one step on
            // the watch's thread. A nudge that lands between the two finds an ask still out, begun
            // 100 ms before (under STALE_ASK_MILLIS), and rightly asks nothing; on a loaded machine
            // that gap was hit and the watch waited for its 60 s turn (K4). A later check is one
            // made after the first ask has ended: the step is let finish first.
            kotlinx.coroutines.withContext(watchThread) {}

            // 2. Later check brings the watch back online while the first ping is still out.
            watch.nudge()
            kotlinx.coroutines.withTimeout(3_000) { watch.state.first { !it.unreachable } }
            assertEquals(2, pings.get())

            // 3. Stale first ping's 502 now lands -> must NOT invoke onUnsound or start a 3rd ping.
            releaseFirst502.countDown()
            // Landed: its ping has returned (anything it was to tell has been told), and whatever
            // that started on the watch's thread has had its turn there.
            kotlinx.coroutines.withTimeout(10_000) { firstPingEnded.await() }
            kotlinx.coroutines.withContext(watchThread) {}
            assertEquals("stale first ping 502 must not call onUnsound", 0, unsound.get())
            assertEquals("stale first ping 502 after recovery must start no further ping", 2, pings.get())
            assertEquals(2, server.requestCount)
            assertFalse("watch must stay online", watch.state.value.unreachable)
        } finally {
            releaseFirst502.countDown()
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            worker.shutdown()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            server.close()
        }
    }

    /** P75r ordering (f): with the person's own Offline mode on, reached/check send zero pings. */
    @Test
    fun manualOfflineModeNeverChecksFromUnsoundOrFailure() = runTest {
        var pings = 0
        val watch = ServerWatch(
            backgroundScope,
            ping = { pings++ },
            cameOnline = {},
            signInGone = {},
            clock = { testScheduler.currentTime },
        )
        watch.manual(true)
        watch.reached(false)
        watch.reached(true)
        watch.check()
        advanceTimeBy(60_000)
        watch.reached(false)
        runCurrent()
        assertEquals(0, pings)
        assertTrue(watch.state.value.manual)
    }

    /** P75r ordering (g): sign-out (reset) while a check asked by onUnsound/reached is in flight
     *  changes nothing for the next account (the line's generation fence still holds). */
    @Test
    fun signOutWhileUnsoundCheckIsOutChangesNothingForNextAccount() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var pings = 0
        var came = 0
        val watch = ServerWatch(
            backgroundScope,
            ping = {
                if (++pings == 1) {
                    gate.await()
                    throw ApiError.Network("account 1 down")
                }
            },
            cameOnline = { came++ },
            signInGone = {},
            clock = { testScheduler.currentTime },
        )
        // Account 1: R1/onUnsound triggers a check that stays in flight.
        watch.reached(false)
        runCurrent()
        assertEquals(1, pings)
        // Sign out and switch to Account 2 (healthy).
        watch.reset()
        watch.begin(networkThere = true)
        runCurrent()
        assertEquals(2, pings)
        assertFalse(watch.state.value.unreachable)
        // Account 1's check completes with failure -> must not knock Account 2 offline.
        gate.complete(Unit)
        runCurrent()
        assertFalse("account 1 failure must not touch account 2", watch.state.value.unreachable)
        assertEquals(0, came)
    }
}
