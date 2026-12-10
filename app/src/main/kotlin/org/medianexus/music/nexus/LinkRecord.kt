package org.medianexus.music.nexus

import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.medianexus.music.store.writeAtomically

@Serializable internal data class LinkEvent(val at: Long, val proc: Int, val line: Long = 0L, val text: String, val count: Int = 1, val last: Long = at)
@Serializable internal data class LinkBook(val form: Int = 1, val proc: Int = 0, val events: List<LinkEvent> = emptyList(), val dropped: Int = 0)

internal enum class LinkServiceEvent(val words: String) { CREATED("service created"), PLAYER_MADE("player made"), DESTROYED("service destroyed") }
internal enum class LinkServiceCause(val words: String) { PERSON("person"), CONTROLLER("controller connecting"), BROWSER("media browser connecting"), MEDIA_BUTTON("media button"), NOTIFICATION_BUTTON("notification button"), START_REQUEST("start request"), BIND("bind"), OTHER("other") }
internal enum class LinkEligSource(val words: String) { ACTIVITY("activity"), PLAY_INTENT("play intent"), PEER_PAUSE("peer-pause hold"), OFFLINE("offline"), ACCOUNT("account"), ROUTE("route"), PERMISSION("permission") }
internal enum class LinkQuietEvent(val words: String) { ARMED("quiet armed"), KEPT("quiet kept"), CLEARED("quiet cleared"), FIRED("quiet fired") }
internal enum class LinkOpenReason(val words: String) { ACTIVITY("activity"), PLAY("play"), PEER_PAUSE("peer-pause hold"), QUIET_GRACE("quiet grace"), SHARING_REFRESH("sharing refresh"), REPLY_HOLD("reply hold"), LEAVE_NOW("leave now"), OTHER("other") }
internal enum class LinkCloseWho(val words: String) { CORE("core"), PHONE("phone"), TRANSPORT("transport") }
internal enum class LinkCloseWhy(val words: String) { QUIET_EXPIRED("quiet expiry"), LEAVE_NOW("leave now"), INELIGIBLE("ineligible"), OFFLINE("offline"), NO_NETWORK("no network"), ROUTE("route"), PERMISSION("permission"), SESSION_FENCE("session fence"), PEER_CLOSE("socket end"), IO_RESET("socket reset"), PROTOCOL("malformed"), LOCAL_CANCEL("local cancel"), OPEN_TIMEOUT("open timeout"), SILENCE("silence"), CORE_CANCEL("core cancel") }
internal enum class LinkLeaving(val words: String) { WRITTEN("written"), NOT_WRITTEN("not written"), FAILED("failed"), NONE("none") }
internal enum class LinkRefuseWhy(val words: String) { OFFLINE("offline"), NO_NETWORK("no network"), LOCAL_PERMISSION("local permission"), NO_SESSION("no session"), STAY_AWAY("stay away"), RETIRED("retired"), INELIGIBLE("ineligible"), HTTP_REFUSED("http") }
internal enum class LinkAskStage(val words: String) { RECEIVED("received"), APPLIED("applied"), REFUSED("refused"), ANSWERED("answered") }
internal enum class LinkAskKind(val words: String) { LOOK("look"), ADOPT("adopt"), PLAY_THIS("play_this"), START("start"), TRANSPORT("transport"), VOLUME("volume"), QUEUE("queue"), OTHER("other") }
internal enum class LinkAskRefusal(val words: String) { CHANGED("changed"), BUSY("busy"), LATE("late"), INVALID("invalid"), CANNOT("cannot"), NOTHING("nothing"), NOT_HOST("not_host"), EMPTY("empty"), OTHER("other") }

internal class LinkRecord(stored: LinkBook?, since: Long, awake: Long) {
    val proc: Int = (stored?.proc ?: 0) + 1
    var book: LinkBook = (stored ?: LinkBook()).copy(proc = proc); private set
    private var lastSince = since; private var lastAwake = awake

    fun record(line: Long, text: String, at: Long, since: Long, awake: Long) {
        checkGap(at, since, awake); add(at, line, text)
    }

    fun wake(lateMs: Long, at: Long, since: Long, awake: Long): Boolean = checkGap(at, since, awake, lateMs)

    private fun checkGap(at: Long, since: Long, awake: Long, lateMs: Long = 0L): Boolean {
        val dSince = (since - lastSince).coerceAtLeast(0L); val dAwake = (awake - lastAwake).coerceAtLeast(0L)
        lastSince = since; lastAwake = awake
        val slept = (dSince - dAwake).coerceAtLeast(0L)
        val msg = when {
            lateMs >= GAP_LATE_MS && dAwake >= lateMs - GAP_SLACK_MS -> "gap: not run for ${span(dSince)} while phone awake (wake late ${span(lateMs)})"
            lateMs >= GAP_LATE_MS -> "gap: phone slept ${span(slept)} (wake late ${span(lateMs)}, awake ${span(dAwake)})"
            dSince >= GAP_SLEEP_MS && slept >= GAP_SLEEP_MS -> "gap: phone slept ${span(slept)} (awake ${span(dAwake)} in ${span(dSince)})"
            else -> return false
        }
        add(at, 0L, msg); return true
    }

    private fun add(at: Long, line: Long, raw: String) {
        val text = raw.take(MAX_CHARS); val events = book.events.toMutableList(); var dropped = book.dropped
        val prev = events.lastOrNull()
        if (prev != null && prev.proc == proc && prev.line == line && prev.text == text) events[events.lastIndex] = prev.copy(count = prev.count + 1, last = at)
        else { events += LinkEvent(at, proc, line, text); while (events.size > MAX_ENTRIES) { events.removeAt(0); dropped++ } }
        book = book.copy(events = events, dropped = dropped)
    }

