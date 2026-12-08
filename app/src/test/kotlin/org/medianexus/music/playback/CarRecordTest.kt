package org.medianexus.music.playback

import java.io.File
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The car record (P77): after a drive, the phone's export says what happened between it and
 * the car, with times, across restarts of the app; above all, a car session in which no car
 * app connected to us or asked for the library.
 */
class CarRecordTest {
    @get:Rule val folder = TemporaryFolder()

    private var wall = 1_800_000_000_000L
    private var since = 100_000L
    private var awake = 100_000L
    private val file get() = File(folder.root, "car-record.json")

    private fun log() = CarLog(file, wall = { wall }, since = { since }, awake = { awake }, run = { it.run() }, every = { _, _ -> null })

    /** Time passes with the phone awake (and the app running, or not: that is the beat's). */
    private fun pass(ms: Long) {
        wall += ms
        since += ms
        awake += ms
    }

    private fun text(log: CarLog) = CarRecord.section(log.book(), ZoneOffset.UTC)

    @Test
    fun aSessionWithNoCarAppIsSaidPlainlyAtThirtySeconds() {
        val log = log()
        log.processBegan(since - 120_000)
        log.car(true)
        repeat(2) { pass(10_000); log.tick() }
        assertFalse(text(log).contains("no car app has connected"))
        pass(10_000)
        log.tick()
        val said = text(log)
        assertTrue(said, said.contains("in the car for 30 s and no car app has connected to Nexus Music or asked for its library in this session"))
        assertTrue(said, said.contains("Car apps: NONE connected to Nexus Music or asked for its library in this session"))
        // Said once, not at every beat.
        repeat(5) { pass(10_000); log.tick() }
        assertEquals(1, Regex("no car app has connected").findAll(text(log)).count())
    }

    @Test
    fun aCarAppThatConnectsAndAsksIsNotSilence() {
        val log = log()
        log.processBegan(since)
        log.cause("a media browser connecting (a car, or the system), to the player")
        log.car(true)
        pass(2_000)
        log.client("com.google.android.projection.gearhead", "let in", car = true, refused = false)
        log.root("com.google.android.projection.gearhead", car = true)
        log.folder("com.google.android.projection.gearhead", "Home", 340, 12, null, car = true)
        log.folder("com.google.android.projection.gearhead", "Playlists", 1_200, null, "sign-in needed or to be renewed", car = true)
        log.errorGiven("com.google.android.projection.gearhead", "sign in")
        repeat(6) { pass(10_000); log.tick() }
        pass(1_000)
        log.car(false)
        val said = text(log)
        assertFalse(said, said.contains("no car app"))
        assertTrue(said, said.contains("Car apps: connected, and asked for the library"))
        assertTrue(said, said.contains("first car app to connect or ask: com.google.android.projection.gearhead, 2 s into the session"))
        assertTrue(said, said.contains("folder Home asked for by com.google.android.projection.gearhead: answered with 12 entries in 340 ms"))
        assertTrue(said, said.contains("folder Playlists asked for by com.google.android.projection.gearhead: answered with an error (sign-in needed or to be renewed) in 1200 ms"))
        assertTrue(said, said.contains("error shown by com.google.android.projection.gearhead: sign in"))
        assertTrue(said, said.contains("car session ended after 1 min 3 s"))
        assertTrue(said, said.contains("by a media browser connecting (a car, or the system), to the player"))
    }

    @Test
    fun aRefusedCarAppIsKeptWithTheReason() {
        val log = log()
        log.car(true)
        log.client("com.google.android.projection.gearhead", "refused (Android trusts it: no; known host: no)", car = true, refused = true)
        repeat(3) { pass(10_000); log.tick() }
        val said = text(log)
        assertTrue(said, said.contains("connection from com.google.android.projection.gearhead: refused (Android trusts it: no; known host: no)"))
        // Refused is not connected: the silence is still said.
        assertTrue(said, said.contains("no car app has connected"))
    }

    @Test
    fun aConnectionLeftFromBeforeTheSessionDoesNotHideTheSilence() {
        // Found on the rig (P77, C8): Android's older kind of connection, Android Auto's, never
        // tells the player it has ended. One from the drive before looks connected still.
        val log = log()
        log.client("com.google.android.projection.gearhead", "let in", car = true, refused = false)
        log.root("com.google.android.projection.gearhead", car = true)
        pass(60_000)
        log.car(true)
        repeat(4) { pass(10_000); log.tick() }
        val said = text(log)
        assertTrue(said, said.contains("connected before it began, and not known to have gone (an older connection may never say): com.google.android.projection.gearhead"))
        assertTrue(said, said.contains("no car app has connected to Nexus Music or asked for its library in this session"))
        assertTrue(said, said.contains("Car apps: NONE connected to Nexus Music or asked for its library in this session"))
    }

    @Test
    fun anAppFrozenThroughTheSessionStillSaysSoAsItEnds() {
        val log = log()
        log.car(true)
        // Not let run for two minutes: no beat; then the session ends.
        pass(120_000)
        log.car(false)
        val said = text(log)
        assertTrue(said, said.contains("no car app has connected to Nexus Music or asked for its library in this session (seen 2 min 0 s in)"))
    }

