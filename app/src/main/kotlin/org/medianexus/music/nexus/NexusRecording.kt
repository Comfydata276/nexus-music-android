package org.medianexus.music.nexus

import java.io.File
import java.util.concurrent.ConcurrentHashMap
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
    val recapEnabled: Boolean = false,
    reportSpeedForTests: Int = 1,
) {
    private val journal: ListeningJournal = ListeningJournal(
        File(root, "nexus-listening"), wall, port, ::journalLossChanged, recapEnabled, reportSpeedForTests,
    )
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
        // The journal decides the durable form before any queued capture from this life.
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

    fun recapStatus(status: RecapStatus?, emit: RecordingEvent) {
        journal.confirmRecap(status?.scope?.takeIf { status.confirmed }, emit)
    }

    fun recapEffect(thing: JsonObject, emit: RecordingEvent, complete: (Boolean) -> Unit) =
        recapEffect(thing, emit, 0, complete)

    /** [turn]: the core turn it was said in (a Switch on lifts only an Off said before it). */
    fun recapEffect(thing: JsonObject, emit: RecordingEvent, turn: Long, complete: (Boolean) -> Unit) {
        journal.recapEffect(thing, emit, turn, complete)
    }

    /** A2: core has said Off for these in its turn [turn] (see [ListeningJournal.offSaid]). */
    fun offSaid(scopes: List<JournalScope>, turn: Long) = scopes.forEach { journal.offSaid(it, turn) }

    fun recaps(scope: JournalScope): Boolean = journal.recapScope == scope && !journal.offHeld(scope)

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
        return id.takeIf { journal.offer(Captured(scope, id, at, event, recapTime(at))) }
    }

    /** `ordinary`: the search was begun so before (the Search page asking again for saved words). */
    fun search(words: String, person: String, requests: Boolean = false, ordinary: Boolean = false): SearchObservation? {
        val scope = scopeFor(person) ?: return null
        val id = journal.takeId() ?: return null
        val at = wall()
        // What counts is when it happened: begun while this account does not record in the recap
        // form here (Off said or on disk, or the form not known yet), it is ordinary for good,
        // whatever the form when it finishes.
        return SearchObservation(scope, id, words, requests, at, recapTime(at), ordinary = ordinary || !recaps(scope))
    }

    fun found(search: SearchObservation?, count: Int) {
        if (search != null) {
            journal.offer(Captured(search.scope, search.id, search.at, Listening.Search(search.words, count, search.requests), search.local,
                ordinary = search.ordinary))
        }
    }

    private fun recapTime(at: Long) = if (recapEnabled) RecapTime.at(at) else RecapTime.unknown

    /** The press of an action by this person, if their account records in the recap form now
     *  (read in memory: Part 1's switch is the only gate). Never touches disk or network. */
    fun press(person: String): ActionPress? {
        if (!recapEnabled) return null
        val scope = scopeFor(person) ?: return null
        if (journal.recapScope != scope || journal.offHeld(scope)) return null
        val id = journal.takeId() ?: return null
        val at = wall()
        return ActionPress(id.wire(), scope.wire(), at, RecapTime.at(at).wire())
    }

    /** An action that has taken effect, recorded under its press. */
    fun record(press: ActionPress?, actions: List<RecapAction>, claim: Boolean = false) {
        if (press == null || actions.isEmpty()) return
        val scope = press.journalScope() ?: return
        journal.offerAction(ListeningJournal.Job.Action(scope, press, actions, claim))
    }

    /** The person's actions, for their account's own parts (likes, playlists, downloads). */
    fun actions(person: String): ActionRecorder = object : ActionRecorder {
        override fun press() = press(person)
        override fun record(press: ActionPress?, actions: List<RecapAction>, claim: Boolean) =
            this@NexusRecording.record(press, actions, claim)
    }

    /** The current account's actions (a setting of the app's own, as Offline). */
    fun currentPress(): ActionPress? = scope()?.let { press(it.person) }

    private fun journalLossChanged() {
        diagnostics.refresh()
    }

    private fun fault(fault: DiagnosticFault) {
        capture(Listening.Fault(fault))
    }
}