    companion object {
        const val MAX_ENTRIES = 600; const val MAX_CHARS = 140
        const val GAP_LATE_MS = 5_000L; const val GAP_SLACK_MS = 2_000L; const val GAP_SLEEP_MS = 5_000L
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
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
            for (e in book.events) {
                append("  ").append(day.format(Instant.ofEpochMilli(e.at))).append(if (e.line > 0L) "  [p${e.proc} l${e.line}] " else "  [p${e.proc}] ").append(e.text)
                if (e.count > 1) append("  (${e.count} times, last ").append(time.format(Instant.ofEpochMilli(e.last))).append(')')
                appendLine()
            }
        }.trimEnd()
    }
}

internal class LinkLog(
    private val file: File,
    private val wall: () -> Long = System::currentTimeMillis,
    private val since: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val awake: () -> Long = android.os.SystemClock::uptimeMillis,
    run: ((Runnable) -> Unit)? = null,
) {
    private val thread: ScheduledExecutorService? = if (run == null) Executors.newSingleThreadScheduledExecutor { Thread(it, "link-record").apply { isDaemon = true } } else null
    private val submit: (Runnable) -> Unit = run ?: { task -> thread!!.execute(task) }
    private lateinit var record: LinkRecord
    private var pendingSave: ScheduledFuture<*>? = null; private var dirty = false

    init {
        val s = since(); val a = awake()
        post { record = LinkRecord(LinkRecord.decode(try { if (file.exists()) file.readText() else null } catch (_: IOException) { null }), s, a) }
    }

    private fun post(task: () -> Unit) { try { submit(Runnable { try { task() } catch (_: Throwable) {} }) } catch (_: Throwable) {} }
    private fun note(line: Long, text: String, flush: Boolean = false) {
        val w = wall(); val s = since(); val a = awake()
        post { record.record(line, text, w, s, a); markDirty(flush) }
    }
    private fun markDirty(flush: Boolean) {
        dirty = true
        if (flush || thread == null) { pendingSave?.cancel(false); pendingSave = null; flushNow() }
        else if (pendingSave == null) pendingSave = thread.schedule({ pendingSave = null; try { flushNow() } catch (_: Throwable) {} }, 1_500L, TimeUnit.MILLISECONDS)
    }
    private fun flushNow() { if (!dirty) return; dirty = false; try { writeAtomically(file, LinkRecord.encode(record.book).toByteArray()) } catch (_: IOException) {} }

    fun activity(started: Boolean, screenOn: Boolean, locked: Boolean) = note(0L, "activity ${if (started) "started" else "stopped"} (screen ${if (screenOn) "on" else "off"}, locked ${if (locked) "yes" else "no"})")
    fun service(event: LinkServiceEvent, cause: LinkServiceCause? = null) = note(0L, event.words + (cause?.let { " (${it.words})" } ?: ""), flush = event == LinkServiceEvent.DESTROYED)
    fun eligibility(source: LinkEligSource, on: Boolean) = note(0L, "eligibility ${source.words}: ${if (on) "on" else "off"}", flush = (source == LinkEligSource.OFFLINE && on) || (source == LinkEligSource.ACCOUNT && !on))
    fun quiet(event: LinkQuietEvent, source: LinkEligSource? = null, lateMs: Long? = null) = note(0L, event.words + (lateMs?.let { " (late ${LinkRecord.spanMs(it)})" } ?: source?.let { " (${it.words})" } ?: ""), flush = event == LinkQuietEvent.FIRED)
    fun lineAsked(line: Long) = note(line, "asked")
    fun lineOpened(line: Long, reason: LinkOpenReason) = note(line, "opened (by ${reason.words})")
    fun lineReady(line: Long) = note(line, "ready")
    fun lineClosed(line: Long, who: LinkCloseWho, why: LinkCloseWhy, leaving: LinkLeaving, silenceMs: Long? = null) = note(line, "closed (${who.words}: ${why.words}, leaving=${leaving.words}${silenceMs?.let { ", quiet ${LinkRecord.span(it)}" } ?: ""})", flush = true)
    fun retryScheduled(line: Long, delayMs: Long) = note(line, "retry scheduled (next wake ${LinkRecord.spanMs(delayMs)})")
    fun retryRefused(line: Long, why: LinkRefuseWhy, httpStatus: Int? = null) = note(line, "retry refused (${why.words}${httpStatus?.let { " $it" } ?: ""})")
    fun peerAsk(line: Long, stage: LinkAskStage, kind: LinkAskKind, refusal: LinkAskRefusal? = null) = note(line, "peer ask ${stage.words} (${kind.words}${refusal?.let { ": ${it.words}" } ?: ""})")
    fun wake(lateMs: Long) { val w = wall(); val s = since(); val a = awake(); post { if (record.wake(lateMs, w, s, a)) markDirty(flush = true) } }
    fun section(): String { val done = CompletableFuture<String>(); post { flushNow(); done.complete(LinkRecord.section(record.book)) }; return try { done.get(2, TimeUnit.SECONDS) } catch (_: Exception) { "Linking line: the record could not be read just now." } }
    internal fun book(): LinkBook { val done = CompletableFuture<LinkBook>(); post { done.complete(record.book) }; return done.get(2, TimeUnit.SECONDS) }
}
