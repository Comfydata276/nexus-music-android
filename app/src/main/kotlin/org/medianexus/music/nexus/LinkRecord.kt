package org.medianexus.music.nexus

import java.io.File; import java.io.IOException; import java.time.*
import java.time.format.DateTimeFormatter; import java.util.concurrent.*
import java.util.concurrent.atomic.*; import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json; import org.medianexus.music.store.writeAtomically

@Serializable
internal data class LinkEvent(val at: Long, val mono: Long = 0L, val seq: Long = 0L, val proc: Int, val line: Long = 0L, val text: String, val count: Int = 1, val last: Long = at)

@Serializable
internal data class LinkBook(val form: Int = LinkRecord.FORM, val proc: Int = 0, val events: List<LinkEvent> = emptyList(), val dropped: Int = 0)

internal enum class LinkBindKind(val words: String) { MEDIA3("media3"), BROWSER("browser"), OTHER("other") }
internal enum class LinkStartKind(val words: String) { MEDIA_BUTTON("media button"), START_REQUEST("start request"), NOTIFICATION_BUTTON("notification button"), OTHER("other") }
internal enum class LinkEligSource(val words: String) { PLAY_INTENT("play intent"), PEER_PAUSE("peer-pause hold"), OFFLINE("offline"), ACCOUNT("account"), ROUTE("route"), PERMISSION("permission") }
internal enum class LinkCloseWho(val words: String) { CORE_CANCEL("core cancel"), LOCAL_CANCEL("local cancel"), TRANSPORT_END("transport end"), TRANSPORT_RESET("transport reset"), PROTOCOL("malformed") }
internal enum class LinkWriteResult(val words: String) { WRITTEN("written"), NOT_ATTEMPTED("not attempted"), FAILED("failed"), NONE("none") }
internal enum class LinkRefuseWhy(val words: String) { NO_NETWORK("no network"), LOCAL_PERMISSION("local permission"), NO_SESSION("no session"), STAY_AWAY("stay away"), RETIRED("retired"), NOT_ALLOWED("not allowed"), HTTP("http") }

internal class LinkRecord(stored: LinkBook?) {
    private val valid = stored?.takeIf { it.form == FORM }
    val proc: Int = (valid?.proc ?: 0) + 1
    private val events = ArrayList<LinkEvent>()
    private var dropped: Int = valid?.dropped?.coerceAtLeast(0) ?: 0
    private val openedAt = LinkedHashMap<Long, Long>()
    private val leavingRes = LinkedHashMap<Long, LinkWriteResult>()
    private var lastMono: Long? = null; private var lastAwake: Long? = null

    init {
        if (valid != null) {
            for (e in valid.events) if (isValidRow(e)) events.add(e) else dropped++
            while (events.size > MAX_ENTRIES) { events.removeAt(0); dropped++ }
        }
    }

    val book: LinkBook get() = LinkBook(FORM, proc, events.toList(), dropped)

    fun record(line: Long, text: String, at: Long, mono: Long, seq: Long, awake: Long) {
        insert(LinkEvent(at, mono, seq, proc, line, text.take(MAX_CHARS)))
        advanceClock(mono, awake)
    }
    fun opened(line: Long, at: Long, mono: Long, seq: Long, awake: Long) { remember(openedAt, line, mono); record(line, "opened", at, mono, seq, awake) }
    fun leavingWrite(line: Long, res: LinkWriteResult, at: Long, mono: Long, seq: Long, awake: Long) { remember(leavingRes, line, res); record(line, "leaving write: ${res.words}", at, mono, seq, awake) }

    fun closed(line: Long, who: LinkCloseWho, at: Long, mono: Long, seq: Long, awake: Long) {
        val tail = events.lastOrNull()
        if (who == LinkCloseWho.LOCAL_CANCEL && tail != null && tail.proc == proc && tail.line == line && tail.text.startsWith("closed (core cancel,")) return
        if (who == LinkCloseWho.CORE_CANCEL && tail != null && tail.proc == proc && tail.line == line && tail.text.startsWith("closed (local cancel,")) events.removeAt(events.lastIndex)
        val openSpan = openedAt[line]?.let { ", open ${spanMs((mono - it).coerceAtLeast(0L))}" } ?: ""
        val leaving = (leavingRes[line] ?: LinkWriteResult.NONE).words
        val cause = if (who == LinkCloseWho.CORE_CANCEL) "core cancel, cause not known here" else who.words
        record(line, "closed ($cause, leaving=$leaving$openSpan)", at, mono, seq, awake)
    }

