package org.medianexus.music.nexus

import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import java.util.concurrent.ScheduledThreadPoolExecutor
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

class LinkRecordTest {
    private fun tempFile(): File = File(Files.createTempDirectory("link-record-test").toFile(), "link-record.json")

    @Test
    fun boundsAt600EntriesCountsDroppedAndCapsSize() {
        val file = tempFile()
        var wall = 1_700_000_000_000L
        var mono = 1_000L
        val log = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, run = Runnable::run)
        for (i in 1..650) {
            wall += 100L; mono += 100L
            log.lineAsked(i.toLong())
        }
        val book = log.book()
        assertEquals(600, book.events.size)
        assertEquals(50, book.dropped)
        assertEquals(51L, book.events.first().line)
        assertEquals(650L, book.events.last().line)
        val section = LinkRecord.section(book, ZoneOffset.UTC)
        assertTrue(section.contains("(50 earlier lines not kept)"))

        // Worst-case encoded size: 600 distinct 140-char lines stays well under 160 KB.
        val rec = LinkRecord(null, 0L, 0L)
        for (i in 1..LinkRecord.MAX_ENTRIES) {
            rec.record(i.toLong(), "x".repeat(200), wall + i, mono + i, mono + i)
        }
        assertTrue(rec.book.events.all { it.text.length == LinkRecord.MAX_CHARS })
        val worstBytes = LinkRecord.encode(rec.book).toByteArray().size
        assertTrue("expected worst-case <= 160 KB, got $worstBytes", worstBytes <= 160_000)
    }

    @Test
    fun foldsOnlyConsecutiveIdenticalEntriesAndIncrementsProcAcrossRestarts() {
        val file = tempFile()
        var wall = 1_700_000_000_000L
        var mono = 1_000L
        val log1 = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, run = Runnable::run)
        log1.peerAsk(2L, LinkAskStage.RECEIVED, LinkAskKind.LOOK)
        wall += 2_000L; mono += 2_000L
        log1.peerAsk(2L, LinkAskStage.RECEIVED, LinkAskKind.LOOK)
        wall += 2_000L; mono += 2_000L
        log1.peerAsk(2L, LinkAskStage.ANSWERED, LinkAskKind.LOOK)
        wall += 2_000L; mono += 2_000L
        log1.peerAsk(2L, LinkAskStage.RECEIVED, LinkAskKind.LOOK)

        val b1 = log1.book()
        assertEquals(1, b1.proc)
        assertEquals(3, b1.events.size)
        assertEquals(2, b1.events[0].count)
        assertEquals(1, b1.events[2].count)

        wall += 1_000L; mono += 1_000L
        val log2 = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, run = Runnable::run)
        log2.activity(started = true, screenOn = true, locked = false)
        val b2 = log2.book()
        assertEquals(2, b2.proc)
        assertEquals(4, b2.events.size)
        val text = LinkRecord.section(b2, ZoneOffset.UTC)
        assertTrue(text.contains("[p1 l2] peer ask received (look)  (2 times, last "))
        assertTrue(text.contains("[p2] activity started (screen on, locked no)"))
    }

    @Test
    fun distinguishesAwakeFreezeFromSleepAndSilentWhenIdle() {
        val rec = LinkRecord(null, since = 10_000L, awake = 10_000L)
        // Idle with no line open and no late wake: no spurious gap.
        rec.record(0L, "activity started (screen on, locked no)", 1_000L, since = 60_000L, awake = 60_000L)
        assertEquals(1, rec.book.events.size)

        // Idle with a 30 s quiet stretch while awake and no late wake: no spurious gap.
        rec.record(1L, "ready", 2_000L, since = 62_000L, awake = 62_000L)
        rec.record(1L, "peer ask received (look)", 32_000L, since = 92_000L, awake = 92_000L)
        assertEquals(3, rec.book.events.size)

        // Freeze for 40 s while awake; wake fires 12 s late.
        assertTrue(rec.wake(lateMs = 12_000L, at = 72_000L, since = 132_000L, awake = 132_000L))
        assertTrue(rec.book.events.last().text.contains("not run for 40 s while phone awake (wake late 12 s)"))

        // Device sleeps 35 s out of 40 s elapsed.
        assertTrue(rec.wake(lateMs = 10_000L, at = 112_000L, since = 172_000L, awake = 137_000L))
        assertTrue(rec.book.events.last().text.contains("phone slept 35 s (wake late 10 s, awake 5 s)"))
    }

    @Test
    fun privacyNoMadeUpNamesAddressesOrTitlesInRecordOrExport() {
        val secrets = listOf(
            "Porch-Living-Room-PC",
            "ada.lovelace@example.invalid",
            "https://192.168.1.77:8443/nexus",
            "192.168.1.77",
            "Midnight Train to Nowhere",
            "secret-bearer-token-999",
        )
        val file = tempFile()
        var wall = 1_700_000_000_000L
        var mono = 1_000L
        val log = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, run = Runnable::run)
        // Exercise every LinkLog hook.
        log.activity(started = true, screenOn = true, locked = false)
        log.activity(started = false, screenOn = false, locked = true)
        LinkServiceEvent.entries.forEach { ev -> LinkServiceCause.entries.forEach { c -> log.service(ev, c) } }
        LinkEligSource.entries.forEach { s -> log.eligibility(s, true); log.eligibility(s, false) }
        log.quiet(LinkQuietEvent.ARMED)
        log.quiet(LinkQuietEvent.KEPT)
        log.quiet(LinkQuietEvent.CLEARED, LinkEligSource.ACTIVITY)
        log.quiet(LinkQuietEvent.FIRED, lateMs = 250L)
        log.lineAsked(7L)
        LinkOpenReason.entries.forEach { log.lineOpened(7L, it) }
        log.lineReady(7L)
        LinkCloseWhy.entries.forEach { log.lineClosed(7L, LinkCloseWho.CORE, it, LinkLeaving.WRITTEN, 35_000L) }
        log.retryScheduled(7L, 1_000L)
        LinkRefuseWhy.entries.forEach { log.retryRefused(7L, it, 403) }
        LinkAskStage.entries.forEach { st -> LinkAskKind.entries.forEach { k -> log.peerAsk(7L, st, k, LinkAskRefusal.CANNOT) } }

        // Also drive LiveDriver with a server URL and refusal body carrying every secret.
        val worker = ScheduledThreadPoolExecutor(1)
        try {
            var use = LiveUse(foreground = false, playing = false, steering = true, connected = true, localPermission = false, quietSince = mono, oneHost = true)
            val driver = LiveDriver(
                worker = worker,
                use = { use },
                online = { true },
                http = { OkHttpClient() },
                now = { mono },
                whenReadable = { it() },
                event = {},
                grant = { null },
                oneHost = true,
                linkLog = log,
            )
            val scope = AppScope(buildJsonObject { put("generation", 1); put("account", "ada.lovelace@example.invalid") })
            driver.configure(AppSession(scope, verified = true, offline = false), "https://192.168.1.77:8443".toHttpUrl())
            val openEffect = buildJsonObject {
                put("effects", JsonArray(listOf(buildJsonObject {
                    put("open", buildJsonObject {
                        put("permit", buildJsonObject {
                            put("line", buildJsonObject { put("account_generation", 1); put("line_generation", 9) })
                            put("serial", 1)
                        })
                    })
                })))
            }
            driver.apply(driver.receive(openEffect, mono))
            driver.stop()
        } finally {
            worker.shutdownNow()
        }

        val persisted = file.readText()
        val exported = log.section()
        for (secret in secrets) {
            assertFalse("persisted JSON leaked $secret", persisted.contains(secret, ignoreCase = true))
            assertFalse("export text leaked $secret", exported.contains(secret, ignoreCase = true))
        }
        assertTrue(exported.contains("retry refused (local permission)"))
    }

    @Test
    fun hookFailuresNeverThrowOrAffectCaller() {
        val file = tempFile()
        val log = LinkLog(file, run = { throw IllegalStateException("writer down") })
        log.activity(started = true, screenOn = true, locked = false)
        log.lineAsked(1L)
        log.lineClosed(1L, LinkCloseWho.PHONE, LinkCloseWhy.LOCAL_CANCEL, LinkLeaving.NONE)
        log.wake(30_000L)
    }

    @Test
    fun liveDriverLogsQuietRaceAndReopeningSequence() {
        val file = tempFile()
        var wall = 1_700_000_000_000L
        var mono = 10_000L
        val log = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, run = Runnable::run)
        val worker = ScheduledThreadPoolExecutor(1)
        try {
            var use = LiveUse(foreground = true, playing = false, steering = true, connected = true, localPermission = true, quietSince = null, oneHost = true)
            val driver = LiveDriver(
                worker = worker, use = { use }, online = { true }, http = { OkHttpClient() }, now = { mono },
                whenReadable = { it() }, event = {}, grant = { null }, oneHost = true, linkLog = log,
            )
            val scope = AppScope(buildJsonObject { put("generation", 1) })
            val session = AppSession(scope, verified = true, offline = false)
            driver.configure(session, "https://example.invalid".toHttpUrl())

            // Simulate screen-off race: visible=false with quietSince=null -> ineligible, then quietSince armed.
            use = use.copy(foreground = false, quietSince = null)
            driver.configure(session, "https://example.invalid".toHttpUrl())
            mono += 50L; wall += 50L
            use = use.copy(quietSince = mono)
            driver.configure(session, "https://example.invalid".toHttpUrl())

            // Show reopening schedules retry.
            val reopening = buildJsonObject {
                put("effects", JsonArray(listOf(buildJsonObject {
                    put("show", buildJsonObject { put("status", "reopening"); put("words", "Reconnecting") })
                })))
                put("next_ms", JsonPrimitive(mono + 1_200L))
            }
            driver.apply(driver.receive(reopening, mono))

            // Quiet expires past 30 s.
            mono += 31_000L; wall += 31_000L
            driver.configure(session, "https://example.invalid".toHttpUrl())
            driver.stop()
        } finally {
            worker.shutdownNow()
        }

        val text = LinkRecord.section(log.book(), ZoneOffset.UTC)
        assertTrue(text, text.contains("quiet armed"))
        assertTrue(text, text.contains("retry scheduled (next wake 1 s)"))
        assertTrue(text, text.contains("quiet fired (late 1 s)"))
    }
}
