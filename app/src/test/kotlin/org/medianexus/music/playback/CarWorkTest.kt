package org.medianexus.music.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.medianexus.music.store.ListPrefs
import org.medianexus.music.store.Settings

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CarWorkTest {
    // ---- A list's own shuffle ---------------------------------------------------------------

    @Test
    fun shuffleChosenOnAListIsThatListsOwnWhateverShuffleWasBefore() {
        // Shuffle is already on (the last thing played was shuffled). In the car, "Shuffle"
        // at the top of another playlist is chosen: nothing changes overall, so nothing used
        // to be written, and that playlist played in order the next time it was started.
        val before = Settings(shuffle = true, repeat = Repeat.OFF)
        assertTrue(Remembered.differs(before, shuffle = true, repeat = Repeat.OFF, source = "playlist:p1"))
        // The list's own choice is what is remembered (as a change, for other devices too:
        // sync/Chosen.kt), beside how the queue plays overall.
        fun remembered(settings: Settings, shuffle: Boolean, repeat: Int, source: String, now: Long): Settings {
            val overall = Remembered.with(settings, shuffle, repeat)
            return Remembered.listChoice(settings, shuffle, source)?.let { org.medianexus.music.sync.Chosen.made(overall, it, overall.sharedFor, now) } ?: overall
        }
        val after = remembered(before, shuffle = true, repeat = Repeat.OFF, source = "playlist:p1", now = 1_800_000_000)
        assertEquals(ListPrefs(shuffle = true, at = 1_800_000_000), after.lists["playlist:p1"])
        assertTrue(after.shuffle)
        // Remembered: nothing more to write while it plays on.
        assertFalse(Remembered.differs(after, shuffle = true, repeat = Repeat.OFF, source = "playlist:p1"))
        // A list played in order when its own choice was shuffle is told so too.
        val off = remembered(after, shuffle = false, repeat = Repeat.OFF, source = "playlist:p1", now = 1_800_000_100)
        assertEquals(false, off.lists["playlist:p1"]!!.shuffle)
        // What it had chosen besides (its sort) is kept.
        val sorted = Settings(shuffle = true, lists = mapOf("album:a" to ListPrefs(sort = 3, descending = true, sortChosen = true)))
        assertEquals(ListPrefs(shuffle = true, sort = 3, descending = true, sortChosen = true, at = 5), remembered(sorted, true, Repeat.OFF, "album:a", 5).lists["album:a"])
        // A list never shuffled, played in order: nothing to remember. Nor for songs that
        // came from no list.
        assertFalse(Remembered.differs(Settings(), shuffle = false, repeat = Repeat.OFF, source = "playlist:p2"))
        assertTrue(remembered(Settings(), true, Repeat.ALL, source = "", now = 5).lists.isEmpty())
        assertEquals(Repeat.ALL, remembered(Settings(), true, Repeat.ALL, source = "", now = 5).repeat)
    }

    // ---- Work for the car, off the main thread ----------------------------------------------------

    @Test
    fun workThatNeverPausesIsStillGivenUpOnAndRunsOnAnotherThread() = runTest {
        val scope = CoroutineScope(SupervisorJob())
        val asking = Thread.currentThread()
        var worked: Thread? = null
        // Laying out a very long list: it does not pause anywhere a time limit could reach
        // it. Here it is work that has begun and is held at a gate, on its own thread, for
        // as long as the test likes. Wrapped in a limit on the thread that asked, such work
        // held that thread (the main thread) until it had finished, limit or no limit.
        val begun = CountDownLatch(1)
        val gate = CountDownLatch(1)
        try {
            // (The limit runs on this test's clock, which moves on by itself when nothing
            // else can: no real time is waited, however long the limit is.)
            // On a thread of its own that has begun the work before the limit is armed:
            // handed to Dispatchers.Default, the work could still be waiting for a thread
            // when the test's clock (which has nothing else to wait for) reached the limit,
            // and was then never begun at all, and the test waited for it for ever (seen with
            // the machine busy).
            val startedFirst = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    Thread(block).start()
                    begun.await()
                }
            }
            OffMain.within(scope, limitMs = 7_000, on = startedFirst) {
                worked = Thread.currentThread()
                begun.countDown()
                gate.await()
                "too late"
            }
            fail("the answer was waited for")
        } catch (_: TimeoutCancellationException) {
            // Given up on at the limit, with the work still where it was: not when the
            // work chose to finish, which it has not.
            assertEquals("the work finished before it was given up on", 1L, gate.count)
        }
        begun.await()
        assertNotEquals(asking, worked)
        gate.countDown()
        // And an answer in time is the answer. (Worked out on the test's own clock too:
        // on a real thread it would be racing a limit that takes no real time to pass.)
        assertEquals("the songs", OffMain.within(scope, limitMs = 5_000, on = StandardTestDispatcher(testScheduler)) { "the songs" })
        scope.cancel()
    }

    // ---- P75 hostile orderings (c, f, j) ---------------------------------------------------------

    /** Ordering (c): a car browse giving up while a check is already running sends one ping, not
     *  two; five folders giving up together send one ping. */
    @Test
    fun carBrowseGivingUpWhileCheckRunsOrFiveFoldersTogetherSendsOnePing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var pings = 0
        val watch = org.medianexus.music.ServerWatch(
            backgroundScope,
            ping = { pings++; kotlinx.coroutines.delay(10_000) },
            cameOnline = {}, signInGone = {},
            clock = { testScheduler.currentTime },
        )
        // A check is already running when a car browse gives up at 7 s: still one ping.
        val browse = async {
            runCatching {
                OffMain.forCar(backgroundScope, limitMs = 7_000, on = dispatcher, onTimeout = watch::check) {
                    kotlinx.coroutines.delay(30_000)
                }
            }
        }
        testScheduler.advanceTimeBy(5_000)
        watch.check()
        testScheduler.runCurrent()
        assertEquals(1, pings)
        testScheduler.advanceTimeBy(2_001)
        testScheduler.runCurrent()
        assertTrue(browse.await().exceptionOrNull() is org.medianexus.music.net.ApiError.Network)
        assertEquals("browse giving up while a check is running sends one ping, not two", 1, pings)

        pings = 0
        val watch5 = org.medianexus.music.ServerWatch(
            backgroundScope,
            ping = { pings++; kotlinx.coroutines.delay(10_000) },
            cameOnline = {}, signInGone = {},
            clock = { testScheduler.currentTime },
        )
        val five = (1..5).map {
            async {
                runCatching {
                    OffMain.forCar(backgroundScope, limitMs = 7_000, on = dispatcher, onTimeout = watch5::check) {
                        kotlinx.coroutines.delay(30_000)
                    }
                }
            }
        }
        testScheduler.advanceTimeBy(7_001)
        testScheduler.runCurrent()
        five.forEach { assertTrue(it.await().exceptionOrNull() is org.medianexus.music.net.ApiError.Network) }
        assertEquals("five folders giving up together sent one ping", 1, pings)
    }

    /** Ordering (f): every request takes 8 s, warm, driver opens an uncached folder:
     *  give-up at 7 s -> check -> offline at 12 s -> back online at 15 s by the late yes (1 ping). */
    @Test
    fun warmEightSecondServerGivesUpAtSevenOfflineAtTwelveAndBackAtFifteen() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var pings = 0
        var online = 0
        val watch = org.medianexus.music.ServerWatch(
            backgroundScope,
            ping = { pings++; kotlinx.coroutines.delay(8_000) },
            cameOnline = { online++ }, signInGone = {},
            clock = { testScheduler.currentTime },
        )
        val browse = async {
            runCatching {
                OffMain.forCar(backgroundScope, limitMs = 7_000, on = dispatcher, onTimeout = watch::check) {
                    kotlinx.coroutines.delay(8_000)
                    "rows"
                }
            }
        }
        // t = 7 s: browse gives up, triggers watch.check().
        testScheduler.advanceTimeBy(7_001)
        testScheduler.runCurrent()
        assertTrue(browse.await().exceptionOrNull() is org.medianexus.music.net.ApiError.Network)
        assertEquals(1, pings)
        assertFalse("not offline yet at 7 s", watch.state.value.unreachable)
        // t = 12 s (7 s + 5 s): ping gives up -> offline.
        testScheduler.advanceTimeBy(5_000)
        testScheduler.runCurrent()
        assertTrue("offline at ~12 s", watch.state.value.unreachable)
        assertEquals(1, pings)
        // t = 15 s (7 s + 8 s): late yes arrives -> back online with no second ping.
        testScheduler.advanceTimeBy(3_000)
        testScheduler.runCurrent()
        assertFalse("back online by late yes at ~15 s", watch.state.value.unreachable)
        assertEquals("no second ping", 1, pings)
        assertEquals(1, online)
    }

    /** Ordering (j): car disconnects while a browse wait is pending: cancels cleanly, nothing
     *  thrown, and no check storm. */
    @Test
    fun carDisconnectWhileBrowseWaitIsPendingCancelsCleanlyWithNoCheck() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var checks = 0
        var unexpected: Throwable? = null
        var workCancelled = false
        val pending = launch {
            try {
                OffMain.forCar(backgroundScope, limitMs = 7_000, on = dispatcher, onTimeout = { checks++ }) {
                    try {
                        kotlinx.coroutines.delay(30_000)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        workCancelled = true
                        throw e
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                unexpected = e
            }
        }
        testScheduler.advanceTimeBy(2_000)
        testScheduler.runCurrent()
        pending.cancel()
        testScheduler.advanceTimeBy(10_000)
        testScheduler.runCurrent()
        assertEquals("nothing thrown", null, unexpected)
        assertTrue("background work was cancelled", workCancelled)
        assertEquals("no check triggered on disconnect", 0, checks)
    }
}
