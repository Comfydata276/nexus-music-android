package org.medianexus.music.nexus

import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.medianexus.music.BuildConfig
import org.medianexus.music.core.Core

internal typealias RecordingEvent = (JsonObject) -> Unit

internal fun recordingEvent(name: String, value: JsonElement) = buildJsonObject { put(name, value) }

internal enum class RecordingConsent { NONE, LISTENING, LISTENING_WITH_GENRES }

internal class NexusRecording(
    root: File,
    private val version: String = BuildConfig.VERSION_NAME,
    private val wall: () -> Long = System::currentTimeMillis,
    port: (JsonObject) -> JsonElement = Core::nexusJournal,
) {
    private val journal: ListeningJournal = ListeningJournal(File(root, "nexus-listening"), wall, port, ::journalLossChanged)
    val diagnostics: CleanDiagnostics = CleanDiagnostics(File(root, "nexus-diagnostics"), version, wall, journal::losses, ::fault)
    private var opened = false
    @Volatile private var genreScope: JournalScope? = null

    /** For the tests: the clock both retries (a failed write, a failed choice) are timed by,
     *  and a wake-up for both workers once it has been moved on. */
    internal fun retryAfter(clock: () -> Long) {
        journal.retryClock = clock
        diagnostics.retryClock = clock
    }
    internal fun wake() {
        journal.wake()
        diagnostics.wake()
    }

    fun publish(saved: JsonObject?, consent: RecordingConsent, emit: RecordingEvent) {
        diagnostics.attach(emit)
        val next = saved?.takeUnless { consent == RecordingConsent.NONE }?.let(JournalScope::saved)
        genreScope = next?.takeIf { consent == RecordingConsent.LISTENING_WITH_GENRES }
        journal.publish(next, emit)
        if (next != null && !opened) {
            opened = true
            capture(Listening.Open(version))
        }
    }

    fun journal(thing: JsonObject, scheduleKept: Boolean, emit: RecordingEvent, complete: (Boolean) -> Unit) {
        val (kind, value) = thing.entries.singleOrNull() ?: return complete(false)
        val body = value as? JsonObject ?: return complete(false)
        when (kind) {
            "read_events" -> {
                journal.read(body, emit)
                complete(true)
            }
            "read_diagnostics" -> {
                val read = body["read"] ?: return complete(false)
                diagnostics.readForMachine(scheduleKept) { text ->
                    emit(recordingEvent("diagnostics_read", buildJsonObject {
                        put("read", read)
                        put("text", text?.let(::JsonPrimitive) ?: JsonNull)
                    }))
                }
                complete(true)
            }
            "taken", "refused", "life_moved", "resend_all" -> journal.change(thing, complete)
            else -> complete(false)
        }
    }

    suspend fun recent(scope: JournalScope): JsonArray? = journal.recent(scope)

    fun scope(): JournalScope? = journal.current
    internal fun losses(): JournalLoss = journal.losses()

    fun scopeFor(person: String): JournalScope? = scope()?.takeIf { it.person == person }

    /** The local queue can rejoin a play which the journal had actually written. */
    suspend fun continuation(scope: JournalScope, songId: String): EventId? =
        journal.continuation(scope, songId)

    fun capture(data: Listening, scope: JournalScope? = scope(), at: Long = wall()): EventId? {
        if (scope == null) return null
        val id = journal.takeId(positionOnly = data is Listening.Position) ?: return null
        val event = if (data is Listening.Start && scope != genreScope) {
            data.copy(genreNames = emptyList(), legacyGenre = "")
        } else data
        return id.takeIf { journal.offer(Captured(scope, id, at, event)) }
    }

    fun search(words: String, person: String, requests: Boolean = false): SearchObservation? {
        val scope = scopeFor(person) ?: return null
        val id = journal.takeId() ?: return null
        return SearchObservation(scope, id, words, requests, wall())
    }

    fun found(search: SearchObservation?, count: Int) {
        if (search != null) {
            journal.offer(Captured(search.scope, search.id, search.at, Listening.Search(search.words, count, search.requests)))
        }
    }

    private fun journalLossChanged() {
        diagnostics.refresh()
    }

    private fun fault(fault: DiagnosticFault) {
        capture(Listening.Fault(fault))
    }
}

