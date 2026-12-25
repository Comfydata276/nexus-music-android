package org.medianexus.music.playback

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One thing seen, in words: when first and last, and how many times. */
@Serializable
internal data class CarEvent(val at: Long, val text: String, val count: Int = 1, val last: Long = at)

/**
 * One car session as [CarPresence] saw it: from Android Auto saying the phone is in the car to
 * its saying it is not. `ended` null is a session still open; `unseen` one whose end the app
 * never saw, because its process stopped during it (`ended` is then the last moment the app
 * was seen running).
 */
@Serializable
internal data class CarSession(
    val began: Long,
    val ended: Long? = null,
    val unseen: Boolean = false,
    val events: List<CarEvent> = emptyList(),
    val dropped: Int = 0,
    val clientSeen: Boolean = false,
    val rootAsked: Boolean = false,
    val silenceNoted: Boolean = false,
    val folders: Int = 0,
    val artwork: Int = 0,
)

/** What is kept on the phone, as one file. Times are the wall clock's, in milliseconds. */
@Serializable
internal data class CarBook(
    val form: Int = 1,
    /** Oldest first, at most [CarRecord.SESSIONS]. */
    val sessions: List<CarSession> = emptyList(),
    /** What a car app did with no car session open, latest last, at most [CarRecord.OUTSIDE]. */
    val outside: List<CarEvent> = emptyList(),
    val outsideDropped: Int = 0,
    /** The last update Android put in place, and when the person first opened the app after it. */
    val replacedAt: Long? = null,
    val replacedTo: String? = null,
    val openedAt: Long? = null,
    /** The last moment the app was seen running during a car session. */
    val alive: Long? = null,
    /** The last time Android ended the app for not answering, of those told here already. */
    val notAnswering: Long? = null,
)

/**
 * The car record (P77): what happened between the phone and a car, kept on the phone across
 * restarts of the app and shown in plain words in the Diagnostics export, so that after a
 * drive where the car would not show the library the phone can say what it saw.
 *
 * Plain state, no Android: [CarLog] owns the file and the clocks' sources. Nothing
 * identifying goes in: package names, kinds and reasons, counts and times, never a title, a
 * name, an account or an address. Every text here is made in this class from those.
 *
 * `wall` is the wall clock (for the times shown); `since` is time since boot, sleep included
 * (`elapsedRealtime`); `awake` is time the phone was awake (`uptimeMillis`). The two last
 * tell a phone that slept from an app that was not let run (frozen) while the phone was awake.
 */
