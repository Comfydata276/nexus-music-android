package org.medianexus.music.requests

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.AppScope

class ServerBatchTest {
    private fun scope(account: Long = 1, session: Long = 10, restore: Long = 1, life: Long = 1) = AppScope(
        buildJsonObject {
            put("backend", "backend-one")
            put("generation", 1)
            put("account", account)
            put("session", session)
            put("restore", restore)
            put("life", life)
        },
    )

    private class FakeTarget(override val scope: AppScope, @Volatile var isActive: Boolean = true) : QueueTarget {
        override fun active(): Boolean = isActive
    }

    @Serializable
    private data class OldLine(val artist: String, val album: String, val song: String)

    /** Exact 0.9.14 / 538190c5 schema decoded with strict ignoreUnknownKeys = false. */
    @Serializable
    private data class Old0914Saved(
        val request: Long,
        val session: JsonPrimitive,
        val singles: Boolean,
        val lines: List<OldLine>,
        val job: JsonPrimitive? = null,
        val resolutions: Map<Int, JsonElement> = emptyMap(),
    )

    private fun tempDir(tag: String): File = Files.createTempDirectory("nexus-p96-$tag").toFile()

    private suspend fun waitUntil(timeoutMs: Long = 4_000L, msg: String, cond: () -> Boolean) {
        val met = withTimeoutOrNull(timeoutMs) {
            while (!cond()) delay(5)
            true
        }
        assertTrue(if (met == null) "$msg (not within $timeoutMs ms)" else msg, met == true && cond())
    }

    private fun progressJson(
        working: Boolean,
        notice: String = if (working) "Your Nexus server is working through this batch." else "The request batch has finished.",
        rows: List<Triple<Int, String, Boolean>> = listOf(Triple(0, if (working) "Waiting" else "On the list", false)),
    ): JsonObject = buildJsonObject {
        put("working", working)
        put("notice", notice)
        put("rows", buildJsonArray {
            for ((idx, detail, needs) in rows) {
                add(buildJsonObject {
                    put("index", idx)
                    put("detail", detail)
                    put("needs_resolution", needs)
                })
            }
        })
    }

    private fun queueJson(states: Map<Long, String>): JsonObject = buildJsonObject {
        put("states", buildJsonObject {
            for ((job, state) in states) put(job.toString(), state)
        })
    }

    private fun errJson(
        words: String,
        missing: Boolean = false,
        temporary: Boolean = false,
        busy: Boolean = false,
        unconfirmed: Boolean = false,
        stopped: Boolean = false,
        switchedOff: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("error", words)
        put("missing", missing)
        put("temporary", temporary)
        put("busy", busy)
        put("unconfirmed", unconfirmed)
        put("stopped", stopped)
        put("switched_off", switchedOff)
    }

    @Test
    fun p96PurePlanMergeAndSignedOutDeciders() {
        val plan = planBatchPass(
            listOf(JsonPrimitive(1), JsonPrimitive(2), JsonPrimitive(3), JsonPrimitive(4), JsonPrimitive(5)),
            mapOf("1" to "working", "2" to "parked", "3" to "queued", "4" to "other"),
        )
        assertEquals(listOf(JsonPrimitive(1)), plan.working)
        assertEquals(listOf(JsonPrimitive(2)), plan.parked)
        assertEquals(listOf(JsonPrimitive(3)), plan.queued)
        assertEquals(listOf(JsonPrimitive(4), JsonPrimitive(5)), plan.check)

        // Trap W6 (Replay Review #3): retry notice in same pass as a rank-1 finished notice joins instead of overwriting.
        val s = scope()
        val finished = ServerBatch.View(s, "The request batch has finished.", listOf(ServerBatch.Row("S1", "A · On the list")), working = false, job = JsonPrimitive(1))
        val joined = mergePassNotice(1, finished, previous = null, scope = s, errNotice = "Requests can’t be reached right now. Nexus Music will retry.", pending = true)
        assertNotNull(joined)
        assertEquals("The request batch has finished.\nRequests can’t be reached right now. Nexus Music will retry.", joined!!.notice)
        assertEquals(finished.rows, joined.rows)
        assertEquals(JsonPrimitive(1), joined.job)
        assertFalse(joined.working)

        // Signed-out notices (singular, plural, unconfirmed).
        assertNotNull(signedOutNotice(1, 0))
        assertTrue(signedOutNotice(1, 0)!!.contains("this phone"))
        assertTrue(signedOutNotice(2, 0)!!.contains("some"))
        assertTrue(signedOutNotice(0, 1)!!.contains("confirm the batch number"))
        assertNull(signedOutNotice(0, 0))
    }

