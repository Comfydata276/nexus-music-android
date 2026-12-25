package org.medianexus.music.playback

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowActivityManager

/**
 * The car record, when the app's main thread is frozen. A car's questions are answered on that
 * thread, so the record would only show a car that asks nothing: it has to say itself that the
 * thread did not answer, and that Android ended the app for it. By the test's own clock, and with
 * a main thread that runs only when it is told to.
 */
@RunWith(RobolectricTestRunner::class)
class CarMainThreadTest {
    @get:Rule val folder = TemporaryFolder()

    private var wall = 1_800_000_000_000L
    private var since = 100_000L
    private var awake = 100_000L
    private var frozen = false
    private val waiting = ArrayList<Runnable>()

    private fun log() = CarLog(
        File(folder.root, "car-record.json"), wall = { wall }, since = { since }, awake = { awake },
        run = { it.run() }, every = { _, _ -> null }, main = { if (frozen) waiting += it else it.run() },
    )

    private fun pass(ms: Long, asleep: Boolean = false) {
        wall += ms
        since += ms
        if (!asleep) awake += ms
    }

    private fun beat(log: CarLog) {
        pass(CarRecord.TICK_MS)
        log.tick()
    }

    private fun thaw() {
        frozen = false
        waiting.toList().also { waiting.clear() }.forEach { it.run() }
    }

    private fun text(log: CarLog) = CarRecord.section(log.book(), ZoneOffset.UTC)
    private fun count(said: String, words: String) = Regex.fromLiteral(words).findAll(said).count()

    @Test
    fun aMainThreadThatAnswersIsNotSpokenOf() {
        val log = log()
        log.processBegan(since)
        log.car(true)
        repeat(20) { beat(log) }
        assertFalse(text(log), text(log).contains("main thread"))
    }

    @Test
    fun aFrozenMainThreadIsSaidOnceAtTheNextBeatAndWhenItAnswersAgain() {
        val log = log()
        log.processBegan(since)
        log.car(true)
        beat(log)
        // It freezes after this beat, and the next beat is the first to ask it.
        frozen = true
        beat(log)
        assertFalse(text(log), text(log).contains(SILENT))
        beat(log)
        assertTrue(text(log), text(log).contains("the app's main thread did not answer for 10 s"))
        repeat(4) { beat(log) }
        assertEquals("said once, not at every beat", 1, count(text(log), SILENT))
        assertEquals("and asked once: nothing piles up on it", 1, waiting.size)
        pass(3_000)
        thaw()
        assertTrue(text(log), text(log).contains("the app's main thread answered again, after 53 s"))
        // Another freeze is another line in the count.
        beat(log)
        frozen = true
        repeat(2) { beat(log) }
        assertTrue(text(log), text(log).contains(Regex("did not answer for 10 s .*\\(2 times")))
    }

    @Test
    fun aMainThreadFrozenAsTheCarBeginsIsSaidAtTheFirstBeatAndKeptIfTheAppEndsThere() {
        val log = log()
        log.processBegan(since)
        frozen = true
        log.car(true)
        beat(log)
        assertTrue(text(log), text(log).contains(SILENT))
        // The app is gone, and its record is read by the next one.
        assertTrue(text(log()), text(log()).contains(SILENT))
    }