    fun wake(lateMs: Long, replaced: Boolean, at: Long, mono: Long, seq: Long, awake: Long) {
        if (lateMs < WAKE_LOG_MS) return
        val dElapsed = lastMono?.let { (mono - it).coerceAtLeast(0L) } ?: 0L
        val dAwake = lastAwake?.let { (awake - it).coerceAtLeast(0L) } ?: 0L
        advanceClock(mono, awake)
        insert(LinkEvent(at, mono, seq, proc, 0L, "${if (replaced) "wake replaced late" else "wake late"} ${spanMs(lateMs)} (since prev: elapsed ${spanMs(dElapsed)}, awake ${spanMs(dAwake)})"))
    }

    private fun advanceClock(mono: Long, awake: Long) { if (lastMono == null || mono >= lastMono!!) { lastMono = mono; lastAwake = awake } }
    private fun <V> remember(map: LinkedHashMap<Long, V>, k: Long, v: V) { map[k] = v; while (map.size > 32) map.remove(map.keys.first()) }
    private fun afterOrEq(a: LinkEvent, b: LinkEvent) = a.proc < b.proc || (a.proc == b.proc && (a.mono < b.mono || (a.mono == b.mono && a.seq <= b.seq)))

    private fun insert(item: LinkEvent) {
        var i = events.size
        while (i > 0 && !afterOrEq(events[i - 1], item)) i--
        if (i > 0 && events[i - 1].proc == item.proc && events[i - 1].line == item.line && events[i - 1].text == item.text) {
            events[i - 1] = events[i - 1].copy(count = events[i - 1].count + 1, last = maxOf(events[i - 1].last, item.at))
        } else {
            events.add(i, item); while (events.size > MAX_ENTRIES) { events.removeAt(0); dropped++ }
        }
    }

    companion object {
        const val FORM = 2; const val MAX_ENTRIES = 600; const val MAX_CHARS = 140
        const val WAKE_LOG_MS = 500L; const val QUEUE_CAPACITY = 256; const val SAVE_INTERVAL_MS = 30_000L
        private val VALID_ROW = Regex("""^(activity |service |eligibility |quiet |asked |opened$|ready$|closed |leaving write: |open refused |status: |wake |ask reached the app |reply handed to send |frame write: |\d+ entries dropped$)[a-zA-Z0-9 _:,()=+\-.]*$""")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        fun isValidRow(e: LinkEvent): Boolean = e.proc >= 1 && e.line >= 0L && e.count >= 1 && e.text.length in 1..MAX_CHARS && VALID_ROW.matches(e.text)
        fun encode(book: LinkBook): String = json.encodeToString(LinkBook.serializer(), book)
        fun decode(text: String?): LinkBook? = if (text.isNullOrBlank()) null else runCatching { json.decodeFromString(LinkBook.serializer(), text) }.getOrNull()
        fun span(ms: Long): String { val s = (ms.coerceAtLeast(0L) + 500L) / 1000L; return when { s < 60 -> "$s s"; s < 3600 -> "${s / 60} min ${s % 60} s"; else -> "${s / 3600} h ${(s % 3600) / 60} min" } }
        fun spanMs(ms: Long): String = if (ms < 1_000L) "${ms.coerceAtLeast(0L)} ms" else span(ms)
        fun section(book: LinkBook, zone: ZoneId = ZoneId.systemDefault()): String = buildString {
            val day = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone)
            val time = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(zone)
            appendLine("Linking line (kept on this phone, not sent; the phone's local time):")
            if (book.dropped > 0) appendLine("  (${book.dropped} earlier lines not kept)")
            if (book.events.isEmpty()) appendLine("  (nothing yet)")
            for (e in book.events.sortedWith(compareBy<LinkEvent> { it.proc }.thenBy { it.mono }.thenBy { it.seq })) {
                append("  ").append(day.format(Instant.ofEpochMilli(e.at))).append(if (e.line > 0L) "  [p${e.proc} l${e.line}] " else "  [p${e.proc}] ").append(e.text)
                if (e.count > 1) append("  (${e.count} times, last ").append(time.format(Instant.ofEpochMilli(e.last))).append(')')
                appendLine()
            }
        }.trimEnd()
    }
}