internal data class SearchObservation(val scope: JournalScope, val id: EventId, val words: String, val requests: Boolean, val at: Long) {
    override fun toString() = "Search(${id.wire()})"
}

internal data class JournalScope(val backend: JsonPrimitive, val number: JsonPrimitive, val life: JsonPrimitive) {
    val person = Folders.personOf(KeptAccount("", backend.content, number.content))

    val account: JsonObject get() = buildJsonObject {
        put("backend_id", backend)
        put("account", number)
    }

    fun wire(): JsonObject = buildJsonObject {
        put("account", account)
        put("life", life)
    }

    companion object {
        fun saved(body: JsonObject): JournalScope? = of(body, body["life"])
        fun read(body: JsonObject): JournalScope? {
            return of(body["account"] as? JsonObject ?: return null, body["life"])
        }

        private fun of(account: JsonObject, life: JsonElement?): JournalScope? {
            return JournalScope(
                account["backend_id"] as? JsonPrimitive ?: return null,
                account["account"] as? JsonPrimitive ?: return null,
                life as? JsonPrimitive ?: return null,
            )
        }
    }
}

/** A 16-byte random ID assigned when the event is observed and encoded by the writer. */
internal data class EventId(private val high: Long, private val low: Long) {
    fun wire() = high.toULong().toString(16).padStart(16, '0') + low.toULong().toString(16).padStart(16, '0')

    companion object {
        fun fromWire(text: String): EventId? {
            if (text.length != 32) return null
            val high = text.substring(0, 16).toULongOrNull(16) ?: return null
            val low = text.substring(16).toULongOrNull(16) ?: return null
            return EventId(high.toLong(), low.toLong())
        }
    }
}

internal data class Captured(val scope: JournalScope, val id: EventId, val at: Long, val data: Listening) {
    override fun toString() = "${data.javaClass.simpleName}(${id.wire()})"

    fun wire(): JsonObject = buildJsonObject {
        put("scope", scope.wire())
        put("id", id.wire())
        put("at", at)
        put("data", data.wire())
    }
}

internal data class JournalLoss(val line: ULong = 0u, val files: ULong = 0u, val refused: ULong = 0u) {
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun wire() = buildJsonObject {
        put("line_full", JsonUnquotedLiteral(line.toString()))
        put("files_full", JsonUnquotedLiteral(files.toString()))
        put("refused", JsonUnquotedLiteral(refused.toString()))
    }

    companion object {
        fun read(value: JsonObject) = JournalLoss(value.total("line_full"), value.total("files_full"), value.total("refused"))
        private fun JsonObject.total(key: String) = (get(key) as? JsonPrimitive)?.content?.toULongOrNull() ?: 0u
    }
}

/**
 * The producer has a fixed budget and shares no monitor with the disk or the client.
 * Control messages are independent of that budget. A single writer is the only caller
 * allowed to change the journal. The reader uses a separate thread and committed sequence.
 */