    /** An ordinary drive with much browsing fills a session's lines; these are the ones it is all for. */
    @Test
    fun aFrozenMainThreadIsSaidInASessionThatIsFullToo() {
        val log = log()
        log.processBegan(since)
        log.car(true)
        repeat(CarRecord.EVENTS + 5) { log.client("made.up.app$it", "let in", car = false, refused = false) }
        assertTrue("full", log.book().sessions.single().dropped > 0)
        beat(log)
        frozen = true
        repeat(2) { beat(log) }
        assertTrue(text(log), text(log).contains("the app's main thread did not answer for 10 s"))
        thaw()
        assertTrue(text(log), text(log).contains("the app's main thread answered again, after 10 s"))
        pass(45_000)
        log.tick()
        assertTrue(text(log), text(log).contains("the app did not run for 45 s"))
        // Again and again, each of another length: none is lost, and the lines have an end.
        for (more in 1..12) {
            beat(log)
            frozen = true
            beat(log)
            pass(CarRecord.TICK_MS + more * 1_000)
            log.tick()
            thaw()
        }
        val events = log.book().sessions.single().events
        assertEquals("every one counted", 13, events.filter { it.text.startsWith(SILENT) }.sumOf { it.count })
        assertEquals("the lines of it", 8, events.count { it.text.startsWith(SILENT) })
        assertTrue("${events.size}", events.size <= CarRecord.EVENTS + 3 * 8)
        assertEquals("the latest is the last seen", events.filter { it.text.startsWith(SILENT) }.maxOf { it.last }, events.last { it.text.startsWith(SILENT) }.last)
    }

    @Test
    fun aPhoneThatSleptOrAnAppHeldBackIsNotCalledFrozen() {
        val log = log()
        log.processBegan(since)
        log.car(true)
        beat(log)
        // Asked, and the whole app stopped before the main thread's turn came.
        frozen = true
        beat(log)
        pass(600_000, asleep = true)
        log.tick()
        assertTrue(text(log), text(log).contains("the phone slept for about"))
        assertFalse(text(log), text(log).contains(SILENT))
        thaw()
        frozen = true
        beat(log)
        pass(45_000)
        log.tick()
        assertTrue(text(log), text(log).contains("the app did not run for 45 s while the phone was awake"))
        assertFalse(text(log), text(log).contains(SILENT))
        // Let run again, and the main thread still doesn't answer: that is its own.
        beat(log)
        assertTrue(text(log), text(log).contains(SILENT))
    }

    @Test
    fun anEndForNotAnsweringIsToldInTheCarSessionItCutShortAndOnlyOnce() {
        val first = log()
        first.processBegan(since)
        first.car(true)
        repeat(3) { beat(first) }
        pass(8_000)
        val end = wall
        pass(60_000)
        val second = log()
        second.processBegan(since) { listOf(end) }
        val session = second.book().sessions.single()
        assertEquals(CarEvent(end, ENDED), session.events.last())
        assertEquals(emptyList<CarEvent>(), second.book().outside)
        // Android goes on remembering it.
        log().processBegan(since) { listOf(end) }
        assertEquals(1, count(text(log()), ENDED))
    }

    @Test
    fun anEndForNotAnsweringWithNoCarIsToldOutsideTheSessions() {
        val first = log()
        first.processBegan(since)
        first.car(true)
        beat(first)
        first.car(false)
        pass(500_000)
        val earlier = wall
        pass(500_000)
        val later = wall
        val second = log()
        // Android gives the latest first.
        second.processBegan(since) { listOf(later, earlier) }
        assertEquals(listOf(earlier, later), second.book().outside.map { it.at })
        assertEquals(0, second.book().sessions.single().events.count { it.text == ENDED })
        // Asking Android can fail, and the record goes on.
        val third = log()
        third.processBegan(since) { throw IllegalStateException("not now") }
        third.car(true)
        assertEquals(2, third.book().sessions.size)
    }

    @Test
    fun onlyAnEndForNotAnsweringIsTakenFromAndroidsList() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val manager = shadowOf(app.getSystemService(ActivityManager::class.java))
        fun ended(reason: Int, at: Long) = manager.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder().setProcessName(app.packageName).setReason(reason).setTimestamp(at).build(),
        )
        ended(ApplicationExitInfo.REASON_USER_REQUESTED, 1_000)
        ended(ApplicationExitInfo.REASON_ANR, 2_000)
        ended(ApplicationExitInfo.REASON_LOW_MEMORY, 3_000)
        assertEquals(listOf(2_000L), endedForNotAnswering(app))
    }

    private companion object {
        const val SILENT = "the app's main thread did not answer for"
        const val ENDED = "Android ended the app because it did not answer"
    }
}
