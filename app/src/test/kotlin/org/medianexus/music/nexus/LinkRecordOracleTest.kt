package org.medianexus.music.nexus

import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Oracles for P86a step 2 (R1–R9).
 * Verified failing on 2d404f06 before step-2 code changes; now verified green on step 2.
 */
class LinkRecordOracleTest {
    private fun tempFile(): File = File(Files.createTempDirectory("link-oracle").toFile(), "link-record.json")

    private fun throwingLinkLog(): LinkLog = object : LinkLog(tempFile(), inline = true) {
        private fun boom(): Nothing = throw RuntimeException("observer exploded")
        override fun activity(started: Boolean) = boom()
        override fun service(created: Boolean) = boom()
        override fun serviceBound(front: Boolean, kind: LinkBindKind) = boom()
        override fun serviceStarted(kind: LinkStartKind) = boom()
        override fun eligibility(source: LinkEligSource, on: Boolean) = boom()
        override fun quiet(armed: Boolean) = boom()
        override fun lineAsked(line: Long, front: Boolean, playing: Boolean, quiet: Boolean, held: Boolean, paused: Boolean) = boom()
        override fun lineOpened(line: Long) = boom()
        override fun lineReady(line: Long) = boom()
        override fun leavingWrite(line: Long, res: LinkWriteResult) = boom()
        override fun lineClosed(line: Long, who: LinkCloseWho) = boom()
        override fun openRefused(line: Long, why: LinkRefuseWhy, httpStatus: Int?) = boom()
        override fun lineStatus(raw: String?) = boom()
        override fun wakeDeadline(inMs: Long) = boom()
        override fun wake(lateMs: Long, replaced: Boolean) = boom()
        override fun askReached(line: Long, kind: String?) = boom()
        override fun replyHanded(line: Long, kind: String?, outcome: String?, refusal: String?) = boom()
        override fun frameWrite(line: Long, res: LinkWriteResult) = boom()
    }