    @Test
    fun p96ThreeListsBeginImmediatelyQueuedSkipProgressAndFinishedWordsShownBeforeNext() = runBlocking {
        val dir = tempDir("three")
        try {
            val target = FakeTarget(scope(session = 10))
            val nextJob = AtomicLong(1)
            val queueStates = java.util.concurrent.ConcurrentHashMap<Long, String>()
            val progressCalls = CopyOnWriteArrayList<Long>()
            val queueRefreshes = AtomicInteger(0)
            val batch = ServerBatch(
                dir, activeWaitMs = 20, finishPauseMs = 60, errorWaitMs = 30, maxErrorWaitMs = 150,
                call = { _, step, fields ->
                    val arg = buildJsonObject(fields)
                    when (step) {
                        "batch_begin" -> {
                            val id = nextJob.getAndIncrement()
                            queueStates[id] = if (id == 1L) "working" else "queued"
                            buildJsonObject { put("job", id) }
                        }
                        "batch_queue" -> queueJson(queueStates)
                        "batch_progress" -> {
                            val j = arg.getValue("job").jsonPrimitive.long
                            progressCalls += j
                            val live = arg["live"]?.jsonPrimitive?.contentOrNull == "true"
                            if (live) progressJson(working = true) else progressJson(working = false)
                        }
                        else -> error("unexpected step $step")
                    }
                },
            )
            val views = CopyOnWriteArrayList<ServerBatch.View>()
            val watch = launch(Dispatchers.Unconfined) { batch.state.collect { views += it } }
            val runner = launch(Dispatchers.IO) { batch.follow(target, onQueueChanged = { queueRefreshes.incrementAndGet() }) }

            assertNull(batch.submit(target, "Artist A | Album A | Song A1\nArtist A | Album A | Song A2", false))
            assertNull(batch.submit(target, "Artist B | Album B | Song B1", false))
            assertNull(batch.submit(target, "Artist C | Album C | Song C1", false))

            val batchesFile = File(dir, "nexus-requests-batches-1.json")
            waitUntil(msg = "all 3 lists begun and saved") {
                batchesFile.exists() && runCatching {
                    val arr = Json.parseToJsonElement(batchesFile.readText())
                    arr.toString().contains("\"job\":3")
                }.getOrDefault(false)
            }
            delay(50)
            // Queued lists 2 and 3 MUST NOT get batch_progress calls while 1 is working.
            assertTrue("queued lists got progress calls: $progressCalls", progressCalls.all { it == 1L })
            assertTrue("queue refreshed on begin", queueRefreshes.get() >= 3)
            assertEquals(JsonPrimitive(1), batch.state.value.job)
            assertTrue(batch.state.value.working)

            // List 1 finishes AND server immediately starts list 2 in the same transition!
            queueStates.remove(1L)
            queueStates[2L] = "working"
            waitUntil(msg = "list 2 takes block after list 1 finishes") { batch.state.value.job == JsonPrimitive(2) && batch.state.value.working }

            // List 1's finished words MUST have been shown BEFORE list 2 took the block!
            val idx1Done = views.indexOfFirst { it.job == JsonPrimitive(1) && !it.working && it.notice == "The request batch has finished." }
            val idx2Start = views.indexOfFirst { it.job == JsonPrimitive(2) && it.working }
            assertTrue("list 1 finished view must appear before list 2 takes block: $views", idx1Done >= 0 && idx2Start > idx1Done)

            // List 2 finishes -> list 3 takes block; then list 3 finishes -> files pruned.
            queueStates.remove(2L)
            queueStates[3L] = "working"
            waitUntil(msg = "list 3 takes block after list 2 finishes") { batch.state.value.job == JsonPrimitive(3) && batch.state.value.working }
            val idx2Done = views.indexOfFirst { it.job == JsonPrimitive(2) && !it.working && it.notice == "The request batch has finished." }
            val idx3Start = views.indexOfFirst { it.job == JsonPrimitive(3) && it.working }
            assertTrue("list 2 finished view must appear before list 3 takes block: $views", idx2Done >= 0 && idx3Start > idx2Done)

            queueStates.remove(3L)
            waitUntil(msg = "all 3 finished and pruned") {
                !batchesFile.exists() && !File(dir, "nexus-requests-batch-1.json").exists() &&
                    batch.state.value.job == JsonPrimitive(3) && !batch.state.value.working && !batch.state.value.pending
            }
            runner.cancel()
            watch.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96QueuedListBehindAnotherDeviceIsNeverShownAsWorkingThrough() = runBlocking {
        val dir = tempDir("queued-only")
        try {
            val target = FakeTarget(scope(session = 10))
            val state = AtomicBoolean(false) // false = queued behind PC, true = working
            val progressCalls = AtomicInteger(0)
            val batch = ServerBatch(
                dir, activeWaitMs = 20, finishPauseMs = 40, errorWaitMs = 30, maxErrorWaitMs = 150,
                call = { _, step, _ ->
                    when (step) {
                        "batch_begin" -> buildJsonObject { put("job", 5) }
                        "batch_queue" -> queueJson(mapOf(5L to if (state.get()) "working" else "queued"))
                        "batch_progress" -> {
                            progressCalls.incrementAndGet()
                            progressJson(working = true)
                        }
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            assertNull(batch.submit(target, "Quillon Vane | Glass Orchard | S1", false))
            waitUntil(msg = "saved as job 5, its first pass over") { File(dir, "nexus-requests-batches-1.json").exists() && batch.state.value.pending }
            delay(70)
            assertEquals("queued list must make 0 batch_progress calls", 0, progressCalls.get())
            assertFalse("queued list must never claim working through: ${batch.state.value}", batch.state.value.notice.contains("working through"))
            assertTrue("pending stays true while queued", batch.state.value.pending)

            state.set(true)
            waitUntil(msg = "moves to working when claimed") { batch.state.value.working && batch.state.value.job == JsonPrimitive(5) }
            runner.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96CurrentFormatJobNotFoundShowsExactNoticeWhileLegacyStaysSilent() = runBlocking {
        // (a) Current-format list file -> JobNotFound MUST show "The Nexus server no longer has that request."
        val dirA = tempDir("gone-current")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dirA, "nexus-requests-batches-1.json").writeText(
                """[{"request":71,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S"}],"job":88}]""",
            )
            val batch = ServerBatch(
                dirA, activeWaitMs = 15, finishPauseMs = 30, errorWaitMs = 25, maxErrorWaitMs = 120,
                call = { _, step, _ ->
                    when (step) {
                        "batch_queue" -> queueJson(emptyMap())
                        "batch_progress" -> errJson("The Nexus server no longer has that request.", missing = true)
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "current-format JobNotFound pruned with notice") {
                !File(dirA, "nexus-requests-batches-1.json").exists() &&
                    batch.state.value.notice == "The Nexus server no longer has that request."
            }
            runner.cancel()
        } finally {
            dirA.deleteRecursively()
        }

        // (b) Legacy 0.9.14 single-object file -> JobNotFound (>24h old) pruned silently.
        val dirB = tempDir("gone-legacy")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dirB, "nexus-requests-batch-1.json").writeText(
                """{"request":72,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S"}],"job":89}""",
            )
            val batch = ServerBatch(
                dirB, activeWaitMs = 15, finishPauseMs = 30, errorWaitMs = 25, maxErrorWaitMs = 120,
                call = { _, step, _ ->
                    when (step) {
                        "batch_queue" -> queueJson(emptyMap())
                        "batch_progress" -> errJson("The Nexus server no longer has that request.", missing = true)
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "legacy JobNotFound pruned") { !File(dirB, "nexus-requests-batch-1.json").exists() }
            delay(30)
            assertEquals("legacy JobNotFound must stay silent", "", batch.state.value.notice)
            runner.cancel()
        } finally {
            dirB.deleteRecursively()
        }
    }

    @Test
    fun p96QueueNonCompatErrorBacksOffWithoutTreatingAsEmptyOrPruningOldLegacy() = runBlocking {
        // (a) Same session: NotDealtWith on batch_queue backs off with sentence, 0 batch_progress calls, then recovers!
        val dirA = tempDir("qerr-same")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dirA, "nexus-requests-batches-1.json").writeText(
                """[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S"}],"job":1}]""",
            )
            val qCalls = AtomicInteger(0)
            val progressCalls = AtomicInteger(0)
            val batch = ServerBatch(
                dirA, activeWaitMs = 15, finishPauseMs = 30, errorWaitMs = 25, maxErrorWaitMs = 150,
                call = { _, step, _ ->
                    when (step) {
                        "batch_queue" -> if (qCalls.incrementAndGet() <= 2) errJson("The Nexus server couldn't complete that request.") else queueJson(mapOf(1L to "queued"))
                        "batch_progress" -> { progressCalls.incrementAndGet(); progressJson(working = true) }
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "NotDealtWith sentence shown") {
                qCalls.get() >= 1 && batch.state.value.notice == "The Nexus server couldn't complete that request." && !batch.state.value.working
            }
            waitUntil(msg = "recovers and clears stale error") {
                qCalls.get() >= 3 && batch.state.value.notice.isEmpty()
            }
            assertEquals("NotDealtWith on Queue must never fall through to batch_progress", 0, progressCalls.get())
            runner.cancel()
        } finally {
            dirA.deleteRecursively()
        }

        // (b) Earlier-session legacy file: NotDealtWith on Queue must NOT prune silently; once Queue answers live, show signed-out notice!
        val dirB = tempDir("qerr-legacy")
        try {
            val target = FakeTarget(scope(session = 11))
            File(dirB, "nexus-requests-batch-1.json").writeText(
                """{"request":55,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S"}],"job":13}""",
            )
            val qCalls = AtomicInteger(0)
            val batch = ServerBatch(
                dirB, activeWaitMs = 15, finishPauseMs = 30, errorWaitMs = 25, maxErrorWaitMs = 150,
                call = { _, step, _ ->
                    when (step) {
                        "batch_queue" -> if (qCalls.incrementAndGet() == 1) errJson("The Nexus server couldn't complete that request.") else queueJson(mapOf(13L to "other"))
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "waits through NotDealtWith then shows signed-out notice") {
                !File(dirB, "nexus-requests-batch-1.json").exists() && batch.state.value.notice.contains("signed out")
            }
            assertTrue(qCalls.get() >= 2)
            runner.cancel()
        } finally {
            dirB.deleteRecursively()
        }
    }

    @Test
    fun p96RetryErrorInSamePassJoinsRatherThanOverwritingFinishedNotice() = runBlocking {
        val dir = tempDir("join-notice")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dir, "nexus-requests-batches-1.json").writeText(
                """[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S1"}],"job":1},{"request":2,"session":10,"singles":false,"lines":[{"artist":"C","album":"D","song":"S2"}]}]""",
            )
            val batch = ServerBatch(
                dir, activeWaitMs = 20, finishPauseMs = 80, errorWaitMs = 120, maxErrorWaitMs = 300,
                call = { _, step, _ ->
                    when (step) {
                        "batch_begin" -> errJson("Requests can’t be reached right now.", temporary = true)
                        "batch_queue" -> queueJson(emptyMap())
                        "batch_progress" -> progressJson(working = false)
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "finished notice preserved alongside retry notice") {
                val n = batch.state.value.notice
                n.contains("The request batch has finished.") && n.contains("retry")
            }
            assertTrue("list 1 lines kept", batch.state.value.rows.any { it.title == "S1" })
            assertTrue("unsent list 2 kept on disk for retry", File(dir, "nexus-requests-batches-1.json").readText().contains("\"request\":2"))
            runner.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96MidPassErrorAndNotAllowedRecoverWithBackoffAndContinueOtherLists() = runBlocking {
        // (a) NotAllowed (late: kept Accepted + missed) on line 0 continues line 1 and parked list 2.
        val dirA = tempDir("late-cont")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dirA, "nexus-requests-batches-1.json").writeText(
                """[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"","song":"Closed0"},{"artist":"A","album":"","song":"Open1"}],"job":1},{"request":2,"session":10,"singles":false,"lines":[{"artist":"B","album":"","song":"Parked2"}],"job":2}]""",
            )
            val resolved = CopyOnWriteArrayList<Pair<Long, Int>>()
            val allDone = AtomicBoolean(false)
            val batch = ServerBatch(
                dirA, activeWaitMs = 15, finishPauseMs = 25, errorWaitMs = 25, maxErrorWaitMs = 120,
                call = { _, step, fields ->
                    val arg = buildJsonObject(fields)
                    when (step) {
                        "batch_queue" -> queueJson(if (allDone.get()) emptyMap() else mapOf(1L to "parked", 2L to "parked"))
                        "batch_progress" -> {
                            val j = arg.getValue("job").jsonPrimitive.long
                            val live = arg["live"]?.jsonPrimitive?.contentOrNull == "true"
                            if (!live) progressJson(working = false)
                            else if (j == 1L) progressJson(true, rows = listOf(Triple(0, "Finding the song's release", true), Triple(1, "Finding the song's release", true)))
                            else progressJson(true, rows = listOf(Triple(0, "Finding the song's release", true)))
                        }
                        "batch_lookup" -> buildJsonObject { put("release", JsonNull) }
                        "batch_resolve" -> {
                            val j = arg.getValue("job").jsonPrimitive.long
                            val idx = arg.getValue("index").jsonPrimitive.int
                            if (j == 1L && idx == 0) buildJsonObject { put("kept", "Accepted"); put("note", buildJsonObject { put("missed", true) }) }
                            else {
                                resolved += j to idx
                                if (resolved.size >= 2) allDone.set(true)
                                buildJsonObject { put("accepted", true) }
                            }
                        }
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "both lists finish despite late on line 0") { !File(dirA, "nexus-requests-batches-1.json").exists() }
            assertEquals(listOf(1L to 1, 2L to 0), resolved.toList())
            assertFalse("must never show NotAllowed", batch.state.value.notice.contains("can't make that request"))
            runner.cancel()
        } finally {
            dirA.deleteRecursively()
        }

        // (b) Mid-pass NotDealtWith backs off, recovers automatically, and never claims working while retrying.
        val dirB = tempDir("mid-err")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dirB, "nexus-requests-batches-1.json").writeText(
                """[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S"}],"job":1}]""",
            )
            val attempts = AtomicInteger(0)
            val sawErrorNotWorking = AtomicBoolean(false)
            val batch = ServerBatch(
                dirB, activeWaitMs = 15, finishPauseMs = 25, errorWaitMs = 25, maxErrorWaitMs = 100,
                call = { _, step, _ ->
                    when (step) {
                        "batch_queue" -> queueJson(mapOf(1L to "working"))
                        "batch_progress" -> {
                            val n = attempts.incrementAndGet()
                            if (n <= 3) errJson("The Nexus server couldn't complete that request.")
                            else progressJson(working = true)
                        }
                        else -> error("unexpected $step")
                    }
                },
            )
            val watch = launch(Dispatchers.Unconfined) {
                batch.state.collect { v ->
                    if (v.notice.contains("couldn't complete") && !v.working) sawErrorNotWorking.set(true)
                }
            }
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "recovers after mid-pass errors") { attempts.get() >= 4 && batch.state.value.working && batch.state.value.notice.contains("working through") }
            assertTrue("showed error with working=false while retrying", sawErrorNotWorking.get())
            runner.cancel()
            watch.cancel()
        } finally {
            dirB.deleteRecursively()
        }
    }

    @Test
    fun p96UnreadableSavedFilePlusPressDoesNotSpinOrTouchFile() = runBlocking {
        val dir = tempDir("corrupt")
        try {
            val target = FakeTarget(scope(session = 10))
            val file = File(dir, "nexus-requests-batches-1.json")
            val corrupt = "{not valid json"
            file.writeText(corrupt)
            val emissions = AtomicInteger(0)
            val began = AtomicInteger(0)
            val batch = ServerBatch(
                dir, activeWaitMs = 15, finishPauseMs = 25, errorWaitMs = 60, maxErrorWaitMs = 240,
                call = { _, step, _ ->
                    when (step) {
                        "batch_begin" -> { began.incrementAndGet(); buildJsonObject { put("job", 1) } }
                        "batch_queue" -> queueJson(emptyMap())
                        "batch_progress" -> progressJson(working = false)
                        else -> error("unexpected $step")
                    }
                },
            )
            val watch = launch(Dispatchers.Unconfined) { batch.state.collect { emissions.incrementAndGet() } }
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "read error surfaced") { batch.state.value.notice == "Couldn't read this phone's saved batch." }
            // Submit while corrupt file blocks -> must NOT spin or overwrite file!
            assertNull(batch.submit(target, "Quillon Vane | Glass Orchard | S1", false))
            delay(180)
            assertTrue("must not spin/flood emissions (saw ${emissions.get()})", emissions.get() <= 4)
            assertFalse("must not claim working while unreadable", batch.state.value.working)
            assertEquals("must never delete or overwrite corrupt file", corrupt, file.readText())
            // Removing corrupt file lets the queued press recover automatically!
            assertTrue(file.delete())
            waitUntil(msg = "queued press recovers once corrupt file is gone") { began.get() == 1 && !file.exists() && batch.state.value.notice == "The request batch has finished." }
            runner.cancel()
            watch.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96FailingBeginDoesNotHoldUpParkedListLookups() = runBlocking {
        val dir = tempDir("begin-fail")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dir, "nexus-requests-batches-1.json").writeText(
                """[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"","song":"Parked0"}],"job":1},{"request":2,"session":10,"singles":false,"lines":[{"artist":"B","album":"Alb2","song":"Unsent2"}]}]""",
            )
            val resolved = AtomicBoolean(false)
            val batch = ServerBatch(
                dir, activeWaitMs = 15, finishPauseMs = 25, errorWaitMs = 40, maxErrorWaitMs = 200,
                call = { _, step, _ ->
                    when (step) {
                        "batch_begin" -> errJson("Requests can’t be reached right now.", temporary = true)
                        "batch_queue" -> queueJson(mapOf(1L to "parked"))
                        "batch_progress" -> progressJson(true, rows = listOf(Triple(0, "Finding the song's release", true)))
                        "batch_lookup" -> buildJsonObject { put("release", JsonNull) }
                        "batch_resolve" -> { resolved.set(true); buildJsonObject { put("accepted", true) } }
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "parked list 1 resolves even while list 2 Begin fails") { resolved.get() }
            runner.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96EleventhListBusyRefusalDropsOnlyUnsentAndSurfacesServerSentence() = runBlocking {
        val dir = tempDir("busy11")
        try {
            val target = FakeTarget(scope(session = 10))
            val ten = (1..10).joinToString(",") { n ->
                """{"request":$n,"session":10,"singles":false,"lines":[{"artist":"A","album":"Alb$n","song":"S$n"}],"job":$n}"""
            }
            val file = File(dir, "nexus-requests-batches-1.json")
            file.writeText("[$ten]")
            val errors = CopyOnWriteArrayList<String>()
            val batch = ServerBatch(
                dir, activeWaitMs = 20, finishPauseMs = 30, errorWaitMs = 40, maxErrorWaitMs = 200,
                call = { _, step, _ ->
                    when (step) {
                        "batch_queue" -> queueJson((1L..10L).associateWith { "queued" })
                        "batch_begin" -> errJson("Requests are busy. Try again in a moment.", busy = true)
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target, onError = { errors += it }) }
            assertNull(batch.submit(target, "A | Eleventh | S11", false))
            waitUntil(msg = "11th list refusal delivered") { errors.isNotEmpty() }
            assertEquals(listOf("Requests are busy. Try again in a moment."), errors.toList())
            val savedCount = Json.parseToJsonElement(file.readText()).toString().split("\"request\":").size - 1
            assertEquals("lists 1..10 kept, 11th dropped", 10, savedCount)
            runner.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96LegacySingleFileLoadsCarriesOnAndDowngradeMirrorDecodesAsOldSchema() = runBlocking {
        // (a) Legacy 0.9.14 file with job=null replays exact request id and carries on!
        val dirA = tempDir("legacy-unsent")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dirA, "nexus-requests-batch-1.json").writeText(
                """{"request":9001,"session":10,"singles":true,"lines":[{"artist":"A","album":"B","song":"S"}]}""",
            )
            val seenReq = AtomicLong(0)
            val batch = ServerBatch(
                dirA, activeWaitMs = 15, finishPauseMs = 25, errorWaitMs = 25, maxErrorWaitMs = 120,
                call = { _, step, fields ->
                    val arg = buildJsonObject(fields)
                    when (step) {
                        "batch_begin" -> { seenReq.set(arg.getValue("request").jsonPrimitive.long); buildJsonObject { put("job", 55) } }
                        "batch_queue" -> queueJson(emptyMap())
                        "batch_progress" -> progressJson(working = false)
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "legacy unconfirmed replayed 9001 and finished") {
                seenReq.get() == 9001L && !File(dirA, "nexus-requests-batch-1.json").exists() && !File(dirA, "nexus-requests-batches-1.json").exists()
            }
            runner.cancel()
        } finally {
            dirA.deleteRecursively()
        }

        // (b) With 3 lists saved (1 working, 2 & 3 queued), the downgrade mirror file decodes cleanly under strict 0.9.14 schema and holds working list 1!
        val dirB = tempDir("downgrade-mirror")
        try {
            val target = FakeTarget(scope(session = 10))
            val nextJob = AtomicLong(1)
            val queueStates = java.util.concurrent.ConcurrentHashMap<Long, String>()
            val batch = ServerBatch(
                dirB, activeWaitMs = 20, finishPauseMs = 30, errorWaitMs = 30, maxErrorWaitMs = 150,
                call = { _, step, _ ->
                    when (step) {
                        "batch_begin" -> {
                            val id = nextJob.getAndIncrement()
                            queueStates[id] = if (id == 1L) "working" else "queued"
                            buildJsonObject { put("job", id) }
                        }
                        "batch_queue" -> queueJson(queueStates)
                        "batch_progress" -> progressJson(working = queueStates.containsKey(1L))
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            assertNull(batch.submit(target, "Artist 1 | Alb 1 | Song 1", false))
            assertNull(batch.submit(target, "Artist 2 | Alb 2 | Song 2", false))
            assertNull(batch.submit(target, "Artist 3 | Alb 3 | Song 3", false))
            val mirror = File(dirB, "nexus-requests-batch-1.json")
            waitUntil(msg = "all 3 begun and mirror written") {
                mirror.exists() && File(dirB, "nexus-requests-batches-1.json").readText().contains("\"job\":3")
            }
            val strictJson = Json { ignoreUnknownKeys = false }
            val decoded = strictJson.decodeFromString(Old0914Saved.serializer(), mirror.readText())
            assertEquals("mirror holds working list 1 for 0.9.14 downgrade", JsonPrimitive(1), decoded.job)
            assertEquals("Song 1", decoded.lines.single().song)
            assertFalse("mirror must have no extra legacy key", mirror.readText().contains("\"legacy\""))
            runner.cancel()
        } finally {
            dirB.deleteRecursively()
        }
    }

    @Test
    fun p96SignOutDropsOldSessionEntriesWithExactWordsAndLegacyFinishedIsSilent() = runBlocking {
        // Current-format 2 confirmed entries from old session -> plural signed-out notice.
        val dirA = tempDir("signout-many")
        try {
            val target = FakeTarget(scope(session = 20))
            File(dirA, "nexus-requests-batches-1.json").writeText(
                """[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S1"}],"job":1},{"request":2,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S2"}],"job":2}]""",
            )
            val batch = ServerBatch(dirA, activeWaitMs = 15, finishPauseMs = 25, errorWaitMs = 25, maxErrorWaitMs = 120, call = { _, _, _ -> queueJson(emptyMap()) })
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "old-session entries dropped with plural notice") {
                !File(dirA, "nexus-requests-batches-1.json").exists() && batch.state.value.notice == signedOutNotice(2, 0)
            }
            runner.cancel()
        } finally {
            dirA.deleteRecursively()
        }

        // Legacy old-session entry that is NO LONGER live -> pruned silently.
        val dirB = tempDir("signout-legacy-done")
        try {
            val target = FakeTarget(scope(session = 20))
            File(dirB, "nexus-requests-batch-1.json").writeText(
                """{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"B","song":"S1"}],"job":1}""",
            )
            val batch = ServerBatch(dirB, activeWaitMs = 15, finishPauseMs = 25, errorWaitMs = 25, maxErrorWaitMs = 120, call = { _, _, _ -> queueJson(emptyMap()) })
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "old-session finished legacy pruned") { !File(dirB, "nexus-requests-batch-1.json").exists() }
            delay(30)
            assertEquals("finished old-session legacy must stay silent", "", batch.state.value.notice)
            runner.cancel()
        } finally {
            dirB.deleteRecursively()
        }
    }

    @Test
    fun p96PerListMissedLinesAndHintWorkAcrossMultipleLists() = runBlocking {
        val dir = tempDir("missed-per-list")
        try {
            val target = FakeTarget(scope(session = 10))
            File(dir, "nexus-requests-batches-1.json").writeText(
                """[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"","song":"MissedSong"}],"job":1},{"request":2,"session":10,"singles":false,"lines":[{"artist":"B","album":"AlbB","song":"GoodSong"}],"job":2}]""",
            )
            val queueStates = java.util.concurrent.ConcurrentHashMap<Long, String>(mapOf(2L to "working"))
            val batch = ServerBatch(
                dir, activeWaitMs = 15, finishPauseMs = 60, errorWaitMs = 25, maxErrorWaitMs = 120,
                call = { _, step, fields ->
                    val arg = buildJsonObject(fields)
                    when (step) {
                        "batch_queue" -> queueJson(queueStates)
                        "batch_progress" -> {
                            val j = arg.getValue("job").jsonPrimitive.long
                            if (j == 1L) progressJson(
                                working = false,
                                notice = "The request batch has finished.\nRequest the batch again to finish the songs that were missed.",
                                rows = listOf(Triple(0, "Missed while this phone was away", false)),
                            ) else {
                                val live = arg["live"]?.jsonPrimitive?.contentOrNull == "true"
                                progressJson(working = live, rows = listOf(Triple(0, if (live) "Waiting" else "On the list", false)))
                            }
                        }
                        else -> error("unexpected $step")
                    }
                },
            )
            val views = CopyOnWriteArrayList<ServerBatch.View>()
            val watch = launch(Dispatchers.Unconfined) { batch.state.collect { views += it } }
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "list 2 takes block after list 1 missed view shown") { batch.state.value.job == JsonPrimitive(2) && batch.state.value.working }
            val missedView = views.firstOrNull { it.job == JsonPrimitive(1) && !it.working }
            assertNotNull("list 1 missed finished view was shown", missedView)
            assertTrue(missedView!!.notice.contains("Request the batch again to finish the songs that were missed."))
            assertEquals("A · Missed while this phone was away", missedView.rows.single().detail)

            queueStates.remove(2L)
            waitUntil(msg = "list 2 finishes cleanly with no hint") {
                !File(dir, "nexus-requests-batches-1.json").exists() && batch.state.value.job == JsonPrimitive(2) && !batch.state.value.working
            }
            assertEquals("The request batch has finished.", batch.state.value.notice)
            assertEquals("B · On the list", batch.state.value.rows.single().detail)
            runner.cancel()
            watch.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96Fix1RefusedBeginDeliversErrorAfterPassUpdatesBlockState() = runBlocking {
        val dir = tempDir("fix1-order")
        try {
            val target = FakeTarget(scope(session = 10))
            val beginCount = AtomicInteger(0)
            val seenJobAtError = java.util.concurrent.atomic.AtomicReference<JsonPrimitive?>(null)
            val seenNoticeAtError = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val errDelivered = AtomicBoolean(false)
            val batch = ServerBatch(
                dir, activeWaitMs = 20, finishPauseMs = 30, errorWaitMs = 40, maxErrorWaitMs = 200,
                call = { _, step, _ ->
                    when (step) {
                        "batch_begin" -> if (beginCount.incrementAndGet() == 1) buildJsonObject { put("job", 1) } else errJson("Requests are busy. Try again in a moment.", busy = true)
                        "batch_queue" -> queueJson(mapOf(1L to "working"))
                        "batch_progress" -> progressJson(working = true)
                        else -> error("unexpected $step")
                    }
                },
            )
            assertNull(batch.submit(target, "Artist 1 | Alb 1 | Song 1", false))
            assertNull(batch.submit(target, "Artist 2 | Alb 2 | Song 2", false))
            val runner = launch(Dispatchers.IO) {
                batch.follow(target, onError = {
                    seenJobAtError.set(batch.state.value.job)
                    seenNoticeAtError.set(batch.state.value.notice)
                    errDelivered.set(true)
                })
            }
            waitUntil(msg = "refusal delivered") { errDelivered.get() }
            assertEquals("state must already hold job 1 when refusal callback runs so view change does not wipe it", JsonPrimitive(1), seenJobAtError.get())
            assertEquals("Your Nexus server is working through this batch.", seenNoticeAtError.get())
            runner.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p96Fix4SubmittedListIsOnDiskBeforeSlowLookupReturns() = runBlocking {
        // (a) Submitted during slow lookup is on disk BEFORE lookup returns, and survives force-stop (asked once).
        val dirA = tempDir("fix4-kill")
        try {
            val target = FakeTarget(scope(session = 10))
            val file = File(dirA, "nexus-requests-batches-1.json")
            file.writeText("""[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"","song":"SlowSong"}],"job":1}]""")
            val inLookup = kotlinx.coroutines.CompletableDeferred<Unit>()
            val releaseLookup = kotlinx.coroutines.CompletableDeferred<Unit>()
            val begins = CopyOnWriteArrayList<Long>()
            val batch1 = ServerBatch(
                dirA, activeWaitMs = 20, finishPauseMs = 30, errorWaitMs = 40, maxErrorWaitMs = 200,
                call = { _, step, fields ->
                    val arg = buildJsonObject(fields)
                    when (step) {
                        "batch_queue" -> queueJson(mapOf(1L to "parked"))
                        "batch_progress" -> progressJson(working = true, rows = listOf(Triple(0, "Finding the song's release", true)))
                        "batch_lookup" -> { inLookup.complete(Unit); releaseLookup.await(); buildJsonObject { put("release", JsonNull) } }
                        "batch_resolve" -> buildJsonObject { put("accepted", true) }
                        "batch_begin" -> { begins += arg.getValue("request").jsonPrimitive.long; buildJsonObject { put("job", 2) } }
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner1 = launch(Dispatchers.IO) { batch1.follow(target) }
            inLookup.await()
            assertNull(batch1.submit(target, "Quillon Vane | Harbor Fog | New Song", false))
            assertTrue("submitted list must be on disk BEFORE slow lookup returns", file.readText().contains("New Song"))
            // Simulate force-stop while lookup is still blocked: the old app is gone before the new one
            // starts. (Since P98 a cancel is a clean stop that puts the line back on disk; it must
            // land before "the restart", as a real force-stop writes nothing after it.)
            runner1.cancelAndJoin()
            releaseLookup.complete(Unit)

            // Restart: new ServerBatch loads both entries from disk and asks for list 2 exactly once.
            val batch2 = ServerBatch(
                dirA, activeWaitMs = 20, finishPauseMs = 30, errorWaitMs = 40, maxErrorWaitMs = 200,
                call = { _, step, fields ->
                    val arg = buildJsonObject(fields)
                    when (step) {
                        "batch_begin" -> { begins += arg.getValue("request").jsonPrimitive.long; buildJsonObject { put("job", 2) } }
                        "batch_queue" -> queueJson(emptyMap())
                        "batch_progress" -> progressJson(working = false)
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner2 = launch(Dispatchers.IO) { batch2.follow(target) }
            waitUntil(msg = "restarted app sends submitted list once and finishes") { begins.size == 1 && !file.exists() }
            runner2.cancel()
        } finally {
            dirA.deleteRecursively()
        }

        // (b) When the slow lookup DOES return and saves resolutions, the concurrently submitted list is NOT overwritten and is begun once.
        val dirB = tempDir("fix4-complete")
        try {
            val target = FakeTarget(scope(session = 10))
            val file = File(dirB, "nexus-requests-batches-1.json")
            file.writeText("""[{"request":1,"session":10,"singles":false,"lines":[{"artist":"A","album":"","song":"SlowSong"}],"job":1}]""")
            val inLookup = kotlinx.coroutines.CompletableDeferred<Unit>()
            val releaseLookup = kotlinx.coroutines.CompletableDeferred<Unit>()
            val resolved = AtomicBoolean(false)
            val begins = CopyOnWriteArrayList<Long>()
            val batch = ServerBatch(
                dirB, activeWaitMs = 20, finishPauseMs = 30, errorWaitMs = 40, maxErrorWaitMs = 200,
                call = { _, step, fields ->
                    val arg = buildJsonObject(fields)
                    when (step) {
                        "batch_queue" -> queueJson(if (resolved.get()) emptyMap() else mapOf(1L to "parked"))
                        "batch_progress" -> {
                            val j = arg.getValue("job").jsonPrimitive.long
                            if (j == 1L && !resolved.get()) progressJson(working = true, rows = listOf(Triple(0, "Finding the song's release", true)))
                            else progressJson(working = false)
                        }
                        "batch_lookup" -> { inLookup.complete(Unit); releaseLookup.await(); buildJsonObject { put("release", JsonNull) } }
                        "batch_resolve" -> { resolved.set(true); buildJsonObject { put("accepted", true) } }
                        "batch_begin" -> { begins += arg.getValue("request").jsonPrimitive.long; buildJsonObject { put("job", 2) } }
                        else -> error("unexpected $step")
                    }
                },
            )
            val runner = launch(Dispatchers.IO) { batch.follow(target) }
            inLookup.await()
            assertNull(batch.submit(target, "Quillon Vane | Harbor Fog | Kept Song", false))
            assertTrue("on disk before lookup returns", file.readText().contains("Kept Song"))
            releaseLookup.complete(Unit)
            waitUntil(msg = "lookup resolves AND list 2 is kept and begun once") { resolved.get() && begins.size == 1 && !file.exists() }
            runner.cancel()
        } finally {
            dirB.deleteRecursively()
        }
    }

    /** The 0.9.15 (595b7e78) list entry, decoded as strictly as that build decodes it. */
    @Serializable
    private data class Old0915Saved(
        val request: Long,
        val session: JsonPrimitive,
        val singles: Boolean,
        val lines: List<OldLine>,
        val job: JsonPrimitive? = null,
        val resolutions: Map<Int, JsonElement> = emptyMap(),
        val legacy: Boolean = false,
    )

    /**
     * P98: a server that wants line 0 of list 1 looked up. [lookup] answers each look-up (n from 1);
     * every `batch_resolve` is kept in [sent] (release, note as sent), answered [resolved].
     */
    @Test
    fun leavingRequestsDuringLookupDoesNotCancelOrRepeatItAndOnlyOurOwnListWakesUs() = runBlocking {
        val dir = tempDir("foreground")
        val target = FakeTarget(scope())
        val targets = MutableStateFlow<QueueTarget?>(target)
        val page = MutableStateFlow(true)
        val front = MutableStateFlow(true)
        val queue = MutableStateFlow(QueueView())
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val steps = CopyOnWriteArrayList<String>()
        val batch = ServerBatch(dir, activeWaitMs = 10, call = { _, step, _ ->
            steps += step
            when (step) {
                "batch_begin" -> buildJsonObject { put("job", 1) }
                "batch_queue" -> queueJson(if ("batch_resolve" !in steps) mapOf(1L to "parked") else emptyMap())
                "batch_progress" -> if ("batch_resolve" in steps) progressJson(false)
                    else progressJson(true, rows = listOf(Triple(0, "Waiting", true)))
                "batch_lookup" -> { started.complete(Unit); release.await(); released }
                "batch_resolve" -> buildJsonObject { put("kept", "Accepted") }
                else -> error(step)
            }
        })
        val worker = launch { batch.followInFront(checkNotNull(target.scope.person), targets, front, page, queue) }
        try {
            assertNull(batch.submit(target, "Wren Hollow | | Field Song", false))
            withTimeout(10_000) { started.await() }
            page.value = false // Home or Now Playing. Neither ends this connection.
            queue.value = QueueView(scope = target.scope, sidebar = "Requests (1)")
            release.complete(Unit)
            withTimeout(10_000) { batch.state.first { it.finished } }
            worker.cancelAndJoin()
            assertEquals(1, steps.count { it == "batch_begin" })
            assertEquals(1, steps.count { it == "batch_lookup" })
            assertEquals(1, steps.count { it == "batch_resolve" })
            assertFalse(hasSavedBatch(dir, target.scope))
            assertTrue(batch.state.value.finished)
        } finally { worker.cancelAndJoin(); dir.deleteRecursively() }
    }

    @Test
    fun returningWhileTheServerAddsSongsKeepsTheLiveRowsWorkingUntilTheResult() = runBlocking {
        val dir = tempDir("working-return")
        val target = FakeTarget(scope())
        val page = MutableStateFlow(true)
        val queue = MutableStateFlow(QueueView(scope = target.scope))
        val lookup = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sent = AtomicBoolean()
        val adding = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val returning = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val batch = ServerBatch(dir, activeWaitMs = 10, call = { _, step, _ ->
            when (step) {
                "batch_begin" -> buildJsonObject { put("job", 1) }
                "batch_queue" -> queueJson(when {
                    !sent.get() -> emptyMap()
                    !adding.isCompleted -> mapOf(1L to "working")
                    else -> { returning.complete(Unit); finish.await(); emptyMap() }
                })
                "batch_progress" -> {
                    val live = !sent.get()
                    if (!live && !adding.isCompleted) { adding.complete(Unit); leave.await() }
                    progressJson(!finish.isCompleted, rows = (0..30).map { Triple(it, "Waiting", live && it == 0) })
                }
                "batch_lookup" -> { lookup.complete(Unit); release.await(); released }
                "batch_resolve" -> { check(sent.compareAndSet(false, true)); buildJsonObject { put("kept", "Accepted") } }
                else -> error(step)
            }
        })
        val worker = launch {
            batch.followInFront(checkNotNull(target.scope.person), MutableStateFlow(target), MutableStateFlow(true), page, queue)
        }
        try {
            val songs = (1..31).joinToString("\n") { "Wren Hollow | | Field Song $it" }
            assertNull(batch.submit(target, songs, false))
            withTimeout(10_000) {
                lookup.await()
                assertTrue(batch.state.value.working)
                release.complete(Unit)
                adding.await()
                page.value = false
                queue.value = QueueView(scope = target.scope,
                    items = Json.parseToJsonElement("""[{"job":1,"state":{"state":"batch_working","total":31,"added":0}}]"""))
                leave.complete(Unit)
                // Wait behind the running pass on its mutex, with the same off-page queue.
                batch.followUntilIdle(target, { queue.value })
                page.value = true
                returning.await()
                val before = batch.state.value
                assertEquals(31, before.rows.size)
                assertTrue(before.pending && !before.finished)
                assertTrue("returning to the working songs before the result arrives", before.working)
                finish.complete(Unit)
                val result = batch.state.first { it.finished }
                assertFalse(result.working)
                assertEquals(before.job, result.job)
            }
        } finally { worker.cancelAndJoin(); dir.deleteRecursively() }
    }

    @Test
    fun missingJobAtResolutionEndsTheLookupAndLeavesNoWorkToPoll() = runBlocking {
        val dir = tempDir("missing-at-resolution")
        val target = FakeTarget(scope())
        val saved = p98File(dir)
        val lookup = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sent = CopyOnWriteArrayList<JsonObject>()
        val missing = "The Nexus server no longer has that request."
        val batch = p98Batch(dir, AtomicInteger(), sent,
            lookup = { lookup.complete(Unit); release.await(); released },
            resolved = { errJson(missing, missing = true) })
        val worker = launch {
            batch.followInFront(checkNotNull(target.scope.person), MutableStateFlow(target), MutableStateFlow(true),
                MutableStateFlow(true), MutableStateFlow(QueueView()))
        }
        try {
            withTimeout(10_000) { lookup.await() }
            val live = batch.state.value
            assertTrue(live.working && live.pending)
            release.complete(Unit)
            val result = withTimeout(10_000) { batch.state.first { !it.pending } }
            assertEquals(1, sent.size)
            assertFalse(saved.exists())
            assertEquals(live.job, result.job)
            assertEquals(missing, result.notice)
            assertTrue(result.finished)
            assertFalse(result.working || result.pending)
        } finally { worker.cancelAndJoin(); dir.deleteRecursively() }
    }

    @Test
    fun stayingOnRequestsHandsTheRowsBackWhenTheListBecomesQueued() = runBlocking {
        val dir = tempDir("queued-on-page")
        val target = FakeTarget(scope())
        p98File(dir)
        val queued = AtomicBoolean()
        val reads = AtomicInteger()
        val progress = AtomicInteger()
        val batch = ServerBatch(dir, activeWaitMs = 10, call = { _, step, _ ->
            when (step) {
                "batch_queue" -> queueJson(mapOf(1L to if (queued.get()) {
                    reads.incrementAndGet()
                    "queued"
                } else "parked"))
                "batch_progress" -> {
                    progress.incrementAndGet()
                    progressJson(true, "Looking up releases · 1 left", listOf(Triple(0, "Waiting", true)))
                }
                "batch_lookup" -> released
                "batch_resolve" -> { queued.set(true); buildJsonObject { put("kept", "Accepted") } }
                else -> error(step)
            }
        })
        val worker = launch {
            batch.followInFront(checkNotNull(target.scope.person), MutableStateFlow(target), MutableStateFlow(true),
                MutableStateFlow(true), MutableStateFlow(QueueView()))
        }
        try {
            // The second queued read proves the previous pass has published its view.
            waitUntil(msg = "two queue reads after resolving") { reads.get() >= 2 }
            val view = batch.state.value
            assertTrue(view.pending && !view.working && !view.finished)
            assertNull(view.job)
            assertTrue(view.notice.isEmpty() && view.rows.isEmpty())
            assertEquals(1, progress.get())
        } finally { worker.cancelAndJoin(); dir.deleteRecursively() }
    }

    @Test
    fun returningToAQueuedListLeavesItsRowToTheQueueInsteadOfShowingThePreviousLookup() = runBlocking {
        val dir = tempDir("queued-return")
        val target = FakeTarget(scope())
        val page = MutableStateFlow(true)
        val queue = MutableStateFlow(QueueView(scope = target.scope))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val queued = AtomicBoolean()
        val progress = AtomicInteger()
        val batch = ServerBatch(dir, activeWaitMs = 10, call = { _, step, _ ->
            when (step) {
                "batch_begin" -> buildJsonObject { put("job", 1) }
                "batch_queue" -> queueJson(if (queued.get()) mapOf(1L to "queued") else emptyMap())
                "batch_progress" -> {
                    progress.incrementAndGet()
                    progressJson(true, "Looking up releases · 1 left", listOf(Triple(0, "Waiting", true)))
                }
                "batch_lookup" -> { started.complete(Unit); release.await(); released }
                "batch_resolve" -> { queued.set(true); buildJsonObject { put("kept", "Accepted") } }
                else -> error(step)
            }
        })
        val worker = launch {
            batch.followInFront(checkNotNull(target.scope.person), MutableStateFlow(target), MutableStateFlow(true), page, queue)
        }
        try {
            assertNull(batch.submit(target, "Wren Hollow | | Field Song", false))
            withTimeout(10_000) { started.await() }
            assertEquals("Looking up releases · 1 left", batch.state.value.notice)
            page.value = false
            queue.value = QueueView(scope = target.scope,
                items = Json.parseToJsonElement("""[{"job":1,"state":{"state":"batch_queued","total":1}}]"""))
            release.complete(Unit)
            withTimeout(10_000) { batch.state.first { !it.working && it.pending } }
            assertTrue(queued.get())
            page.value = true
            // A job named by the batch block is omitted from core's queue projection.
            waitUntil(msg = "queued row no longer hidden by stale progress") {
                batch.state.value.let { it.job == null && it.notice.isEmpty() && it.pending }
            }
            assertEquals(1, progress.get())
        } finally { worker.cancelAndJoin(); dir.deleteRecursively() }
    }

    @Test
    fun backgroundOrLostConnectionStopsTheLookupAndOnlyTheSameSessionResumesIt() = runBlocking {
        for (leaveApp in listOf(true, false)) {
            val dir = tempDir("interrupt")
            val target = FakeTarget(scope())
            val targets = MutableStateFlow<QueueTarget?>(target)
            val front = MutableStateFlow(true)
            val page = MutableStateFlow(false)
            val queue = MutableStateFlow(QueueView())
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val lookups = AtomicInteger()
            val sent = CopyOnWriteArrayList<JsonObject>()
            val batch = p98Batch(dir, lookups, sent, lookup = { n ->
                if (n == 1) {
                    started.complete(Unit)
                    try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
                }
                released
            })
            val saved = p98File(dir)
            val worker = launch { batch.followInFront(checkNotNull(target.scope.person), targets, front, page, queue) }
            try {
                withTimeout(10_000) { started.await() }
                if (leaveApp) front.value = false else targets.value = null
                withTimeout(10_000) { cancelled.await() }
                waitUntil(msg = "cancelled lookup restored") { !saved.readText().contains("Started") }
                assertTrue(sent.isEmpty())
                targets.value = FakeTarget(scope(session = 11))
                front.value = true
                // A new sign-in cannot inherit the former session's line on Home.
                batch.followUntilIdle(FakeTarget(scope(session = 11)), { QueueView() })
                assertTrue(sent.isEmpty())
                assertTrue(saved.exists())
                targets.value = FakeTarget(scope(life = 2))
                withTimeout(10_000) { batch.state.first { it.finished } }
                assertEquals(2, lookups.get())
                assertEquals(1, sent.size)
                assertFalse(saved.exists())
            } finally { worker.cancelAndJoin(); dir.deleteRecursively() }
        }
    }

    @Test
    fun homeLeavesIdleAndServerOwnedListsToTheExistingQueueReader() = runBlocking {
        val dir = tempDir("idle")
        val target = FakeTarget(scope())
        val calls = CopyOnWriteArrayList<String>()
        val batch = ServerBatch(dir, call = { _, step, _ ->
            calls += step
            when (step) {
                "batch_queue" -> queueJson(emptyMap())
                "batch_progress" -> progressJson(false)
                else -> error(step)
            }
        })
        fun row(state: String) = QueueView(scope = target.scope,
            items = Json.parseToJsonElement("""[{"job":1,"state":{"state":"$state"}}]"""))
        try {
            batch.followUntilIdle(target, { QueueView() })
            val saved = p98File(dir)
            batch.followUntilIdle(target, { row("batch_queued") })
            batch.followUntilIdle(target, { row("batch_working") })
            assertTrue(calls.isEmpty())
            assertTrue(saved.exists())
            batch.followUntilIdle(target, { QueueView(scope = target.scope) })
            assertEquals(listOf("batch_queue", "batch_progress"), calls.toList())
            assertTrue(batch.state.value.finished)
            assertFalse(saved.exists())
        } finally { dir.deleteRecursively() }
    }

    private fun p98Batch(
        dir: File, lookups: AtomicInteger, sent: CopyOnWriteArrayList<JsonObject>,
        lookup: suspend (Int) -> JsonObject, resolved: (JsonObject) -> JsonObject = { buildJsonObject { put("kept", "Accepted"); put("note", JsonNull) } },
        finishes: Boolean = true,
    ) = ServerBatch(
        dir, activeWaitMs = 15, finishPauseMs = 20, errorWaitMs = 20, maxErrorWaitMs = 60,
        call = { _, step, fields ->
            val arg = buildJsonObject(fields)
            when (step) {
                "batch_queue" -> queueJson(if (sent.isEmpty() || !finishes) mapOf(1L to "parked") else emptyMap())
                "batch_progress" -> if (sent.isEmpty()) progressJson(true, rows = listOf(Triple(0, "Finding the song's release", true)))
                    else progressJson(!finishes)
                "batch_lookup" -> lookup(lookups.incrementAndGet())
                "batch_resolve" -> { sent += arg; resolved(arg) }
                else -> error("unexpected $step")
            }
        },
    )

    private fun p98File(dir: File, resolutions: String = "{}") = File(dir, "nexus-requests-batches-1.json").also {
        it.writeText("""[{"request":1,"session":10,"singles":false,"lines":[{"artist":"Wren Hollow","album":"","song":"Field Song"}],"job":1,"resolutions":$resolutions}]""")
    }
    private fun p98Notes(dir: File) = File(dir, "nexus-requests-batch-notes-1.json")
    @Test
    fun aTemporaryOutageAfterAnAnswerDoesNotRepeatTheLookupOrTheSendFromHome() = runBlocking {
        val dir = tempDir("restart")
        val sent = AtomicInteger()
        val looked = AtomicInteger()
        val reads = AtomicInteger()
        val batch = ServerBatch(dir, activeWaitMs = 10, errorWaitMs = 10, call = { _, step, _ ->
            when (step) {
                "batch_queue" -> when (reads.incrementAndGet()) {
                    1 -> queueJson(mapOf(1L to "parked"))
                    2 -> errJson("Unavailable", temporary = true)
                    3 -> queueJson(mapOf(1L to "parked"))
                    else -> queueJson(emptyMap())
                }
                // Even a stale read asking for the same line after reconnecting is safe.
                "batch_progress" -> if (reads.get() < 4) progressJson(true, rows = listOf(Triple(0, "Waiting", true)))
                    else progressJson(false)
                "batch_lookup" -> { looked.incrementAndGet(); released }
                "batch_resolve" -> { sent.incrementAndGet(); buildJsonObject { put("kept", "Accepted") } }
                else -> error(step)
            }
        })
        try {
            val saved = p98File(dir)
            withTimeout(10_000) { batch.followUntilIdle(FakeTarget(scope()), { QueueView() }) }
            assertEquals(4, reads.get())
            assertEquals(1, looked.get())
            assertEquals(1, sent.get())
            assertTrue(batch.state.value.finished)
            assertFalse(saved.exists())
        } finally { dir.deleteRecursively() }
    }

    private val released = buildJsonObject { put("release", "5e1f0000-0000-4000-8000-000000000101") }

    /** P98 (review 11 Dec, item 1): leaving the page (or Now Playing over it) cancels the page's
     *  work during a look-up; the line goes back as it was, twice over, and the next visit looks
     *  it up afresh and sends what it found: never an empty answer, and the one retry not spent. */
    @Test
    fun p98LeavingThePageDuringALookUpPutsTheLineBackAndTheNextVisitLooksItUp() = runBlocking {
        val dir = tempDir("p98-leave")
        try {
            val file = p98File(dir)
            val target = FakeTarget(scope(session = 10))
            val (lookups, sent) = AtomicInteger() to CopyOnWriteArrayList<JsonObject>()
            val inLookup = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val batch = p98Batch(dir, lookups, sent, lookup = { n -> inLookup.send(n); if (n <= 2) kotlinx.coroutines.awaitCancellation() else released })
            repeat(2) { visit ->
                val page = launch(Dispatchers.IO) { batch.follow(target) }
                assertEquals(visit + 1, inLookup.receive())
                assertTrue("Started is kept while the look-up runs", file.readText().contains("Started"))
                page.cancel(); page.join()
                assertFalse("left the page: the line is back as it was", file.readText().contains("Started"))
                assertFalse("and nothing is noted against it", p98Notes(dir).exists())
            }
            val page = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "the third visit looks the song up and sends it") { sent.isNotEmpty() && !file.exists() }
            page.cancel()
            assertEquals(3, lookups.get())
            assertEquals(listOf(released.getValue("release")), sent.map { it.getValue("release") })
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P98: Home or the screen locking takes the Requests endpoint away during a look-up (the
     *  page's work not yet cancelled): a stop, the line put back, nothing sent meanwhile. */
    @Test
    fun p98TheEndpointGoingAwayDuringALookUpIsAStopNotACutOff() = runBlocking {
        val dir = tempDir("p98-home")
        try {
            val file = p98File(dir)
            val target = FakeTarget(scope(session = 10))
            val (lookups, sent) = AtomicInteger() to CopyOnWriteArrayList<JsonObject>()
            val batch = p98Batch(dir, lookups, sent, lookup = { n -> if (n == 1) { target.isActive = false; released } else released })
            val page = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "the follow stops once the endpoint has gone") { page.isCompleted }
            assertEquals(1, lookups.get())
            assertTrue("nothing sent while behind", sent.isEmpty())
            assertFalse("the line is back as it was", file.readText().contains("Started") || file.readText().contains("Ready"))
            target.isActive = true
            val again = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "back in front: looked up afresh and sent") { sent.isNotEmpty() && !file.exists() }
            again.cancel()
            assertEquals(2, lookups.get())
            assertEquals(released.getValue("release"), sent.single().getValue("release"))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P98 (C83's rule): the app ending during a look-up leaves it Started. Met again, it is looked
     *  up once more, the count on disk before that look-up starts (and the files still read by
     *  0.9.15 and 0.9.14); ended during that one too, it is given up: one empty answer, missed. */
    @Test
    fun p98ALookUpCutOffByTheAppEndingIsDoneOnceMoreThenGivenUp() = runBlocking {
        val dir = tempDir("p98-ended")
        try {
            val file = p98File(dir, """{"0":"Started"}""")
            val target = FakeTarget(scope(session = 10))
            val (lookups, sent) = AtomicInteger() to CopyOnWriteArrayList<JsonObject>()
            val atLookup = kotlinx.coroutines.CompletableDeferred<Triple<String, String, String>>()
            val strict = Json { ignoreUnknownKeys = false }
            val first = p98Batch(dir, lookups, sent, lookup = {
                atLookup.complete(Triple(file.readText(), p98Notes(dir).readText(), File(dir, "nexus-requests-batch-1.json").readText()))
                kotlinx.coroutines.awaitCancellation()
            })
            val page = launch(Dispatchers.IO) { first.follow(target) }
            val (list, notes, mirror) = atLookup.await()
            page.cancel(); page.join()
            assertEquals("""{"1":{"0":{"cut_off":1,"missed":false}}}""", notes)
            assertEquals(JsonPrimitive("Started"), strict.decodeFromString(kotlinx.serialization.builtins.ListSerializer(Old0915Saved.serializer()), list).single().resolutions[0])
            assertEquals(JsonPrimitive("Started"), strict.decodeFromString(Old0914Saved.serializer(), mirror).resolutions[0])
            // The app ended there: its files as they were at that moment.
            file.writeText(list); p98Notes(dir).writeText(notes)
            val second = p98Batch(dir, lookups, sent, lookup = { error("a line cut off twice is not looked up again") })
            val again = launch(Dispatchers.IO) { second.follow(target) }
            waitUntil(msg = "given up: one empty answer") { sent.isNotEmpty() && !file.exists() }
            again.cancel()
            assertEquals(1, lookups.get())
            assertEquals(JsonNull, sent.single().getValue("release"))
            assertEquals(buildJsonObject { put("cut_off", 1); put("missed", true) }, sent.single().getValue("note"))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P98: a reply refused as late is kept as core says (Accepted, its note saying missed, in the
     *  notes file): never a bare "Late", which 0.9.14 can't read. */
    @Test
    fun p98ALateReplyIsKeptAsAcceptedWithItsNoteApart() = runBlocking {
        val dir = tempDir("p98-late")
        try {
            val file = p98File(dir)
            val target = FakeTarget(scope(session = 10))
            val (lookups, sent) = AtomicInteger() to CopyOnWriteArrayList<JsonObject>()
            val batch = p98Batch(dir, lookups, sent, lookup = { released },
                resolved = { buildJsonObject { put("kept", "Accepted"); put("note", buildJsonObject { put("cut_off", 0); put("missed", true) }) } }, finishes = false)
            val page = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "the late reply is kept") { sent.isNotEmpty() && p98Notes(dir).exists() }
            page.cancel(); page.join()
            assertTrue(file.readText(), file.readText().contains(""""resolutions":{"0":"Accepted"}""") && !file.readText().contains("Late"))
            assertEquals("""{"1":{"0":{"cut_off":0,"missed":true}}}""", p98Notes(dir).readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * P98b: a server that wants [songs] lines of list 1 looked up, each until it is answered.
     * [seen] is what it saw, in order: "pass" (the lines read), "look 0", "send 0". [lookup] answers
     * a line's nth look-up (n from 1), [send] its nth send; a list all answered has finished.
     */
    private inner class P98bServer(
        val dir: File, val songs: Int,
        val lookup: (line: Int, n: Int) -> JsonObject = { _, _ -> released },
        val send: (line: Int, n: Int) -> JsonObject = { _, _ -> buildJsonObject { put("kept", "Accepted"); put("note", JsonNull) } },
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
    ) {
        val seen = CopyOnWriteArrayList<String>()
        val released: MutableMap<Int, JsonElement> = java.util.concurrent.ConcurrentHashMap()
        val file = File(dir, "nexus-requests-batches-1.json").also {
            it.writeText((0 until songs).joinToString(",", """[{"request":1,"session":10,"singles":false,"lines":[""", """],"job":1}]""") {
                n -> """{"artist":"Wren Hollow","album":"","song":"Field Song $n"}""" })
        }
        fun looks(line: Int? = null) = seen.count { if (line == null) it.startsWith("look") else it == "look $line" }
        val batch = ServerBatch(dir, activeWaitMs = 15, finishPauseMs = 20, errorWaitMs = 20, maxErrorWaitMs = 60, clock = clock, call = { _, step, fields ->
            val arg = buildJsonObject(fields)
            when (step) {
                "batch_queue" -> queueJson(if (released.size < songs) mapOf(1L to "parked") else emptyMap())
                "batch_progress" -> {
                    seen += "pass"
                    progressJson(released.size < songs, rows = (0 until songs).map { Triple(it, "", it !in released) })
                }
                "batch_lookup" -> {
                    val line = arg.getValue("line").jsonObject.getValue("song").jsonPrimitive.content.substringAfterLast(' ').toInt()
                    seen += "look $line"
                    lookup(line, looks(line))
                }
                "batch_resolve" -> {
                    val line = arg.getValue("index").jsonPrimitive.int
                    seen += "send $line"
                    send(line, seen.count { it == "send $line" }).also { released[line] = arg.getValue("release") }
                }
                "batch_begin" -> { seen += "begin"; buildJsonObject { put("job", 1) } }
                else -> error("unexpected $step")
            }
        })
        fun saved() = Json { ignoreUnknownKeys = false }.decodeFromString(kotlinx.serialization.builtins.ListSerializer(Old0915Saved.serializer()), file.readText()).single()
    }

    private fun failedLook(down: Boolean) = buildJsonObject {
        put("failed", true); put("down", down)
        put("note", buildJsonObject { put("cut_off", 0); put("missed", false); put("failed", true) })
    }

    /** P98b (C83b): MusicBrainz is down for a while. No line is answered "no release": one look-up a
     *  pass, noted as failed (in the notes file, the list itself as 0.9.15 reads it), the others only
     *  waiting: nothing is said of a song never looked up (P99). The server is not called unreachable;
     *  once MusicBrainz answers, every line is found, sent once. */
    @Test
    fun p98bAnOutageIsNoAnswerAndEveryLineIsFoundAfterIt() = runBlocking {
        val dir = tempDir("p98b-down")
        try {
            val up = AtomicBoolean(false)
            // (The fourth look-up is held till the page is left: never all nine, however slow the machine.)
            val tries = AtomicInteger(); val held = java.util.concurrent.CountDownLatch(1); val left = java.util.concurrent.CountDownLatch(1)
            val server = P98bServer(dir, 9, lookup = { _, _ ->
                if (up.get()) released else { if (tries.incrementAndGet() == 4) { held.countDown(); left.await() }; failedLook(down = true) } })
            val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
            waitUntil(msg = "some passes into the outage") { held.count == 0L }
            val words = server.batch.state.value.notice
            page.cancel(); left.countDown(); page.join()
            assertTrue("nothing is sent: ${server.seen}", server.seen.none { it.startsWith("send") })
            for (pass in server.seen.joinToString(",").split("pass").drop(1)) assertTrue("one look-up a pass: ${server.seen}", pass.split("look").size <= 2)
            assertEquals("Your Nexus server is working through this batch.", words)
            assertEquals("the list as 0.9.15 reads it, no line started", emptyMap<Int, JsonElement>(), server.saved().resolutions)
            val notes = Json.parseToJsonElement(p98Notes(dir).readText()).jsonObject.getValue("1").jsonObject
            val tried = (0..8).filter { server.looks(it) > 0 }
            assertEquals("a look-up for some, not yet for all: $tried", 4, tried.size)
            assertEquals("those whose own look-up failed are noted, no other", tried.map(Int::toString).toSet(), notes.keys)
            assertTrue(notes.values.all { it.jsonObject["failed"] == JsonPrimitive(true) })
            up.set(true)
            val again = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
            waitUntil(msg = "back: the whole list found and finished") { !server.file.exists() }
            again.cancelAndJoin()
            assertEquals("each sent once", (0..8).map { "send $it" }, server.seen.filter { it.startsWith("send") }.sorted())
            assertTrue("each with what was found", server.released.values.all { it == released.getValue("release") })
            assertFalse("and no note left", p98Notes(dir).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P99: MusicBrainz is down for the first song, and the phone leaves at once: only that song's note
     *  says failed. The others were never looked up, so core reads them as missed once the server ends them. */
    @Test
    fun p99ThePhoneLeavingAfterTheFirstFailureSaysNothingOfTheSongsNeverLookedUp() = runBlocking {
        val dir = tempDir("p99-left")
        try {
            val target = FakeTarget(scope(session = 10))
            val server = P98bServer(dir, 4, lookup = { _, _ -> failedLook(down = true) })
            val page = launch(Dispatchers.IO) { server.batch.follow(target) }
            waitUntil(msg = "the first pass is over") { server.seen.count { it == "pass" } >= 1 && server.looks() == 1 && p98Notes(dir).exists() && server.saved().resolutions.isEmpty() }
            page.cancelAndJoin()
            val notes = Json.parseToJsonElement(p98Notes(dir).readText()).jsonObject.getValue("1").jsonObject
            assertEquals((0..3).filter { server.looks(it) > 0 }.map(Int::toString).toSet(), notes.keys)
            assertTrue("three never looked up: ${server.seen}", notes.size < 4)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P98b: one song MusicBrainz always fails on, even with its own fault ("5xx", so the pass's
     *  other look-ups wait), doesn't hold up the others: it goes behind them on the next pass. */
    @Test
    fun p98bASongThatAlwaysFailsDoesNotHoldUpTheOthers() = runBlocking {
        for (down in listOf(true, false)) {
            val dir = tempDir("p98b-one")
            try {
                val server = P98bServer(dir, 4, lookup = { line, _ -> if (line == 0) failedLook(down) else released })
                val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
                waitUntil(msg = "the others are sent") { server.released.size == 3 }
                waitUntil(msg = "and it is still tried") { server.looks(0) >= 3 }
                page.cancelAndJoin()
                assertEquals(setOf(1, 2, 3), server.released.keys.toSet())
                val first = server.seen.joinToString(",").split("pass").drop(1).map { it.trim(',').split(",") }
                if (down) assertEquals("the others on the very next pass, it last", listOf("look 1", "send 1", "look 2", "send 2", "look 3", "send 3", "look 0"), first[1])
                else assertEquals("this song only: the others in the same pass", listOf("look 0", "look 1", "send 1", "look 2", "send 2", "look 3", "send 3"), first[0])
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    /** P98b: a look-up this phone had no room for (its door was full) never went out: the line is
     *  put back as it was, with nothing noted against it, and looked up on a later pass. */
    @Test
    fun p98bALookUpThePhoneHadNoRoomForIsPutBack() = runBlocking {
        val dir = tempDir("p98b-busy")
        try {
            val kept = AtomicLong()
            lateinit var server: P98bServer
            server = P98bServer(dir, 1, lookup = { _, n ->
                if (n == 1) throw org.medianexus.music.core.CoreHttp.Busy()
                if (server.saved().resolutions[0] == JsonPrimitive("Started") && !p98Notes(dir).exists()) kept.incrementAndGet()
                released
            })
            val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
            waitUntil(msg = "looked up on a later pass and sent") { !server.file.exists() }
            page.cancelAndJoin()
            assertEquals("the second look-up began as a first one: not a cut-off met again", 1L, kept.get())
            assertEquals(2, server.looks())
            assertEquals(released.getValue("release"), server.released[0])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun p102bProgressBeforeARefusalRestartsTheOrdinaryRetry() = runBlocking {
        val dir = tempDir("p102b-partial")
        try {
            p98File(dir)
            val polls = CopyOnWriteArrayList<Long>()
            val batch = ServerBatch(dir, activeWaitMs = 10, errorWaitMs = 800, maxErrorWaitMs = 800,
                call = { _, step, _ ->
                    when (step) {
                        "batch_queue" -> {
                            polls += System.nanoTime()
                            if (polls.size == 1 || polls.size == 3) throw org.medianexus.music.core.CoreHttp.Busy()
                            queueJson(emptyMap())
                        }
                        "batch_progress" -> if (polls.size == 2) {
                            progressJson(true, rows = listOf(Triple(0, "Finding the song's release", true)))
                        } else progressJson(false)
                        "batch_lookup" -> released
                        "batch_resolve" -> throw org.medianexus.music.core.CoreHttp.Busy()
                        else -> error("unexpected $step")
                    }
                })
            val page = launch(Dispatchers.IO) { batch.follow(FakeTarget(scope())) }
            try {
                waitUntil(msg = "resumed after a useful pass") { polls.size >= 4 }
                val gaps = polls.zipWithNext { a, b -> (b - a) / 1_000_000L }
                assertTrue("a useful pass breaks the refusal streak: $gaps", gaps.drop(1).all { it < 600 })
            } finally { page.cancelAndJoin() }
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun p102bRepeatedLocalRefusalSlowsDownWithoutAnOutage() = runBlocking {
        val dir = tempDir("p102b-retry")
        try {
            p98File(dir)
            val polls = AtomicInteger()
            val calls = CopyOnWriteArrayList<Long>()
            val batch = ServerBatch(dir, activeWaitMs = 10, errorWaitMs = 100, maxErrorWaitMs = 400,
                call = { _, step, _ ->
                    when (step) {
                        "batch_queue" -> { polls.incrementAndGet(); queueJson(emptyMap()) }
                        "batch_progress" -> {
                            calls += System.nanoTime()
                            if (calls.size <= 3) throw org.medianexus.music.core.CoreHttp.Busy()
                            progressJson(false)
                        }
                        else -> error("unexpected $step")
                    }
                })
            val notices = CopyOnWriteArrayList<String>()
            val watch = launch(Dispatchers.Unconfined) { batch.state.collect { notices += it.notice } }
            val page = launch(Dispatchers.IO) { batch.follow(FakeTarget(scope())) }
            try {
                waitUntil(msg = "read again once there is room") { batch.state.value.job == JsonPrimitive(1L) }
                assertFalse(notices.contains(RequestsWords["unavailable"]))
                assertEquals(4, polls.get())
                val gaps = calls.zipWithNext { a, b -> (b - a) / 1_000_000L }
                assertTrue("three local refusals should slow the repeated queue reads: $gaps", gaps.last() >= 150)
            } finally { page.cancelAndJoin(); watch.cancelAndJoin() }
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun p102TwoLocalRefusalsStillLeaveBothSendsAndNeverShowAnOutage() = runBlocking {
        val dir = tempDir("p102-busy")
        try {
            val counts = CopyOnWriteArrayList<Int>()
            val notices = CopyOnWriteArrayList<String>()
            lateinit var server: P98bServer
            server = P98bServer(dir, 1, send = { _, n ->
                counts += server.saved().resolutions.getValue(0).jsonObject.getValue("Ready").jsonObject.getValue("sends").jsonPrimitive.int
                notices += server.batch.state.value.notice
                if (n <= 2) throw org.medianexus.music.core.CoreHttp.Busy()
                buildJsonObject { put("kept", "Accepted"); put("note", JsonNull) }
            })
            val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
            try {
                waitUntil(msg = "answered or two sends spent") { !server.file.exists() || server.seen.count { it == "pass" } >= 5 }
                assertEquals(listOf(1, 1, 1), counts.toList())
                assertFalse(notices.contains(RequestsWords["unavailable"]))
                assertEquals(1, server.looks())
                assertEquals(released.getValue("release"), server.released[0])
            } finally { page.cancelAndJoin() }
        } finally { dir.deleteRecursively() }
    }

    /** P98b: an answer found, whose send this phone refused before it went out, is kept and sent on
     *  a later pass: the same answer, without another look-up. */
    @Test
    fun p98bAnAnswerRefusedBeforeItWentOutIsSentLaterWithoutAnotherLookUp() = runBlocking {
        val dir = tempDir("p98b-ready")
        try {
            val server = P98bServer(dir, 1, send = { _, n ->
                if (n == 1) throw org.medianexus.music.core.CoreHttp.Busy()
                buildJsonObject { put("kept", "Accepted"); put("note", JsonNull) }
            })
            val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
            waitUntil(msg = "sent on a later pass") { !server.file.exists() }
            page.cancelAndJoin()
            assertEquals(listOf("look 0", "send 0", "send 0"), server.seen.filter { it != "pass" })
            assertEquals(released.getValue("release"), server.released[0])
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * P98b (C83b): what this phone says of how long it watched a line whose answer comes late. The
     * wall clock is [wall]; the server asks for the line once [asks] says so.
     * [during] is what happens while the (slow) look-up runs; gives back each send's watched_secs.
     * [queued]: while it waits behind another list. The first [fails] songs' look-ups fail, of one more.
     */
    private fun p98bWatched(saved: Boolean = false, asks: () -> Boolean = { true }, queued: () -> Boolean = { false }, fails: Int = 0, during: suspend (Watched) -> Unit): List<Long> = runBlocking {
        val dir = tempDir("p98b-watched")
        try {
            val given = Watched(dir, saved, asks, queued, fails)
            given.visit(this) { during(given) }
            given.sent.toList()
        } finally {
            dir.deleteRecursively()
        }
    }

    private inner class Watched(dir: File, saved: Boolean, val asks: () -> Boolean, val queued: () -> Boolean, val fails: Int) {
        val wall = AtomicLong(1_000_000_000L)
        val sent = CopyOnWriteArrayList<Long>()
        val looking = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val found = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val passes = AtomicInteger()
        val polls = AtomicInteger()
        val target = FakeTarget(scope(session = 10))
        val batch = ServerBatch(dir, activeWaitMs = 15, finishPauseMs = 20, errorWaitMs = 20, maxErrorWaitMs = 60, wall = wall::get, call = { _, step, fields ->
            val arg = buildJsonObject(fields)
            when (step) {
                "batch_begin" -> buildJsonObject { put("job", 1) }
                "batch_queue" -> { polls.incrementAndGet(); queueJson(if (sent.isEmpty()) mapOf(1L to if (queued()) "queued" else "parked") else emptyMap()) }
                "batch_progress" -> { passes.incrementAndGet(); progressJson(sent.isEmpty(), rows = (0..fails).map { Triple(it, "", sent.isEmpty() && asks()) }) }
                "batch_lookup" -> { looking.send(Unit); found.receive(); if (fails == 0 || "Field Song $fails" in arg.toString()) released else failedLook(down = false) }
                "batch_resolve" -> { sent += arg.getValue("watched_secs").jsonPrimitive.long; buildJsonObject { put("kept", "Accepted"); put("note", JsonNull) } }
                else -> error("unexpected $step")
            }
        })
        init { if (saved) p98File(dir) else batch.submit(target, (0..fails).joinToString("\n") { "Wren Hollow | | Field Song $it" }, false) }
        fun pass(seconds: Long) { wall.addAndGet(seconds * 1000) }
        suspend fun visit(on: kotlinx.coroutines.CoroutineScope, during: suspend () -> Unit) {
            val page = on.launch(Dispatchers.IO) { batch.follow(target) }
            during()
            waitUntil(msg = "sent") { sent.isNotEmpty() }
            page.cancelAndJoin()
        }
    }

    /** P98b: asked for and answered on one unbroken visit, however slowly: every second counts
     *  (looks no longer apart than core's 120 s), so core calls the line too late. */
    @Test
    fun p98bATooSlowLookUpOnAnOpenPageCountsItsWholeWait() {
        var ask = false
        val sent = p98bWatched(asks = { ask }) { given ->
            waitUntil(msg = "the batch is begun") { given.passes.get() >= 2 }
            repeat(3) { given.pass(90); val at = given.passes.get(); waitUntil(msg = "and read again") { given.passes.get() >= at + 2 } }
            ask = true
            given.looking.receive(); given.pass(100); given.found.send(Unit)
        }
        assertEquals("from the last time it was read as not yet asked for", listOf(100L), sent)
    }

    /** P98b: a batch begun on this visit is known from then on, though its first reading already asks. */
    @Test
    fun p98bABatchBegunOnThisVisitIsWatchedFromItsStart() {
        assertEquals(listOf(110L), p98bWatched { given -> given.looking.receive(); given.pass(110); given.found.send(Unit) })
    }

    /** P99: the page stayed open while the batch waited behind another for longer than core's 120 s, and its
     *  first reading already asks: the phone was here all along. Nothing before a break in that wait counts;
     *  from its end on, the batch still queued, the phone was here before the server asked (P100). */
    @Test
    fun p99ABatchWatchedWhileItWaitedBehindAnotherIsStillWatched() {
        fun waited(hops: List<Long>): List<Long> {
            val waiting = AtomicBoolean(true)
            return p98bWatched(queued = waiting::get) { given ->
                waitUntil(msg = "the batch is begun, and queued") { given.polls.get() >= 2 }
                for (seconds in hops) { given.pass(seconds); val at = given.polls.get(); waitUntil(msg = "the queue read again") { given.polls.get() >= at + 2 } }
                waiting.set(false)
                given.looking.receive(); given.pass(100); given.found.send(Unit)
            }
        }
        assertEquals("three minutes in the queue, then a slow look-up", listOf(280L), waited(listOf(60L, 60L, 60L)))
        assertEquals("the phone asleep while it was queued", listOf(100L), waited(listOf(60L, 121L)))
    }

    /** P99: several slow look-ups that fail, one after another in the same pass, are no break either. */
    @Test
    fun p99SlowLookUpsOneAfterAnotherAreNoBreakInTheWatch() {
        assertEquals(listOf(200L), p98bWatched(fails = 3) { given -> repeat(4) { given.looking.receive(); given.pass(50); given.found.send(Unit) } })
    }

    /** P100: Requests left and come back to, twice, while the batch is still queued: from the last return on the
     *  phone was here before the server asked for anything, so a late answer was slow. A batch back in the queue
     *  with a song already asked for (Lidarr was away) is another matter: that song's wait began before. */
    @Test
    fun p100ABatchStillQueuedWhenThePageIsComeBackToIsWatchedFromThenOn() {
        fun back(asked: Boolean): List<Long> {
            val waiting = AtomicBoolean(!asked)
            return p98bWatched(queued = waiting::get) { given ->
                if (asked) given.looking.receive() else waitUntil(msg = "the batch is begun, and queued") { given.polls.get() >= 2 }
                waiting.set(true)
                lateinit var page: kotlinx.coroutines.Job
                repeat(2) {
                    given.target.isActive = false
                    if (asked && it == 0) given.found.send(Unit)
                    delay(100)
                    given.pass(300)
                    given.target.isActive = true
                    page = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { given.batch.follow(given.target) }
                    val at = given.polls.get(); waitUntil(msg = "the queue read on this visit") { given.polls.get() >= at + 2 }
                }
                repeat(3) { given.pass(60); val at = given.polls.get(); waitUntil(msg = "the queue read again") { given.polls.get() >= at + 2 } }
                waiting.set(false)
                given.looking.receive(); given.pass(100); given.found.send(Unit)
                waitUntil(msg = "sent on the last visit") { given.sent.isNotEmpty() }
                page.cancelAndJoin()
            }
        }
        assertEquals("three minutes in the queue since the return, then a slow look-up", listOf(280L), back(asked = false))
        assertEquals("already asked for before the page was left", listOf(0L), back(asked = true))
    }

    /** P100: what is on disk each time a file has been written: what a start would find had the app been
     *  killed there (the other file not written yet, or both), `from` then on. */
    private fun p100Kills(dir: File, from: () -> Boolean = { true }, during: () -> Unit): List<Map<String, String>> {
        val kills = CopyOnWriteArrayList<Map<String, String>>(); val sync = org.medianexus.music.store.folderSync
        org.medianexus.music.store.folderSync = { folder -> if (folder == dir && from()) kills += dir.listFiles { f -> f.name.endsWith(".json") }!!.associate { it.name to it.readText() }; sync(folder) }
        try { during() } finally { org.medianexus.music.store.folderSync = sync }
        return kills.toList()
    }

    /** P100: a look-up done once more (cut off before) fails, and the app is killed between the two files'
     *  writes: at the next start the song is looked up again, never given up with an empty answer. */
    @Test
    fun p100KilledAsAFailedLookUpIsKeptTheSongIsLookedUpAgain() = runBlocking {
        val dir = tempDir("p100-failed"); val start = tempDir("p100-start")
        try {
            p98File(dir, """{"0":"Started"}""")
            val answered = AtomicBoolean()
            val failed = buildJsonObject { put("failed", true); put("down", false); put("note", buildJsonObject { put("cut_off", 1); put("missed", false); put("failed", true) }) }
            val kills = p100Kills(dir, answered::get) {
                runBlocking {
                    val batch = p98Batch(dir, AtomicInteger(), CopyOnWriteArrayList(), lookup = { if (it > 1) kotlinx.coroutines.awaitCancellation(); answered.set(true); failed })
                    val page = launch(Dispatchers.IO) { batch.follow(FakeTarget(scope(session = 10))) }
                    waitUntil(msg = "the failure is kept") { answered.get() && p98Notes(dir).takeIf { it.exists() }?.readText()?.contains("failed") == true && "Started" !in File(dir, "nexus-requests-batches-1.json").readText() }
                    page.cancelAndJoin()
                }
            }
            assertTrue("the two writes of the failure: $kills", kills.size >= 2)
            for ((n, kill) in kills.take(2).withIndex()) {
                start.listFiles()!!.forEach(File::delete)
                for ((name, text) in kill) File(start, name).writeText(text)
                val (lookups, sent) = AtomicInteger() to CopyOnWriteArrayList<JsonObject>()
                val page = launch(Dispatchers.IO) { p98Batch(start, lookups, sent, lookup = { released }).follow(FakeTarget(scope(session = 10))) }
                waitUntil(msg = "answered") { sent.isNotEmpty() }
                page.cancelAndJoin()
                assertEquals("killed after write ${n + 1}, $kill: looked up again", 1, lookups.get())
                assertEquals(released.getValue("release"), sent.single().getValue("release"))
            }
        } finally {
            dir.deleteRecursively(); start.deleteRecursively()
        }
    }

    /** P100: a finished list goes, and the app is killed between the two files' writes: a song whose answer
     *  came late (kept as answered, its note saying so) is never left without its note, which would read
     *  "Couldn't find a release." */
    @Test
    fun p100KilledAsAFinishedListGoesItsLateSongKeepsItsNote() = runBlocking {
        val dir = tempDir("p100-gone")
        try {
            fun entry(n: Int) = """{"request":$n,"session":10,"singles":false,"lines":[{"artist":"Wren Hollow","album":"","song":"Field Song $n"}],"job":$n,"resolutions":{"0":"Accepted"}}"""
            val late = """{"0":{"cut_off":0,"missed":false,"late":true}}"""
            File(dir, "nexus-requests-batches-1.json").writeText("[${entry(1)},${entry(2)}]")
            p98Notes(dir).writeText("""{"1":$late,"2":$late}""")
            val kills = p100Kills(dir) {
                runBlocking {
                    val batch = ServerBatch(dir, activeWaitMs = 15, finishPauseMs = 20, errorWaitMs = 20, maxErrorWaitMs = 60, call = { _, step, fields ->
                        if (step == "batch_queue") queueJson(mapOf(2L to "working")) else progressJson(buildJsonObject(fields)["job"] == JsonPrimitive(2L)) })
                    val page = launch(Dispatchers.IO) { batch.follow(FakeTarget(scope(session = 10))) }
                    waitUntil(msg = "the first list is gone, its note too") { "\"1\"" !in p98Notes(dir).readText() }
                    page.cancelAndJoin()
                }
            }
            assertTrue("$kills", kills.size >= 2)
            for (kill in kills) for (n in 1..2) if ("Field Song $n" in kill.getValue("nexus-requests-batches-1.json"))
                assertTrue("list $n is there without its note: $kill", "\"$n\":$late" in kill["nexus-requests-batch-notes-1.json"].orEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P100: the server takes no answer later than five minutes after it asked, but goes on showing the song
     *  as asked for while it works through others. One whose look-up keeps failing is tried till then, and no
     *  more. One that failed and was found after all still has its answer sent: only look-ups stop. */
    @Test
    fun p100ASongThatKeepsFailingIsNotTriedPastTheServersWait() = runBlocking {
        val dir = tempDir("p100-wait")
        try {
            val on = AtomicLong(); val found = AtomicBoolean(); val reached = AtomicBoolean()
            val server = P98bServer(dir, 2, clock = { System.nanoTime() / 1_000_000L + on.get() },
                lookup = { line, _ -> if (line == 1 && found.get()) released else failedLook(down = false) },
                send = { _, _ -> if (!reached.get()) throw org.medianexus.music.core.CoreHttp.Busy(); buildJsonObject { put("kept", "Accepted"); put("note", JsonNull) } })
            val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
            waitUntil(msg = "tried some times") { server.looks(0) >= 3 }
            on.set(290_000L)
            val at = server.looks(0)
            waitUntil(msg = "and still, before the five minutes are over") { server.looks(0) >= at + 3 }
            found.set(true)
            waitUntil(msg = "the other is found, and can't be sent yet") { "send 1" in server.seen }
            on.set(300_000L); reached.set(true)
            waitUntil(msg = "its answer goes out") { 1 in server.released }
            val last = server.looks(); val passes = server.seen.count { it == "pass" }
            waitUntil(msg = "the list is still read") { server.seen.count { it == "pass" } >= passes + 5 }
            page.cancelAndJoin()
            assertEquals("not tried again: ${server.seen.takeLast(12)}", last, server.looks())
            assertTrue("its note still says that it failed", "\"failed\":true" in p98Notes(dir).readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P109a: a server with S19k restarts the wait of a list's lines still waiting at each answer it takes on
     *  that list. A song whose look-up keeps failing is then tried for as long as the server would take its
     *  answer: five minutes after the last answer taken, not five minutes after the phone first saw it. And
     *  no longer than that. (On 49da9c41 it was given up at 300 s, while the server still waited.) */
    @Test
    fun p109aASongThatKeepsFailingIsTriedAsLongAsTheServerWaits() = runBlocking {
        val dir = tempDir("p109a-restart")
        try {
            val on = AtomicLong(); val found = AtomicBoolean()
            val server = P98bServer(dir, 2, clock = { System.nanoTime() / 1_000_000L + on.get() },
                lookup = { line, _ -> if (line == 1 && found.get()) released else failedLook(down = false) })
            val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
            waitUntil(msg = "both tried") { server.looks(0) >= 2 && server.looks(1) >= 2 }
            // The other song is found and taken at 200 s: the server's wait for this one starts again.
            on.set(200_000L); found.set(true)
            waitUntil(msg = "the other is sent") { "send 1" in server.seen }
            // (Its answer dealt with, at 200 s: the next pass has begun.)
            server.seen.indexOf("send 1").let { sent -> waitUntil(msg = "a pass after it") { "pass" in server.seen.drop(sent) } }
            on.set(400_000L)
            val at = server.looks(0)
            waitUntil(msg = "still tried at 400 s, within five minutes of the last answer") { server.looks(0) >= at + 3 }
            on.set(501_000L)
            val passes = server.seen.count { it == "pass" }
            waitUntil(msg = "a pass after the wait") { server.seen.count { it == "pass" } >= passes + 1 }
            val last = server.looks(0)
            waitUntil(msg = "the list is still read") { server.seen.count { it == "pass" } >= passes + 6 }
            page.cancelAndJoin()
            assertEquals("not tried past the server's wait: ${server.seen.takeLast(12)}", last, server.looks(0))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P109a: against a server without S19k, the first answer it refuses as late that this phone still had
     *  in time puts the phone back on the first-sight count (P100), for that list: a song that keeps failing
     *  is tried no more once five minutes have passed since the phone first saw it. Against a server with
     *  S19k, the same answer is taken, and the other song is still tried. */
    @Test
    fun p109aAServerWithoutTheRestartPutsThePhoneBackOnItsFirstCount() = runBlocking {
        for (restarts in listOf(false, true)) {
            val dir = tempDir("p109a-old-$restarts")
            try {
                val on = AtomicLong(); val found1 = AtomicBoolean(); val found0 = AtomicBoolean()
                val server = P98bServer(dir, 3, clock = { System.nanoTime() / 1_000_000L + on.get() },
                    lookup = { line, _ -> if ((line == 1 && found1.get()) || (line == 0 && found0.get())) released else failedLook(down = false) },
                    send = { line, _ -> buildJsonObject {
                        put("kept", "Accepted")
                        // Today's server: the answer for line 0 at 400 s is after its own wait.
                        if (line == 0 && !restarts) put("note", buildJsonObject { put("cut_off", 0); put("missed", false); put("late", true) }) else put("note", JsonNull)
                    } })
                val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
                waitUntil(msg = "all tried") { (0..2).all { server.looks(it) >= 2 } }
                on.set(200_000L); found1.set(true)
                waitUntil(msg = "line 1 sent") { "send 1" in server.seen }
                server.seen.indexOf("send 1").let { sent -> waitUntil(msg = "a pass after it") { "pass" in server.seen.drop(sent) } }
                // (Found only after a pass at 400 s: a pass begun before the clock moved can't find it at a time the phone
                // had already judged.)
                on.set(400_000L)
                server.seen.size.let { from -> waitUntil(msg = "a pass at 400 s") { "pass" in server.seen.drop(from) } }
                found0.set(true)
                waitUntil(msg = "line 0 found at 400 s and sent") { "send 0" in server.seen }
                val passes = server.seen.count { it == "pass" }
                waitUntil(msg = "a pass after it") { server.seen.count { it == "pass" } >= passes + 1 }
                val last = server.looks(2)
                waitUntil(msg = "the list is still read") { server.seen.count { it == "pass" } >= passes + 6 }
                page.cancelAndJoin()
                if (restarts) assertTrue("with the restart, line 2 is still tried: ${server.seen.takeLast(12)}", server.looks(2) > last)
                else assertEquals("without it, line 2 is tried no more: ${server.seen.takeLast(12)}", last, server.looks(2))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    /**
     * P109a fix round: a server as today's (build-88bbf66) or S19k is, for lists asked for one after another on one
     * run of the app ([restarts] may change between them, as an update or a roll-back would). A list's lines wait
     * from its begin, five minutes each; with [restarts], an answer taken restarts the wait of the lines of its list
     * still within theirs. A line is answered only within its wait: later, it is refused as late (kept Accepted, the
     * note late), as core keeps it. Once over, a line is no longer listed as asked for, [staleMs] later (a
     * progress read can be behind the server's own close); a list with none listed has finished. An answer sent
     * again for a line already taken is taken again, nothing restarted. Lines are "Song k.i": list k (its job k),
     * line i. [seen]: "pass k" (a progress read), "look k.i", "taken k.i", "again k.i", "refused k.i", "end k" (a progress read with none
     * left). [finds] says which songs a look-up finds; [replying] may stand in for the reply to a send the
     * server has dealt with (a reply lost) or move the clock first (a reply late).
     */
    private inner class P109aServer(dir: File) {
        val on = AtomicLong()
        fun now() = System.nanoTime() / 1_000_000L + on.get()
        @Volatile var restarts = true
        @Volatile var staleMs = 0L
        /** The songs a look-up now finds: "k.i". (Each put here after a pass at the time it is found, so that a pass
         *  begun before the clock moved can't find it at a time the phone had already judged.) */
        val finds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** Round 2: songs whose failed look-up says MusicBrainz is down ("k.i"): the pass tries no other after it. */
        val downs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        @Volatile var replying: (k: Int, i: Int, again: Boolean) -> JsonObject? = { _, _, _ -> null }
        /** Round 2: by line, how long after its list's begin a line first needs the phone (the server reaches lines one
         *  by one): till then it is not listed, and its five minutes start then. Read at each begin. */
        @Volatile var startsAfter: Map<Int, Long> = emptyMap()
        /** Round 2: called as a progress read is answered, its rows already made (a read that reaches the phone late). */
        @Volatile var reading: (k: Int) -> Unit = {}
        /** Round 2: called as a look-up is answered (a slow look-up). */
        @Volatile var looking: (k: Int, i: Int) -> Unit = { _, _ -> }
        /** Lines listed as asked for though taken (a progress read behind the server): "k.i". */
        val relisted: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val seen = CopyOnWriteArrayList<String>()
        inner class Job(val songs: Int, start: Long) {
            val from = LongArray(songs) { start + (startsAfter[it] ?: 0L) }
            val until = LongArray(songs) { from[it] + 300_000L }
            val taken = HashSet<Int>(); val refused = HashSet<Int>()
            fun listed(k: Int, i: Int) = "$k.$i" in relisted || (i !in taken && i !in refused && now() >= from[i] && now() < until[i] + staleMs)
        }
        val jobs = java.util.concurrent.ConcurrentHashMap<Int, Job>()
        val target = FakeTarget(scope(session = 10))
        fun ask(k: Int, songs: Int) = assertNull(batch.submit(target, (0 until songs).joinToString("\n") { "Wren Hollow | | Song $k.$it" }, false))
        fun count(word: String) = seen.count { it == word }
        fun ended(k: Int) = "end $k" in seen
        /** Some passes over list [k] after now. */
        suspend fun passes(k: Int, n: Int = 6) { val from = count("pass $k"); waitUntil(msg = "list $k still read") { count("pass $k") >= from + n } }
        val batch = ServerBatch(dir, activeWaitMs = 15, finishPauseMs = 20, errorWaitMs = 20, maxErrorWaitMs = 60, clock = ::now, call = { _, step, fields ->
            val arg = buildJsonObject(fields)
            synchronized(this) {
                when (step) {
                    "batch_begin" -> { val k = jobs.size + 1; jobs[k] = Job(arg.getValue("lines").let { (it as kotlinx.serialization.json.JsonArray).size }, now()); buildJsonObject { put("job", k) } }
                    "batch_queue" -> queueJson(jobs.filter { (k, j) -> (0 until j.songs).any { j.listed(k, it) || now() < j.from[it] } }.keys.associate { it.toLong() to "parked" })
                    "batch_progress" -> {
                        val k = arg.getValue("job").jsonPrimitive.int; val j = jobs.getValue(k); seen += "pass $k"
                        val rows = (0 until j.songs).map { Triple(it, if (it in j.taken) "On the list" else "Finding the song's release", j.listed(k, it)) }
                        // (Working while any line is listed or still to be reached.)
                        val working = rows.any { it.third } || (0 until j.songs).any { now() < j.from[it] }
                        if (!working) seen += "end $k"
                        reading(k)
                        progressJson(working, rows = rows)
                    }
                    "batch_lookup" -> {
                        val (k, i) = arg.getValue("line").jsonObject.getValue("song").jsonPrimitive.content.substringAfterLast(' ').split('.').map(String::toInt)
                        seen += "look $k.$i"
                        looking(k, i)
                        if ("$k.$i" in finds) released else failedLook(down = "$k.$i" in downs)
                    }
                    "batch_resolve" -> {
                        val k = arg.getValue("job").jsonPrimitive.int; val i = arg.getValue("index").jsonPrimitive.int; val j = jobs.getValue(k); val at = now()
                        val again = i in j.taken
                        when {
                            again -> seen += "again $k.$i"
                            at >= j.until[i] -> { seen += "refused $k.$i"; j.refused += i }
                            else -> {
                                seen += "taken $k.$i"; j.taken += i
                                if (restarts) for (o in 0 until j.songs) if (o !in j.taken && o !in j.refused && at < j.until[o]) j.until[o] = at + 300_000L
                            }
                        }
                        replying(k, i, again) ?: buildJsonObject {
                            put("kept", "Accepted")
                            if ("refused $k.$i" in seen && !again) put("note", buildJsonObject { put("cut_off", 0); put("missed", false); put("failed", true); put("late", true) })
                            else put("note", JsonNull)
                        }
                    }
                    else -> error("unexpected $step")
                }
            }
        })
    }

    /** P109a fix round (the first test of the round report, now as it claims): a song that keeps failing while the
     *  other is answered at 200 s is still tried at 400 s, and found at 450 s it is taken: the list ends with both.
     *  (On 49da9c41 it was given up at 300 s: not tried at 400 s.) */
    @Test
    fun p109aFixASongThatKeepsFailingIsRecoveredAfterFiveMinutes() = runBlocking {
        val dir = tempDir("p109a-recovered")
        try {
            val s = P109aServer(dir)
            s.ask(1, 2)
            val page = launch(Dispatchers.IO) { s.batch.follow(s.target) }
            waitUntil(msg = "both tried") { s.count("look 1.0") >= 2 && s.count("look 1.1") >= 2 }
            s.on.set(200_000L); s.finds += "1.1"
            waitUntil(msg = "the other taken at 200 s") { "taken 1.1" in s.seen }
            s.passes(1, 1)   // (its reply dealt with)
            s.on.set(400_000L)
            val at = s.count("look 1.0")
            waitUntil(msg = "still tried at 400 s") { s.count("look 1.0") >= at + 3 }
            s.on.set(450_000L); s.passes(1, 1); s.finds += "1.0"
            waitUntil(msg = "found at 450 s and taken") { "taken 1.0" in s.seen }
            waitUntil(msg = "the list ends") { s.ended(1) }
            page.cancelAndJoin()
            assertFalse("nothing refused: ${s.seen.takeLast(12)}", s.seen.any { it.startsWith("refused") })
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P109a fix round, must-fix 1: one run of the app, today's server, then S19k (an update with the app running).
     *  On today's server a song found at 400 s is refused as late, and that list goes back to the first count: its
     *  other failing song is tried no more. Then, on S19k, the reader's short list: ten songs, nine answered at
     *  124 s, the first failing till 360 s. It is still tried and taken (the server waits for it till 424 s).
     *  (On b40aae41 the refusal on the first list put every later list on the first count: the song was given up
     *  at 300 s, and the list ended without it.) */
    @Test
    fun p109aFixAListRefusedOnTodaysServerDoesNotCostTheNextOnS19k() = runBlocking {
        val dir = tempDir("p109a-old-new")
        try {
            val s = P109aServer(dir)
            s.restarts = false; s.staleMs = 3_600_000L   // (still listed after its close: so the late answer is sent)
            val t2 = 1_000_000L
            s.ask(1, 3)
            val page = launch(Dispatchers.IO) { s.batch.follow(s.target) }
            waitUntil(msg = "all tried") { (0..2).all { s.count("look 1.$it") >= 2 } }
            s.on.set(200_000L); s.finds += "1.1"
            waitUntil(msg = "line 1 taken at 200 s") { "taken 1.1" in s.seen }
            s.passes(1, 1)   // (its reply dealt with)
            s.on.set(400_000L); s.passes(1, 1); s.finds += "1.0"
            waitUntil(msg = "line 0 found at 400 s and refused as late") { "refused 1.0" in s.seen }
            s.passes(1, 1)
            val last = s.count("look 1.2")
            s.passes(1)
            assertEquals("that list's other song is tried no more: ${s.seen.takeLast(12)}", last, s.count("look 1.2"))
            s.staleMs = 0L
            waitUntil(msg = "the first list ends") { s.ended(1) }
            // The server is updated; the app runs on.
            s.restarts = true; s.on.set(t2)
            s.ask(2, 10)
            waitUntil(msg = "all ten tried") { (0..9).all { s.count("look 2.$it") >= 1 } }
            s.on.set(t2 + 124_000L); s.finds += (1..9).map { "2.$it" }
            waitUntil(msg = "nine taken at 124 s") { (1..9).all { "taken 2.$it" in s.seen } }
            s.passes(2, 1)   // (their replies dealt with)
            s.on.set(t2 + 360_000L); s.passes(2, 1); s.finds += "2.0"
            waitUntil(msg = "the first found at 360 s and taken: ${s.seen.takeLast(12)}") { "taken 2.0" in s.seen }
            waitUntil(msg = "the list ends with all ten") { s.ended(2) }
            page.cancelAndJoin()
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P109a fix round, must-fix 1, the other way: one run of the app, S19k, then today's server (put back). On
     *  S19k a song found at 400 s is taken. On today's server, the next list's song that keeps failing is tried
     *  till the server stops listing it at its five minutes: nothing is refused, and the list ends without it
     *  ("Look-up failed", as today). */
    @Test
    fun p109aFixAListOnS19kThenTodaysServerEndsAsToday() = runBlocking {
        val dir = tempDir("p109a-new-old")
        try {
            val s = P109aServer(dir)
            val t2 = 1_000_000L
            s.ask(1, 2)
            val page = launch(Dispatchers.IO) { s.batch.follow(s.target) }
            waitUntil(msg = "both tried") { s.count("look 1.0") >= 2 && s.count("look 1.1") >= 2 }
            s.on.set(200_000L); s.finds += "1.1"
            waitUntil(msg = "line 1 taken at 200 s") { "taken 1.1" in s.seen }
            s.passes(1, 1)   // (its reply dealt with)
            s.on.set(400_000L); s.passes(1, 1); s.finds += "1.0"
            waitUntil(msg = "line 0 taken at 400 s") { "taken 1.0" in s.seen }
            waitUntil(msg = "the first list ends") { s.ended(1) }
            // The server is put back; the app runs on.
            s.restarts = false; s.on.set(t2)
            s.ask(2, 2)
            waitUntil(msg = "both tried") { s.count("look 2.0") >= 2 && s.count("look 2.1") >= 2 }
            s.on.set(t2 + 200_000L); s.finds += "2.1"
            waitUntil(msg = "line 1 taken at 200 s") { "taken 2.1" in s.seen }
            s.passes(2, 1)   // (its reply dealt with)
            s.on.set(t2 + 400_000L)
            waitUntil(msg = "the list ends") { s.ended(2) }
            page.cancelAndJoin()
            assertFalse("line 0 not taken: ${s.seen.takeLast(12)}", "taken 2.0" in s.seen)
            assertFalse("nothing refused: ${s.seen.takeLast(12)}", s.seen.any { it.startsWith("refused") })
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P109a fix round: the words a person can now see on today's server. A song failing till just after its five
     *  minutes, while a progress read still lists it (the server closes it, then lists it no more a moment later), is
     *  looked up and sent, refused as late, and kept with the note "late": core's words for it are "Looked up too
     *  late". On 49da9c41 it was not tried after five minutes from first sight, and ended "Look-up failed". */
    @Test
    fun p109aFixOnTodaysServerASongFoundJustAfterItsCloseReadsLookedUpTooLate() = runBlocking {
        val dir = tempDir("p109a-too-late")
        try {
            val s = P109aServer(dir)
            s.restarts = false; s.staleMs = 5_000L
            // (A third song never found keeps the list, and its notes, while the clock stands at 301 s.)
            s.ask(1, 3)
            val page = launch(Dispatchers.IO) { s.batch.follow(s.target) }
            waitUntil(msg = "both tried") { s.count("look 1.0") >= 2 && s.count("look 1.1") >= 2 }
            s.on.set(200_000L); s.finds += "1.1"
            waitUntil(msg = "line 1 taken at 200 s") { "taken 1.1" in s.seen }
            s.passes(1, 1)   // (its reply dealt with)
            s.on.set(301_000L); s.passes(1, 1); s.finds += "1.0"
            waitUntil(msg = "line 0 found at 301 s, sent, refused") { "refused 1.0" in s.seen }
            waitUntil(msg = "kept as late") { runCatching { "\"late\":true" in p98Notes(dir).readText() }.getOrDefault(false) }
            page.cancelAndJoin()
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P109a round 2, must-fix: the phone's extra try of a song past five minutes from first sight must not cost
     *  another song on today's server. The reader's case: three songs; A waits from 0 s, B and C only from 12 s (the
     *  server reached them later), so the server closes A at 300 s and B at 312 s. C is found and taken at 25 s,
     *  which moves this phone's count for A and B to 25 s. A and B keep failing, A's failure first each pass (B's
     *  failure says MusicBrainz is down, as in an outage: the pass tries nothing after it, so B is always the
     *  later failure, and a pass begins with A). A
     *  progress read made at 298 s reaches the phone at 304 s, listing both, and both look-ups now work: A's takes
     *  12 s, B's 2 s. B must be taken before A is tried. (On 37479f41 A was tried first: refused at 316 s, which put
     *  B back on its first count, and B was given up: the album lost. On 49da9c41 A was not tried: B taken at 306 s.) */
    @Test
    fun p109aRound2AnExtraTryNeverHoldsUpASongTriedAsBefore() = runBlocking {
        val dir = tempDir("p109a-round2-order")
        try {
            val s = P109aServer(dir)
            s.restarts = false
            s.startsAfter = mapOf(1 to 12_000L, 2 to 12_000L)   // A = 0, B = 1, C = 2
            s.downs += "1.1"
            s.ask(1, 3)
            val page = launch(Dispatchers.IO) { s.batch.follow(s.target) }
            waitUntil(msg = "A tried") { s.count("look 1.0") >= 2 }
            s.on.set(12_000L)
            waitUntil(msg = "B and C tried from 12 s") { s.count("look 1.1") >= 2 && s.count("look 1.2") >= 1 }
            s.on.set(25_000L); s.finds += "1.2"
            waitUntil(msg = "C taken at 25 s") { "taken 1.2" in s.seen }
            s.passes(1, 2)   // (its reply dealt with; A and B failed again)
            waitUntil(msg = "a pass that begins with A") { s.seen.takeLast(3).let { it.size == 3 && it[0] == "pass 1" && it[1] == "look 1.0" } }
            // The read made at 298 s reaches the phone at 304 s; from then on both look-ups work, A's slowly.
            val read = AtomicBoolean(); val mark = AtomicInteger()
            s.looking = { _, i -> if ("1.$i" in s.finds) s.on.addAndGet(if (i == 0) 12_000L else 2_000L) }
            s.reading = { _ -> if (s.on.get() >= 298_000L && read.compareAndSet(false, true)) { mark.set(s.seen.size); s.on.set(304_000L); s.finds += listOf("1.0", "1.1") } }
            s.on.set(298_000L)
            waitUntil(msg = "the late read") { read.get() }
            waitUntil(msg = "B taken: ${s.seen.takeLast(12)}") { "taken 1.1" in s.seen }
            val after = s.seen.drop(mark.get())   // (from that read on)
            assertTrue("B taken before A is tried: $after", after.indexOf("taken 1.1") >= 0 && after.indexOf("taken 1.1") < after.indexOf("look 1.0").let { if (it < 0) Int.MAX_VALUE else it })
            page.cancelAndJoin()
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P109a fix round, must-fix 2: a reply late. The other song's answer reaches S19k at 200 s and is taken (the
     *  failing song's wait restarts there), but its reply comes at 350 s. The failing song is still tried, and
     *  found at 400 s it is taken. (On b40aae41 the count moved only on the reply, at 350 s, when the song's own
     *  five minutes had passed: it was given up.) */
    @Test
    fun p109aFixALateReplyStillRestartsTheWait() = runBlocking {
        val dir = tempDir("p109a-late-reply")
        try {
            val s = P109aServer(dir)
            s.replying = { _, i, _ -> if (i == 1) s.on.set(350_000L); null }
            s.ask(1, 2)
            val page = launch(Dispatchers.IO) { s.batch.follow(s.target) }
            waitUntil(msg = "both tried") { s.count("look 1.0") >= 2 && s.count("look 1.1") >= 2 }
            s.on.set(200_000L); s.finds += "1.1"
            waitUntil(msg = "line 1 taken") { "taken 1.1" in s.seen }
            waitUntil(msg = "line 0 still tried after the reply at 350 s") { s.seen.drop(s.seen.indexOf("taken 1.1")).count { it == "look 1.0" } >= 3 }
            s.on.set(400_000L); s.passes(1, 1); s.finds += "1.0"
            waitUntil(msg = "line 0 found at 400 s and taken: ${s.seen.takeLast(12)}") { "taken 1.0" in s.seen }
            waitUntil(msg = "the list ends") { s.ended(1) }
            page.cancelAndJoin()
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P109a fix round, must-fix 2: a reply lost, then the answer sent again. The other song's answer is taken at
     *  200 s and its reply lost; the phone is back at 350 s, a progress read still lists that song, and its answer
     *  goes again, taken again with nothing restarted. The failing song is still tried; found at 400 s, it is
     *  taken. Found never, it is tried no later than five minutes from the first send (about 500 s), not five
     *  minutes from the second (650 s). (On b40aae41 nothing moved on the lost reply, and the second came after the
     *  song's own five minutes: it was given up at 300 s.) */
    @Test
    fun p109aFixALostReplyThenTheAnswerAgainCountsFromTheFirstSend() = runBlocking {
        for (recovers in listOf(true, false)) {
            val dir = tempDir("p109a-lost-reply-$recovers")
            try {
                val s = P109aServer(dir)
                if (!recovers) s.staleMs = 3_600_000L
                s.replying = { _, i, again ->
                    if (i == 1 && !again) { s.relisted += "1.1"; s.on.set(350_000L); errJson("The Nexus server didn't answer.", unconfirmed = true) }
                    else { if (i == 1) s.relisted -= "1.1"; null }
                }
                s.ask(1, 2)
                val page = launch(Dispatchers.IO) { s.batch.follow(s.target) }
                waitUntil(msg = "both tried") { s.count("look 1.0") >= 2 && s.count("look 1.1") >= 2 }
                s.on.set(200_000L); s.finds += "1.1"
                waitUntil(msg = "line 1 taken, its reply lost, then sent again: ${s.seen.takeLast(12)}") { "again 1.1" in s.seen }
                waitUntil(msg = "line 0 still tried after it") { s.seen.drop(s.seen.indexOf("again 1.1")).count { it == "look 1.0" } >= 3 }
                if (recovers) {
                    s.on.set(400_000L); s.passes(1, 1); s.finds += "1.0"
                    waitUntil(msg = "line 0 found at 400 s and taken: ${s.seen.takeLast(12)}") { "taken 1.0" in s.seen }
                    waitUntil(msg = "the list ends") { s.ended(1) }
                } else {
                    s.on.set(520_000L)
                    s.passes(1, 1)
                    val last = s.count("look 1.0")
                    s.passes(1)
                    assertEquals("not tried at 520 s, past five minutes from the first send: ${s.seen.takeLast(12)}", last, s.count("look 1.0"))
                }
                page.cancelAndJoin()
                assertEquals("taken once, sent again once", 1, s.count("again 1.1"))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    /** P100 fix round: a list begun in the middle of a pass, answered with the number of the list being read,
     *  takes back when its lines were asked for. The pass goes on, and a song that failed is still tried. */
    @Test
    fun p100AListBegunInTheMiddleOfAPassDoesNotEndIt() = runBlocking {
        val dir = tempDir("p100-begun")
        try {
            lateinit var server: P98bServer
            server = P98bServer(dir, 2, lookup = { line, n ->
                if (line == 0 && n == 2) server.batch.submit(FakeTarget(scope(session = 10)), "Wren Hollow | | Field Song 0\nWren Hollow | | Field Song 1", false)
                failedLook(down = false)
            })
            val said = CopyOnWriteArrayList<String>()
            val listen = launch(Dispatchers.Unconfined) { server.batch.state.collect { said += it.notice } }
            val page = launch(Dispatchers.IO) { server.batch.follow(FakeTarget(scope(session = 10))) }
            waitUntil(msg = "begun, and tried again after it") { server.seen.indexOf("begin").let { at -> at >= 0 && server.seen.drop(at).count { it == "look 1" } >= 2 } }
            page.cancelAndJoin(); listen.cancelAndJoin()
            assertEquals("the same pass goes on to the other song: ${server.seen}", "look 1", server.seen[server.seen.indexOf("begin") + 1])
            assertFalse("no error is said: ${said.distinct()}", "Couldn't read the request batch." in said)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P98b: never "too late" when the phone may have been away. Counted as nothing: a line first
     *  seen already asked for (the app was restarted), a visit after the page was left, and one
     *  with a break longer than core's in it (the app frozen, the phone asleep). */
    @Test
    fun p98bABreakInTheWatchCountsNothingBeforeIt() {
        assertEquals("restarted", listOf(0L), p98bWatched(saved = true) { given -> given.looking.receive(); given.pass(110); given.found.send(Unit) })
        assertEquals("frozen during the look-up", listOf(0L), p98bWatched { given -> given.looking.receive(); given.pass(121); given.found.send(Unit) })
        assertEquals("the clock set back", listOf(0L), p98bWatched { given -> given.looking.receive(); given.pass(-5); given.found.send(Unit) })
        assertEquals("the page left and come back to", listOf(0L), p98bWatched { given ->
            given.looking.receive()
            given.target.isActive = false; given.found.send(Unit)
            delay(100)
            given.target.isActive = true
            val again = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { given.batch.follow(given.target) }
            given.looking.receive(); given.pass(60); given.found.send(Unit)
            waitUntil(msg = "sent on the second visit") { given.sent.isNotEmpty() }
            again.cancelAndJoin()
        })
    }

    @Test
    fun p102bTenSessionsRetireOnlyEmptyOldResultFolders() = runBlocking {
        val dir = tempDir("p102b-folders")
        try {
            fun folder(n: Long) = File(dir, "nexus-requests-results-1-$n")
            val unrelated = File(dir, "nexus-requests-results-1-other").apply { mkdir() }
            val regular = folder(11).apply { writeText("keep") }
            val damaged = File(folder(12).apply { mkdir() }, "damaged").apply { writeText("keep") }
            for (session in 1L..10L) {
                val current = folder(session)
                if (session == 5L) {
                    // The directory was made but staging the first result failed before install.
                    val failure = runCatching {
                        org.medianexus.music.store.writeAtomically(File(current, "5.json"), durable = true) {
                            throw java.io.IOException("simulated interrupted write")
                        }
                    }
                    assertTrue(failure.exceptionOrNull() is java.io.IOException)
                    assertTrue(current.isDirectory && current.listFiles()!!.isEmpty())
                    continue
                }
                val target = FakeTarget(scope(session = session))
                val batch = ServerBatch(dir, activeWaitMs = 15, call = { _, step, _ ->
                    when (step) {
                        "batch_begin" -> buildJsonObject { put("job", session) }
                        "batch_queue" -> queueJson(emptyMap())
                        "batch_progress" -> progressJson(false)
                        else -> error("unexpected $step")
                    }
                })
                assertNull(batch.submit(target, "Finch | | Song $session", false))
                val page = launch(Dispatchers.IO) { batch.follow(target) }
                try {
                    waitUntil(msg = "session's own result") { batch.state.value.job == JsonPrimitive(session) }
                    assertTrue(batch.state.value.ended.isEmpty())
                    if (session != 1L && session != 10L) batch.seen(batch.state.value)
                } finally { page.cancelAndJoin() }
            }
            for (n in listOf(1L, 10L)) assertTrue(File(folder(n), "$n.json").readText().contains("Song $n"))
            assertEquals("keep", regular.readText())
            assertEquals("keep", damaged.readText())
            assertEquals(setOf(folder(1), folder(10), folder(12), unrelated), dir.listFiles()!!.filter(File::isDirectory).toSet())
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun p102NewSubmissionKeepsOnlyUnseenResults() = runBlocking {
        val dir = tempDir("p102-submit")
        try {
            val target = FakeTarget(scope())
            val jobs = AtomicLong()
            val batch = ServerBatch(dir, activeWaitMs = 15, finishPauseMs = 20, call = { _, step, _ ->
                when (step) {
                    "batch_begin" -> buildJsonObject { put("job", jobs.incrementAndGet()) }
                    "batch_queue" -> queueJson(emptyMap())
                    "batch_progress" -> progressJson(false)
                    else -> error("unexpected $step")
                }
            })
            for (title in listOf("Sun", "Moon")) assertNull(batch.submit(target, "Finch | | $title", false))
            val page = launch(Dispatchers.IO) { batch.follow(target) }
            try {
                waitUntil(msg = "both finished") { batch.state.value.ended.size == 1 && !batch.state.value.pending }
                val both = batch.state.value
                val unseen = both.ended.single()
                batch.seen(both)
                assertNull(batch.submit(target, "Finch | | Stars", false))
                waitUntil(msg = "new batch shown") { batch.state.value.job == JsonPrimitive(3L) }
                assertEquals(listOf(unseen), batch.state.value.ended)
            } finally { page.cancelAndJoin() }
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun p102UnseenResultsSurviveRestartAndNeverCompleteWorkAgain() = runBlocking {
        val dir = tempDir("p102-unseen")
        try {
            val target = FakeTarget(scope(session = 10))
            val jobs = AtomicLong()
            val first = ServerBatch(dir, activeWaitMs = 15, finishPauseMs = 20, call = { _, step, _ ->
                when (step) {
                    "batch_begin" -> buildJsonObject { put("job", jobs.incrementAndGet()) }
                    "batch_queue" -> queueJson(emptyMap())
                    "batch_progress" -> progressJson(false)
                    else -> error("unexpected $step")
                }
            })
            for (title in listOf("Sun", "Moon")) assertNull(first.submit(target, "Finch | | $title", false))
            val page = launch(Dispatchers.IO) { first.follow(target) }
            waitUntil(msg = "both ended") { first.state.value.ended.size == 1 && !first.state.value.pending }
            page.cancelAndJoin()
            val both = first.state.value
            suspend fun restart(session: Int): ServerBatch {
                val batch = ServerBatch(dir, call = { _, _, _ -> error("no work to replay") })
                val page = launch(Dispatchers.IO) { batch.follow(FakeTarget(scope(session = session.toLong()))) }
                try {
                    if (session == 10) waitUntil(msg = "unread result restored") { batch.state.value.job != null }
                    else delay(100)
                } finally { page.cancelAndJoin() }
                return batch
            }
            assertNull(restart(11).state.value.job)
            val leftover = p98File(dir) // Job 1 remains on disk after a kill between writes.
            val again = restart(10)
            assertFalse("retire without calling the server", leftover.exists())
            assertEquals(both, again.state.value)
            again.seen(both.copy(notice = "Another message"))
            assertEquals(both, restart(10).state.value)
            again.seen(both)
            val last = restart(10)
            assertEquals("Sun", last.state.value.rows.single().title)
            assertTrue(last.state.value.ended.isEmpty())
            last.seen(last.state.value)
            assertFalse(File(dir, "nexus-requests-results-1-10").exists())
        } finally { dir.deleteRecursively() }
    }

    /** P98b: a finished list's lines and hint stay on the page while the next list is worked through
     *  (once each, apart from the list in the block, as another batch's), and after that one has
     *  finished too; the next batch asked for clears them. */
    @Test
    fun p98bAFinishedListStaysWhileTheNextIsWorkedThrough() = runBlocking {
        val dir = tempDir("p98b-ended")
        try {
            val done = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
            val missed = "The request batch has finished.\nRequest the batch again to finish the songs that were missed."
            val jobs = AtomicLong()
            val batch = ServerBatch(dir, activeWaitMs = 15, finishPauseMs = 30, errorWaitMs = 20, maxErrorWaitMs = 60, call = { _, step, fields ->
                val arg = buildJsonObject(fields)
                when (step) {
                    "batch_begin" -> buildJsonObject { put("job", jobs.incrementAndGet()) }
                    "batch_queue" -> queueJson((1..jobs.get()).filter { it !in done }.associateWith { if (it == (1..9L).first { n -> n !in done }) "working" else "queued" })
                    "batch_progress" -> arg.getValue("job").jsonPrimitive.long.let { job ->
                        if (job in done) progressJson(false, missed, listOf(Triple(0, "Missed while this phone was away", false))) else progressJson(true)
                    }
                    else -> error("unexpected $step")
                }
            })
            val target = FakeTarget(scope(session = 10))
            assertNull(batch.submit(target, "Wren Hollow | | Song One", false))
            assertNull(batch.submit(target, "Wren Hollow | | Song Two", false))
            fun shown() = batch.state.value.let { v -> (listOf(v) + v.ended).map { e -> "${e.working} ${e.rows.singleOrNull()?.title} ${e.notice.lineSequence().first()}" } }
            val page = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "the first is worked through") { shown() == listOf("true Song One Your Nexus server is working through this batch.") }
            done += 1L
            waitUntil(msg = "the second in the block, the first's result under it") {
                shown() == listOf("true Song Two Your Nexus server is working through this batch.", "false Song One Another batch has finished.") }
            assertEquals("with its hint", listOf("Request the batch again to finish the songs that were missed."), batch.state.value.ended.single().notice.lines().drop(1))
            assertEquals("Wren Hollow · Missed while this phone was away", batch.state.value.ended.single().rows.single().detail)
            done += 2L
            val both = listOf("false Song Two The request batch has finished.", "false Song One Another batch has finished.")
            waitUntil(msg = "both finished, each once") { shown() == both }
            delay(120)
            assertEquals("and they stay", both, shown())
            page.cancelAndJoin()
            assertEquals("off the page too", both, shown())
            batch.seen(batch.state.value)
            batch.state.value.ended.forEach { batch.seen(it) }
            assertNull(batch.submit(target, "Wren Hollow | | Song Three", false))
            val again = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "a new batch clears the old results") { shown() == listOf("true Song Three Your Nexus server is working through this batch.") }
            again.cancelAndJoin()
        } finally {
            dir.deleteRecursively()
        }
    }

    /** P99: a list that failed as a whole, its result kept under the next one: not also a row under
     *  "Didn't go through", and a row there again once the kept result is gone. */
    @Test
    fun p99AListThatFailedAsAWholeIsInOnePlace() = runBlocking {
        val dir = tempDir("p99-failed")
        try {
            val failed = AtomicBoolean(); val jobs = AtomicLong(); val why = "The Nexus server couldn't deal with the request."
            val batch = ServerBatch(dir, activeWaitMs = 15, finishPauseMs = 30, errorWaitMs = 20, maxErrorWaitMs = 60, call = { _, step, fields ->
                val arg = buildJsonObject(fields)
                when (step) {
                    "batch_begin" -> buildJsonObject { put("job", jobs.incrementAndGet()) }
                    "batch_queue" -> queueJson((1..jobs.get()).filter { it != 1L || !failed.get() }.associateWith { "working" })
                    "batch_progress" -> if (failed.get() && arg.getValue("job") == JsonPrimitive(1L)) progressJson(false, why) else progressJson(true)
                    else -> error("unexpected $step")
                }
            })
            val target = FakeTarget(scope(session = 10))
            assertNull(batch.submit(target, "Wren Hollow | | Song One", false))
            assertNull(batch.submit(target, "Wren Hollow | | Song Two", false))
            val items = Json.parseToJsonElement("""[{"job":1,"kind":"batch","release":null,"artist_id":null,"title":"","artist":"","cover":"","state":{"state":"failed","reason":"not_dealt_with"}}]""")
            val queue = QueueView(failed = listOf(QueueRow(1, "List of albums", why)), items = items)
            val page = launch(Dispatchers.IO) { batch.follow(target) }
            waitUntil(msg = "the first is begun and worked through") { batch.state.value.job == JsonPrimitive(1L) && jobs.get() == 2L }
            failed.set(true)
            waitUntil(msg = "the second in the block, the first under it with why") {
                batch.state.value.let { it.job == JsonPrimitive(2L) && it.ended.singleOrNull()?.let { e -> e.job == JsonPrimitive(1L) && e.notice == why } == true } }
            assertEquals("in the block only", emptyList<QueueRow>(), queue.beside(batch.state.value).failed)
            batch.seen(batch.state.value)
            batch.state.value.ended.forEach { batch.seen(it) }
            assertNull(batch.submit(target, "Wren Hollow | | Song Three", false))
            waitUntil(msg = "the next batch clears the kept result") { batch.state.value.let { it.job != null && it.ended.isEmpty() } }
            page.cancelAndJoin()
            assertEquals("a row again", listOf(1L), queue.beside(batch.state.value).failed.map { it.job })
        } finally {
            dir.deleteRecursively()
        }
    }
}
