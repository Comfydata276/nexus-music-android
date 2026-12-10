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
    fun aCarAppConnectedOneSecondBeforeTheSessionBeginsCounts() {
        // The X-ray of P81's fault (r13, Session 18): a car app connects a moment before the
        // session begins; the session names it, never says NONE connected, and writes no 30 s silence.
        val log = log()
        log.client("com.google.android.projection.gearhead", "let in", car = true, refused = false)
        pass(1_000)
        log.car(true)
        repeat(4) { pass(10_000); log.tick() }
        val said = text(log)
        assertTrue(said, said.contains("Car apps: connected, and did not ask for the library"))
        assertTrue(said, said.contains("com.google.android.projection.gearhead"))
        assertFalse(said, said.contains("NONE connected"))
        assertFalse(said, said.contains("no car app has connected"))

        // And with a top-folder ask a moment before the session began too: both connected and asked.
        val asked = CarLog(File(folder.root, "car-record-preask.json"), wall = { wall }, since = { since }, awake = { awake }, run = { it.run() }, every = { _, _ -> null })
        asked.client("com.google.android.projection.gearhead", "let in", car = true, refused = false)
        asked.root("com.google.android.projection.gearhead", car = true)
        pass(1_000)
        asked.car(true)
        repeat(4) { pass(10_000); asked.tick() }
        val askedText = text(asked)
        assertTrue(askedText, askedText.contains("Car apps: connected, and asked for the library"))
        assertFalse(askedText, askedText.contains("NONE connected"))
        assertFalse(askedText, askedText.contains("no car app has connected"))
    }

    @Test
    fun aCarAppAskingForFoldersOrArtworkWithNoConnectionEventCounts() {
        val log = log()
        log.car(true)
        pass(2_000)
        log.folder("com.google.android.projection.gearhead", "Home", 25, 4, null, car = true)
        repeat(4) { pass(10_000); log.tick() }
        val said = text(log)
        assertTrue(said, said.contains("Car apps: connected, and asked for the library"))
        assertTrue(said, said.contains("first car app to connect or ask: com.google.android.projection.gearhead, 2 s into the session"))
        assertFalse(said, said.contains("NONE connected"))
        assertFalse(said, said.contains("no car app has connected"))

        // Artwork asked during a session with no connection event counts as well.
        val art = CarLog(File(folder.root, "car-record-art.json"), wall = { wall }, since = { since }, awake = { awake }, run = { it.run() }, every = { _, _ -> null })
        art.car(true)
        pass(3_000)
        art.artwork("com.google.android.projection.gearhead", 40, given = true) { null }
        repeat(4) { pass(10_000); art.tick() }
        val artText = text(art)
        assertTrue(artText, artText.contains("Car apps: connected, and asked for the library"))
        assertTrue(artText, artText.contains("first car app to connect or ask: com.google.android.projection.gearhead, 3 s into the session"))
        assertFalse(artText, artText.contains("NONE connected"))
        assertFalse(artText, artText.contains("no car app has connected"))

        // A folder ask 1 s before the session begins with no connection event also belongs to it.
        val pre = CarLog(File(folder.root, "car-record-prefolder.json"), wall = { wall }, since = { since }, awake = { awake }, run = { it.run() }, every = { _, _ -> null })
        pre.folder("com.google.android.projection.gearhead", "Home", 12, 4, null, car = true)
        pass(1_000)
        pre.car(true)
        repeat(4) { pass(10_000); pre.tick() }
        val preText = text(pre)
        assertTrue(preText, preText.contains("Car apps: connected, and asked for the library"))
        assertTrue(preText, preText.contains("first car app to connect or ask: com.google.android.projection.gearhead, 0 s into the session"))
        assertFalse(preText, preText.contains("NONE connected"))
        assertFalse(preText, preText.contains("no car app has connected"))
    }

    @Test
    fun aCarAppThatDisconnectsBeforeTheSessionBeginsLeavesNoneConnected() {
        val log = log()
        log.client("com.google.android.projection.gearhead", "let in", car = true, refused = false)
        log.root("com.google.android.projection.gearhead", car = true)
        pass(500)
        log.clientGone("com.google.android.projection.gearhead", car = true)
        pass(500)
        log.car(true)
        repeat(4) { pass(10_000); log.tick() }
        val said = text(log)
        assertTrue(said, said.contains("Car apps: NONE connected to Nexus Music or asked for its library in this session"))
        assertTrue(said, said.contains("in the car for 30 s and no car app has connected to Nexus Music or asked for its library in this session"))
        assertFalse(said, said.contains("connected before it began"))
    }

    @Test
    fun twoSessionsInARowDoNotLetTheSecondInheritTheFirstsCarApp() {
        val log = log()
        // First session: a car app connects and asks (and never sends disconnect, like Android Auto).
        log.car(true)
        pass(1_000)
        log.client("com.google.android.projection.gearhead", "let in", car = true, refused = false)
        log.root("com.google.android.projection.gearhead", car = true)
        log.folder("com.google.android.projection.gearhead", "Home", 15, 4, null, car = true)
        pass(2_000)
        log.car(false)
        // Second session begins only 2 s later with no car app connecting or asking.
        pass(2_000)
        log.car(true)
        repeat(4) { pass(10_000); log.tick() }
        log.car(false)
        val said = text(log)
        val session2 = said.substringAfter("  Session 2:").substringBefore("  Session 1:")
        val session1 = said.substringAfter("  Session 1:")
        assertTrue(session1, session1.contains("Car apps: connected, and asked for the library"))
        assertFalse(session1, session1.contains("no car app has connected"))
        assertTrue(session2, session2.contains("Car apps: NONE connected to Nexus Music or asked for its library in this session"))
        assertTrue(session2, session2.contains("in the car for 30 s and no car app has connected to Nexus Music or asked for its library in this session"))

        // Same when the car app connected 1 s before the first session rather than during it.
        val pre = CarLog(File(folder.root, "car-record-two-pre.json"), wall = { wall }, since = { since }, awake = { awake }, run = { it.run() }, every = { _, _ -> null })
        pre.client("com.google.android.projection.gearhead", "let in", car = true, refused = false)
        pass(1_000)
        pre.car(true)
        pass(2_000)
        pre.car(false)
        pass(1_000)
        pre.car(true)
        repeat(4) { pass(10_000); pre.tick() }
        val preText = text(pre)
        val preSession2 = preText.substringAfter("  Session 2:").substringBefore("  Session 1:")
        val preSession1 = preText.substringAfter("  Session 1:")
        assertTrue(preSession1, preSession1.contains("Car apps: connected, and did not ask for the library"))
        assertFalse(preSession1, preSession1.contains("no car app has connected"))
        assertTrue(preSession2, preSession2.contains("Car apps: NONE connected to Nexus Music or asked for its library in this session"))
        assertTrue(preSession2, preSession2.contains("in the car for 30 s and no car app has connected to Nexus Music or asked for its library in this session"))
    }

    @Test
    fun thePhonesOwnAppAskingNeverCountsAsACarApp() {
        val ownUid = 10_042
        assertFalse(CarRecordWords.isCarApp("org.medianexus.music", ownUid, ownUid))
        assertFalse(CarRecordWords.isCarApp("com.google.android.projection.gearhead", ownUid, ownUid))
        assertTrue(CarRecordWords.isCarApp("com.google.android.projection.gearhead", ownUid + 1, ownUid))
        assertTrue(CarRecordWords.isCarApp("com.android.car.media", ownUid + 1, ownUid))

        val ownCar = CarRecordWords.isCarApp("org.medianexus.music", ownUid, ownUid)
        val log = log()
        log.client("org.medianexus.music", "let in as the app's own screens", car = ownCar, refused = false)
        log.root("org.medianexus.music", car = ownCar)
        log.folder("org.medianexus.music", "Home", 5, 4, null, car = ownCar)
        pass(1_000)
        log.car(true)
        log.client("org.medianexus.music", "let in as the app's own screens", car = ownCar, refused = false)
        log.root("org.medianexus.music", car = ownCar)
        log.folder("org.medianexus.music", "Home", 5, 4, null, car = ownCar)
        repeat(4) { pass(10_000); log.tick() }
        val said = text(log)
        assertTrue(said, said.contains("Car apps: NONE connected to Nexus Music or asked for its library in this session"))
        assertTrue(said, said.contains("in the car for 30 s and no car app has connected to Nexus Music or asked for its library in this session"))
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
        log.car(false)
        // P82: a car app connecting shortly before the next session begins.
        log.client("com.google.android.projection.gearhead", "let in", car = true, refused = false)
        pass(1_000)
        log.car(true)
        val said = text(log)
        assertTrue(said.contains("folder Album asked for by"))
        assertTrue(said, said.contains("its slowest call: a list: queued 0 ms, connecting 3 ms, at the login Gate 1500 ms behind a stream; server had not answered after 497 ms (the slowest of 2)"))
        assertTrue(said, said.contains("artwork asked for by com.google.android.projection.gearhead: not given in 1600 ms"))
        assertTrue(said, said.contains("the music login proven in this process by its first proving request: a stream, 1520 ms from its start"))
        // Nothing that could be an address, a query, an id or anyone's name: words, numbers, package names.
        assertFalse(said, said.contains("al-made-up"))
        assertTrue(said, said.all { it.isLetterOrDigit() || it in " \n.,:;()'+-" })
    }

    @Test
    fun legacyTransportRemovalNamesRemainingConnectionsUntilLastDisconnects() {
        val log = log()
        val pkg = "com.google.android.projection.gearhead"
        log.car(true)
        // Browser connects, then legacy transport controller connects (count = 2).
        log.client(pkg, "let in", car = true, refused = false)
        log.client(pkg, "let in", car = true, refused = false)
        pass(300_000)
        // Legacy transport controller removed while browser connection still remains (count = 1).
        log.clientGone(pkg, car = true, legacyTransport = true)
        val mid = text(log)
        assertTrue(mid, mid.contains("$pkg legacy transport controller removed (1 still connected)"))
        assertFalse(mid, mid.contains("$pkg disconnected"))
        // Last connection gone (count = 0): real disconnect.
        pass(60_000)
        log.clientGone(pkg, car = true)
        val end = text(log)
        assertTrue(end, end.contains("$pkg disconnected"))
        assertTrue(end, end.all { it.isLetterOrDigit() || it in " \n.,:;()'+-" })

        // Transport-only connection reaching count 0 still logs a real disconnect.
        val solo = CarLog(File(folder.root, "car-record-solo.json"), wall = { wall }, since = { since }, awake = { awake }, run = { it.run() }, every = { _, _ -> null })
        solo.car(true)
        solo.client(pkg, "let in", car = true, refused = false)
        pass(300_000)
        solo.clientGone(pkg, car = true, legacyTransport = true)
        val soloText = text(solo)
        assertTrue(soloText, soloText.contains("$pkg disconnected"))
        assertFalse(soloText, soloText.contains("still connected"))
    }
}