internal open class LinkLog(
    private val file: File, private val wall: () -> Long = System::currentTimeMillis,
    private val since: () -> Long = android.os.SystemClock::elapsedRealtime, private val awake: () -> Long = android.os.SystemClock::uptimeMillis,
    private val screenState: () -> Pair<Boolean?, Boolean?> = { null to null }, private val inline: Boolean = false, private val onSave: () -> Unit = {},
) {
    private val queue = ArrayBlockingQueue<() -> Unit>(LinkRecord.QUEUE_CAPACITY)
    private val overflow = AtomicLong(0L); private val seqGen = AtomicLong(0L); private val started = AtomicBoolean(false)
    private var record: LinkRecord? = null; private var dirty = false; private var lastSaveMono = Long.MIN_VALUE

    private fun startIfNeeded() { if (!inline && started.compareAndSet(false, true)) Thread(::loop, "link-record").apply { isDaemon = true; uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ -> } }.start() }
    private fun ensureLoaded(): LinkRecord = record ?: LinkRecord(LinkRecord.decode(try { if (file.exists()) file.readText() else null } catch (_: IOException) { null })).also { record = it }

    private fun loop() {
        while (true) {
            try {
                val wait = if (lastSaveMono == Long.MIN_VALUE) LinkRecord.SAVE_INTERVAL_MS else (LinkRecord.SAVE_INTERVAL_MS - (since() - lastSaveMono)).coerceAtLeast(1L)
                val first = if (dirty) queue.poll(wait, TimeUnit.MILLISECONDS) else queue.take()
                if (first != null) { safely(first); var n = 0; while (n++ < LinkRecord.QUEUE_CAPACITY) safely(queue.poll() ?: break) }
                drainOverflow()
                if (dirty && (lastSaveMono == Long.MIN_VALUE || since() - lastSaveMono >= LinkRecord.SAVE_INTERVAL_MS)) saveNow()
            } catch (_: InterruptedException) { return } catch (_: Throwable) {}
        }
    }

    private fun drainOverflow() { val lost = overflow.getAndSet(0L); if (lost > 0L) { ensureLoaded().record(0L, "$lost entries dropped", wall(), since(), seqGen.incrementAndGet(), awake()); dirty = true } }
    private fun saveNow() { val r = ensureLoaded(); try { writeAtomically(file, LinkRecord.encode(r.book).toByteArray()); dirty = false; lastSaveMono = since(); onSave() } catch (_: IOException) {} }
    private inline fun safely(block: () -> Unit) { try { block() } catch (_: Throwable) {} }

    private fun stamp(op: (LinkRecord, Long, Long, Long, Long) -> Unit): Unit = safely {
        val w = wall(); val m = since(); val a = awake(); val s = seqGen.incrementAndGet()
        if (inline) { drainOverflow(); op(ensureLoaded(), w, m, s, a); dirty = true; if (lastSaveMono == Long.MIN_VALUE || since() - lastSaveMono >= LinkRecord.SAVE_INTERVAL_MS) saveNow(); return }
        startIfNeeded()
        if (!queue.offer { op(ensureLoaded(), w, m, s, a); dirty = true }) overflow.incrementAndGet()
    }

    private fun post(line: Long, text: () -> String) = stamp { r, w, m, s, a -> r.record(line, text(), w, m, s, a) }
    private fun yn(v: Boolean) = if (v) "yes" else "no"
    private fun askKind(s: String?) = when (s) { "look", "adopt", "play_this", "start", "transport", "volume", "queue" -> s; else -> "other" }
    private fun refusalWord(s: String?) = when (s) { null -> null; "changed", "busy", "late", "invalid", "cannot", "nothing", "not_host", "empty" -> s; else -> "other" }

    open fun activity(started: Boolean) = stamp { r, w, m, s, a ->
        val (scr, lck) = try { screenState() } catch (_: Throwable) { null to null }
        r.record(0L, "activity ${if (started) "started" else "stopped"} (screen ${when (scr) { true -> "on"; false -> "off"; null -> "unknown" }}, locked ${when (lck) { true -> "yes"; false -> "no"; null -> "unknown" }})", w, m, s, a)
    }
    open fun service(created: Boolean) = post(0L) { if (created) "service created" else "service destroyed" }
    open fun serviceBound(front: Boolean, kind: LinkBindKind) = post(0L) { "service bound (front=${yn(front)}, ${kind.words})" }
    open fun serviceStarted(kind: LinkStartKind) = post(0L) { "service started (${kind.words})" }
    open fun eligibility(source: LinkEligSource, on: Boolean) = post(0L) { "eligibility ${source.words}: ${if (on) "on" else "off"}" }
    open fun quiet(armed: Boolean) = post(0L) { if (armed) "quiet armed" else "quiet cleared" }
    open fun lineAsked(line: Long, front: Boolean, playing: Boolean, quiet: Boolean, held: Boolean, paused: Boolean) = post(line) { "asked (front=${yn(front)}, playing=${yn(playing)}, quiet=${yn(quiet)}, held=${yn(held)}, paused=${yn(paused)})" }
    open fun lineOpened(line: Long) = stamp { r, w, m, s, a -> r.opened(line, w, m, s, a) }
    open fun lineReady(line: Long) = post(line) { "ready" }
    open fun leavingWrite(line: Long, res: LinkWriteResult) = stamp { r, w, m, s, a -> r.leavingWrite(line, res, w, m, s, a) }
    open fun lineClosed(line: Long, who: LinkCloseWho) = stamp { r, w, m, s, a -> r.closed(line, who, w, m, s, a) }
    open fun openRefused(line: Long, why: LinkRefuseWhy, httpStatus: Int? = null) = post(line) { "open refused (${why.words}${httpStatus?.let { " $it" } ?: ""})" }
    open fun lineStatus(raw: String?) = post(0L) { "status: ${when (raw) { "disabled", "unsupported", "offline", "away", "opening", "ready", "unavailable", "reopening" -> raw; else -> "other" }}" }
    open fun wakeDeadline(inMs: Long) = post(0L) { "wake deadline in ${LinkRecord.spanMs(inMs)}" }
    open fun wake(lateMs: Long, replaced: Boolean = false) = stamp { r, w, m, s, a -> r.wake(lateMs, replaced, w, m, s, a) }
    open fun askReached(line: Long, kind: String?) = post(line) { "ask reached the app (${askKind(kind)})" }
    open fun replyHanded(line: Long, kind: String?, outcome: String?, refusal: String? = null) = stamp { r, w, m, s, a ->
        val out = when (outcome) { "applied", "look", "refused" -> outcome; else -> return@stamp }
        r.record(line, "reply handed to send (${askKind(kind)}, $out${refusalWord(refusal)?.let { ": $it" } ?: ""})", w, m, s, a)
    }
    open fun frameWrite(line: Long, res: LinkWriteResult) = post(line) { "frame write: ${res.words}" }

    open fun section(): String {
        if (inline) { drainOverflow(); val r = ensureLoaded(); if (dirty) saveNow(); return LinkRecord.section(r.book) }
        val done = CompletableFuture<String>(); startIfNeeded()
        if (!queue.offer({ drainOverflow(); val r = ensureLoaded(); done.complete(LinkRecord.section(r.book)); if (dirty) saveNow() }, 2, TimeUnit.SECONDS)) return "Linking line: the record is busy just now."
        return try { done.get(2, TimeUnit.SECONDS) } catch (_: Exception) { "Linking line: the record could not be read just now." }
    }
    internal fun book(): LinkBook {
        if (inline) { drainOverflow(); return ensureLoaded().book }
        val done = CompletableFuture<LinkBook>(); startIfNeeded()
        return if (queue.offer({ drainOverflow(); done.complete(ensureLoaded().book) }, 2, TimeUnit.SECONDS)) try { done.get(2, TimeUnit.SECONDS) } catch (_: Exception) { LinkBook() } else LinkBook()
    }
}
