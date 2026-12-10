package org.medianexus.music.nexus

import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import java.util.concurrent.ScheduledThreadPoolExecutor
import kotlinx.serialization.json.JsonArray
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
        val log = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, inline = true)
        for (i in 1..650) {
            wall += 100L; mono += 100L
            log.lineAsked(i.toLong(), front = true, playing = false, quiet = false, held = false, paused = false)
        }
        val book = log.book()
        assertEquals(600, book.events.size)
        assertEquals(50, book.dropped)
        assertEquals(51L, book.events.first().line)
        assertEquals(650L, book.events.last().line)
        assertTrue(LinkRecord.section(book, ZoneOffset.UTC).contains("(50 earlier lines not kept)"))

        // Worst-case encoded size: 600 distinct 140-char lines stays well under 180 KB.
        val rec = LinkRecord(null)
        for (i in 1..LinkRecord.MAX_ENTRIES) {
            rec.record(i.toLong(), "asked (" + "a".repeat(200) + ")", wall + i, mono + i, i.toLong(), mono + i)
        }
        assertTrue(rec.book.events.all { it.text.length == LinkRecord.MAX_CHARS })
        val worstBytes = LinkRecord.encode(rec.book).toByteArray().size
        assertTrue("expected worst-case <= 180 KB, got $worstBytes", worstBytes <= 180_000)
    }

    @Test
    fun foldsOnlyConsecutiveIdenticalEntriesAndIncrementsProcAcrossRestarts() {
        val file = tempFile()
        var wall = 1_700_000_000_000L
        var mono = 1_000L
        val log1 = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, screenState = { true to false }, inline = true)
        log1.askReached(2L, "look")
        wall += 2_000L; mono += 2_000L
        log1.askReached(2L, "look")
        wall += 2_000L; mono += 2_000L
        log1.replyHanded(2L, "look", "look")
        wall += 2_000L; mono += 2_000L
        log1.askReached(2L, "look")
        log1.section() // flush before restart

        val b1 = log1.book()
        assertEquals(1, b1.proc)
        assertEquals(3, b1.events.size)
        assertEquals(2, b1.events[0].count)
        assertEquals(1, b1.events[2].count)

        wall += 1_000L; mono += 1_000L
        val log2 = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, screenState = { true to false }, inline = true)
        log2.activity(started = true)
        val b2 = log2.book()
        assertEquals(2, b2.proc)
        assertEquals(4, b2.events.size)
        val text = LinkRecord.section(b2, ZoneOffset.UTC)
        assertTrue(text, text.contains("[p1 l2] ask reached the app (look)  (2 times, last "))
        assertTrue(text, text.contains("[p2] activity started (screen on, locked no)"))
    }

    @Test
    fun wakeReportsMeasuredNumbersOnlyAndSilentWhenIdle() {
        val rec = LinkRecord(null)
        rec.record(0L, "activity started (screen on, locked no)", 1_000L, mono = 10_000L, seq = 1L, awake = 10_000L)
        rec.record(1L, "ready", 2_000L, mono = 60_000L, seq = 2L, awake = 60_000L)
        // On-time wake (< 500 ms) is not logged and does not reset prev clocks.
        rec.wake(lateMs = 50L, replaced = false, at = 61_000L, mono = 61_000L, seq = 3L, awake = 61_000L)
        assertEquals(2, rec.book.events.size)

        // Freeze for 40 s while awake; wake fires 12 s late.
        rec.wake(lateMs = 12_000L, replaced = false, at = 42_000L, mono = 100_000L, seq = 4L, awake = 100_000L)
        assertEquals("wake late 12 s (since prev: elapsed 40 s, awake 40 s)", rec.book.events.last().text)

        // Device sleeps 35 s out of 40 s elapsed; timer replaced while 10 s overdue.
        rec.wake(lateMs = 10_000L, replaced = true, at = 82_000L, mono = 140_000L, seq = 5L, awake = 105_000L)
        assertEquals("wake replaced late 10 s (since prev: elapsed 40 s, awake 5 s)", rec.book.events.last().text)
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
        val log = LinkLog(file, wall = { wall }, since = { mono }, awake = { mono }, screenState = { null to null }, inline = true)
        log.activity(started = true); log.activity(started = false)
        log.service(created = true); log.service(created = false)
        LinkBindKind.entries.forEach { log.serviceBound(true, it); log.serviceBound(false, it) }
        LinkStartKind.entries.forEach { log.serviceStarted(it) }
        LinkEligSource.entries.forEach { s -> log.eligibility(s, true); log.eligibility(s, false) }
        log.quiet(armed = true); log.quiet(armed = false)
        log.lineAsked(7L, front = true, playing = false, quiet = true, held = false, paused = false)
        log.lineOpened(7L); log.lineReady(7L)
        LinkWriteResult.entries.forEach { log.leavingWrite(7L, it); log.frameWrite(7L, it) }
        LinkCloseWho.entries.forEach { log.lineClosed(7L, it) }
        LinkRefuseWhy.entries.forEach { log.openRefused(7L, it, 403) }
        log.wakeDeadline(1_200L)
        // Feed every secret directly into string-taking hooks: closed mapping must replace with "other".
        for (secret in secrets) {
            log.lineStatus(secret)
            log.askReached(7L, secret)
            log.replyHanded(7L, secret, "refused", secret)
            log.replyHanded(7L, "adopt", secret, secret)
        }

        // Drive LiveDriver with a server URL carrying a secret IP and account email.
        val worker = ScheduledThreadPoolExecutor(1)
        try {
            val use = LiveUse(foreground = false, playing = false, steering = true, connected = true, localPermission = false, quietSince = mono, oneHost = true)
            val driver = LiveDriver(
                worker = worker, use = { use }, online = { true }, http = { OkHttpClient() }, now = { mono },
                whenReadable = { it() }, event = {}, grant = { null }, oneHost = true, linkLog = log,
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

        val exported = log.section()
        val persisted = file.readText()
        for (secret in secrets) {
            assertFalse("persisted JSON leaked $secret", persisted.contains(secret, ignoreCase = true))
            assertFalse("export text leaked $secret", exported.contains(secret, ignoreCase = true))
        }
        assertTrue(exported, exported.contains("open refused (local permission)"))
        assertTrue(exported, exported.contains("activity started (screen unknown, locked unknown)"))
        assertFalse(exported, exported.contains("answered"))
    }

    @Test
    fun liveDriverLogsStatusWakeDeadlineAndPerAttemptClose() {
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
            driver.configure(AppSession(scope, verified = true, offline = false), "https://example.invalid".toHttpUrl())
            val reopening = buildJsonObject {
                put("effects", JsonArray(listOf(buildJsonObject {
                    put("show", buildJsonObject { put("status", "reopening"); put("words", "Reconnecting") })
                })))
                put("next_ms", JsonPrimitive(mono + 1_200L))
            }
            driver.apply(driver.receive(reopening, mono))
            // Second turn while still reopening (e.g., repeated refusal): still logs wake deadline!
            mono += 1_500L; wall += 1_500L
            driver.apply(driver.receive(buildJsonObject {
                put("effects", JsonArray(emptyList()))
                put("next_ms", JsonPrimitive(mono + 3_000L))
            }, mono))
            driver.stop()
        } finally {
            worker.shutdownNow()
        }

        val text = LinkRecord.section(log.book(), ZoneOffset.UTC)
        assertTrue(text, text.contains("status: reopening"))
        assertTrue(text, text.contains("wake deadline in 1 s"))
        assertTrue(text, text.contains("wake deadline in 3 s"))
        assertFalse(text, text.contains("retry scheduled"))
    }
}