internal class CarRecord(
    stored: CarBook?,
    private val wall: () -> Long,
    private val since: () -> Long,
    private val awake: () -> Long,
    private val silenceAfterMs: Long = SILENCE_MS,
) {
    var book: CarBook = stored ?: CarBook()
        private set

    private var processStartedSince: Long? = null
    private var processStartedWall: Long? = null
    private var cause: String? = null
    private var sessionBeganSince: Long? = null
    private var lastTick: Pair<Long, Long>? = null
    private var aliveSaved = 0L
    private val liveCarClients = HashMap<String, Int>()
    /** Unattached car-app connections and asks seen outside a session: if a session begins within
     *  [PRE_SESSION_MS], they belong to that session rather than to none. */
    private val recentClients = HashMap<String, Long>()
    private val recentAsks = HashMap<String, Long>()
    private var askedInProcess = false
    private var proofTold = false
    /** When (awake time) the main thread was asked for a sign of life it hasn't given yet. */
    private var mainAsked: Long? = null
    private var mainSilent = false

    init {
        // A session left open by a process that stopped during it: the app did not see its end.
        val last = book.sessions.lastOrNull()
        if (last != null && last.ended == null) {
            val end = maxOf(last.began, book.alive ?: last.began)
            book = book.copy(sessions = book.sessions.dropLast(1) + last.copy(ended = end, unseen = true))
        }
    }

    private val open: CarSession? get() = book.sessions.lastOrNull()?.takeIf { it.ended == null }

    /** The process this record lives in started at `startedSince` (time since boot). */
    fun processBegan(startedSince: Long): Boolean {
        processStartedSince = startedSince
        processStartedWall = wall() - (since() - startedSince).coerceAtLeast(0)
        return false
    }

    /**
     * Something asked for the app: the first to ask within [COLD_MS] of the process starting
     * is what started it; one that asks later says the process was started by something else.
     * Only the first counts.
     */
    fun cause(by: String): Boolean {
        if (cause != null) return false
        val started = processStartedSince ?: return false
        val cold = since() - started < COLD_MS
        cause = if (cold) by else "something else (not a car app, a media button or the person)"
        add("the app's process started at ${clock(processStartedWall ?: wall())}, by $cause")
        return true
    }

    /** Android Auto's answer, as [CarPresence] has it: in the car or not. */
    fun car(connected: Boolean): Boolean {
        val now = wall()
        val current = open
        if (connected) {
            if (current != null) return false
            val nowSince = since()
            sessionBeganSince = nowSince
            lastTick = nowSince to awake()
            val firsts = ArrayList<CarEvent>()
            val running = processStartedSince?.let { nowSince - it }
            firsts += CarEvent(now, "car session began" + (running?.let { "; the app's process had been running ${span(it)}" + (cause?.let { c -> ", started by $c" } ?: "") } ?: ""))
            if (book.replacedAt != null && book.openedAt == null) {
                firsts += CarEvent(now, "the app has not been opened since Android put ${book.replacedTo ?: "an update"} in place at ${clock(book.replacedAt!!)}")
            }
            // Connected before the session, as far as the player knows. A stale legacy connection
            // from an earlier drive does not count as this session's, since older connections never
            // report disconnect; one that connected or asked within PRE_SESSION_MS does.
            val recent = recentClients.filterValues { nowSince - it <= PRE_SESSION_MS }.keys.sorted()
            val asked = recentAsks.filterValues { nowSince - it <= PRE_SESSION_MS }.keys.sorted()
            recentClients.clear()
            recentAsks.clear()
            val already = liveCarClients.filterValues { it > 0 }.keys.sorted()
            if (already.isNotEmpty()) firsts += CarEvent(now, "connected before it began, and not known to have gone (an older connection may never say): ${already.joinToString()}")
            if (already.isEmpty() && asked.isNotEmpty()) firsts += CarEvent(now, "first car app to connect or ask: ${asked.first()}, 0 s into the session")
            val session = CarSession(
                began = now,
                events = firsts,
                clientSeen = recent.isNotEmpty() || asked.isNotEmpty(),
                rootAsked = asked.isNotEmpty(),
            )
            book = book.copy(sessions = (book.sessions + session).takeLast(SESSIONS), alive = now)
            return true
        }
        if (current == null) return false
        silenceCheck(ending = true)
        val after = open ?: return true
        val ended = after.copy(ended = now, events = after.events + CarEvent(now, "car session ended after ${span(now - after.began)}"))
        book = book.copy(sessions = book.sessions.dropLast(1) + ended, alive = now)
        sessionBeganSince = null
        lastTick = null
        return true
    }

    /** A car app (or, during a session, any app) asked to connect to the player; `outcome` is
     *  what it was told, in words ("let in", "refused: …"). */
    fun client(pkg: String, outcome: String, car: Boolean, refused: Boolean): Boolean {
        if (!car && !(refused || open != null)) return false
        if (car && !refused) {
            liveCarClients[pkg] = (liveCarClients[pkg] ?: 0) + 1
            if (open == null) recentClients[pkg] = since()
        }
        add("connection from $pkg: $outcome")
        if (car && !refused) firstClient(pkg)
        return true
    }

    /** A connected app has gone. */
    fun clientGone(pkg: String, car: Boolean, legacyTransport: Boolean = false): Boolean {
        var left = 0
        if (car) {
            left = (liveCarClients[pkg] ?: 0) - 1
            if (left <= 0) {
                liveCarClients.remove(pkg)
                recentClients.remove(pkg)
                recentAsks.remove(pkg)
            } else {
                liveCarClients[pkg] = left
            }
        }
        if (!car) return false
        if (open == null) return false
        add(if (legacyTransport && left > 0) "$pkg legacy transport controller removed ($left still connected)" else "$pkg disconnected")
        return true
    }

    /** The library's top folder asked for, and answered at once with it. */
    fun root(pkg: String, car: Boolean): Boolean {
        if (!car && open == null) return false
        add("the library's top folder asked for by $pkg: answered with it")
        val current = open
        if (car && current == null) recentAsks[pkg] = since()
        if (car && current != null && !current.rootAsked) replaceOpen(current.copy(rootAsked = true))
        if (car) firstClient(pkg)
        return true
    }

    /** A folder's contents asked for and answered: `items` when answered with a list,
     *  `error` (a kind, in words) when not. The first [FIRST_FOLDERS] of a session one by one. */
    fun folder(pkg: String, kind: String, ms: Long, items: Int?, error: String?, car: Boolean, gaveUp: Boolean = false, waits: String? = null): Boolean {
        val current = open
        if (current == null) {
            if (car) recentAsks[pkg] = since()
            if (!car || (error == null && !gaveUp)) return false
            add("folder $kind asked for by $pkg: " + (if (gaveUp) GAVE_UP else "an error ($error)"))
            waits?.let { add("  its slowest call: $it", merge = false) }
            return true
        }
        val answer = if (gaveUp) "$GAVE_UP, after $ms ms" else "answered with " + (if (error != null) "an error ($error)" else "${items ?: 0} entries") + " in $ms ms"
        if (current.folders < FIRST_FOLDERS) {
            add("folder $kind asked for by $pkg: $answer", merge = false)
            waits?.let { add("  its slowest call: $it", merge = false) }
        } else {
            add(if (error != null) "later folders answered with an error ($error)" else if (gaveUp) "later folders $GAVE_UP" else "later folders answered (each not kept)")
        }
        open?.let { replaceOpen(it.copy(folders = it.folders + 1, rootAsked = it.rootAsked || car)) }
        if (car) firstClient(pkg)
        return true
    }

    /** A car's artwork asked for in a session: given or not after `ms`, and the fetch it waited
     *  on. The first [FIRST_FOLDERS] of a session one by one; later ones counted by what came of them. */
    fun artwork(pkg: String, ms: Long, given: Boolean, waits: String?): Boolean {
        val current = open
        if (current == null) {
            recentAsks[pkg] = since()
            return false
        }
        if (current.artwork < FIRST_FOLDERS) {
            add("artwork asked for by $pkg: ${if (given) "given" else "not given"} in $ms ms", merge = false)
            waits?.let { add("  its fetch: $it", merge = false) }
        } else {
            add("later artwork ${if (given) "given" else "not given"} (each not kept)")
        }
        open?.let { replaceOpen(it.copy(artwork = it.artwork + 1, rootAsked = true)) }
        firstClient(pkg)
        return true
    }

    /** The car's first ask in this process: whether the music login was proven by then (null: no
     *  one signed in), and its first proving request, if that is known yet. Once per process. */
    fun firstAsk(proven: Boolean?, proof: String?): Boolean {
        if (askedInProcess) return false
        askedInProcess = true
        proofTold = proof != null
        add(
            when (proven) {
                null -> "at the car's first ask in this process no one was signed in"
                true -> "at the car's first ask in this process the music login was already proven (first proving request: ${proof ?: "not seen"})"
                false -> "at the car's first ask in this process the music login was NOT yet proven: requests to the music server go one at a time until it is"
            },
            merge = false,
        )
        return true
    }

    /** The music login's first proving request in this process, once known, if the car has asked. */
    fun proof(words: String): Boolean {
        if (!askedInProcess || proofTold) return false
        proofTold = true
        add("the music login proven in this process by its first proving request: $words", merge = false)
        return true
    }

    /** An error said to a car app on its screen: its kind, in words. */
    fun errorGiven(pkg: String, kind: String): Boolean {
        add("error shown by $pkg: $kind")
        return true
    }

    /** To be asked at each beat: whether to ask the main thread for a sign of life now. Not while
     *  the last one is still to come: the time counts from the first that got no answer. */
    fun askMain(): Boolean {
        if (mainAsked != null) return false
        mainAsked = awake()
        return true
    }

    /** The main thread gave its sign of life. Said only if its silence was. */
    fun mainAnswered(): Boolean {
        val asked = mainAsked ?: return false
        mainAsked = null
        if (!mainSilent) return false
        mainSilent = false
        add("$MAIN_BACK ${span(awake() - asked)}", always = MAIN_BACK)
        return true
    }

    /** At a beat: the main thread has not answered since the last one. A beat that came `late`
     *  says nothing of it, as the whole app was not let run: the time counts anew. */
    private fun mainCheck(late: Boolean): Boolean {
        val asked = mainAsked ?: return false
        if (mainSilent) return false
        if (late) {
            mainAsked = awake()
            return false
        }
        val silent = awake() - asked
        if (silent < TICK_MS - TICK_SLACK_MS) return false
        mainSilent = true
        add("$MAIN_SILENT ${span(silent)} (what a car asks waits for it)", always = MAIN_SILENT)
        return true
    }

    /**
     * Android ended the app at each of these `times` because it did not answer. Each is told
     * once: in the car session it cut short, if the app was in one, or else with what happened
     * outside a session.
     */
    fun endedForNotAnswering(times: List<Long>): Boolean {
        val told = book.notAnswering
        val fresh = times.filter { told == null || it > told }.sorted()
        if (fresh.isEmpty()) return false
        for (at in fresh) {
            val event = CarEvent(at, "Android ended the app because it did not answer")
            val index = book.sessions.indexOfLast { it.unseen && at >= it.began && at <= (it.ended ?: it.began) + UNSEEN_MS }
            if (index >= 0) {
                val session = book.sessions[index]
                book = book.copy(sessions = book.sessions.toMutableList().also { it[index] = session.copy(events = session.events + event) })
            } else {
                val events = (book.outside + event).sortedBy { it.last }
                val over = (events.size - OUTSIDE).coerceAtLeast(0)
                book = book.copy(outside = events.drop(over), outsideDropped = book.outsideDropped + over)
            }
        }
        book = book.copy(notAnswering = fresh.last())
        return true
    }

    /** Android put a new version of the app in place. */
    fun replaced(version: String): Boolean {
        val now = wall()
        book = book.copy(replacedAt = now, replacedTo = version, openedAt = null)
        add("Android put $version in place (an update)")
        return true
    }

    /** The person brought the app's screen up. */
    fun opened(): Boolean {
        if (book.replacedAt == null || book.openedAt != null) return false
        val now = wall()
        book = book.copy(openedAt = now)
        add("the app opened by the person, the first time since the update")
        return true
    }

    /**
     * The beat, every few seconds while a session is open. Says whether to write the file:
     * at once for something noted, and every [ALIVE_EVERY_MS] for the moment last seen alive.
     */
    fun tick(): Boolean {
        if (open == null) return false
        var changed = false
        val nowSince = since()
        val nowAwake = awake()
        val late = lastTick?.let { nowSince - it.first >= GAP_MS } == true
        lastTick?.let { (beforeSince, beforeAwake) ->
            val gap = nowSince - beforeSince
            if (gap >= GAP_MS) {
                val awakeFor = nowAwake - beforeAwake
                if (awakeFor >= GAP_MS - TICK_SLACK_MS) add("$HELD_BACK ${span(gap)} while the phone was awake (Android froze or held it back)", always = HELD_BACK)
                else add("the phone slept for about ${span(gap - awakeFor)}")
                changed = true
            }
        }
        lastTick = nowSince to nowAwake
        if (mainCheck(late)) changed = true
        if (silenceCheck(ending = false)) changed = true
        val now = wall()
        book = book.copy(alive = now)
        if (now - aliveSaved >= ALIVE_EVERY_MS) changed = true
        if (changed) aliveSaved = now
        return changed
    }

    /** The important line: in the car for [silenceAfterMs] and no car app has connected to
     *  us or asked for the library. Seen at the beat, or as the session ends if the app was
     *  not let run meanwhile. */
    private fun silenceCheck(ending: Boolean): Boolean {
        val current = open ?: return false
        if (current.silenceNoted || current.clientSeen || current.rootAsked) return false
        val inFor = sessionBeganSince?.let { since() - it } ?: return false
        if (inFor < silenceAfterMs && !ending) return false
        val words = if (ending && inFor < silenceAfterMs) "the car session ended after ${span(inFor)} and no car app had connected to Nexus Music or asked for its library in it"
        else "in the car for ${span(silenceAfterMs)} and no car app has connected to Nexus Music or asked for its library in this session (seen ${span(inFor)} in)"
        add(words)
        open?.let { replaceOpen(it.copy(silenceNoted = true)) }
        return true
    }

    private fun firstClient(pkg: String) {
        val current = open ?: return
        if (current.clientSeen) return
        val inFor = wall() - current.began
        add("first car app to connect or ask: $pkg, ${span(inFor)} into the session", merge = false)
        open?.let { replaceOpen(it.copy(clientSeen = true)) }
    }

    private fun replaceOpen(session: CarSession) {
        book = book.copy(sessions = book.sessions.dropLast(1) + session)
    }

    /**
     * Adds `text` to the open session, or to the outside list; the same words again add to
     * the count of the line already there (unless `merge` is off).
     *
     * A session that is full only counts what comes after, but for a line that is never thrown
     * away: `always` is how every line of its sort begins. The first [ALWAYS] of a sort have room
     * of their own, and a later one adds to the count of the last of them.
     */
    private fun add(text: String, merge: Boolean = true, always: String? = null) {
        val line = text.take(MOST_CHARS)
        val now = wall()
        val current = open
        if (current != null) {
            var index = if (merge) current.events.indexOfFirst { it.text == line } else -1
            val ofItsSort = if (always == null) 0 else current.events.count { it.text.startsWith(always) }
            if (index < 0 && always != null && current.events.size >= EVENTS && ofItsSort >= ALWAYS) index = current.events.indexOfLast { it.text.startsWith(always) }
            val events = current.events.toMutableList()
            var dropped = current.dropped
            if (index >= 0) {
                val was = events[index]
                events[index] = was.copy(count = was.count + 1, last = now)
            } else if (events.size < EVENTS || always != null) {
                events += CarEvent(now, line)
            } else {
                dropped++
            }
            replaceOpen(current.copy(events = events, dropped = dropped))
        } else {
            val events = book.outside.toMutableList()
            val index = events.indexOfFirst { it.text == line }
            var dropped = book.outsideDropped
            if (index >= 0) {
                val was = events.removeAt(index)
                events += was.copy(count = was.count + 1, last = now)
            } else {
                events += CarEvent(now, line)
                while (events.size > OUTSIDE) {
                    events.removeAt(0)
                    dropped++
                }
            }
            book = book.copy(outside = events, outsideDropped = dropped)
        }
    }

    companion object {
        const val SESSIONS = 24
        const val EVENTS = 40
        /** The lines of one sort that a full session still has room for (see [add]). */
        private const val ALWAYS = 8
        private const val MAIN_SILENT = "the app's main thread did not answer for"
        private const val MAIN_BACK = "the app's main thread answered again, after"
        private const val HELD_BACK = "the app did not run for"
        const val OUTSIDE = 30
        const val FIRST_FOLDERS = 8
        const val GAVE_UP = "given up at the car's 7 s (shown as Tap to try again)"
        const val MOST_CHARS = 200
        const val SILENCE_MS = 30_000L
        const val PRE_SESSION_MS = 10_000L
        const val COLD_MS = 3_000L
        const val TICK_MS = 10_000L
        const val GAP_MS = 30_000L
        private const val TICK_SLACK_MS = 5_000L
        const val ALIVE_EVERY_MS = 30_000L
        /** How long after the app was last seen alive in a session its end still belongs to it: a
         *  save and a beat, and some room. */
        const val UNSEEN_MS = 60_000L

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

        fun encode(book: CarBook): String = json.encodeToString(CarBook.serializer(), book)

        /** What was kept, or null if there was nothing or it could not be read. */
        fun decode(text: String?): CarBook? = if (text.isNullOrBlank()) null else runCatching { json.decodeFromString(CarBook.serializer(), text) }.getOrNull()

        fun span(ms: Long): String {
            val s = (ms.coerceAtLeast(0) + 500) / 1000
            return when {
                s < 60 -> "$s s"
                s < 3600 -> "${s / 60} min ${s % 60} s"
                else -> "${s / 3600} h ${(s % 3600) / 60} min"
            }
        }

        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        private fun clock(ms: Long): String = TIME.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

        /**
         * The section of the export, in plain words: the last update and whether the app has
         * been opened since, then each car session newest first with what happened in it, then
         * what car apps did outside a session.
         */
        fun section(book: CarBook, zone: ZoneId = ZoneId.systemDefault()): String = buildString {
            val day = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx").withZone(zone)
            val time = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(zone)
            fun at(ms: Long) = day.format(Instant.ofEpochMilli(ms))
            fun t(ms: Long) = time.format(Instant.ofEpochMilli(ms))
            appendLine("Car (kept on this phone, not sent; the phone's local time):")
            if (book.replacedAt != null) {
                append("  Last update: Android put ${book.replacedTo ?: "a new version"} in place ${at(book.replacedAt)}; ")
                appendLine(if (book.openedAt != null) "opened by the person since: yes, ${at(book.openedAt)}" else "opened by the person since: not yet")
            } else {
                appendLine("  Last update: none seen since this record began")
            }
            if (book.sessions.isEmpty()) appendLine("  Car sessions: none seen yet (the app sees one only while it is running)")
            else appendLine("  Car sessions: the last ${book.sessions.size}, newest first (at most $SESSIONS kept)")
            for ((index, session) in book.sessions.withIndex().reversed()) {
                append("  Session ${index + 1}: ${at(session.began)}")
                when {
                    session.ended == null -> append(", still open")
                    session.unseen -> append(" to about ${t(session.ended)}: its end was not seen (the app's process stopped during it)")
                    else -> append(" to ${t(session.ended)} (${span(session.ended - session.began)})")
                }
                appendLine()
                append("    Car apps: ")
                appendLine(
                    when {
                        session.clientSeen && session.rootAsked -> "connected, and asked for the library"
                        session.clientSeen -> "connected, and did not ask for the library"
                        session.rootAsked -> "asked for the library"
                        else -> "NONE connected to Nexus Music or asked for its library in this session"
                    },
                )
                for (event in session.events) {
                    append("    ").append(t(event.at)).append("  ").append(event.text)
                    if (event.count > 1) append("  (${event.count} times, last ${t(event.last)})")
                    appendLine()
                }
                if (session.dropped > 0) appendLine("    (${session.dropped} later lines not kept)")
            }
            if (book.outside.isNotEmpty() || book.outsideDropped > 0) {
                appendLine("  Outside car sessions (latest last):")
                if (book.outsideDropped > 0) appendLine("    (${book.outsideDropped} earlier lines not kept)")
                for (event in book.outside) {
                    append("    ").append(at(event.last)).append("  ").append(event.text)
                    if (event.count > 1) append("  (${event.count} times since ${at(event.at)})")
                    appendLine()
                }
            }
        }.trimEnd()
    }
}
