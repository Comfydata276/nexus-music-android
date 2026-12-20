package org.medianexus.music.sync

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.KeptAccount
import org.medianexus.music.nexus.KeptMusic
import org.medianexus.music.nexus.Listening
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.NexusKept
import org.medianexus.music.nexus.NexusRecording
import org.medianexus.music.nexus.PlayBegan
import org.medianexus.music.nexus.PlayOrigin
import org.medianexus.music.nexus.PlaySound
import org.medianexus.music.nexus.RecordingConsent
import org.medianexus.music.nexus.recordingEvent
import org.medianexus.music.store.Account
import org.medianexus.music.store.AccountDirs
import org.medianexus.music.store.Added
import org.medianexus.music.store.Played
import org.medianexus.music.store.RecentlyPlayed
import org.medianexus.music.store.SecretBox
import org.medianexus.music.store.SettingsStore

/**
 * RECENT-OFFLINE-OFF round 2 (MUST): the phone's Recently played while recording is Off, at a
 * cold start offline, is never worse than the line. With no ordinary Start left (they expire
 * after eight days; here none was ever made) and a play from before the Off still in the recap
 * journal, the Off read answers nothing, so the person's own Recently played file is shown as
 * it was on the line: C B A, not the one older recap play A in place of it.
 */
class RecentWhileOffFallbackTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val limit: Timeout = Timeout.seconds(30)

    private val backend = "01".repeat(16)
    private val now = AtomicLong(1_800_000_000_000L)
    private val events = LinkedBlockingQueue<JsonObject>()
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() = work.cancel()

    private fun waitFor(kind: String, accepts: (JsonObject) -> Boolean = { true }): JsonObject {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (System.nanoTime() < end) {
            val event = events.poll(100, TimeUnit.MILLISECONDS) ?: continue
            val body = event[kind] as? JsonObject ?: continue
            if (accepts(body)) return body
        }
        error("Timed out waiting for $kind")
    }

    private fun switchRecap(recorder: NexusRecording, scope: JournalScope, kind: String, turn: Long): Boolean {
        val receipt = LinkedBlockingQueue<Boolean>()
        recorder.recapEffect(recordingEvent(kind, buildJsonObject {
            put("account", scope.account)
            put("life", scope.life)
        }), events::add, turn, receipt::add)
        return receipt.poll(8, TimeUnit.SECONDS) ?: error("No receipt")
    }

    /** Song A played with the recap form On, then Off; no play in the ordinary form at all. */
    private fun onlyARecordedBeforeTheOff(): Pair<NexusRecording, JournalScope> {
        val recorder = NexusRecording(folder.newFolder("recording"), "0.9.9", now::get, recapEnabled = true)
        val saved = buildJsonObject {
            put("backend_id", backend)
            put("account", 1)
            put("life", 1)
            put("session", "fixture")
        }
        recorder.publish(saved, RecordingConsent.LISTENING, events::add)
        val scope = JournalScope.saved(saved)!!
        assertTrue(switchRecap(recorder, scope, "switch_on", 1))
        requireNotNull(recorder.capture(Listening.Start(Song(id = "a"), PlayOrigin.from(""),
            PlayBegan.HERE, PlaySound.STREAM, 0), scope))
        waitFor("recap_waiting") { it["pending"] == JsonPrimitive(1) }
        now.addAndGet(20_000)
        recorder.offSaid(listOf(scope), 2)
        assertTrue(switchRecap(recorder, scope, "switch_off", 2))
        assertFalse(recorder.recaps(scope))
        return recorder to scope
    }

    /** A record that is never asked for anything: [NexusRecent.refreshLocal] does not use it. */
    private fun idleRecord(person: String, data: File): NexusRecord {
        val box = object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray? = sealed
        }
        val nexus = Nexus(
            kept = NexusKept(File(folder.root, "signin"), File(folder.root, "device"), box),
            side = object : Nexus.Side {
                override fun handLogin(music: KeptMusic, account: KeptAccount?, generation: String) {}
                override fun notKept() {}
                override fun musicForgotten(account: KeptAccount?, leaveOffline: Boolean) {}
                override fun inside(host: String): Boolean? = null
                override val permission: Boolean? = null
            },
            userAgent = "nexus-test",
            appVersion = "0.9.9",
            deviceName = "Test phone",
            offlineNow = { true },
        )
        val account = Account(
            server = "https://music.invalid",
            username = "tester",
            key = person,
            dirs = AccountDirs(data, folder.newFolder("cache")),
            nexusPerson = person,
        )
        val settings = SettingsStore.open(File(folder.root, "settings.json"), work, Dispatchers.Unconfined)
        val added = Added(File(data, "added.json"), null, Dispatchers.Unconfined)
        return NexusRecord(account, SharingProfile(File(data, "shared-record.json")), settings, added, nexus, work, current = { false }, note = {})
    }

    /** What the phone's Recently played is given, read cold, with C B A in its own file. */
    private fun shownCold(fallbackAllowed: Boolean): List<String> = runBlocking {
        val (recorder, scope) = onlyARecordedBeforeTheOff()
        val data = folder.newFolder("data")
        val clock = AtomicLong(1_800_000_100L)
        val history = RecentlyPlayed(File(data, "history.json"), work, Dispatchers.IO, now = { clock.incrementAndGet() })
        history.open()
        for (id in listOf("a", "b", "c")) history.played(Song(id = id, title = id.uppercase()))
        assertEquals(listOf("c", "b", "a"), history.state.value.map { it.song.id })
        // A history labelled for a later life is not this life's to show (as on the line).
        if (!fallbackAllowed) File(data, "history.life").writeText("2")
        val appScope = AppScope(buildJsonObject {
            put("backend", backend)
            put("account", 1)
            put("life", 1)
        })
        val shown = AtomicReference<List<Played>?>(null)
        val recent = NexusRecent(
            idleRecord(scope.person, data), recorder, history,
            knownSongs = { emptyMap() },
            lookUp = { null },
            person = scope.person,
            historyLife = HistoryLife(File(data, "history.life"), initiallyEmpty = true, erase = { true }),
            currentScope = { appScope },
            checkedAllowed = { false },
            publish = { shown.set(it) },
        )
        withTimeout(8_000) { recent.refreshLocal() }
        requireNotNull(shown.get()) { "nothing published" }.map { it.song.id }
    }

    @Test fun offWithNoOrdinaryStartLeftShowsThePhonesOwnRecentlyPlayedAsTheLineDid() {
        assertEquals(listOf("c", "b", "a"), shownCold(fallbackAllowed = true))
    }

    @Test fun offWithNoOrdinaryStartLeftAndNoHistoryOfThisLifeShowsNothingAsTheLineDid() {
        assertEquals(emptyList<String>(), shownCold(fallbackAllowed = false))
    }
}
