package org.medianexus.music.net

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Connection
import okhttp3.Dispatcher
import okhttp3.EventListener

/**
 * What each call to the music server waited on, for the car record (P81). **It only measures**:
 * a call's own events note the time on the call's own thread; nothing waits and nothing is
 * sent. Kept in memory only: the calls under way and the last [KEPT] ended, each with its kind
 * (a stream, a cover, a list, a server check), its times and, for a cover, a hash of its cover id (to find the
 * fetch a car's artwork waited on). Never an address, an id or a name.
 */
object MusicCalls {
    private fun now() = System.nanoTime() / 1_000_000

    /** The clock the times here are on (milliseconds). */
    fun clock(): Long = now()

    class Call internal constructor(val kind: String, internal val coverKey: Int?) {
        val began = now()
        @Volatile internal var queued = 0L
        @Volatile internal var dequeued = 0L
        @Volatile internal var acquired = 0L
        @Volatile internal var wire = 0L
        @Volatile internal var answered = 0L
        @Volatile internal var ended = 0L
        @Volatile internal var unsent = false
        /** The kind of the one request the music-login Gate let go first, if this call waited behind it. */
        @Volatile internal var behind: String? = null

        /** Its times as they stood at `at`: what happened after is not yet seen. */
        private class Seen(call: Call, val at: Long) {
            private fun by(t: Long) = if (t in 1..at) t else 0L
            val queued = by(call.queued); val dequeued = by(call.dequeued); val acquired = by(call.acquired)
            val wire = by(call.wire); val answered = by(call.answered); val ended = by(call.ended)
            val stop = if (ended != 0L) ended else at
            val queue = if (queued == 0L) 0 else (if (dequeued != 0L) dequeued else stop) - queued
            val connecting = if (queued != 0L && dequeued == 0L) 0 else maxOf(0, (if (acquired != 0L) acquired else if (wire != 0L) wire else stop) - (if (dequeued != 0L) dequeued else call.began))
            val gate = if (acquired == 0L) 0 else (if (wire != 0L) wire else stop) - acquired
            val server = if (wire == 0L) 0 else (if (answered != 0L) answered else stop) - wire
        }

        /** Its whole time as of `at`. */
        fun tookMs(at: Long = now()): Long = maxOf(0, Seen(this, at).stop - began)

        /** What it waited on, in fixed words and milliseconds, as of `at`. */
        fun words(at: Long = now()): String = Seen(this, at).run {
            "$kind: queued $queue ms, connecting $connecting ms, at the login Gate $gate ms${behind?.let { " behind $it" } ?: ""}; " + when {
                unsent && ended != 0L -> "not sent: given up at the Gate's 20 s"
                wire == 0L -> if (ended == 0L) "still before the wire" else "failed before the wire"
                answered != 0L -> "server answered in $server ms"
                ended != 0L -> "no answer (failed after $server ms)"
                else -> "server had not answered after $server ms"
            }
        }
    }

    private val out = ConcurrentHashMap<okhttp3.Call, Call>()
    private val done = ArrayDeque<Call>()
    const val KEPT = 64

    /** The first request that proved the music login in this process, in words, once known. */
    @Volatile var firstProof: String? = null
        private set

    /** For a test: as at a process's start. */
    @androidx.annotation.VisibleForTesting
    internal fun forget() { firstProof = null; out.clear(); synchronized(done) { done.clear() } }

    /** Told the words of [firstProof] when they are first known (the car record). */
    @Volatile var onFirstProof: ((String) -> Unit)? = null

    fun kindOf(path: String): String = when {
        path.endsWith("/stream") || path.endsWith("/download") -> "a stream"
        path.endsWith("/getCoverArt") -> "a cover"
        path.endsWith("/ping") || path.endsWith("/getScanStatus") -> "a server check"
        path.contains("/rest/get") || path.contains("/rest/search") -> "a list"
        else -> "another request"
    }

    /** The music-login Gate holds `call` back behind `prover`. */
    internal fun waitingBehind(call: okhttp3.Call, prover: okhttp3.Call?) {
        val waiting = out[call] ?: return
        if (waiting.behind == null) waiting.behind = prover?.let { kindOf(it.request().url.encodedPath) } ?: "another request"
    }

    /** `call`'s answer proved the music login, which was not proven before. */
    internal fun proved(call: okhttp3.Call) {
        val proving = out[call] ?: return
        if (firstProof != null) return
        val words = "${proving.kind}, ${now() - proving.began} ms from its start"
        firstProof = words
        onFirstProof?.let { tell -> runCatching { tell(words) } }
    }

    /** The calls of `kind` begun since `since` (a [clock] time): a folder's or artwork's own,
     *  not one already under way when it was asked for (what it waited behind is said by its own). */
    fun since(since: Long, kind: String): List<Call> =
        (out.values + synchronized(done) { done.toList() }).filter { it.kind == kind && it.began >= since }

    /** The fetches of this cover begun since `since`. */
    fun coverFetches(coverId: String, since: Long): List<Call> = since(since, "a cover").filter { it.coverKey == coverId.hashCode() }

    /** Every call to the music server (`/rest/`) is measured; any other is not. */
    val listeners = EventListener.Factory { call ->
        val url = call.request().url
        val kind = kindOf(url.encodedPath)
        if (!url.encodedPath.contains("/rest/")) EventListener.NONE else Listener(Call(kind, if (kind == "a cover") url.queryParameter("id")?.hashCode() else null))
    }

    private class Listener(private val measured: Call) : EventListener() {
        override fun callStart(call: okhttp3.Call) { out[call] = measured }
        override fun dispatcherQueueStart(call: okhttp3.Call, dispatcher: Dispatcher) { measured.queued = now() }
        override fun dispatcherQueueEnd(call: okhttp3.Call, dispatcher: Dispatcher) { measured.dequeued = now() }
        override fun connectionAcquired(call: okhttp3.Call, connection: Connection) { if (measured.acquired == 0L) measured.acquired = now() }
        override fun requestHeadersStart(call: okhttp3.Call) { if (measured.wire == 0L) measured.wire = now() }
        override fun responseHeadersStart(call: okhttp3.Call) { if (measured.answered == 0L) measured.answered = now() }
        override fun callEnd(call: okhttp3.Call) = finish(call, null)
        override fun callFailed(call: okhttp3.Call, ioe: IOException) = finish(call, ioe)

        private fun finish(call: okhttp3.Call, failure: IOException?) {
            measured.unsent = failure is NotSentYet
            measured.ended = now()
            out.remove(call)
            synchronized(done) {
                done.addLast(measured)
                while (done.size > KEPT) done.removeFirst()
            }
        }
    }
}
