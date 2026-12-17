package org.medianexus.music.requests

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreHttp
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.FeatureEndpoint
import org.medianexus.music.store.writeAtomically

internal data class BatchPlan(val check: List<JsonPrimitive>, val parked: List<JsonPrimitive>, val working: List<JsonPrimitive>, val queued: List<JsonPrimitive>)

internal fun planBatchPass(jobs: List<JsonPrimitive>, states: Map<String, String>): BatchPlan {
    val (check, parked, working, queued) = List(4) { mutableListOf<JsonPrimitive>() }
    for (job in jobs) when (states[job.content]) { "parked" -> parked += job; "working" -> working += job; "queued" -> queued += job; else -> check += job }
    return BatchPlan(check, parked, working, queued)
}

internal fun mergePassNotice(viewRank: Int, best: ServerBatch.View?, previous: ServerBatch.View?, scope: AppScope, errNotice: String?, pending: Boolean): ServerBatch.View? {
    if (errNotice == null) return best?.copy(pending = pending)
    if (viewRank == 1 && best != null) return best.copy(notice = "${best.notice}\n$errNotice", working = false, pending = pending)
    val kept = best ?: previous?.takeIf { it.scope?.sameSession(scope) == true }
    return ServerBatch.View(scope, errNotice, kept?.rows.orEmpty(), working = false, job = kept?.job, pending = pending, finished = kept?.finished == true)
}

internal fun signedOutNotice(oldJobs: Int, oldUnsent: Int): String? = listOfNotNull(
    "You signed out during a batch. The server carries on adding the albums it found, but this phone can no longer look up the others. Request the batch again to finish it.".takeIf { oldJobs == 1 },
    "You signed out during some batches. The server carries on adding the albums it found, but this phone can no longer look up the others. Request those batches again to finish them.".takeIf { oldJobs > 1 },
    "The previous sign-in ended before this phone could confirm the batch number.".takeIf { oldUnsent > 0 },
).joinToString(" ").ifEmpty { null }

internal fun hasSavedBatch(dir: File, scope: AppScope): Boolean {
    val restore = (scope.wire["restore"] as? JsonPrimitive)?.content ?: return false
    return File(dir, "nexus-requests-batches-$restore.json").exists() || File(dir, "nexus-requests-batch-$restore.json").exists()
}

// Off the page, leave jobs in the server's hands until the existing queue
// reader sees a request for our help or a result to put away.
private val serverStates = setOf("batch_working", "batch_queued")
private fun QueueView.batchState(job: JsonPrimitive): String? =
    (items as? JsonArray).orEmpty().firstNotNullOfOrNull { item ->
        val row = item as? JsonObject ?: return@firstNotNullOfOrNull null
        if (row["job"] != job) return@firstNotNullOfOrNull null
        ((row["state"] as? JsonObject)?.get("state") as? JsonPrimitive)?.content
    }