    @Test
    fun aFrozenAppAndASleepingPhoneAreToldApart() {
        val log = log()
        log.car(true)
        pass(10_000); log.tick()
        // Awake, and the app not let run for 45 s.
        pass(45_000); log.tick()
        // The phone asleep for 60 s.
        wall += 60_000; since += 60_000; awake += 1_000
        log.tick()
        val said = text(log)
        assertTrue(said, said.contains("the app did not run for 45 s while the phone was awake (Android froze or held it back)"))
        assertTrue(said, said.contains("the phone slept for about 59 s"))
    }

    @Test
    fun aSessionOutlivesTheProcessAndIsClosedAsUnseenByTheNext() {
        val first = log()
        first.processBegan(since)
        first.car(true)
        repeat(4) { pass(10_000); first.tick() }
        // The process ends here, without seeing the end. A new one starts later.
        pass(300_000)
        val second = log()
        second.processBegan(since)
        val said = text(second)
        assertTrue(said, said.contains("its end was not seen (the app's process stopped during it)"))
        assertEquals(1, second.book().sessions.size)
        assertTrue(second.book().sessions.single().unseen)
    }

    @Test
    fun theUpdateAndWhetherTheAppWasOpenedSinceAreKept() {
        val log = log()
        log.replaced("0.9.11")
        assertTrue(text(log).contains("opened by the person since: not yet"))
        pass(60_000)
        log.car(true)
        assertTrue(text(log), text(log).contains("the app has not been opened since Android put 0.9.11 in place"))
        log.car(false)
        pass(60_000)
        val again = log()
        again.opened()
        assertTrue(text(again), text(again).contains("opened by the person since: yes"))
    }

    @Test
    fun theProcessCauseIsTheFirstAskerWithinThreeSeconds() {
        val log = log()
        log.processBegan(since - 1_000)
        log.cause("a media button")
        log.cause("the person opening the app")
        assertTrue(text(log).contains("the app's process started at"))
        assertTrue(text(log).contains(", by a media button"))
        val late = log()
        late.processBegan(since - 60_000)
        late.cause("the person opening the app")
        assertTrue(text(late).contains("by something else (not a car app, a media button or the person)"))
    }

    @Test
    fun itIsBoundedInSessionsAndLines() {
        val log = log()
        repeat(CarRecord.SESSIONS + 6) {
            log.car(true)
            repeat(CarRecord.EVENTS + 10) { n -> log.folder("com.android.car.media", "Folder$n", 1, 1, null, car = true) }
            pass(1_000)
            log.car(false)
            pass(1_000)
        }
        repeat(CarRecord.OUTSIDE + 10) { n -> log.client("com.example.car$n", "refused", car = true, refused = true) }
        val book = log.book()
        assertEquals(CarRecord.SESSIONS, book.sessions.size)
        assertTrue(book.sessions.all { it.events.size <= CarRecord.EVENTS })
        assertEquals(CarRecord.OUTSIDE, book.outside.size)
        assertTrue("file ${file.length()} bytes", file.length() < 200_000)
    }

    @Test
    fun aFileThatCannotBeReadStartsAfresh() {
        file.writeText("{not the record")
        val log = log()
        log.car(true)
        assertEquals(1, log.book().sessions.size)
    }

    @Test
    fun nothingButPackageNamesKindsAndTimesGoesIn() {
        // Every text is made from the record's own words and what callers pass: package names,
        // kinds and counts. (A folder is named by its kind, never its title.)
        val log = log()
        log.car(true)
        log.folder("com.google.android.projection.gearhead", "Album", 10, 3, null, car = true)
        // P81: what the car's calls waited on is the record's own words and milliseconds too (the
        // requests' ids, user, token and address never reach it: see CarWaitsTest).
        val call = org.medianexus.music.net.MusicCalls.Call("a list", "al-made-up".hashCode()).apply { acquired = began + 3; behind = "a stream"; wire = began + 1_503 }
        log.firstAsk(false, null)
        log.proof("a stream, 1520 ms from its start")
        log.folder("com.google.android.projection.gearhead", "albums in the server's order", 7_004, 1, null, car = true, gaveUp = true) { CarRecordWords.waits(listOf(call, call), call.began + 2_000) }
        log.artwork("com.google.android.projection.gearhead", 1_600, given = false) { CarRecordWords.waits(listOf(call), call.began + 1_600) }
        val said = text(log)
        assertTrue(said.contains("folder Album asked for by"))
        assertTrue(said, said.contains("its slowest call: a list: queued 0 ms, connecting 3 ms, at the login Gate 1500 ms behind a stream; server had not answered after 497 ms (the slowest of 2)"))
        assertTrue(said, said.contains("artwork asked for by com.google.android.projection.gearhead: not given in 1600 ms"))
        assertTrue(said, said.contains("the music login proven in this process by its first proving request: a stream, 1520 ms from its start"))
        // Nothing that could be an address, a query, an id or anyone's name: words, numbers, package names.
        assertFalse(said, said.contains("al-made-up"))
        assertTrue(said, said.all { it.isLetterOrDigit() || it in " \n.,:;()'+-" })
    }
}
