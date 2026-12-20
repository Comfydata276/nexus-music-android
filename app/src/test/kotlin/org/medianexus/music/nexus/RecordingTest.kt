package org.medianexus.music.nexus

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.medianexus.music.core.Core
import org.medianexus.music.fastTestClocks
import org.medianexus.music.net.Song
import org.medianexus.music.net.ItemGenre

class RecordingTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val limit: Timeout = Timeout.seconds(30)

    private val backend = "01".repeat(16)
    private val otherBackend = "02".repeat(16)
    private val now = AtomicLong(1_800_000_000_000L)
    private val events = LinkedBlockingQueue<JsonObject>()

    // Opt in only where the notification is a barrier before reading durable state.
    // Keep the audio burst (two notifications), diagnostics and retry tests on real time.
    private val reportSpeed = if (fastTestClocks) 10 else 1
    private fun recording(
        speed: Int = 1,
        port: (JsonObject) -> kotlinx.serialization.json.JsonElement = Core::nexusJournal,
    ) = NexusRecording(folder.root, "0.6.3", now::get, port = port, reportSpeedForTests = speed)

    private fun saved(account: Int, life: Int = 1, backendId: String = backend) = buildJsonObject {
        put("backend_id", backendId)
        put("account", account)
        put("life", life)
        put("session", "fixture")
    }

    private fun publish(recording: NexusRecording, account: Int, life: Int = 1, backendId: String = backend): JournalScope {
        val saved = saved(account, life, backendId)
        recording.publish(saved, RecordingConsent.LISTENING, events::add)
        return JournalScope.saved(saved)!!
    }

    private fun waitFor(kind: String, accepts: (JsonObject) -> Boolean = { true }): JsonObject {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (System.nanoTime() < end) {
            val event = events.poll(100, TimeUnit.MILLISECONDS) ?: continue
            val body = event[kind] as? JsonObject ?: continue
            if (accepts(body)) return body
        }
        error("Timed out waiting for " + kind)
    }

    private fun apply(recording: NexusRecording, kind: String, body: JsonObject): Boolean {
        val receipt = LinkedBlockingQueue<Boolean>()
        recording.journal(recordingEvent(kind, body), true, events::add, receipt::add)
        return receipt.poll(8, TimeUnit.SECONDS) ?: error("No receipt")
    }

    private fun read(recording: NexusRecording, scope: JournalScope, maximum: Int = 500): JsonArray {
        assertTrue(apply(recording, "read_events", buildJsonObject {
            put("read", 1)
            put("account", scope.account)
            put("life", scope.life)
            put("from_sequence", 1)
            put("max_events", maximum)
            put("max_bytes", 512 * 1024)
        }))
        return waitFor("events_read").getValue("events").jsonArray
    }

    private fun change(scope: JournalScope, id: EventId) = buildJsonObject {
        put("account", scope.account)
        put("life", scope.life)
        put("ids", buildJsonArray { add(JsonPrimitive(id.wire())) })
        put("at_ms", now.get())
    }

    private fun waitForPending(scope: JournalScope, minimum: Int) {
        waitFor("events_waiting") {
            it["account"] == scope.account && it["life"] == scope.life &&
                it.getValue("pending").jsonPrimitive.content.toInt() >= minimum
        }
    }

    /** A2 (R-A2P round 2, item 1): an Off core said in its turn 5 holds at once; a Switch on said
     *  before it (turn 3) and applied after it does not lift it; one said after it (turn 6) does. */
    @Test fun anOnSaidBeforeTheNewestOffDoesNotLiftItAndALaterOneDoes() {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        fun switchOn(turn: Long): Boolean {
            val receipt = LinkedBlockingQueue<Boolean>()
            recorder.recapEffect(recordingEvent("switch_on", buildJsonObject {
                put("account", scope.account)
                put("life", scope.life)
            }), events::add, turn, receipt::add)
            return receipt.poll(8, TimeUnit.SECONDS) ?: error("No receipt")
        }
        assertTrue(switchOn(1))
        assertTrue("on", recorder.recaps(scope))
        recorder.offSaid(listOf(scope), 5)
        assertFalse("held at once", recorder.recaps(scope))
        assertTrue(switchOn(3))
        assertFalse("an On said before the Off does not lift it", recorder.recaps(scope))
        assertTrue(switchOn(6))
        assertTrue("an On said after it does", recorder.recaps(scope))
    }

    private fun switchRecap(recorder: NexusRecording, scope: JournalScope, kind: String, turn: Long): Boolean {
        val receipt = LinkedBlockingQueue<Boolean>()
        recorder.recapEffect(recordingEvent(kind, buildJsonObject {
            put("account", scope.account)
            put("life", scope.life)
        }), events::add, turn, receipt::add)
        return receipt.poll(8, TimeUnit.SECONDS) ?: error("No receipt")
    }

    /** The ids in this life's recap journal (every row, pending or not: core's read). */
    private fun recapIds(recorder: NexusRecording, scope: JournalScope): List<String> {
        val receipt = LinkedBlockingQueue<Boolean>()
        recorder.recapEffect(recordingEvent("read", buildJsonObject {
            put("read", 77)
            put("account", scope.account)
            put("life", scope.life)
            put("from_sequence", 0)
            put("max_events", 500)
            put("max_bytes", 512 * 1024)
        }), events::add, receipt::add)
        assertEquals(true, receipt.poll(8, TimeUnit.SECONDS))
        return waitFor("recap_read") { it["read"] == JsonPrimitive(77) }["rows"]!!.jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }
    }

    /** Which journal on disk holds this id: "ordinary", "recap", both or neither. Read once the
     *  writer has written it (a read queued behind it on the writer comes first). */
    private fun heldIn(recorder: NexusRecording, root: File, scope: JournalScope, id: EventId): Set<String> {
        recapIds(recorder, scope)
        fun holds(dir: String) = File(root, dir).walkTopDown().filter { it.isFile }.any { id.wire() in it.readText(Charsets.ISO_8859_1) }
        return setOfNotNull("ordinary".takeIf { holds("nexus-listening") }, "recap".takeIf { holds("listening-recap") })
    }

    /** PHONE-SEARCH-OFF: what counts is when the search happened. One begun while recording is Off
     *  is written in the ordinary journal only, though an On has been applied before it finishes. */
    @Test fun aSearchBegunWhileOffAndFinishedAfterAnOnIsOrdinaryOnly() {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        assertTrue(switchRecap(recorder, scope, "switch_on", 1))
        recorder.offSaid(listOf(scope), 2)
        assertTrue(switchRecap(recorder, scope, "switch_off", 2))
        val search = requireNotNull(recorder.search("words while off", scope.person))
        assertTrue(switchRecap(recorder, scope, "switch_on", 3))
        assertTrue("on again before the search finishes", recorder.recaps(scope))
        recorder.found(search, 4)
        assertEquals(setOf("ordinary"), heldIn(recorder, folder.root, scope, search.id))
    }

    /** The same when the search does not finish but is let go (the page left, the app sent to the
     *  background: its `finally` reports it), and the writer then stops. */
    @Test fun aSearchBegunWhileOffAndLetGoAfterAnOnIsOrdinaryOnly() = runBlocking {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        assertTrue(switchRecap(recorder, scope, "switch_on", 1))
        recorder.offSaid(listOf(scope), 2)
        assertTrue(switchRecap(recorder, scope, "switch_off", 2))
        val begun = CompletableDeferred<SearchObservation>()
        val page = launch(kotlinx.coroutines.Dispatchers.Default) {
            val search = requireNotNull(recorder.search("let go while off", scope.person, requests = true))
            begun.complete(search)
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                recorder.found(search, 0)
            }
        }
        val search = withTimeout(8_000) { begun.await() }
        assertTrue(switchRecap(recorder, scope, "switch_on", 3))
        assertTrue(recorder.recaps(scope))
        page.cancel()
        page.join()
        assertEquals(setOf("ordinary"), heldIn(recorder, folder.root, scope, search.id))
        recorder.publish(null, RecordingConsent.NONE, events::add)
    }

    /** A later start where only the off marker on disk says Off (no Off said in this run): a search
     *  begun then and finished after an On is ordinary only. */
    @Test fun aSearchBegunUnderAStoredOffAtALaterStartIsOrdinaryOnly() {
        val first = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(first, 1)
        assertTrue(switchRecap(first, scope, "switch_on", 1))
        assertTrue(switchRecap(first, scope, "switch_off", 2))
        val later = folder.newFolder("later")
        folder.root.listFiles()!!.filter { it.name != "later" }.forEach { it.copyRecursively(File(later, it.name)) }
        val offs = later.walkTopDown().filter { it.name == "off.json" }.toList()
        assertEquals("the off marker on disk: $offs", 1, offs.size)
        events.clear()
        val recorder = NexusRecording(later, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        assertEquals(scope, publish(recorder, 1))
        assertTrue("the read waits behind the activation", recapIds(recorder, scope).isEmpty())
        assertFalse(recorder.recaps(scope))
        val search = requireNotNull(recorder.search("words under a stored off", scope.person))
        assertTrue(switchRecap(recorder, scope, "switch_on", 1))
        assertTrue(recorder.recaps(scope))
        recorder.found(search, 2)
        assertEquals(setOf("ordinary"), heldIn(recorder, later, scope, search.id))
    }

    /** The control: a search begun and finished while On is in the recap form, as before. */
    @Test fun aSearchBegunAndFinishedWhileOnIsInTheRecapForm() {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        assertTrue(switchRecap(recorder, scope, "switch_on", 1))
        val search = requireNotNull(recorder.search("words while on", scope.person))
        recorder.found(search, 3)
        assertEquals(setOf("recap"), heldIn(recorder, folder.root, scope, search.id))
    }

    // PHONE-SEARCH-OFF: the Search page asks again for words begun while Off, after an On (it
    // was left, and made again); that search is ordinary though recording is On by then.
    @Test fun aSearchAskedForAgainAsOrdinaryWhileOnIsOrdinaryOnly() = askedForAgainAsOrdinary(requests = false)

    // The look beyond the library (requests) under the same words, asked for again so.
    @Test fun aRequestsLookAskedForAgainAsOrdinaryWhileOnIsOrdinaryOnly() = askedForAgainAsOrdinary(requests = true)

    private fun askedForAgainAsOrdinary(requests: Boolean) {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        assertTrue(switchRecap(recorder, scope, "switch_on", 1))
        val search = requireNotNull(recorder.search("words begun while off", scope.person, requests = requests, ordinary = true))
        recorder.found(search, 3)
        assertEquals(setOf("ordinary"), heldIn(recorder, folder.root, scope, search.id))
    }

    private fun songs(starts: JsonArray?): List<String>? =
        starts?.map { it.jsonObject.getValue("song").jsonPrimitive.content }

    /** Every file under the recording folders, byte for byte. */
    private fun onDisk(): Map<String, String> = folder.root.walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(folder.root).path to java.util.Base64.getEncoder().encodeToString(it.readBytes()) }

    /** Recently played, asked until it says `expected` (the shipped writer makes a row visible
     *  just after it takes it) or 8 s pass. */
    private suspend fun recentUntil(recorder: NexusRecording, scope: JournalScope, expected: List<String>): List<String>? {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (true) {
            val found = songs(withTimeout(8_000) { recorder.recent(scope) })
            if (found == expected || System.nanoTime() > until) return found
            Thread.sleep(100)
        }
    }

    /** Song "one" started with the recap form on, then Off, then song "two" in the ordinary form. */
    private fun playedAcrossAnOff(recorder: NexusRecording, scope: JournalScope): Pair<EventId, EventId> {
        assertTrue(switchRecap(recorder, scope, "switch_on", 1))
        assertTrue(recorder.recaps(scope))
        val one = requireNotNull(recorder.capture(Listening.Start(Song(id = "one"), PlayOrigin.from(""),
            PlayBegan.HERE, PlaySound.STREAM, 0), scope))
        waitFor("recap_waiting") { it["pending"] == JsonPrimitive(1) }
        now.addAndGet(20_000)
        recorder.offSaid(listOf(scope), 2)
        assertTrue(switchRecap(recorder, scope, "switch_off", 2))
        assertFalse(recorder.recaps(scope))
        val two = requireNotNull(recorder.capture(Listening.Start(Song(id = "two"), PlayOrigin.from(""),
            PlayBegan.HERE, PlaySound.STREAM, 0), scope))
        return one to two
    }

    /** RECENT-OFFLINE-OFF: after Switch off, Recently played read from the phone keeps the play
     *  recorded before the Off beside the one after it. */
    @Test fun recentlyPlayedAfterAnOffKeepsThePlaysFromBeforeIt() = runBlocking {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        playedAcrossAnOff(recorder, scope)
        assertEquals(listOf("two", "one"), recentUntil(recorder, scope, listOf("two", "one")))
    }

    /** RECENT-OFFLINE-OFF, choice B: while Off a restored queue looks only in the ordinary
     *  journal, as before. A play from before the Off that has ended (a real Stop after the Off,
     *  in the ordinary journal) does not come back. */
    @Test fun aPlayFromBeforeTheOffThatEndedIsNotContinuedWhileOff() = runBlocking {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        assertTrue(switchRecap(recorder, scope, "switch_on", 1))
        val one = requireNotNull(recorder.capture(Listening.Start(Song(id = "one"), PlayOrigin.from(""),
            PlayBegan.HERE, PlaySound.STREAM, 0), scope))
        waitFor("recap_waiting") { it["pending"] == JsonPrimitive(1) }
        recorder.offSaid(listOf(scope), 2)
        assertTrue(switchRecap(recorder, scope, "switch_off", 2))
        requireNotNull(recorder.capture(Listening.Stop(one, 2000, null, 1800, StopReason.NEXT), scope))
        assertNull(withTimeout(8_000) { recorder.continuation(scope, "one") })
    }

    /** RECENT-OFFLINE-OFF: reading Recently played while Off writes nothing. The files are
     *  taken once the writer has settled and before the very first query: both journals, the
     *  off marker and the absent switch file are byte for byte the same after three reads. */
    @Test fun readingRecentlyPlayedWhileOffWritesNothing() = runBlocking {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        val (_, two) = playedAcrossAnOff(recorder, scope)
        // No query yet: wait for the play after the Off in the shipped journal, then for the
        // files to stop changing.
        val settled = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        var before = onDisk()
        while (true) {
            Thread.sleep(300)
            val again = onDisk()
            val held = File(folder.root, "nexus-listening").walkTopDown().filter { it.isFile }.any { two.wire() in it.readText() }
            if (held && again == before) break
            assertTrue("the files did not settle", System.nanoTime() < settled)
            before = again
        }
        val recap = before.keys.filter { it.startsWith("listening-recap") }
        assertTrue("the off marker is on disk: $recap", recap.any { it.endsWith("off.json") })
        assertFalse("no switch file: $recap", recap.any { it.endsWith("switch.json") })
        repeat(3) { assertEquals(listOf("two", "one"), songs(withTimeout(8_000) { recorder.recent(scope) })) }
        Thread.sleep(500)
        assertEquals(before, onDisk())
    }

    /** RECENT-OFFLINE-OFF round 2 (SHOULD 1): an Off said while the writer is busy, before it
     *  has applied the Off (the recap form still in hand), is read on the reader at once: the
     *  list comes before the writer is let go. The writer is held on a change of its own (the
     *  only port call here), so a list queued for the writer would wait for the release. */
    @Test fun recentlyPlayedWithAnOffHeldBehindABusyWriterIsReadAtOnce() = runBlocking {
        val holding = java.util.concurrent.atomic.AtomicBoolean(false)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, port = { request ->
            if (holding.get() && request.containsKey("change")) {
                held.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
            Core.nexusJournal(request)
        }, recapEnabled = true, reportSpeedForTests = reportSpeed)
        try {
            val scope = publish(recorder, 1)
            requireNotNull(recorder.capture(Listening.Start(Song(id = "zero"), PlayOrigin.from(""),
                PlayBegan.HERE, PlaySound.STREAM, 0), scope))
            assertEquals(listOf("zero"), recentUntil(recorder, scope, listOf("zero")))
            assertTrue(switchRecap(recorder, scope, "switch_on", 1))
            now.addAndGet(10_000)
            requireNotNull(recorder.capture(Listening.Start(Song(id = "one"), PlayOrigin.from(""),
                PlayBegan.HERE, PlaySound.STREAM, 0), scope))
            waitFor("recap_waiting") { it["pending"] == JsonPrimitive(1) }
            holding.set(true)
            recorder.journal(recordingEvent("resend_all", buildJsonObject { put("backend_id", backend) }), true, events::add) {}
            assertTrue("the writer is held", held.await(8, TimeUnit.SECONDS))
            recorder.offSaid(listOf(scope), 2)
            assertFalse(recorder.recaps(scope))
            val found = songs(kotlinx.coroutines.withTimeoutOrNull(3_000) { recorder.recent(scope) })
            assertEquals("the list before the writer is let go", listOf("one", "zero"), found)
        } finally {
            release.countDown()
        }
    }

    @Test fun republishingTheSameLifeDoesNotRecoverAnOpenPlayOnTheWriter() = runBlocking {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        waitForPending(scope, 1)
        recorder.recapStatus(RecapStatus(scope, true, null, false, false), events::add)
        waitFor("recap_waiting")
        val start = requireNotNull(recorder.capture(Listening.Start(Song(id = "one"), PlayOrigin.from(""),
            PlayBegan.HERE, PlaySound.STREAM, 0), scope))
        waitFor("recap_waiting") { it["pending"] == JsonPrimitive(1) }
        recorder.publish(null, RecordingConsent.NONE, events::add)
        assertEquals(scope, publish(recorder, 1))
        waitFor("recap_waiting")
        val stop = requireNotNull(recorder.capture(Listening.Stop(start, 2000, null, 1800, StopReason.NEXT), scope))
        val receipt = LinkedBlockingQueue<Boolean>()
        recorder.recapEffect(recordingEvent("read", buildJsonObject {
            put("read", 46)
            put("account", scope.account)
            put("life", scope.life)
            put("from_sequence", 1)
            put("max_events", 100)
            put("max_bytes", 512 * 1024)
        }), events::add, receipt::add)
        assertEquals(true, receipt.poll(8, TimeUnit.SECONDS))
        val written = waitFor("recap_read")["rows"]!!.jsonArray
        assertEquals(listOf(start.wire(), stop.wire()), written.map { it.jsonObject.getValue("id").jsonPrimitive.content })
    }

    @Test fun recapChangesOnlyAfterConfirmationForThisLifeAndSurvivesAnOlderServer() = runBlocking {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true, reportSpeedForTests = reportSpeed)
        val scope = publish(recorder, 1)
        val old = Listening.Start(Song(id = "one", title = "First"), PlayOrigin.from(""),
            PlayBegan.HERE, PlaySound.STREAM, 0)
        val first = requireNotNull(recorder.capture(old, scope))
        waitForPending(scope, 2)
        recorder.recapStatus(RecapStatus(scope.copy(life = JsonPrimitive(2)), true, null, false, false), events::add)
        withTimeout(8_000) { recorder.continuation(scope, "one") }
        assertFalse(File(folder.root, "listening-recap").exists())

        recorder.recapStatus(RecapStatus(scope, true, null, false, false), events::add)
        waitFor("recap_waiting")
        assertTrue(recorder.recaps(scope))
        recorder.recapStatus(null, events::add)
        val second = requireNotNull(recorder.capture(Listening.Stop(first, 2000, null, 1800, StopReason.NEXT), scope))
        waitFor("recap_waiting") { it["pending"]?.jsonPrimitive?.content == "1" }
        val receipt = LinkedBlockingQueue<Boolean>()
        recorder.recapEffect(recordingEvent("read", buildJsonObject {
            put("read", 45)
            put("account", scope.account)
            put("life", scope.life)
            put("from_sequence", 1)
            put("max_events", 100)
            put("max_bytes", 512 * 1024)
        }), events::add, receipt::add)
        assertEquals(true, receipt.poll(8, TimeUnit.SECONDS))
        val row = waitFor("recap_read")["rows"]!!.jsonArray.single().jsonObject
        assertEquals(second.wire(), row.getValue("id").jsonPrimitive.content)
        val stop = row.getValue("event").jsonObject
        assertEquals(first.wire(), stop.getValue("start").jsonPrimitive.content)
        assertEquals("next", stop.getValue("why").jsonObject.getValue("kind").jsonPrimitive.content)
        assertNull(withTimeout(8_000) { recorder.continuation(scope, "one") })
    }

    /** Another account's files that cannot be swept are a loss the Settings line shows, counted
     *  once a process (P69 closing round, the audit's SHOULD). */
    @Test fun anotherAccountsUnsweepableFilesAreCountedOnceAsALoss() = runBlocking {
        val recorder = NexusRecording(folder.root, "0.9.9", now::get, recapEnabled = true)
        val other = publish(recorder, 2)
        recorder.recapStatus(RecapStatus(other, true, null, false, false), events::add)
        withTimeout(8_000) { while (!recorder.recaps(other)) kotlinx.coroutines.delay(10) }
        // Its shipped file names another life in its header: the shipped writer refuses to read it.
        val lane = File(folder.root, "nexus-listening/$backend/2/1").apply { mkdirs() }
        File(lane, "10.events").writeText("{\"format\":1,\"life\":5}\n")
        assertEquals(0uL, recorder.losses().line)
        val scope = publish(recorder, 1)
        recorder.recapStatus(RecapStatus(scope, true, null, false, false), events::add)
        withTimeout(8_000) { while (!recorder.recaps(scope)) kotlinx.coroutines.delay(10) }
        withTimeout(8_000) { while (recorder.losses().line != 1uL) kotlinx.coroutines.delay(10) }
        // Publishing the same account again, in the same process, counts nothing more.
        recorder.publish(null, RecordingConsent.NONE, events::add)
        assertEquals(scope, publish(recorder, 1))
        withTimeout(8_000) { while (!recorder.recaps(scope)) kotlinx.coroutines.delay(10) }
        kotlinx.coroutines.delay(300)
        assertEquals(1uL, recorder.losses().line)
    }

    @Test fun privateListeningTextIsAbsentFromEveryIntakeDebugString() {
        val title = "private song title"
        val artist = "private artist"
        val album = "private album"
        val words = "private search words"
        val start = Listening.Start(Song(id = "media", title = title, artist = artist, album = album),
            PlayOrigin.from("search:$words"), PlayBegan.HERE, PlaySound.STREAM, 0)
        val search = Listening.Search(words, 2, false)
        val scope = JournalScope.saved(saved(1))!!
        val id = EventId(0, 42)
        val captured = Captured(scope, id, now.get(), start)
        val observation = SearchObservation(scope, id, words, false, now.get())
        val text = listOf(start, start.origin, search, observation, captured, ListeningJournal.Job.Event(captured))
            .joinToString("\n")
        for (secret in listOf(title, artist, album, words)) assertFalse(secret in text)
        assertTrue(id.wire() in text)
    }

    @Test fun replacementDiagnosticsSinkReceivesOffAndTheChoiceSurvivesReopening() {
        val diag = recording().diagnostics
        val previous = LinkedBlockingQueue<JsonObject>()
        val current = LinkedBlockingQueue<JsonObject>()
        diag.attach { previous.add(it) }
        diag.attach { current.add(it) }
        diag.choose(false)
        val off = generateSequence { current.poll(2, TimeUnit.SECONDS) }
            .first { "diagnostics_switch" in it }
        assertEquals(JsonPrimitive(false), off["diagnostics_switch"])
        assertFalse(previous.any { "diagnostics_switch" in it })
        val path = File(folder.root, "nexus-diagnostics/choice")
        runBlocking { withTimeout(8_000) { while (runCatching { path.readText() }.getOrNull() != "0") kotlinx.coroutines.delay(10) } }
        assertEquals(false, recording().diagnostics.choice())
    }

    @Test fun anUnwritableOffChoiceIsShownAndRetriedOnTheWorker() {
        val service = recording()
        val retryClock = AtomicLong(0)
        service.retryAfter(retryClock::get)
        val diag = service.diagnostics
        val blocked = File(folder.root, "nexus-diagnostics/choice")
        assertTrue(blocked.mkdirs())
        // A nonempty directory cannot be replaced by the preference file.
        File(blocked, "held").writeText("fixture")
        diag.choose(false)
        waitForSetting(diag) { it.choiceWrite == ChoiceWrite.FAILED }
        assertFalse(diag.settings.value.switchedOn)
        assertTrue(blocked.deleteRecursively())
        // The retry's five seconds, on its own clock.
        retryClock.addAndGet(6_000_000_000L)
        service.wake()
        waitForSetting(diag) { it.choiceWrite == ChoiceWrite.SAVED }
        assertEquals(false, recording().diagnostics.choice())
    }

    @Test fun anAudioFaultBurstIsKeptAsOneCountedJournalEvent() {
        val service = recording()
        val scope = publish(service, 1)
        waitForPending(scope, 1)
        repeat(12) { service.diagnostics.fault(DiagnosticFault(DiagnosticPlace.AUDIO_OUTPUT, DiagnosticShape.NO_SOUND)) }
        waitForPending(scope, 2)
        val faults = read(service, scope).map { it.jsonObject.getValue("event").jsonObject }
            .filter { it["kind"] == JsonPrimitive("fault") }
        assertEquals(JsonPrimitive(12), faults.single()["count"])
    }

    @Test fun crashClassificationUsesTheExceptionHierarchyAndClosedFrameClasses() {
        class PrivateSocketError : java.net.SocketTimeoutException("private payload")
        val crash = PrivateSocketError().apply {
            stackTrace = arrayOf(StackTraceElement(org.medianexus.music.downloads.DownloadsJob::class.java.name, "renamed", "SourceFile", 13))
        }
        assertEquals(DiagnosticFault(DiagnosticPlace.DOWNLOADS, DiagnosticShape.TIMEOUT, 13), DiagnosticFault.crash(crash))
        // A frame of another app class (named in debug, renamed out of the package in release)
        // above a placed one is passed over in both builds; with no placed frame it is the app.
        for (helper in listOf("org.medianexus.music.ui.Helper", "y5")) {
            val nested = IllegalStateException().apply {
                stackTrace = arrayOf(StackTraceElement(helper, "a", "SourceFile", 5),
                    StackTraceElement(org.medianexus.music.playback.PlaybackService::class.java.name + "\$Watcher", "b", "SourceFile", 40))
            }
            assertEquals(DiagnosticFault(DiagnosticPlace.PLAYBACK, DiagnosticShape.PANIC, 40), DiagnosticFault.crash(nested))
            val elsewhere = IllegalStateException().apply { stackTrace = arrayOf(StackTraceElement(helper, "a", "SourceFile", 5)) }
            assertEquals(DiagnosticFault(DiagnosticPlace.APP, DiagnosticShape.PANIC, null), DiagnosticFault.crash(elsewhere))
        }
    }

    @Test fun coreUsesTheHighestAcknowledgedScopeAndTheKnownNoticeWords() {
        fun state(offered: Int, acknowledged: Int, waiting: Boolean) = Core.nexusRecordingNotice(buildJsonObject {
            put("backend_id", backend)
            put("account", 1)
            put("session", "05".repeat(32))
            put("notice_version", offered)
            put("prior_notice_version", acknowledged)
            put("notice", if (waiting) JsonPrimitive("Waiting for OK") else JsonNull)
        })

        assertEquals(JsonPrimitive("none"), state(3, 0, true)["scope"])
        assertEquals(JsonPrimitive("listening"), state(2, 1, true)["scope"])
        assertEquals(JsonPrimitive("listening_with_genres"), state(3, 2, true)["scope"])
        assertEquals(JsonPrimitive("listening_with_genres"), state(3, 2, false)["scope"])
        assertFalse(state(2, 0, false).getValue("words").jsonPrimitive.content.contains("When your account is removed"))
        assertTrue(state(3, 2, true).getValue("words").jsonPrimitive.content.contains("When your account is removed"))
    }

    @Test fun downloadedStartKeepsGenresOnlyAfterAcknowledgementAndResumeHasNone() {
        val service = recording(reportSpeed)
        val saved = saved(1)
        val scope = JournalScope.saved(saved)!!
        service.publish(saved, RecordingConsent.LISTENING, events::add)
        val song = Song(id = "media", title = "Fixture",
            genre = "Unused legacy", genres = listOf(ItemGenre(" Rock "), ItemGenre("Rock"), ItemGenre("rock")))
        val start = Listening.Start(song, PlayOrigin.from("queue"), PlayBegan.CAR, PlaySound.DOWNLOAD, 0)
        val first = checkNotNull(service.capture(start, scope))
        service.publish(saved, RecordingConsent.LISTENING_WITH_GENRES, events::add)
        assertNotNull(service.capture(Listening.Resume(first, 0), scope))
        assertNotNull(service.capture(start, scope))
        assertNotNull(service.capture(start.copy(genreNames = listOf(" "), legacyGenre = "Jazz; Pop"), scope))
        waitForPending(scope, 5)
        val records = read(service, scope).map { it.jsonObject.getValue("event").jsonObject }
        assertEquals(listOf("open", "start", "resume", "start", "start"), records.map { it["kind"]?.jsonPrimitive?.content })
        assertFalse("genres" in records[1])
        assertFalse("genres" in records[2])
        assertEquals(first.wire(), records[2]["start"]?.jsonPrimitive?.content)
        assertEquals(listOf("Rock", "rock"), records[3]["genres"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("Jazz; Pop"), records[4]["genres"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun unsignedAndOutstandingNoticeRecordNothing() {
        val service = recording(reportSpeed)
        service.publish(saved(1), RecordingConsent.NONE, events::add)
        assertNull(service.capture(Listening.Search("unsigned", 0, false)))
        assertFalse(File(folder.root, "nexus-listening").exists())
        val account = publish(service, 1)
        waitForPending(account, 1)
        assertEquals("open", read(service, account).single().jsonObject.getValue("event").jsonObject["kind"]!!.jsonPrimitive.content)
    }

    @Test fun fullCaptureQueueDropsOneForEveryFailedOfferAndFlushesThatCount() {
        val hold = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val durable = CountDownLatch(1)
        val service = recording(reportSpeed) { request ->
            if ("activate" in request) {
                entered.countDown()
                check(hold.await(8, TimeUnit.SECONDS))
            }
            Core.nexusJournal(request).also { reply ->
                if (reply is JsonObject && reply["counted"] == JsonPrimitive(45)) durable.countDown()
            }
        }
        val scope = publish(service, 1)
        assertTrue(entered.await(8, TimeUnit.SECONDS))
        try {
            // One Open is already queued. Position observations fill the remaining slots
            // without requiring 255 fsyncs to prove what happens when the queue is full.
            repeat(255) { assertNotNull(service.capture(Listening.Position(EventId(0, 2), it.toLong()))) }
            val refused = (1..45).count { service.capture(Listening.Search("fixture", 0, false)) == null }
            assertEquals(45, refused)
            assertEquals(45uL, service.losses().line)
        } finally {
            hold.countDown()
        }
        assertTrue(durable.await(8, TimeUnit.SECONDS))
        waitForPending(scope, 1)
        assertEquals(45uL, service.losses().line)
        assertTrue(File(folder.root, "nexus-listening/state.json").readText().contains("\"line_full\":45"))
    }

    @Test fun continuationLooksUpThePreviousPlayOnTheWriterAfterRecovery() {
        val recovery = LinkedBlockingQueue<Thread>()
        val lookup = LinkedBlockingQueue<Thread>()
        val previous = EventId(0, 4)
        val service = recording { request ->
            when {
                "activate" in request -> Core.nexusJournal(request).also {
                    recovery.add(Thread.currentThread())
                }
                "continuation" in request -> {
                    lookup.add(Thread.currentThread())
                    if (recovery.isEmpty()) JsonNull else JsonPrimitive(previous.wire())
                }
                else -> Core.nexusJournal(request)
            }
        }
        val scope = publish(service, 1)
        assertEquals(previous, runBlocking { withTimeout(8_000) { service.continuation(scope, "fixture") } })
        assertEquals(recovery.remove(), lookup.remove())
    }

    @Test fun failedWriterCountsTheAcceptedAndSubsequentEvents() {
        val failed = CountDownLatch(1)
        val die = CountDownLatch(1)
        val service = recording { request ->
            if ("activate" in request) {
                failed.countDown()
                check(die.await(8, TimeUnit.SECONDS))
                throw AssertionError("writer died")
            }
            Core.nexusJournal(request)
        }
        val scope = publish(service, 1)
        assertTrue(failed.await(8, TimeUnit.SECONDS))
        die.countDown()
        // A change can be completed with false only once the dead writer has abandoned it.
        assertFalse(apply(service, "life_moved", scope.wire()))
        assertNull(service.capture(Listening.Search("fixture", 0, false)))
        assertEquals(2uL, service.losses().line)
    }

    @Test fun unavailableStorageAndFailedAppendAreCounted() {
        File(folder.root, "nexus-listening").writeText("blocks a directory")
        val service = recording()
        // (The retry's own clock, moved on below rather than waited for: P36.)
        val retryClock = AtomicLong(0)
        service.retryAfter(retryClock::get)
        val scope = publish(service, 1)
        assertNotNull(service.capture(Listening.Search("fixture", 2, false)))
        runBlocking {
            withTimeout(8_000) {
                while (service.losses().line != 2uL) kotlinx.coroutines.delay(10)
            }
        }
        File(folder.root, "nexus-listening").delete()
        now.addAndGet(6_000)
        retryClock.addAndGet(6_000_000_000L)
        service.wake()
        waitForPending(scope, 0)
        assertEquals(2uL, service.losses().line)
    }

    @Test fun mutationsAcknowledgeAfterPersistenceAndAccountsNeverCross() {
        val entered = CountDownLatch(1)
        val persist = CountDownLatch(1)
        val service = recording(reportSpeed) { request ->
            val change = request["change"] as? JsonObject
            if (change?.get("effect")?.jsonObject?.get("taken") != null) {
                entered.countDown()
                check(persist.await(8, TimeUnit.SECONDS))
            }
            Core.nexusJournal(request)
        }
        val a = publish(service, 1)
        val start = service.capture(Listening.Search("a only", 3, false))!!
        waitForPending(a, 2)
        val receipt = LinkedBlockingQueue<Boolean>()
        service.journal(recordingEvent("taken", change(a, start)), true, events::add, receipt::add)
        assertTrue(entered.await(8, TimeUnit.SECONDS))
        try {
            assertNull(receipt.poll(150, TimeUnit.MILLISECONDS))
            assertEquals(2, read(service, a).size)
        } finally {
            persist.countDown()
        }
        assertTrue(receipt.poll(8, TimeUnit.SECONDS)!!)
        assertEquals(1, read(service, a).size)
        assertTrue(File(folder.root, "nexus-listening/state.json").readText().contains("\"outcome\":\"taken\""))
        val b = publish(service, 2)
        assertNull(service.scopeFor(a.person))
        assertNotNull(service.scopeFor(b.person))
        assertNotNull(service.capture(Listening.Search("b only", 1, false)))
        waitForPending(b, 1)
        assertTrue(read(service, a).isEmpty())
        assertTrue("b only" in read(service, b).toString())
        assertFalse("a only" in read(service, b).toString())
        assertTrue(apply(service, "resend_all", buildJsonObject { put("backend_id", backend) }))
        publish(service, 1)
        waitForPending(a, 2)
        assertTrue("a only" in read(service, a).toString())
        assertEquals(1, read(service, a, maximum = 1).size)
    }

    @Test fun refusalSurvivesReplayAndItsLossIsCountedExactlyOnce() {
        val service = recording(reportSpeed)
        val a = publish(service, 1)
        val refused = service.capture(Listening.Search("refused line", 0, false))!!
        val taken = service.capture(Listening.Search("taken line", 0, false))!!
        val long = "🎶".repeat(600)
        assertNotNull(service.capture(Listening.Start(Song("id", long, long, long), PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0)))
        waitForPending(a, 4)
        assertTrue(apply(service, "refused", change(a, refused)))
        assertTrue(apply(service, "refused", change(a, refused)))
        assertTrue(apply(service, "taken", change(a, taken)))
        assertEquals(1uL, service.losses().refused)
        assertTrue(apply(service, "resend_all", buildJsonObject { put("backend_id", backend) }))
        val replay = read(service, a)
        assertTrue("taken line" in replay.toString())
        assertFalse("refused line" in replay.toString())
        assertTrue(replay.any { it.jsonObject.getValue("event").jsonObject["kind"] == JsonPrimitive("start") })
        assertEquals(1uL, service.losses().refused)
    }

    @Test fun tornTailAndOpenStartRecoverOnceAndLifeMoveRetiresWithoutLoss() {
        val first = recording(reportSpeed)
        val a = publish(first, 1)
        val start = first.capture(Listening.Start(Song(id = "audio", title = "first"), PlayOrigin.from("album:collection"),
            PlayBegan.HERE, PlaySound.DOWNLOAD, 0))!!
        first.capture(Listening.Position(start, 1234))
        assertTrue(apply(first, "resend_all", buildJsonObject { put("backend_id", backend) }))
        waitForPending(a, 2)
        val segment = File(folder.root, "nexus-listening/$backend/1/1").listFiles()!!.single { it.extension == "events" }
        segment.appendText("{\"torn\":")
        val reopened = recording(reportSpeed)
        publish(reopened, 1)
        waitForPending(a, 3)
        val batch = read(reopened, a).toString()
        assertTrue("\"position_ms\":1234" in batch)
        assertTrue("\"kind\":\"unknown\"" in batch)
        assertEquals(1uL, reopened.losses().line)
        assertFalse("torn" in segment.readText())
        assertTrue(apply(reopened, "life_moved", a.copy(life = JsonPrimitive(2)).wire()))
        assertFalse(segment.exists())
        assertFalse(File(segment.parentFile, "position.json").exists())
        assertEquals(1uL, reopened.losses().line)
        assertEquals(0uL, reopened.losses().files)
        publish(reopened, 1, 2)
        assertTrue(read(reopened, a).isEmpty())
    }

    @Test fun everyPhoneNoteIsAcceptedByCoreAndReachesTheReport() {
        // Core's words at the pin. A wire name core does not know would refuse the whole batch.
        val words = listOf("Player started", "Foreground entered", "Audio output is moving", "Android Auto connected",
            "Android Auto connection refused", "Other controller connected", "Other controller connection refused",
            "Nexus sign-in done", "Nexus sign-in refused", "Nexus sign-in had too many tries", "Music login asked for again",
            "Nexus asked to start again", "Events sent", "Events refused", "App message shown", "Downloads folder changed",
            "Media button started the player", "Media button had nothing to resume",
            "Android refused to start the player from a media button", "Shared library could not be loaded")
        assertEquals(words.size, DiagnosticNote.entries.size)
        val diag = recording().diagnostics
        diag.state(signedIn = true, offline = false, serverDefault = true)
        DiagnosticNote.entries.forEach(diag::note)
        val page = runBlocking {
            withTimeout(8_000) { diag.page.first { it?.contains(words.last()) == true }!! }
        }
        for (word in words) assertTrue(word, word in page)
    }

    @Test fun canonicalPageAndExportAndMachineHaveIndependentlyProducedIdenticalBytes() {
        val service = recording()
        val diag = service.diagnostics
        val payload = "private@example.org https://host.invalid/secret \\local\\folder player–title\nSSID-X"
        val crash = NullPointerException(payload).apply {
            stackTrace = arrayOf(StackTraceElement(org.medianexus.music.playback.PlaybackService::class.java.name, "method-$payload", payload, 72))
        }
        diag.about(PhoneDiagnostics(androidMajor = 17, https = true, localPermission = true, auto = true))
        diag.state(signedIn = true, offline = false, serverDefault = true)
        diag.note(DiagnosticNote.AUTO_ADMITTED)
        diag.fault(DiagnosticFault.crash(crash))
        diag.foreground(850)
        diag.downloadStopped(7)
        diag.attempt(DiagnosticReach.CONNECTION, local = true, permission = false,
            network = DiagnosticNetwork.fromTransport(payload), failed = true)
        diag.sessionEnded(DiagnosticSessionEnd.DATA_PUT_BACK)
        val a = publish(service, 1)
        service.capture(Listening.Search(payload, 0, false))
        waitForPending(a, 2)
        val preview = runBlocking {
            withTimeout(8_000) { diag.page.first { it?.contains("Nexus session ended: data put back") == true }!! }
        }
        val written = LinkedBlockingQueue<ByteArray>()
        diag.export {
            object : ByteArrayOutputStream() {
                override fun close() { written.add(toByteArray()) }
            }
        }
        val export = written.poll(8, TimeUnit.SECONDS)!!
        // Review of P43, 2: the saved file begins with the page's part kept on this phone (the
        // refusals), then the same report.
        val kept = "Kept on this phone, not sent:\nLast refusals of moves (kept on this phone, newest last):\n2026-12-02 19:30:00 refused: \"Den\"; decided by this device; cause no-answer\n\n"
        diag.export(kept = { kept }) {
            object : ByteArrayOutputStream() {
                override fun close() { written.add(toByteArray()) }
            }
        }
        assertArrayEquals((kept + preview).encodeToByteArray(), written.poll(8, TimeUnit.SECONDS)!!)
        assertTrue(apply(service, "read_diagnostics", buildJsonObject { put("read", 12) }))
        val sent = waitFor("diagnostics_read").getValue("text").jsonPrimitive.content
        assertArrayEquals(preview.encodeToByteArray(), export)
        assertArrayEquals(export, sent.encodeToByteArray())
        assertTrue("Fault in playback: missing value at other:72" in sent)
        assertTrue("Nexus last failure: connection opened, local address yes, local permission no, network unknown" in sent)
        assertTrue("Nexus session ended: data put back" in sent)
        for (word in listOf("private@example.org", "host.invalid", "secret", "folder", "player–title", "SSID-X")) {
            assertFalse(word in sent)
        }
        service.journal(recordingEvent("read_diagnostics", buildJsonObject { put("read", 13) }), false, events::add) {}
        assertEquals(JsonNull, waitFor("diagnostics_read")["text"])
    }

    private fun phoneHello(vararg extra: String): JsonObject {
        val body = buildJsonObject {
            put("nexus", "0.41.28")
            put("id", backend)
            put("speaks", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive(1)) })
            put("has", buildJsonArray {
                add(JsonPrimitive("accounts"))
                extra.forEach { add(JsonPrimitive(it)) }
            })
        }
        val answer = Core.nexusHello(200, body.toString().encodeToByteArray(), whole = true)
        return Json.encodeToJsonElement(Core.HelloFound.serializer(), answer).jsonObject
    }

    @Test fun p104AccountsAloneStillGivesTheSamePhoneHello() {
        assertEquals(buildJsonObject {
            put("backend", true)
            put("why", "")
            put("backendId", backend)
            put("diagnosticsDefault", true)
        }, phoneHello())
    }

    @Test fun p104NeitherServerLyricsSearchNorJamsReachesThePhoneThroughHello() {
        val plain = phoneHello()
        assertEquals(plain, phoneHello("lyrics_search"))
        assertEquals(plain, phoneHello("jams"))
        // (Core's word for them since the pin of N1-held / J6, and the ones before it.)
        assertEquals(plain, phoneHello("jams2"))
        assertEquals(plain, phoneHello("jams3"))
        assertEquals(plain, phoneHello("lyrics_search", "jams", "jams2", "jams3"))
    }

    @Test fun checkedHelloDistinguishesOmittedOffAndUnreadableDefaults() {
        val body = buildJsonObject {
            put("nexus", "0.41.0")
            put("id", backend)
            put("speaks", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive(1)) })
            put("has", buildJsonArray { add(JsonPrimitive("accounts")) })
        }
        val accepted = Core.nexusHello(200, body.toString().encodeToByteArray(), whole = true)
        assertTrue(accepted.why, accepted.backend)
        assertEquals(backend, accepted.backendId)
        assertEquals(true, accepted.diagnosticsDefault)
        val disabled = JsonObject(body + ("diagnostics" to JsonPrimitive(false)))
        assertEquals(false, Core.nexusHello(200, disabled.toString().encodeToByteArray(), whole = true).diagnosticsDefault)
        assertNull(Core.nexusHello(200, body.toString().encodeToByteArray(), whole = false).diagnosticsDefault)
    }

    @Test fun diagnosticSwitchFollowsHelloUntilTheExplicitChoiceAndSaysWhyItIsPaused() {
        val service = recording()
        val diag = service.diagnostics
        assertTrue(diag.settings.value.switchedOn)
        assertTrue(diag.settings.value.status!!.contains("Sign in"))
        publish(service, 1)
        diag.state(signedIn = true, offline = false, serverDefault = false)
        waitForSetting(diag) { it.signedIn && it.status == "Sending is off." }
        diag.choose(true)
        assertEquals(JsonPrimitive(true), generateSequence { events.poll(1, TimeUnit.SECONDS) }
            .firstOrNull { "diagnostics_switch" in it }
            ?.get("diagnostics_switch"))
        assertTrue(diag.settings.value.switchedOn)
        waitForSetting(diag) { it.signedIn && it.switchedOn && it.status == null }
        diag.state(signedIn = true, offline = true, serverDefault = false)
        waitForSetting(diag) { it.offline && it.switchedOn && it.status!!.contains("Offline") }
        diag.choose(false)
        waitForSetting(diag) { !it.switchedOn }
        assertFalse(diag.choice()!!)
    }

    private fun waitForSetting(diag: CleanDiagnostics, check: (DiagnosticsState) -> Boolean) = runBlocking {
        withTimeout(8_000) { diag.settings.first(check) }
    }
}