internal class ListeningJournal(
    private val root: File,
    private val wall: () -> Long,
    private val port: (JsonObject) -> JsonElement,
    private val lossChanged: () -> Unit,
) {
    internal sealed interface Job {
        data class Event(val captured: Captured) : Job {
            override fun toString() = captured.toString()
        }
        data class Publish(val scope: JournalScope?, val emit: RecordingEvent) : Job
        data class Change(val effect: JsonObject, val complete: (Boolean) -> Unit) : Job
        data class ReaderMiss(val scope: JournalScope) : Job
        data class Continuation(val scope: JournalScope, val songId: String, val reply: CompletableDeferred<EventId?>) : Job {
            override fun toString() = "Continuation"
        }
    }

    @Volatile var current: JournalScope? = null
        private set

    private val queued = AtomicInteger()
    private val lost = AtomicLong()
    private val jobs = ConcurrentLinkedQueue<Job>()
    private val ids = ConcurrentLinkedQueue<EventId>()
    private val random by lazy { SecureRandom() }
    private val reader = Executors.newSingleThreadExecutor { task ->
        Thread(task, "nexus-journal-reader").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ -> }
        }
    }
    private val writer = Thread(::run, "nexus-journal-writer").apply {
        isDaemon = true
        // A failed writer stops accepting records and counts the losses in run's finally.
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ -> }
    }
    private val started = AtomicBoolean()
    @Volatile private var alive = true

    /** The clock a retry after a failed write is timed by: a test moves it on, then [wake]s
     *  the writer, rather than wait the five seconds. */
    @Volatile internal var retryClock: () -> Long = System::nanoTime

    /** The writer looks again at once (for the tests). */
    internal fun wake() = LockSupport.unpark(writer)
    @Volatile private var visible = Visibility()

    private data class Visibility(
        val through: JsonElement = JsonPrimitive(0),
        val loss: JournalLoss = JournalLoss(),
        val durableOffers: Long = 0,
    )

    // Writer's own fields. None is read by the player or the separate reader.
    private var active: JournalScope? = null
    @Volatile private var destination: RecordingEvent? = null
    private var emit: RecordingEvent? = null
    private var waiting: JsonObject? = null
    private var retriedRead: JsonObject? = null
    private var lastSent: JsonObject? = null
    private var lastSentAt = 0L
    private var readLossAtStart = false
    private var durableOffers = 0L
    private var retryWrites = false
    private var retryActivation = false

    // Only the driver at first publication and then the writer call this. Capture
    // takes a pre-generated token from the queue and never touches the random provider.
    private fun replenishIds() {
        val needed = CAPACITY * 2 - ids.size
        if (needed < CAPACITY) return
        val bytes = ByteArray(needed * 16)
        random.nextBytes(bytes)
        val values = ByteBuffer.wrap(bytes)
        repeat(needed) { ids.offer(EventId(values.long, values.long)) }
    }

    fun takeId(positionOnly: Boolean = false): EventId? {
        if (positionOnly) return EventId(0, 0) // A checkpoint is not a wire event.
        val id = if (alive) ids.poll() else null
        if (id == null) lost.incrementAndGet()
        LockSupport.unpark(writer)
        return id
    }

    /** Called by the driver, before publishing eligibility to any producer. */
    private fun startWriter() {
        if (started.compareAndSet(false, true)) {
            try {
                replenishIds()
                writer.start()
            } catch (_: RuntimeException) {
                alive = false
            }
        }
    }

    fun offer(event: Captured): Boolean {
        if (!alive) {
            countLoss(event)
            return false
        }
        if (queued.getAndIncrement() >= CAPACITY) {
            queued.decrementAndGet()
            countLoss(event)
            LockSupport.unpark(writer)
            return false
        }
        val job = Job.Event(event)
        jobs.offer(job)
        LockSupport.unpark(writer)
        if (!alive && jobs.remove(job)) {
            queued.decrementAndGet()
            countLoss(event)
            return false
        }
        return true
    }

    private fun countLoss(event: Captured) {
        if (event.data !is Listening.Position) lost.incrementAndGet()
    }

    fun publish(next: JournalScope?, emit: RecordingEvent) {
        if (started.get() && current == next && destination == emit) return
        destination = emit
        startWriter()
        // Publish job precedes all captures that can observe the new scope.
        jobs.offer(Job.Publish(next, emit))
        current = next
        LockSupport.unpark(writer)
    }

    fun change(effect: JsonObject, complete: (Boolean) -> Unit) {
        startWriter()
        val job = Job.Change(effect, complete)
        jobs.offer(job)
        LockSupport.unpark(writer)
        if (!alive && jobs.remove(job)) complete(false)
    }

    fun read(request: JsonObject, emit: RecordingEvent) {
        reader.execute {
            val target = JournalScope.read(request)
            val through = visible.through
            val found = if (target == null || current != target) null else
                safe { call("read", JsonObject(request + ("through" to through))) as? JsonArray }
            safe {
                emit(recordingEvent("events_read", buildJsonObject {
                    put("read", request["read"] ?: JsonNull)
                    put("account", request["account"] ?: JsonNull)
                    put("life", request["life"] ?: JsonNull)
                    put("events", if (current == target) found ?: EMPTY else EMPTY)
                }))
            }
            if (found == null && target != null && current == target && alive) {
                jobs.offer(Job.ReaderMiss(target))
                LockSupport.unpark(writer)
            }
        }
    }

    suspend fun recent(scope: JournalScope): JsonArray? =
        kotlinx.coroutines.suspendCancellableCoroutine { reply ->
            reader.execute {
                val found = if (current != scope) null else safe {
                    call("recent", buildJsonObject {
                        put("scope", scope.wire())
                        put("through", visible.through)
                    }) as? JsonArray
                }
                reply.resumeWith(Result.success(found.takeIf { current == scope }))
            }
        }

    fun losses(): JournalLoss {
        val snapshot = visible
        val loss = snapshot.loss
        val extra = (lost.get() - snapshot.durableOffers).coerceAtLeast(0).toULong()
        return loss.copy(line = loss.line + extra.coerceAtMost(ULong.MAX_VALUE - loss.line))
    }

    private fun abandon() {
        while (true) when (val job = jobs.poll() ?: return) {
            is Job.Change -> job.complete(false)
            is Job.Continuation -> job.reply.complete(null)
            is Job.Event -> {
                queued.decrementAndGet()
                if (job.captured.data !is Listening.Position) lost.incrementAndGet()
            }
            is Job.Publish, is Job.ReaderMiss -> Unit
        }
    }

    private fun run() {
        try {
            loop()
        } finally {
            alive = false
            abandon()
        }
    }

    private fun loop() {
        var retryAt = 0L
        while (true) {
            replenishIds()
            val job = jobs.poll()
            val now = wall()
            val monotonic = System.nanoTime()
            val retryNow = retryClock()
            when (job) {
                is Job.Publish -> {
                    active = job.scope
                    emit = job.emit
                    waiting = null
                    retriedRead = null
                    lastSent = null
                    lastSentAt = 0
                    if (!readLossAtStart) {
                        readLossAtStart = true
                        safe { accept(call("inspect", buildJsonObject {})) }
                    }
                    activate(now)
                    retryAt = retryNow + LOSS_RETRY_NANOS
                }
                is Job.Continuation -> {
                    val id = try {
                        if (active == job.scope && current == job.scope) readContinuation(job.scope, job.songId) else null
                    } catch (error: Error) {
                        job.reply.complete(null)
                        throw error
                    }
                    job.reply.complete(id.takeIf { current == job.scope })
                }
                is Job.ReaderMiss -> {
                    if (job.scope == active && waiting != retriedRead) {
                        retriedRead = waiting
                        lastSent = null
                    }
                }
                is Job.Event -> {
                    // Collect already queued records, preserving every control boundary.
                    val records = ArrayList<Captured>()
                    records += job.captured
                    val faultBurst = job.captured.data is Listening.Fault
                    val until = monotonic + FAULT_BATCH_NANOS
                    while (records.size < CAPACITY) {
                        val next = jobs.peek()
                        val left = until - System.nanoTime()
                        if (faultBurst && next == null && left > 0) {
                            LockSupport.parkNanos(left)
                        } else if (next is Job.Event) {
                            records += (jobs.poll() as Job.Event).captured
                        } else {
                            break
                        }
                    }
                    queued.addAndGet(-records.size)
                    try {
                        flush(records, now)
                    } catch (error: Error) {
                        records.forEach(::countLoss)
                        throw error
                    }
                }
                is Job.Change -> {
                    val done = safe {
                        val answer = call("change", buildJsonObject {
                            put("effect", job.effect)
                            put("active", active?.wire() ?: JsonNull)
                            put("now", now)
                        })
                        accept(answer)
                        true
                    } ?: false
                    job.complete(done)
                    if (done) lastSent = null
                }
                null -> if ((retryWrites || retryActivation || lost.get() != durableOffers) && retryNow - retryAt >= 0) {
                    if (retryActivation) activate(now)
                    flush(emptyList(), now)
                    retryAt = retryNow + LOSS_RETRY_NANOS
                }
            }
            publishWaiting()
            if (job == null && jobs.isEmpty()) {
                val hasWaiting = waiting != null && waiting != lastSent && active == current
                val notifyIn = if (hasWaiting) (REPORT_NANOS - (System.nanoTime() - lastSentAt)).coerceAtLeast(1) else Long.MAX_VALUE
                val retryIn = if (retryWrites || retryActivation || lost.get() != durableOffers) (retryAt - retryClock()).coerceAtLeast(1) else Long.MAX_VALUE
                val wait = minOf(notifyIn, retryIn)
                if (wait == Long.MAX_VALUE) LockSupport.park() else LockSupport.parkNanos(wait)
            }
        }
    }

    private fun activate(now: Long) {
        val scope = active
        retryActivation = scope != null && safe {
            accept(call("activate", buildJsonObject { put("scope", scope.wire()); put("now", now) }))
        } == null
    }

    private fun flush(records: List<Captured>, now: Long) {
        val drops = (lost.get() - durableOffers).coerceAtLeast(0)
        val answer = safe {
            call("append", buildJsonObject {
                put("active", active?.wire() ?: JsonNull)
                put("records", JsonArray(records.map(Captured::wire)))
                put("lost", drops)
                put("now", now)
            })
        }
        if (answer == null) {
            retryWrites = true
            lost.addAndGet(records.count { it.data !is Listening.Position }.toLong())
        } else {
            val objectAnswer = answer as JsonObject
            val counted = (objectAnswer["counted"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0
            durableOffers += counted
            accept(answer)
        }
    }

    private fun accept(value: JsonElement) {
        val answer = value as JsonObject
        val loss = JournalLoss.read(answer.getValue("loss") as JsonObject)
        val changed = loss != visible.loss
        visible = Visibility(answer.getValue("through"), loss, durableOffers)
        if (changed) lossChanged()
        waiting = answer["waiting"] as? JsonObject
        retryWrites = (answer["retry"] as? JsonPrimitive)?.booleanOrNull == true
    }

    private fun publishWaiting() {
        val summary = waiting ?: return
        if (active != current || summary == lastSent) return
        val now = System.nanoTime()
        if (lastSentAt != 0L && now - lastSentAt < REPORT_NANOS) return
        lastSentAt = now
        lastSent = summary
        emit?.invoke(recordingEvent("events_waiting", summary))
    }

    // Publication queues activation before exposing the scope. Look up the Start
    // on the same worker, so a recovery append or prune cannot race the read.
    suspend fun continuation(scope: JournalScope, songId: String): EventId? {
        if (current != scope || !alive) return null
        val job = Job.Continuation(scope, songId, CompletableDeferred())
        jobs.offer(job)
        LockSupport.unpark(writer)
        if (!alive && jobs.remove(job)) job.reply.complete(null)
        return job.reply.await()
    }

    private fun readContinuation(scope: JournalScope, songId: String): EventId? = safe {
        val result = call("continuation", buildJsonObject {
            put("scope", scope.wire())
            put("song_id", songId)
        })
        (result as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(EventId::fromWire)
    }

    private fun call(name: String, body: JsonObject): JsonElement = port(buildJsonObject {
        put("root", root.path)
        put(name, body)
    })

    companion object {
        private const val CAPACITY = 256
        private const val FAULT_BATCH_NANOS = 250_000_000L
        private const val REPORT_NANOS = 1_000_000_000L
        private const val LOSS_RETRY_NANOS = 5_000_000_000L
        private val EMPTY = JsonArray(emptyList())
    }
}

internal inline fun <T> safe(work: () -> T): T? = try {
    work()
} catch (_: Exception) {
    null
} catch (_: LinkageError) {
    null
}