/** The phone keeps the original lines and job number. The server owns progress and changes. */
internal class ServerBatch(
    private val dir: File,
    private val activeWaitMs: Long = 3_000L, private val finishPauseMs: Long = 4_000L,
    private val errorWaitMs: Long = 10_000L, private val maxErrorWaitMs: Long = 60_000L,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Goes on while the app is frozen or the phone asleep, as [clock] does not. */
    private val wall: () -> Long = System::currentTimeMillis,
    private val call: suspend (QueueTarget, String, JsonObjectBuilder.() -> Unit) -> JsonObject = { t, s, f -> Core.nexusRequest((t as EndpointQueueTarget).endpoint, s, f) },
) {
    data class View(
        val scope: AppScope? = null,
        val notice: String = "",
        val rows: List<Row> = emptyList(),
        val working: Boolean = false,
        /** The list these lines are of (working, finished, or kept beside an error). */
        val job: JsonPrimitive? = null,
        val pending: Boolean = false,
        /** Lists that ended before this one, newest first, each with its lines and what it ended with. */
        val ended: List<View> = emptyList(),
        /** A terminal reply or a restored result. A paused live batch also has working=false. */
        val finished: Boolean = false,
    )

    @Serializable private data class Stored(val job: JsonPrimitive, val notice: String, val rows: List<Row>)
    @Serializable data class Row(val title: String, val detail: String)

    @Serializable
    private data class SongLine(val artist: String, val album: String, val song: String)

    @Serializable
    private data class Saved(
        val request: Long,
        val session: JsonPrimitive,
        val singles: Boolean,
        val lines: List<SongLine>,
        val job: JsonPrimitive? = null,
        val resolutions: Map<Int, JsonElement> = emptyMap(),
        val legacy: Boolean = false,
        /** Core's note per line beside its resolution (C83: a cut-off look-up counted). Saved in a
         *  file of its own ([notesFile]): 0.9.15 and 0.9.14 read this list strictly, so a field of
         *  this here would make the whole list unreadable to them. */
        @Transient val notes: Map<Int, JsonElement> = emptyMap(),
    )

    @Serializable
    private data class Snapshot(val working: Boolean, val notice: String, val rows: List<Progress>)

    @Serializable
    private data class Progress(val index: Int, val detail: String, @SerialName("needs_resolution") val needsResolution: Boolean)

    private data class QueuedSubmit(val scope: AppScope, val singles: Boolean, val lines: List<SongLine>)

    private val shown = MutableStateFlow(View())
    val state: StateFlow<View> = shown
    /** P98b: what each list ended with, newest first, till another batch is asked for: the next list takes
     *  the block a few seconds after, and a person had not always read it. */
    @Volatile private var results = emptyList<View>()
    private var loaded: AppScope? = null
    private val read = mutableSetOf<File>()
    private fun folder(scope: AppScope) = File(dir, "nexus-requests-results-${scope.wire["restore"]}-${scope.wire["session"]}")
    private fun View.file() = File(folder(checkNotNull(scope)), "$job.json")
    private fun View.beside() = copy(notice = notice.replace(RequestsWords["batch_finished"], RequestsWords["another_finished"]))
    private fun put(view: View) {
        shown.value = view.copy(ended = results.filter { it.job != view.job && it.scope?.sameSession(view.scope ?: return@filter false) == true }.map { it.beside() })
    }

    /** Only the notice actually visible, never an outage occupying its place. */
    suspend fun seen(view: View, keepHere: (View) -> Unit = {}) {
        val result = results.find { it.job == view.job && it.scope == view.scope } ?: return
        val beside = result.beside()
        if (view.notice != result.notice && view.notice != beside.notice) return
        // A new submission can retire this result as soon as read contains it.
        // Give the current page its copy before then, even if it leaves during the delete.
        keepHere(beside)
        withContext(Dispatchers.IO) {
            val file = result.file()
            if (synchronized(inbox) { read.add(file) }) synchronized(fileLock) {
                if (file.delete()) file.parentFile?.delete() // only if empty, between result writes
            }
        }
    }
    private val turn = Mutex()
    private val inbox = ArrayDeque<QueuedSubmit>()
    private val inboxSeq = MutableStateFlow(0L)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val fileLock = Any()
    /** The order this run's look-ups failed in, by list and line (see [Pass.attend]). */
    private val failedAt = HashMap<Pair<String, Int>, Int>(); private var failures = 0
    /** C83b: when this foreground watch last knew a line not yet asked for (its batch begun, or it read
     *  as waiting), by list and line. From then on the phone was here for the server's whole wait, so a
     *  late answer was slow, not away. A new watch starts over, and so does a break in the looks longer
     *  than core's; a line first seen already asked for counts as none: it reads "missed", as before. */
    private val unasked = HashMap<Pair<String, Int>, Long>(); private var lookedAt = 0L
    /** When this run of the app first saw a line asked for, by [clock], the page open since or not (P100). */
    private val firstAsked = HashMap<Pair<String, Int>, Long>()
    /** Where this phone counts a line's wait from: [firstAsked], moved to the first send of each answer on the
     *  same list while the line was still within its wait then (P109a, [restartWaits]). */
    private val asked = HashMap<Pair<String, Int>, Long>()
    /** P109a: by list, whether the server restarts its waits ([restartWaits]): none yet, `true` since it took
     *  an answer later than five minutes after this phone first saw the line, `false` since it refused one as
     *  late that this phone counted as in time. Each list on its own: what an earlier list was refused says
     *  nothing of this one (the server may have been updated since). Nothing on the wire says it; for this
     *  run of the app only. */
    private val restarts = HashMap<String, Boolean>()
    /** P109a: an answer sent and not yet confirmed, by list and line: when it was first sent, and what its
     *  send moved ([restartWaits]): the other lines' counts as they were before. Kept while it may have been
     *  taken (its reply lost, or the page left during it); a resend moves nothing again. */
    private class Sent(val at: Long, val moved: Map<Pair<String, Int>, Long>)
    private val sent = HashMap<Pair<String, Int>, Sent>()
    /** P109a: a server with S19k restarts the wait of a list's lines still waiting for the app when it takes
     *  an answer on that list, each line only while it is still within its own wait. This phone's count
     *  follows from the answer's first send ([at]): the server takes it no sooner. Until the answer is known
     *  to be taken, that is only possible, so what is moved is kept ([Sent]) to be put back if it was not.
     *  A server without the rule refuses as late an answer this count still had in time: from then on that
     *  list counts from first sight again, as before (P100) ([noRestarts]). Gives back what was moved. */
    private fun restartWaits(job: String, answered: Int, at: Long): Map<Pair<String, Int>, Long> {
        if (restarts[job] == false) return emptyMap()
        val moved = HashMap<Pair<String, Int>, Long>()
        for (entry in asked.entries) if (entry.key.first == job && entry.key.second != answered && at > entry.value && at - entry.value < waitMs) {
            moved[entry.key] = entry.value; entry.setValue(at)
        }
        return moved
    }
    /** The answer sent from [Sent.at] was not taken: what its send moved goes back, where nothing moved it since. */
    private fun putBack(line: Pair<String, Int>) {
        val was = sent.remove(line) ?: return
        for ((other, before) in was.moved) if (asked[other] == was.at) asked[other] = before
    }
    private fun noRestarts(job: String) {
        restarts[job] = false
        for (entry in asked.entries) if (entry.key.first == job) firstAsked[entry.key]?.let { entry.setValue(it) }
        sent.keys.removeAll { it.first == job }
    }
    private val waitMs by lazy { RequestsWords["batch_wait"].toLong() * 1_000L }
    private val breakMs by lazy { RequestsWords["batch_watch_gap"].toLong() * 1_000L }
    private fun look(): Long = wall().also { if (it - lookedAt !in 0..breakMs) unasked.clear(); lookedAt = it }

    fun submit(target: QueueTarget, songs: String, singles: Boolean): String? {
        val lines = try { readLines(songs) } catch (e: BatchFailure) { return e.words }
        synchronized(inbox) { results = results.filterNot { it.file() in read }; read.clear() }
        val saved = saveSubmitted(target.scope, singles, lines)
        synchronized(inbox) {
            if (!saved) inbox.addLast(QueuedSubmit(target.scope, singles, lines))
            inboxSeq.value++
        }
        wake.trySend(Unit)
        return null
    }

    suspend fun follow(target: QueueTarget, onQueueChanged: () -> Unit = {}, onError: (String) -> Unit = {}, onSwitchedOff: () -> Unit = {}) =
        loop(target, false, onQueueChanged, onError, onSwitchedOff)

    suspend fun show(endpoint: FeatureEndpoint, songs: String?, singles: Boolean, waitForServer: (() -> Unit)? = null): String? {
        val target = EndpointQueueTarget(endpoint); if (songs != null) submit(target, songs, singles)?.let { return it }
        var err: String? = null; loop(target, true, {}, { if (err == null) err = it }, {}); return err
    }

    /** One worker per foreground connection. Page, queue and submission changes
     *  wake an idle worker but must never cancel a lookup or a send in progress. */
    suspend fun followInFront(
        person: String, targets: Flow<QueueTarget?>, front: StateFlow<Boolean>,
        page: StateFlow<Boolean>, queue: StateFlow<QueueView>,
        onQueueChanged: () -> Unit = {}, onError: (AppScope, String) -> Unit = { _, _ -> },
        onSwitchedOff: () -> Unit = {},
    ) {
        combine(targets, front) { target, visible ->
            target?.takeIf { visible && it.scope.person == person }
        }.distinctUntilChanged().collectLatest { target ->
            if (target == null) return@collectLatest
            try {
                combine(page, queue, inboxSeq) { _, _, _ -> Unit }.collect {
                    followUntilIdle(target, { if (page.value) null else queue.value }, onQueueChanged,
                        { if (target.active()) onError(target.scope, it) }, onSwitchedOff)
                }
            } finally { pause(target.scope) } // The connection can end after the loop has yielded.
        }
    }

    private fun pause(scope: AppScope) {
        if (shown.value.scope?.sameSession(scope) == true) shown.value = shown.value.copy(working = false)
    }

    suspend fun followUntilIdle(
        target: QueueTarget, offPageQueue: () -> QueueView?, onQueueChanged: () -> Unit = {},
        onError: (String) -> Unit = {}, onSwitchedOff: () -> Unit = {},
    ) = loop(target, true, onQueueChanged, onError, onSwitchedOff, offPageQueue)

    private suspend fun loop(
        target: QueueTarget, stopWhenIdle: Boolean, onQueueChanged: () -> Unit, onError: (String) -> Unit,
        onSwitchedOff: () -> Unit, offPageQueue: () -> QueueView? = { null },
    ) = withContext(Dispatchers.IO) {
        val scope = target.scope
        val restore = (scope.wire["restore"] as? JsonPrimitive)?.content ?: return@withContext
        val session = scope.wire["session"] as? JsonPrimitive ?: return@withContext
        val batchesFile = File(dir, "nexus-requests-batches-$restore.json"); val legacyFile = File(dir, "nexus-requests-batch-$restore.json")
        turn.withLock {
            var backoff = errorWaitMs; var inErr = false; var holdFinishedUntil = 0L
            var waitingForRoom = false
            var yielded = false
            unasked.clear()
            try {
                while (target.active()) {
                    val pass = Pass(target, scope, session, batchesFile, legacyFile, onQueueChanged, onError, onSwitchedOff, holdFinishedUntil)
                    var readFailed = false; var hardError: String? = null; var listHasItems = false
                    var refusedLocally = false
                    try {
                        val list = readList(batchesFile, legacyFile)
                        val queue = offPageQueue()
                        // A missing job may have finished. Let the usual pass collect its result.
                        // With nothing local, wait for a submit, a page visit or a queue change.
                        if (queue != null && synchronized(inbox) { inbox.isEmpty() } && list.none { entry ->
                                entry.session == session && (entry.job == null || queue.scope != scope || queue.batchState(entry.job) !in serverStates)
                            }) {
                            val view = shown.value
                            if (queue.scope == scope && view.scope == scope && view.working && view.job != null &&
                                queue.batchState(view.job) == "batch_queued") {
                                put(View(scope, pending = true)) // Show the ordinary queue row instead.
                            }
                            // Keep live songs open only across this handoff to the queue reader.
                            yielded = true
                            break
                        }
                        listHasItems = pass.run(list)
                    }
                    catch (e: CancellationException) { throw e }
                    catch (_: CoreHttp.Busy) { refusedLocally = !pass.madeProgress; listHasItems = true }
                    catch (e: ReadFailure) { readFailed = true; hardError = e.words }
                    catch (e: BatchFailure) { if (e.switchedOff) onSwitchedOff(); hardError = e.words }
                    catch (_: IOException) { hardError = "Couldn't keep the batch on this phone." }
                    catch (_: Exception) { hardError = "Couldn't read the request batch." }

                    val hasMore = listHasItems || synchronized(inbox) { inbox.isNotEmpty() } || (hardError != null && (batchesFile.exists() || legacyFile.exists()))
                    val errNotice = hardError ?: if (pass.unreachable || (pass.beginUnreachable && pass.viewRank < 3)) RequestsWords["unavailable"] else null
                    val isErr = errNotice != null
                    if (target.active() && !pass.stopped && !pass.holdingFinished) {
                        val merged = mergePassNotice(pass.viewRank, pass.bestView, shown.value, scope, errNotice, pending = hasMore)
                        when {
                            merged != null -> put(merged)
                            inErr && !isErr && pass.viewRank == 0 -> put(View(scope = scope, pending = hasMore))
                            shown.value.scope?.sameSession(scope) == true && shown.value.pending != hasMore -> shown.value = shown.value.copy(pending = hasMore)
                            shown.value.scope == null && hasMore -> shown.value = View(scope = scope, pending = true)
                        }
                    }
                    if (target.active() && !pass.stopped) for (words in pass.errors) onError(words)
                    if (!target.active()) break
                    if (pass.showedTerminal && hasMore && !isErr) holdFinishedUntil = clock() + finishPauseMs
                    // One local refusal gets the ordinary retry. Repeating the whole pass can
                    // cost earlier reads, so back off on consecutive refusals without claiming an outage.
                    val slowRetry = isErr || (refusedLocally && waitingForRoom)
                    waitingForRoom = refusedLocally
                    if (!hasMore) {
                        backoff = errorWaitMs; inErr = false; holdFinishedUntil = 0L; if (stopWhenIdle) break else wake.receive()
                    } else {
                        val waitMs = if (slowRetry) { inErr = isErr; backoff.also { backoff = (backoff * 2).coerceAtMost(maxErrorWaitMs) } }
                        else { backoff = errorWaitMs; inErr = false; (holdFinishedUntil - clock()).takeIf { it > 0 } ?: activeWaitMs }
                        val deadline = clock() + waitMs; val seqBefore = inboxSeq.value
                        while (target.active()) {
                            val rem = deadline - clock(); if (rem <= 0L) break
                            if (readFailed) { delay(rem); break }
                            if (withTimeoutOrNull(rem) { wake.receive() } != null && inboxSeq.value != seqBefore) break
                        }
                    }
                }
            } finally {
                if (!yielded) pause(scope)
            }
        }
    }

    private inner class Pass(
        val target: QueueTarget, val scope: AppScope, val session: JsonPrimitive, val batchesFile: File, val legacyFile: File,
        val onQueueChanged: () -> Unit, val onError: (String) -> Unit, val onSwitchedOff: () -> Unit, val holdFinishedUntil: Long,
    ) {
        var unreachable = false; var beginUnreachable = false; var stopped = false
        var madeProgress = false
        var showedTerminal = false; var holdingFinished = false; var viewRank = 0; var bestView: View? = null
        val seen = HashSet<Long>(); val errors = mutableListOf<String>()
        fun mergeDiskLocked(list: MutableList<Saved>) { for (e in readListLocked(batchesFile, legacyFile)) if (seen.add(e.request)) list += e }

        fun propose(rank: Int, view: View) { if (rank > viewRank || (rank == 1 && viewRank <= 1)) { viewRank = rank; bestView = view } }
        /** The app can be killed between the two files. A note goes before what it explains; where a list or a line's
         *  state is cleared, its note goes after: "Started" or "Accepted" is never left beside the wrong note (P100). */
        fun writeList(list: MutableList<Saved>, clears: Boolean = false) = synchronized(fileLock) {
            mergeDiskLocked(list)
            if (!clears) writeNotesLocked(batchesFile, list)
            writeListLocked(list)
            if (clears) writeNotesLocked(batchesFile, list)
        }
        private fun writeListLocked(list: List<Saved>) {
            if (list.isEmpty()) { Files.deleteIfExists(legacyFile.toPath()); Files.deleteIfExists(batchesFile.toPath()); return }
            writeAtomically(batchesFile, Json.encodeToString(ListSerializer(Saved.serializer()), list).encodeToByteArray(), durable = true)
            val shownJob = bestView?.job ?: shown.value.takeIf { it.scope?.sameSession(scope) == true }?.job
            val primary = list.firstOrNull { shownJob != null && it.job == shownJob } ?: list.firstOrNull { it.job != null } ?: list.first()
            // Mirror active list in 0.9.14's exact single-object format (legacy=false omits the field).
            runCatching { writeAtomically(legacyFile, Json.encodeToString(Saved.serializer(), primary.copy(legacy = false)).encodeToByteArray(), durable = false) }
        }

        suspend fun run(list: MutableList<Saved>): Boolean {
            seen += list.map(Saved::request)
            if (loaded != scope) {
                val current = folder(scope)
                // A failed first write can leave an empty result directory after sign-out.
                // A plain directory delete fails if anything remains, including unread results.
                val resultFolder = Regex("nexus-requests-results-[0-9]+-[0-9]+")
                for (other in dir.listFiles().orEmpty()) {
                    if (other != current && resultFolder.matches(other.name) &&
                        Files.isDirectory(other.toPath(), LinkOption.NOFOLLOW_LINKS)) other.delete()
                }
                val restored = current.listFiles().orEmpty().mapNotNull { file ->
                    if (file.extension != "json" || file.nameWithoutExtension.toULongOrNull() == null) return@mapNotNull null
                    runCatching { Json.decodeFromString<Stored>(file.readText()) }.getOrNull()?.takeIf { "${it.job}.json" == file.name }
                        ?.let { View(scope, it.notice, it.rows, job = it.job, finished = true) }
                }.sortedByDescending { it.job.toString().toULong() }
                // Interrupted after the result was flushed, before removing its work.
                if (list.removeAll { e -> e.session == session && restored.any { it.job == e.job } }) writeList(list, clears = true)
                synchronized(inbox) { results = restored }
                loaded = scope
                restored.firstOrNull()?.let { put(it) }
            }
            val queueStates = if (list.any { it.legacy && it.session != session && it.job != null }) fetchQueue() ?: return list.isNotEmpty() else null
            var oldJobs = 0; var oldUnsent = 0; val before = list.size
            val iter = list.iterator()
            while (iter.hasNext()) {
                val e = iter.next(); if (e.session == session) continue
                if (e.legacy) { if (e.job != null && queueStates?.containsKey(e.job.content) == true) oldJobs++ }
                else if (e.job != null) oldJobs++ else oldUnsent++
                iter.remove()
            }
            if (list.size != before) writeList(list)
            signedOutNotice(oldJobs, oldUnsent)?.let { propose(1, View(scope, it)); showedTerminal = true }
            drainInbox(list); if (stopped) return list.isNotEmpty()
            if (clock() < holdFinishedUntil) { holdingFinished = true; return list.isNotEmpty() }
            val jobs = list.filter { it.session == session }.mapNotNull { it.job }
            if (jobs.isNotEmpty() && !unreachable) (queueStates ?: fetchQueue())?.let { states ->
                val plan = planBatchPass(jobs, states)
                // The queue omits the job shown in this block. When that job goes
                // back to queued, let its ordinary queue row replace stale lookup progress.
                val previous = shown.value
                if (bestView == null && previous.scope == scope && !previous.finished && previous.job in plan.queued) {
                    bestView = View(scope)
                }
                for (job in plan.queued) list.indexOfFirst { it.job == job }.takeIf { it >= 0 }?.let { at ->
                    // (Come back to while still queued: here from now on, before the server asks. Not a line it had
                    // asked for before the list went back in the queue, as it does when Lidarr is away: P100.)
                    for (line in list[at].lines.indices) (job.content to line).let { if (it !in asked) unasked.putIfAbsent(it, lookedAt) }
                    if (list[at].legacy) { list[at] = list[at].copy(legacy = false); writeList(list) }
                }
                for (job in plan.check) { if (stopped || unreachable) break; attend(list, job, 4, true, false); if (showedTerminal) break }
                if (!showedTerminal) {
                    for (job in plan.parked) { if (stopped || unreachable) break; attend(list, job, 3, plan.working.isEmpty(), true) }
                    for (job in plan.working) { if (stopped || unreachable) break; attend(list, job, 4, false, true) }
                }
            }
            return list.isNotEmpty()
        }

        suspend fun fetchQueue(): Map<String, String>? = try {
            val states = ask(target, "batch_queue") {}["states"]; look()   // (here all the while a list waits behind another: P99)
            states?.jsonObject?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap()
        } catch (e: BatchFailure) {
            when { e.stopped -> { stopped = true; null }; e.temporary || e.busy -> { unreachable = true; null }; else -> throw e }
        }

        suspend fun drainInbox(list: MutableList<Saved>) {
            synchronized(fileLock) { mergeDiskLocked(list) }
            while (true) {
                if (!target.active()) { stopped = true; return }
                val next = synchronized(inbox) { inbox.removeFirstOrNull() } ?: break
                if (next.scope.sameSession(scope)) { list += Saved(random.nextLong().ushr(1).coerceAtLeast(1L), session, next.singles, next.lines); writeList(list) }
                seen += list.map(Saved::request)
            }
            if (beginUnreachable) return
            var i = 0
            while (i < list.size) {
                if (list[i].job != null) { i++; continue }
                if (list[i].session != session) { i++; continue }
                if (!target.active()) { stopped = true; return }
                val entry = list[i]; val at = look()
                try {
                    val job = ask(target, "batch_begin") { put("request", entry.request); put("singles", entry.singles); put("lines", Json.encodeToJsonElement(entry.lines)) }["job"] as? JsonPrimitive
                    if (job == null) { beginUnreachable = true; i++ } else { madeProgress = true; entry.lines.indices.forEach { unasked[job.content to it] = at; asked -= job.content to it; firstAsked -= job.content to it }; list[i] = entry.copy(job = job, legacy = false); writeList(list); onQueueChanged(); i++ }
                } catch (e: BatchFailure) {
                    if (e.stopped) { stopped = true; return }
                    else if (e.temporary || e.unconfirmed) { beginUnreachable = true; i++ }
                    else { if (e.switchedOff) onSwitchedOff(); list.removeAt(i); writeList(list); errors += e.words; if (list.isEmpty()) propose(1, View(scope, e.words)) }
                }
            }
        }

        private fun finish(list: MutableList<Saved>, idx: Int, reply: View) {
            val result = reply.copy(finished = true)
            val saved = Stored(checkNotNull(result.job), result.notice, result.rows)
            synchronized(fileLock) { writeAtomically(result.file(), Json.encodeToString(Stored.serializer(), saved).encodeToByteArray(), durable = true) }
            list.removeAt(idx); writeList(list, clears = true)
            synchronized(inbox) { results = listOf(result) + results }
            // A lookup can lose its job after we proposed progress for it in this pass.
            if (bestView?.job == result.job) viewRank = 0
            propose(1, result); showedTerminal = true
        }

        fun handleErr(list: MutableList<Saved>, job: JsonPrimitive, e: BatchFailure) = when {
            e.stopped -> stopped = true
            e.temporary || e.busy -> unreachable = true
            e.missing -> list.indexOfFirst { it.job == job }.takeIf { it >= 0 }?.let { idx ->
                if (list[idx].legacy) { list.removeAt(idx); writeList(list) }
                else finish(list, idx, View(scope, e.words, job = job))
            } ?: Unit
            else -> throw e
        }

        suspend fun attend(list: MutableList<Saved>, job: JsonPrimitive, rank: Int, flushNow: Boolean, live: Boolean) {
            drainInbox(list); if (stopped) return
            val idx0 = list.indexOfFirst { it.job == job }.takeIf { it >= 0 } ?: return; val at = look()
            val answer = try {
                ask(target, "batch_progress") {
                    put("waited", Json.encodeToJsonElement(list[idx0].lines.indices.filter { (job.content to it) in asked }))
                    put("job", job); put("kept", JsonObject(list[idx0].resolutions.mapKeys { it.key.toString() })); put("notes", JsonObject(list[idx0].notes.mapKeys { it.key.toString() })); if (live) put("live", true) }
            } catch (e: BatchFailure) { handleErr(list, job, e); return }
            val snapshot = Json.decodeFromJsonElement<Snapshot>(answer)
            // A queue read alone can repeat without getting anywhere. Once progress came
            // back, this pass may also have looked up and sent songs before the next refusal.
            madeProgress = true
            for (row in snapshot.rows) if (row.needsResolution) (job.content to row.index).let { line -> clock().let { now -> firstAsked.putIfAbsent(line, now); asked.putIfAbsent(line, now) } } else unasked[job.content to row.index] = at
            val idx = list.indexOfFirst { it.job == job }.takeIf { it >= 0 } ?: return
            val rows = snapshot.rows.map { row -> Row((list[idx].lines.getOrNull(row.index) ?: throw BatchFailure("The Nexus server answered a different batch.")).song, "${list[idx].lines[row.index].artist} · ${row.detail}") }
            if (!snapshot.working) {
                finish(list, idx, View(scope, snapshot.notice, rows, job = job))
                onQueueChanged(); return
            }
            if (list[idx].legacy) { list[idx] = list[idx].copy(legacy = false); writeList(list) }
            propose(rank, View(scope, snapshot.notice, rows, working = true, job = job))
            if (flushNow && target.active() && !stopped) bestView?.let { put(it.copy(pending = true)) }
            // C83b: once a look-up finds MusicBrainz `down`, this list's others wait for a later pass. A line
            // that failed goes behind the others, longest ago first, so one song MusicBrainz always fails on
            // can't hold up the rest.
            var down = false
            val toDo = ArrayDeque(snapshot.rows.filter(Progress::needsResolution).sortedBy { failedAt[job.content to it.index] ?: 0 })
            val putOff = HashSet<Int>()
            while (true) {
                val row = toDo.removeFirstOrNull() ?: break
                if (!down) drainInbox(list); if (stopped || !target.active()) { stopped = true; return }
                val curIdx = list.indexOfFirst { it.job == job }.takeIf { it >= 0 } ?: return
                val line = job.content to row.index
                if (line in failedAt && list[curIdx].resolutions[row.index] == null) {
                    val now = clock()
                    // Failed, and its wait as this phone counts it is over ([asked]: from when the phone first saw it asked
                    // for, P100, moved by answers sent on the same list while it was still waiting, P109a): this phone gives
                    // it up and does not look it up again. (Only the phone's own count: the server may still take an answer.)
                    if (asked[line]?.let { now - it >= waitMs } == true) continue
                    // P109a round 2: past five minutes from first sight but within its moved count, a failed song's look-up
                    // is one the phone made no more before P109a, and today's server may already have closed it. It goes to
                    // the end of this pass, once, and is judged again there: so it never holds up a song tried as before,
                    // whose own five minutes may be running out. (Decided here, at the row: a pass can cross that time.)
                    if (firstAsked[line]?.let { now - it >= waitMs } == true && putOff.add(row.index)) { toDo.addLast(row); continue }
                }
                try {
                    down = resolve(target, list[curIdx], job, row.index, down) { updated ->
                        list.indexOfFirst { it.job == job }.takeIf { it >= 0 }?.let { list[it] = updated; writeList(list, clears = row.index !in updated.resolutions) }
                    }
                }
                catch (e: BatchFailure) { if (e.unconfirmed) { unreachable = true; return }; handleErr(list, job, e); if (stopped || unreachable || list.none { it.job == job }) return }
            }
        }
    }

    private fun saveSubmitted(scope: AppScope, singles: Boolean, lines: List<SongLine>): Boolean {
        val restore = (scope.wire["restore"] as? JsonPrimitive)?.content ?: return false
        val session = scope.wire["session"] as? JsonPrimitive ?: return false
        val batches = File(dir, "nexus-requests-batches-$restore.json"); val legacy = File(dir, "nexus-requests-batch-$restore.json")
        return synchronized(fileLock) { runCatching {
            val entry = Saved(random.nextLong().ushr(1).coerceAtLeast(1L), session, singles, lines)
            writeAtomically(batches, Json.encodeToString(ListSerializer(Saved.serializer()), readListLocked(batches, legacy) + entry).encodeToByteArray(), durable = true)
            if (!legacy.exists()) runCatching { writeAtomically(legacy, Json.encodeToString(Saved.serializer(), entry).encodeToByteArray(), durable = false) }
        }.isSuccess }
    }
    private fun readList(batchesFile: File, legacyFile: File): MutableList<Saved> = synchronized(fileLock) { readListLocked(batchesFile, legacyFile) }
    private fun readListLocked(batchesFile: File, legacyFile: File): MutableList<Saved> {
        fun readText(f: File): String? = try { f.readText() } catch (e: FileNotFoundException) { if (f.exists()) throw ReadFailure() else null } catch (_: IOException) { throw ReadFailure() }
        val list = readText(batchesFile)?.let { runCatching { Json.decodeFromString(ListSerializer(Saved.serializer()), it).toMutableList() }.getOrElse { throw ReadFailure() } }
            ?: readText(legacyFile)?.let { runCatching { mutableListOf(Json.decodeFromString(Saved.serializer(), it).copy(legacy = true)) }.getOrElse { throw ReadFailure() } }
            ?: return mutableListOf()
        // (A notes file that can't be read costs at most one more look-up of a cut-off line: not the list.)
        val notes = runCatching { Json.decodeFromString(notesSerializer, notesFile(batchesFile).readText()) }.getOrNull().orEmpty()
        return list.mapTo(mutableListOf()) { e -> notes[e.request.toString()]?.let { e.copy(notes = it) } ?: e }
    }

    /** See [Pass.writeList]. */
    private fun writeNotesLocked(batchesFile: File, list: List<Saved>) {
        val notes = list.filter { it.notes.isNotEmpty() }.associate { it.request.toString() to it.notes }
        if (notes.isEmpty()) Files.deleteIfExists(notesFile(batchesFile).toPath())
        else writeAtomically(notesFile(batchesFile), Json.encodeToString(notesSerializer, notes).encodeToByteArray(), durable = true)
    }
    private fun notesFile(batchesFile: File) = File(batchesFile.parentFile, batchesFile.name.replace("-batches-", "-batch-notes-"))

    private fun readLines(songs: String): List<SongLine> {
        val lines = songs.lineSequence().filter(String::isNotBlank).map { text ->
            val fields = text.split('|', limit = 3).map(String::trim)
            if (fields.size != 3 || fields.first().isEmpty() || fields.last().isEmpty()) {
                throw BatchFailure("Enter each song on its own line as Artist | Album | Song.")
            }
            SongLine(fields[0], fields[1], fields[2])
        }.take(2001).toList()
        if (lines.isEmpty() || lines.size > 2000) throw BatchFailure("Enter between 1 and 2,000 songs.")
        return lines
    }

    /** One line the server waits for. `down`: whether MusicBrainz is (C83b), as found earlier in this
     *  pass; gives back whether it still is or was now found so. */
    private suspend fun resolve(endpoint: QueueTarget, saved: Saved, job: JsonPrimitive, index: Int, down: Boolean, save: (Saved) -> Unit): Boolean {
        val original = saved.resolutions[index]; val originalNote = saved.notes[index]
        val next = Core.nexusRequestStep(buildJsonObject {
            put("step", "batch_step")
            put("kept", original ?: JsonNull)
            put("note", originalNote ?: JsonNull)
            put("down", down)
        })
        fun <K> Map<K, JsonElement>.with(key: K, value: JsonElement?) = if (value == null || value is JsonNull) this - key else this + (key to value)
        fun retaining(state: JsonElement?, note: JsonElement?) =
            save(saved.copy(resolutions = saved.resolutions.with(index, state), notes = saved.notes.with(index, note)))
        val note = next["note"]
        val release: JsonElement
        val sends: Int
        when ((next["step"] as? JsonPrimitive)?.content) {
            "lookup" -> {
                look()   // (several slow ones in one pass are no break: P99)
                // With its note (a look-up done once more is counted), before the look-up starts.
                retaining(JsonPrimitive("Started"), note)
                val line = saved.lines.getOrNull(index) ?: throw BatchFailure("The Nexus server answered a different batch.")
                val lookup = try {
                    ask(endpoint, "batch_lookup") {
                        put("line", Json.encodeToJsonElement(line))
                        put("singles", saved.singles)
                        put("note", note ?: JsonNull)
                    }
                } catch (e: Exception) {
                    // Stopped by leaving the app, losing the connection or locking the screen (or
                    // not begun): nothing was sent, so the line goes back exactly as it was, and the next
                    // watch starts it afresh without spending the one retry. Only the app ending leaves
                    // it Started: that is a cut-off.
                    if (e is CancellationException || e is BatchFailure || e is CoreHttp.Busy) retaining(original, originalNote)
                    throw e
                }
                // C83b: it failed. No answer, and no cut-off: looked up again on a later pass, at core's
                // pace, until it is answered or the server stops waiting for the line.
                if ((lookup["failed"] as? JsonPrimitive)?.booleanOrNull == true) {
                    failedAt[job.content to index] = ++failures
                    retaining(null, lookup["note"])
                    return (lookup["down"] as? JsonPrimitive)?.booleanOrNull == true
                }
                release = lookup["release"] ?: JsonNull
                sends = 1
            }
            "send" -> {
                release = next["release"] ?: JsonNull
                sends = (next["sends"] as? JsonPrimitive)?.intOrNull ?: return down
            }
            else -> return down
        }
        fun ready(count: Int) = retaining(buildJsonObject {
            put("Ready", buildJsonObject { put("release", release); put("sends", count) })
        }, note)
        if (!endpoint.active()) { ready(sends - 1); throw BatchFailure("", stopped = true) }
        ready(sends)
        val now = look(); val watched = (now - (unasked[job.content to index] ?: now)) / 1_000L
        // P109a: counted from the first send of this answer; a resend moves nothing again.
        val line = job.content to index
        val first = line !in sent
        if (first) clock().let { at -> sent[line] = Sent(at, restartWaits(job.content, index, at)) }
        val reply = try {
            ask(endpoint, "batch_resolve") {
                put("job", job)
                put("index", index)
                put("release", release)
                put("note", note ?: JsonNull)
                put("watched_secs", watched)
            }
        } catch (busy: CoreHttp.Busy) {
            // Refused here, never sent: nothing was moved by it.
            if (first) putBack(line)
            ready(sends - 1)
            throw busy
        }
        // Taken, or refused because the line had already closed: kept as core says (never sent again).
        retaining(reply["kept"] ?: JsonPrimitive("Accepted"), reply["note"])
        // Core keeps a refusal as Accepted with the note newly missed or late; anything else was taken (P109a).
        fun flag(n: JsonElement?, k: String) = ((n as? JsonObject)?.get(k) as? JsonPrimitive)?.booleanOrNull == true
        val sinceFirst = firstAsked[line]?.let { clock() - it }
        if (listOf("missed", "late").none { flag(reply["note"], it) && !flag(note, it) }) {
            val was = sent.remove(line)
            if (sinceFirst != null && sinceFirst >= waitMs && restarts[job.content] != true) {
                // Taken later than this phone's first count allowed: the list restarts its waits after all. (Sent while
                // the list was counted from first sight, nothing moved then: it is moved now, from that send.)
                val before = restarts.put(job.content, true)
                if (before == false && was != null) restartWaits(job.content, index, was.at)
            }
        } else {
            putBack(line)
            if (flag(reply["note"], "late") && asked[line]?.let { clock() - it < waitMs } == true && sinceFirst?.let { it >= waitMs } == true) noRestarts(job.content)
        }
        return down
    }

    private suspend fun ask(endpoint: QueueTarget, step: String, fields: JsonObjectBuilder.() -> Unit): JsonObject {
        if (!endpoint.active()) throw BatchFailure("", stopped = true)
        val result = call(endpoint, step, fields)
        if (!endpoint.active()) throw BatchFailure("", stopped = true)
        val words = (result["error"] as? JsonPrimitive)?.contentOrNull
        if (words != null) {
            fun flag(k: String) = (result[k] as? JsonPrimitive)?.booleanOrNull == true
            throw BatchFailure(words, flag("missing"), flag("temporary"), flag("busy"), flag("unconfirmed"), flag("stopped"), flag("switched_off"))
        }
        return result
    }

    private class ReadFailure(val words: String = "Couldn't read this phone's saved batch.") : Exception()
    private class BatchFailure(val words: String, val missing: Boolean = false, val temporary: Boolean = false, val busy: Boolean = false, val unconfirmed: Boolean = false, val stopped: Boolean = false, val switchedOff: Boolean = false) : Exception()

    private companion object {
        val random by lazy { SecureRandom() }
        val notesSerializer = MapSerializer(String.serializer(), MapSerializer(Int.serializer(), JsonElement.serializer()))
    }
}