internal data class SearchObservation(val scope: JournalScope, val id: EventId, val words: String, val requests: Boolean, val at: Long,
    val local: RecapTime = RecapTime.unknown,
    /** Begun without recording in the recap form: never written in it. */
    val ordinary: Boolean = false,
) {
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

internal data class Captured(val scope: JournalScope, val id: EventId, val at: Long, val data: Listening,
    val local: RecapTime = RecapTime.unknown,
    /** Decided when it happened: the ordinary journal only, whatever the form at its write. */
    val ordinary: Boolean = false,
) {
    override fun toString() = "${data.javaClass.simpleName}(${id.wire()})"

    fun wire(recap: Boolean = false): JsonObject = buildJsonObject {
        put("scope", scope.wire())
        put("id", id.wire())
        put("at", at)
        put("data", data.wire(recap))
        if (recap) {
            put("local", local.wire())
            if (data is Listening.Start) data.facts?.let { put("facts", it.wire()) }
            if (data is Listening.Position) data.heard?.let { put("heard_ms", it.coerceIn(0, 604_800_000)) }
        }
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
    private val recapEnabled: Boolean = false,
    reportSpeedForTests: Int = 1,
) {
    init { require(reportSpeedForTests > 0) }

    /** Only the interval between changed pending counts. The throttle and the writer's
     *  wake use the same conversion to wall time. Batching and retries have their own clocks. */
    private val reportNanos = REPORT_NANOS / reportSpeedForTests

    internal sealed interface Job {
        data class Event(val captured: Captured) : Job {
            override fun toString() = captured.toString()
        }
        data class Publish(val scope: JournalScope?, val emit: RecordingEvent) : Job
        data class Change(val effect: JsonObject, val complete: (Boolean) -> Unit) : Job
        data class RecapRecent(val scope: JournalScope, val reply: CompletableDeferred<JsonArray?>) : Job
        data class RecapConsent(val confirmed: JournalScope?, val emit: RecordingEvent) : Job
        data class RecapEffect(val effect: JsonObject, val emit: RecordingEvent, val turn: Long, val complete: (Boolean) -> Unit) : Job
        data class ReaderMiss(val scope: JournalScope) : Job
        data class Action(val scope: JournalScope, val press: ActionPress, val actions: List<RecapAction>, val claim: Boolean) : Job {
            override fun toString() = "Action(${press.id})"
        }
        data class Continuation(val scope: JournalScope, val songId: String, val reply: CompletableDeferred<EventId?>) : Job {
            override fun toString() = "Continuation"
        }
    }

    @Volatile var current: JournalScope? = null
        private set

    private val queued = AtomicInteger()
    private val actionsQueued = AtomicInteger()
    private val actionRetries = ArrayDeque<Job.Action>()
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

    /** A2 (R-A2P round 2, item 1): each account and life core has said Off for, with the core turn
     *  it said so in, held from the moment the worker receives it, before that change can reach
     *  this writer (it may wait behind an earlier one). While held, nothing more goes into the
     *  recap form: plays and searches go the ordinary way and actions are not recorded. Lifted
     *  only by a Switch on from a later turn, once applied here, so an older On still queued
     *  cannot undo a newer Off. */
    private val offsSaid = ConcurrentHashMap<JournalScope, Long>()

    fun offSaid(scope: JournalScope, turn: Long) {
        offsSaid.merge(scope, turn, ::maxOf)
    }

    fun offHeld(scope: JournalScope) = offsSaid.containsKey(scope)

    // Writer's own fields. None is read by the player or the separate reader.
    private var active: JournalScope? = null
    @Volatile var recapScope: JournalScope? = null
        private set
    private var confirmedRecap: JournalScope? = null
    private var formKnown = true
    private var recapWaiting: JsonObject? = null
    private var sentRecapWaiting: JsonObject? = null
    private var recapReadRetried = false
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

    /** Actions wait apart from playback's line, which they never take room from. */
    fun offerAction(job: Job.Action) {
        if (!alive || actionsQueued.getAndIncrement() >= ACTION_CAPACITY) {
            if (alive) actionsQueued.decrementAndGet()
            lost.incrementAndGet()
            LockSupport.unpark(writer)
            return
        }
        jobs.offer(job)
        LockSupport.unpark(writer)
        if (!alive && jobs.remove(job)) {
            actionsQueued.decrementAndGet()
            lost.incrementAndGet()
        }
    }

    // Writer only: an action whose write failed is tried again, with the same ids, while
    // the process lives. One of several rows is finished at the next activation too.
    private fun writeAction(job: Job.Action, now: Long): Boolean {
        if (offHeld(job.scope)) return true   // (core has said Off: not recorded)
        val result = safe {
            recapCall("recap_action", buildJsonObject {
                put("scope", job.scope.wire())
                put("press", job.press.wire())
                put("actions", JsonArray(job.actions.map { it.wire() }))
                put("claim", job.claim)
                put("now", now)
            })
        } ?: return false
        if (job.scope == active && job.scope == recapScope && result is JsonObject) recapWaiting = result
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

    fun confirmRecap(confirmed: JournalScope?, emit: RecordingEvent) {
        if (!recapEnabled || confirmed == null) return
        jobs.offer(Job.RecapConsent(confirmed, emit))
        LockSupport.unpark(writer)
    }

    fun recapEffect(effect: JsonObject, emit: RecordingEvent, turn: Long, complete: (Boolean) -> Unit) {
        startWriter()
        val job = Job.RecapEffect(effect, emit, turn, complete)
        jobs.offer(job)
        LockSupport.unpark(writer)
        if (!alive && jobs.remove(job)) complete(false)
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

    suspend fun recent(scope: JournalScope): JsonArray? {
        // RECENT-OFFLINE-OFF: not recording in the recap form here (or an Off held): read only,
        // on the reader, the rows of the life journalled before the Off beside the shipped ones.
        if (recapScope != scope || offHeld(scope)) return recentLegacy(scope)
        val job = Job.RecapRecent(scope, CompletableDeferred())
        jobs.offer(job)
        LockSupport.unpark(writer)
        if (!alive && jobs.remove(job)) job.reply.complete(null)
        return job.reply.await()
    }

    private suspend fun recentLegacy(scope: JournalScope): JsonArray? =
        kotlinx.coroutines.suspendCancellableCoroutine { reply ->
            reader.execute {
                val found = if (current != scope) null else safe {
                    val request = buildJsonObject {
                        put("scope", scope.wire())
                        put("through", visible.through)
                    }
                    (if (recapEnabled) recapCall("recap_recent_read", request) else call("recent", request)) as? JsonArray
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
            is Job.RecapEffect -> job.complete(false)
            is Job.RecapRecent -> job.reply.complete(null)
            is Job.Continuation -> job.reply.complete(null)
            is Job.Event -> {
                queued.decrementAndGet()
                if (job.captured.data !is Listening.Position) lost.incrementAndGet()
            }
            is Job.Action -> {
                actionsQueued.decrementAndGet()
                lost.incrementAndGet()
            }
            is Job.Publish, is Job.ReaderMiss, is Job.RecapConsent -> Unit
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
                    val changed = active != job.scope
                    active = job.scope
                    emit = job.emit
                    if (changed) confirmedRecap = null
                    recapWaiting = null
                    sentRecapWaiting = null
                    recapReadRetried = false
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
                is Job.RecapConsent -> {
                    if (job.confirmed == active && job.confirmed == current && confirmedRecap != job.confirmed) {
                        confirmedRecap = job.confirmed
                        activate(now)
                        retryAt = retryNow + LOSS_RETRY_NANOS
                    }
                }
                is Job.RecapRecent -> {
                    val rows = if (job.scope == active && job.scope == current) safe {
                        recapCall("recap_recent", buildJsonObject { put("scope", job.scope.wire()) }) as? JsonArray
                    } else null
                    job.reply.complete(rows.takeIf { job.scope == current })
                }
                is Job.RecapEffect -> {
                    job.complete(applyRecap(job, now))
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
                is Job.Action -> {
                    actionsQueued.decrementAndGet()
                    if (!writeAction(job, now)) {
                        if (actionRetries.size < ACTION_CAPACITY) actionRetries.addLast(job) else lost.incrementAndGet()
                        retryAt = retryNow + LOSS_RETRY_NANOS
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
                null -> if ((retryWrites || retryActivation || actionRetries.isNotEmpty() || lost.get() != durableOffers) && retryNow - retryAt >= 0) {
                    if (retryActivation) activate(now)
                    repeat(actionRetries.size) {
                        val action = actionRetries.removeFirst()
                        if (!writeAction(action, now)) actionRetries.addLast(action)
                    }
                    flush(emptyList(), now)
                    retryAt = retryNow + LOSS_RETRY_NANOS
                }
            }
            publishWaiting()
            publishRecapWaiting()
            if (job == null && jobs.isEmpty()) {
                val hasWaiting = waiting != null && waiting != lastSent && active == current
                val notifyIn = if (hasWaiting) (reportNanos - (System.nanoTime() - lastSentAt)).coerceAtLeast(1) else Long.MAX_VALUE
                val retryIn = if (retryWrites || retryActivation || actionRetries.isNotEmpty() || lost.get() != durableOffers) (retryAt - retryClock()).coerceAtLeast(1) else Long.MAX_VALUE
                val wait = minOf(notifyIn, retryIn)
                if (wait == Long.MAX_VALUE) LockSupport.park() else LockSupport.parkNanos(wait)
            }
        }
    }

    private fun activate(now: Long) {
        val scope = active
        if (scope == null) {
            recapScope = null
            retryActivation = false
            return
        }
        formKnown = !recapEnabled
        retryActivation = safe {
            if (recapEnabled) {
                // Like Windows, decide on the writer. If that read cannot establish the
                // form, retry and count the loss instead of risking a write to the wrong lane.
                val result = recapCall("recap_activate", buildJsonObject {
                    put("scope", scope.wire())
                    put("confirmed", confirmedRecap == scope)
                    put("now", now)
                    put("local", RecapTime.at(now).wire())
                }) as JsonObject
                recapScope = scope.takeIf { (result["switched"] as? JsonPrimitive)?.booleanOrNull == true }
                recapWaiting = result["waiting"] as? JsonObject
                // Another account's files this activation could not sweep, each counted once a
                // process: a loss, kept and shown as the other recording losses are.
                val faults = (result["sweep_faults"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                if (faults > 0) lost.addAndGet(faults)
            } else recapScope = null
            formKnown = true
            val legacy = if (recapScope == scope) "legacy_after_recap" else "activate"
            accept(call(legacy, buildJsonObject { put("scope", scope.wire()); put("now", now) }))
        } == null
    }

    private fun applyRecap(job: Job.RecapEffect, now: Long): Boolean {
        val (kind, value) = job.effect.entries.singleOrNull() ?: return false
        val body = value as? JsonObject ?: return false
        if (kind == "read") {
            val scope = JournalScope.read(body)
            val rows = if (scope != null && scope == current) safe { recapCall("recap_read", body) as? JsonArray } else null
            if (rows == null && scope != null && scope == current && !recapReadRetried) {
                recapReadRetried = true
                sentRecapWaiting = null
            }
            job.emit(recordingEvent("recap_read", buildJsonObject {
                put("read", body["read"] ?: JsonNull)
                put("account", body["account"] ?: JsonNull)
                put("life", body["life"] ?: JsonNull)
                put("rows", rows.takeIf { scope == current } ?: EMPTY)
            }))
            return true
        }
        val made = safe {
            recapWaiting = recapCall("recap_change", buildJsonObject {
                put("effect", job.effect)
                put("active", active?.wire() ?: JsonNull)
                put("now", now)
            }) as? JsonObject
            sentRecapWaiting = null
            true
        } ?: false
        // A2: the journal's Switch on or off for this life changes where its next records go:
        // decided again on this writer before any later capture is written (core's recap_form,
        // in the native writer).
        val switched = JournalScope.read(body)
        if (kind == "switch_on" && made && switched != null) {
            offsSaid.computeIfPresent(switched) { _, off -> off.takeIf { it >= job.turn } }
        }
        if ((kind == "switch_on" || kind == "switch_off") && switched == active) {
            activate(now)
        }
        return made
    }

    private fun readRecapSwitch(scope: JournalScope): Boolean? = safe {
        (recapCall("recap_switched", buildJsonObject { put("scope", scope.wire()) }) as JsonPrimitive).booleanOrNull
    }

    private fun flush(records: List<Captured>, now: Long) {
        val legacy = ArrayList<Captured>()
        var first = 0
        while (first < records.size) {
            val scope = records[first].scope
            val ordinary = records[first].ordinary
            var end = first + 1
            while (end < records.size && records[end].scope == scope && records[end].ordinary == ordinary) end++
            val group = records.subList(first, end)
            first = end
            val switched = when {
                !recapEnabled -> false
                ordinary -> false
                offHeld(scope) -> false
                scope == active -> (recapScope == scope).takeIf { formKnown }
                else -> readRecapSwitch(scope)
            }
            when (switched) {
                false -> legacy.addAll(group)
                null -> lost.addAndGet(group.count { it.data !is Listening.Position }.toLong())
                true -> {
                    val reported = safe {
                        recapCall("recap_append", buildJsonObject {
                            put("scope", scope.wire())
                            put("records", JsonArray(group.map { it.wire(recap = true) }))
                        }) as JsonObject
                    }
                    if (reported == null) {
                        lost.addAndGet(group.count { it.data !is Listening.Position }.toLong())
                        if (scope == active) {
                            retryActivation = true
                            recapWaiting = null
                            sentRecapWaiting = null
                        }
                    } else if (scope == active) recapWaiting = reported
                }
            }
        }
        val drops = (lost.get() - durableOffers).coerceAtLeast(0)
        if (records.isNotEmpty() && legacy.isEmpty() && drops == 0L && !retryWrites) return
        val answer = safe {
            call("append", buildJsonObject {
                put("active", active?.wire() ?: JsonNull)
                put("records", JsonArray(legacy.map { it.wire() }))
                put("lost", drops)
                put("now", now)
            })
        }
        if (answer == null) {
            retryWrites = true
            lost.addAndGet(legacy.count { it.data !is Listening.Position }.toLong())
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
        if (lastSentAt != 0L && now - lastSentAt < reportNanos) return
        lastSentAt = now
        lastSent = summary
        emit?.invoke(recordingEvent("events_waiting", summary))
    }

    private fun publishRecapWaiting() {
        val summary = recapWaiting ?: return
        if (active != current || summary == sentRecapWaiting) return
        if (sentRecapWaiting != null) recapReadRetried = false
        sentRecapWaiting = summary
        emit?.invoke(recordingEvent("recap_waiting", summary))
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
        val request = buildJsonObject {
            put("scope", scope.wire())
            put("song_id", songId)
        }
        val result = if (recapScope == scope) recapCall("recap_continuation", request) else call("continuation", request)
        (result as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(EventId::fromWire)
    }

    private fun recapCall(name: String, body: JsonObject): JsonElement = Core.nexusRecapJournal(buildJsonObject {
        put("root", root.path)
        put(name, body)
    })

    private fun call(name: String, body: JsonObject): JsonElement = port(buildJsonObject {
        put("root", root.path)
        put(name, body)
    })

    companion object {
        private const val CAPACITY = 256
        private const val ACTION_CAPACITY = 8192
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