    private fun stalledLinkLog(): Pair<LinkLog, CountDownLatch> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val log = LinkLog(
            tempFile(),
            wall = System::currentTimeMillis,
            since = System::currentTimeMillis,
            awake = System::currentTimeMillis,
            screenState = {
                entered.countDown()
                release.await(30, TimeUnit.SECONDS)
                true to false
            },
        )
        log.activity(true)
        assertTrue("worker did not enter stall", entered.await(2, TimeUnit.SECONDS))
        return log to release
    }

    @Test
    fun oracle1_throwingWakeObserverNeverAbortsRealWake() {
        val worker = ScheduledThreadPoolExecutor(1)
        try {
            val woke = CountDownLatch(1)
            val timer = WakeTimer(
                worker = worker,
                now = System::currentTimeMillis,
                onWake = { _, _ -> throw RuntimeException("observer exploded") },
                heldBack = {},
            )
            timer.replace(System.currentTimeMillis() + 10L, System.currentTimeMillis()) { woke.countDown() }
            assertTrue("real wake was aborted by throwing observer", woke.await(2, TimeUnit.SECONDS))
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun oracle1_throwingClockAndScreenStateInLinkLogNeverEscapesToCaller() {
        val log = LinkLog(
            tempFile(),
            wall = { throw IllegalStateException("wall clock broken") },
            since = { throw IllegalStateException("mono clock broken") },
            awake = { throw IllegalStateException("awake clock broken") },
            screenState = { throw IllegalStateException("power manager down") },
            inline = true,
        )
        log.lineAsked(1L, front = true, playing = false, quiet = false, held = false, paused = false)
        log.activity(started = true)
        log.lineClosed(1L, LinkCloseWho.CORE_CANCEL)
        log.wake(5_000L, replaced = false)
    }

    @Test
    fun oracle1_liveDriverEffectsIdenticalWithNullThrowingAndStalledObservers() {
        fun drive(log: LinkLog?): Pair<List<JsonObject>, List<String>> {
            val worker = ScheduledThreadPoolExecutor(1)
            val events = mutableListOf<JsonObject>()
            val statuses = mutableListOf<String>()
            var mono = 10_000L
            try {
                val use = LiveUse(foreground = true, playing = false, steering = true, connected = true, localPermission = true, quietSince = null, oneHost = true)
                val driver = LiveDriver(
                    worker = worker, use = { use }, online = { true }, http = { OkHttpClient() }, now = { mono },
                    whenReadable = { it() }, event = { events.add(it) }, grant = { null }, oneHost = true,
                    shown = { statuses.add(it) }, linkLog = log,
                )
                val scope = AppScope(buildJsonObject { put("generation", 1) })
                val session = AppSession(scope, verified = true, offline = false)
                driver.configure(session, "https://example.invalid".toHttpUrl())
                val lineId = buildJsonObject { put("account_generation", 1); put("line_generation", 2) }
                driver.apply(driver.receive(buildJsonObject {
                    put("effects", JsonArray(listOf(
                        buildJsonObject { put("show", buildJsonObject { put("status", "opening"); put("words", "Connecting") }) },
                        buildJsonObject { put("open", buildJsonObject { put("permit", buildJsonObject { put("line", lineId); put("serial", 1) }) }) },
                    )))
                    put("next_ms", JsonPrimitive(mono + 5_000L))
                }, mono))
                driver.apply(driver.receive(buildJsonObject {
                    put("effects", JsonArray(listOf(
                        buildJsonObject { put("show", buildJsonObject { put("status", "ready"); put("words", "Connected") }) },
                        buildJsonObject { put("ready", buildJsonObject { put("line", lineId); put("ready", buildJsonObject { put("place", "p1") }) }) },
                    )))
                }, mono))
                mono += 500L
                driver.apply(driver.receive(buildJsonObject {
                    put("effects", JsonArray(listOf(
                        buildJsonObject { put("cancel", buildJsonObject { put("line", lineId) }) },
                        buildJsonObject { put("show", buildJsonObject { put("status", "reopening"); put("words", "Reconnecting") }) },
                    )))
                    put("next_ms", JsonPrimitive(mono + 1_000L))
                }, mono))
                driver.stop()
            } finally {
                worker.shutdownNow()
            }
            return events to statuses
        }

        val baseline = drive(null)
        val throwingClock = LinkLog(tempFile(), wall = { throw RuntimeException("clock boom") }, since = { throw RuntimeException("mono boom") }, inline = true)
        val withThrowingClock = drive(throwingClock)
        val (stalled, release) = stalledLinkLog()
        val withStalled = try { drive(stalled) } finally { release.countDown() }

        assertEquals("effects diverged with throwing observer", baseline.first, withThrowingClock.first)
        assertEquals("statuses diverged with throwing observer", baseline.second, withThrowingClock.second)
        assertEquals("effects diverged with stalled observer", baseline.first, withStalled.first)
        assertEquals("statuses diverged with stalled observer", baseline.second, withStalled.second)
        // Verify WakeTimer directly with ThrowingLinkLog too:
        val w = ScheduledThreadPoolExecutor(1)
        try {
            val woke = CountDownLatch(1)
            val t = WakeTimer(w, System::currentTimeMillis, onWake = { l, r -> throwingLinkLog().wake(l, r) }, heldBack = {})
            t.replace(System.currentTimeMillis() + 10L, System.currentTimeMillis()) { woke.countDown() }
            assertTrue(woke.await(2, TimeUnit.SECONDS))
        } finally {
            w.shutdownNow()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun oracle1_phoneLinkEffectsIdenticalWithNullThrowingAndStalledObservers() = kotlinx.coroutines.test.runTest {
        fun drive(log: LinkLog?): List<JsonObject> {
            val sent = mutableListOf<JsonObject>()
            val link = PhoneLink(
                backgroundScope, { true }, {}, { emptyMap() },
                clock = { testScheduler.currentTime },
                dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
                nativeTurn = { _, _ ->
                    buildJsonObject {
                        put("effects", JsonArray(listOf(
                            buildJsonObject { put("send", buildJsonObject { put("n", 1) }) },
                            buildJsonObject { put("peer_ask", buildJsonObject { put("line", 2); put("stage", "reached"); put("kind", "adopt") }) },
                            buildJsonObject { put("peer_ask", buildJsonObject { put("line", 2); put("stage", "handed"); put("kind", "adopt"); put("outcome", "refused"); put("why", "busy") }) },
                        )))
                    }
                },
                oneHost = true,
                linkLog = log,
            )
            link.open(1, { sent += it }, {})
            link.ingress(buildJsonObject {
                put("line", buildJsonObject {
                    put("effects", JsonArray(listOf(buildJsonObject {
                        put("ready", buildJsonObject {
                            put("line", buildJsonObject { put("account_generation", 1); put("line_generation", 2) })
                            put("ready", buildJsonObject { put("places", JsonArray(emptyList())) })
                        })
                    })))
                })
                put("link_ready", JsonPrimitive(true))
            })
            testScheduler.runCurrent()
            return sent
        }
        val baseline = drive(null)
        val throwingClock = LinkLog(tempFile(), wall = { throw RuntimeException("clock") }, since = { throw RuntimeException("mono") }, inline = true)
        val withThrowing = drive(throwingClock)
        val (stalled, release) = stalledLinkLog()
        val withStalled = try { drive(stalled) } finally { release.countDown() }
        assertEquals(baseline, withThrowing)
        assertEquals(baseline, withStalled)
        assertEquals(1, baseline.size)
    }

    @Test
    fun oracle2_flood100kWhileWorkerHeldStaysBoundedDropsAndCounts() {
        val file = tempFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val saves = AtomicInteger(0)
        val mono = AtomicLong(10_000L)
        val wall = AtomicLong(1_700_000_000_000L)
        val log = LinkLog(
            file,
            wall = { wall.get() },
            since = { mono.get() },
            awake = { mono.get() },
            screenState = {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                true to false
            },
            onSave = { saves.incrementAndGet() },
        )
        // Hold the sole worker inside screenState().
        log.activity(true)
        assertTrue("worker did not enter stall", entered.await(2, TimeUnit.SECONDS))

        val t0 = System.nanoTime()
        for (i in 1..100_000) {
            log.lineAsked(i.toLong(), front = true, playing = false, quiet = false, held = false, paused = false)
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("caller blocked too long: ${elapsedMs}ms", elapsedMs < 3_000L)

        // Release worker and inspect dropped count & coalesced saves inside 30 s test time.
        release.countDown()
        val book = log.book()
        val expectedDropped = 100_000 - LinkRecord.QUEUE_CAPACITY
        val droppedLine = book.events.find { it.text == "$expectedDropped entries dropped" }
        assertTrue("expected '$expectedDropped entries dropped', got tail: ${book.events.takeLast(5)}", droppedLine != null)
        assertTrue("book size must stay bounded <= 600, got ${book.events.size}", book.events.size <= LinkRecord.MAX_ENTRIES)
        // Post more events inside the 30 s window: at most 1 save in 30 s test time.
        mono.addAndGet(15_000L); wall.addAndGet(15_000L)
        for (i in 1..20) log.lineStatus("reopening")
        log.book() // drain worker without calling section()
        assertTrue("expected at most 1 save in 30 s test time, got ${saves.get()}", saves.get() <= 1)
    }

    @Test
    fun oracle2_coalescedSaveAtMostOnceIn30sAndSavesOnExport() {
        val file = tempFile()
        var wall = 1_700_000_000_000L
        var mono = 10_000L
        val saves = AtomicInteger(0)
        val log = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, inline = true, onSave = { saves.incrementAndGet() })
        for (i in 1..10) {
            wall += 2_000L; mono += 2_000L
            log.lineClosed(i.toLong(), LinkCloseWho.TRANSPORT_RESET)
        }
        assertEquals("expected exactly 1 coalesced save within 20 s", 1, saves.get())
        // Export triggers one save if dirty.
        log.section()
        assertEquals("expected export to flush once", 2, saves.get())
        // Next event after 30 s saves again.
        wall += 31_000L; mono += 31_000L
        log.lineClosed(11L, LinkCloseWho.TRANSPORT_END)
        assertEquals("expected save after 30 s interval", 3, saves.get())
    }

    @Test
    fun oracle3a_awakeEventJustBeforeLateWakeAndOverdueReplacedTimer() {
        val rec = LinkRecord(null)
        rec.record(1L, "ready", 1_000L, mono = 1_000L, seq = 1L, awake = 1_000L)
        // Intervening awake event at t = 40 s just before the 38 s late wake at t = 40.005 s:
        rec.record(0L, "eligibility route: on", 40_000L, mono = 40_000L, seq = 2L, awake = 40_000L)
        rec.wake(lateMs = 38_000L, replaced = false, at = 40_005L, mono = 40_005L, seq = 3L, awake = 40_005L)
        val text = LinkRecord.section(rec.book, ZoneOffset.UTC)
        assertFalse("must never invent sleep prose: $text", text.contains("phone slept"))
        assertFalse("must never invent 'not run' prose: $text", text.contains("not run for"))
        assertTrue("must report measured wake lateness and elapsed/awake deltas:\n$text",
            text.contains("wake late 38 s (since prev: elapsed 5 ms, awake 5 ms)"))

        // Overdue timer replaced before it ran: WakeTimer records lateness at replacement.
        val worker = ScheduledThreadPoolExecutor(1)
        try {
            var clock = 10_000L
            val log = LinkLog(tempFile(), wall = { 1_700_000_000_000L + clock }, since = { clock }, awake = { clock }, inline = true)
            log.lineReady(1L)
            val timer = WakeTimer(worker, now = { clock }, onWake = { late, replaced -> log.wake(late, replaced) }, heldBack = {})
            timer.replace(next = 15_000L, at = 10_000L) {}
            // Clock jumps past deadline (e.g. freeze/suspend), then a turn replaces the timer before it runs.
            clock = 50_000L
            timer.replace(next = null, at = 50_000L, wake = null)
            val replacedText = log.section()
            assertTrue("expected overdue replaced timer line:\n$replacedText",
                replacedText.contains("wake replaced late 35 s (since prev: elapsed 40 s, awake 40 s)"))
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun oracle3b_expiryAfterThawWithNoLeavingWriteAndOldAttemptAttribution() {
        val file = tempFile()
        var wall = 1_700_000_000_000L
        var mono = 10_000L
        val log = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, inline = true)
        val worker = ScheduledThreadPoolExecutor(1)
        try {
            val use = LiveUse(foreground = false, playing = false, steering = true, connected = true, localPermission = true, quietSince = mono, oneHost = true)
            val driver = LiveDriver(
                worker = worker, use = { use }, online = { true }, http = { OkHttpClient() }, now = { mono },
                whenReadable = { it() }, event = {}, grant = { null }, oneHost = true, linkLog = log,
            )
            val scope = AppScope(buildJsonObject { put("generation", 1) })
            val session = AppSession(scope, verified = true, offline = false)
            driver.configure(session, "https://example.invalid".toHttpUrl())
            val lineId = buildJsonObject { put("account_generation", 1); put("line_generation", 4) }
            driver.apply(driver.receive(buildJsonObject {
                put("effects", JsonArray(listOf(buildJsonObject {
                    put("open", buildJsonObject { put("permit", buildJsonObject { put("line", lineId); put("serial", 1) }) })
                })))
            }, mono))
            driver.apply(driver.receive(buildJsonObject {
                put("effects", JsonArray(listOf(buildJsonObject {
                    put("ready", buildJsonObject { put("line", lineId); put("ready", buildJsonObject { put("place", "p1") }) })
                })))
            }, mono))
            mono += 42_000L; wall += 42_000L
            driver.apply(driver.receive(buildJsonObject {
                put("effects", JsonArray(listOf(buildJsonObject {
                    put("cancel", buildJsonObject { put("line", lineId) })
                })))
            }, mono))
            driver.stop()
        } finally {
            worker.shutdownNow()
        }
        val text = LinkRecord.section(log.book(), ZoneOffset.UTC)
        assertFalse("must not guess silence/open timeout/quiet expiry:\n$text",
            text.contains("silence") || text.contains("open timeout") || text.contains("quiet expiry"))
        assertTrue("must state core cancel, cause not known here, leaving=none:\n$text",
            text.contains("[p1 l4] closed (core cancel, cause not known here, leaving=none)"))

        // Per-attempt attribution: attempt 4 opens and writes leaving, attempt 5 opens, old attempt 4 closes -> attributed to l4!
        val rec = LinkRecord(null)
        rec.opened(4L, 1_000L, mono = 1_000L, seq = 1L, awake = 1_000L)
        rec.leavingWrite(4L, LinkWriteResult.WRITTEN, 2_000L, mono = 2_000L, seq = 2L, awake = 2_000L)
        rec.opened(5L, 3_000L, mono = 3_000L, seq = 3L, awake = 3_000L)
        rec.closed(4L, LinkCloseWho.TRANSPORT_END, 4_000L, mono = 4_000L, seq = 4L, awake = 4_000L)
        rec.closed(5L, LinkCloseWho.TRANSPORT_RESET, 6_000L, mono = 6_000L, seq = 5L, awake = 6_000L)
        val perAttempt = LinkRecord.section(rec.book, ZoneOffset.UTC)
        assertTrue(perAttempt, perAttempt.contains("[p1 l4] closed (transport end, leaving=written, open 3 s)"))
        assertTrue(perAttempt, perAttempt.contains("[p1 l5] closed (transport reset, leaving=none, open 3 s)"))
    }

    @Test
    fun oracle3c_activityStartRacingWorkerAskIsSortedAndCarriesGateInputs() {
        val rec = LinkRecord(null)
        // Worker's ask arrives at recorder FIRST (mono=1002), activity start arrives SECOND (mono=1000):
        rec.record(2L, "asked (front=yes, playing=no, quiet=no, held=no, paused=no)", at = 1_700_000_001_002L, mono = 1_002L, seq = 2L, awake = 1_002L)
        rec.record(0L, "activity started (screen on, locked no)", at = 1_700_000_001_000L, mono = 1_000L, seq = 1L, awake = 1_000L)
        rec.record(0L, "service bound (front=yes, media3)", at = 1_700_000_001_003L, mono = 1_003L, seq = 3L, awake = 1_003L)
        val text = LinkRecord.section(rec.book, ZoneOffset.UTC)
        val actIdx = text.indexOf("activity started (screen on, locked no)")
        val askIdx = text.indexOf("asked (front=yes, playing=no, quiet=no, held=no, paused=no)")
        val bindIdx = text.indexOf("service bound (front=yes, media3)")
        assertTrue("expected activity started before asked before service bound:\n$text", actIdx in 0 until askIdx && askIdx < bindIdx)
        assertFalse("must never say player made (person)", text.contains("player made"))
    }

    @Test
    fun oracle3d_replyWhoseSendIsRefusedNeverSaysAnswered() {
        val file = tempFile()
        var wall = 1_700_000_000_000L
        var mono = 10_000L
        val log = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, inline = true)
        log.askReached(3L, "adopt")
        mono += 5L; wall += 5L
        log.replyHanded(3L, "adopt", "refused", "busy")
        mono += 5L; wall += 5L
        log.frameWrite(3L, LinkWriteResult.NOT_ATTEMPTED)
        val text = LinkRecord.section(log.book(), ZoneOffset.UTC)
        assertTrue(text, text.contains("[p1 l3] ask reached the app (adopt)"))
        assertTrue(text, text.contains("[p1 l3] reply handed to send (adopt, refused: busy)"))
        assertTrue(text, text.contains("[p1 l3] frame write: not attempted"))
        assertFalse("must never claim 'answered':\n$text", text.contains("answered"))
    }

    @Test
    fun oracle4_damagedOrOlderFormFileWithNewlineAndFreeTextIsRejected() {
        // Case 1: older form (form=1 when current is 2) with hostile newline & private free text.
        val file1 = tempFile()
        file1.writeText("""{"form":1,"proc":3,"events":[{"at":1700000000000,"proc":3,"line":1,"text":"opened\ninjected ada@example.invalid ${"Z".repeat(200)}"}]}""")
        val log1 = LinkLog(file1, wall = { 1_700_000_005_000L }, since = { 5_000L }, awake = { 5_000L }, inline = true)
        val exported1 = log1.section()
        assertFalse("poisoned free text leaked:\n$exported1", exported1.contains("injected") || exported1.contains("ada@example.invalid"))
        assertEquals("older form must be discarded completely", 0, log1.book().events.size)
        assertEquals("proc resets to 1 after discarding older form", 1, log1.book().proc)

        // Case 2: current form (form=2) with one valid row, one poisoned newline row, one over-length row, and >600 rows.
        val file2 = tempFile()
        val validRows = (1..610).joinToString(",") { i ->
            """{"at":${1_700_000_000_000L + i},"mono":$i,"seq":$i,"proc":2,"line":$i,"text":"opened"}"""
        }
        val badNewline = """{"at":1700000000999,"mono":999,"seq":999,"proc":2,"line":1,"text":"opened\nsecret-token"}"""
        val badFreeText = """{"at":1700000001000,"mono":1000,"seq":1000,"proc":2,"line":1,"text":"Porch-PC played Midnight Train"}"""
        val badOverlong = """{"at":1700000001001,"mono":1001,"seq":1001,"proc":2,"line":1,"text":"asked (${"a".repeat(160)})"}"""
        file2.writeText("""{"form":2,"proc":2,"events":[$badNewline,$badFreeText,$badOverlong,$validRows]}""")
        val log2 = LinkLog(file2, wall = { 1_700_000_005_000L }, since = { 5_000L }, awake = { 5_000L }, inline = true)
        val book2 = log2.book()
        val exported2 = log2.section()
        assertEquals("count cap must apply on load", 600, book2.events.size)
        assertEquals("dropped must count 3 invalid + 10 overflow = 13", 13, book2.dropped)
        assertFalse(exported2, exported2.contains("secret-token") || exported2.contains("Porch-PC") || exported2.contains("Midnight"))
    }
}
