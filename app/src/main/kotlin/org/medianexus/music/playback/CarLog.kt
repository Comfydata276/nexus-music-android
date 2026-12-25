package org.medianexus.music.playback

import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.medianexus.music.net.MusicCalls
import org.medianexus.music.store.writeAtomically

/**
 * The car record ([CarRecord]) in its file: read once as the process starts, written whole or
 * not at all after each change, every change made on one thread of its own, so a binder
 * thread, the main thread and the beat never meet. While a car session is open a beat runs
 * every [CarRecord.TICK_MS] (see [CarRecord.tick]).
 *
 * `run`, `every` and `main` are for the tests: run each change at once, plan no beat, and stand
 * in for the main thread.
 */
internal class CarLog(
    private val file: File,
    wall: () -> Long = System::currentTimeMillis,
    since: () -> Long = android.os.SystemClock::elapsedRealtime,
    awake: () -> Long = android.os.SystemClock::uptimeMillis,
    run: ((Runnable) -> Unit)? = null,
    every: ((Long, Runnable) -> ScheduledFuture<*>?)? = null,
    main: ((Runnable) -> Unit)? = null,
) {
    private val thread: ScheduledExecutorService? = if (run == null) Executors.newSingleThreadScheduledExecutor { Thread(it, "car-record").apply { isDaemon = true } } else null
    private val run: (Runnable) -> Unit = run ?: { task -> thread!!.execute(task) }
    private val every: (Long, Runnable) -> ScheduledFuture<*>? = every ?: { ms, task -> thread!!.scheduleWithFixedDelay(task, ms, ms, TimeUnit.MILLISECONDS) }
    /** To the app's main thread; a test that stands in for `run` alone has one that answers at once. */
    private val main: (Runnable) -> Unit = main ?: if (run != null) Runnable::run else ({ task -> android.os.Handler(android.os.Looper.getMainLooper()).post(task) })
    private lateinit var record: CarRecord
    private var beat: ScheduledFuture<*>? = null

    init {
        post {
            val text = try { if (file.exists()) file.readText() else null } catch (_: IOException) { null }
            record = try { CarRecord(CarRecord.decode(text), wall, since, awake) } catch (_: RuntimeException) { CarRecord(null, wall, since, awake) }
        }
    }

    /** Queues `task` on the record's thread. Nothing it throws, as it is queued or as it
     *  runs, reaches the caller or ends the thread (closing round of P77, Z3). */
    private fun post(task: () -> Unit) {
        try {
            run(Runnable { CarRecordWords.quietly(task) })
        } catch (_: Throwable) {
        }
    }

    private fun change(what: CarRecord.() -> Boolean) = post {
        if (record.what()) save()
    }

    private fun save() {
        try {
            writeAtomically(file, CarRecord.encode(record.book).toByteArray())
        } catch (_: IOException) {
            // Still held; written with the next change.
        }
    }

    /** `notAnswering`: when Android ended the app for not answering ([endedForNotAnswering]). */
    fun processBegan(startedSince: Long, notAnswering: () -> List<Long> = { emptyList() }) = change {
        processBegan(startedSince)
        val times = try { notAnswering() } catch (_: RuntimeException) { emptyList() }
        endedForNotAnswering(times)
    }
    fun cause(by: String) = change { cause(by) }
    fun client(pkg: String, outcome: String, car: Boolean, refused: Boolean) = change { client(pkg, outcome, car, refused) }
    fun clientGone(pkg: String, car: Boolean, legacyTransport: Boolean = false) = change { clientGone(pkg, car, legacyTransport) }
    fun root(pkg: String, car: Boolean) = change { root(pkg, car) }
    fun folder(pkg: String, kind: String, ms: Long, items: Int?, error: String?, car: Boolean, gaveUp: Boolean = false, waits: (() -> String?)? = null) =
        change { folder(pkg, kind, ms, items, error, car, gaveUp, waits?.invoke()) }
    fun artwork(pkg: String, ms: Long, given: Boolean, waits: () -> String?) = change { artwork(pkg, ms, given, waits()) }
    fun firstAsk(proven: Boolean?, proof: String?) = change { firstAsk(proven, proof) }
    fun proof(words: String) = change { proof(words) }
    fun errorGiven(pkg: String, kind: String) = change { errorGiven(pkg, kind) }
    fun replaced(version: String) = change { replaced(version) }
    fun opened() = change { opened() }

    /** Android Auto's answer changed: a session begins or ends, and the beat with it. */
    fun car(connected: Boolean) = post {
        val changed = try { record.car(connected) } catch (_: RuntimeException) { false }
        if (changed) save()
        if (connected && beat == null) {
            beat = every(CarRecord.TICK_MS, Runnable { tick() })
            askMain()
        }
        if (!connected) {
            beat?.cancel(false)
            beat = null
        }
    }

    /** The beat (the tests call it by hand). */
    fun tick() = post {
        if (record.tick()) save()
        askMain()
    }

    /**
     * Asks the main thread for a sign of life; the next beat says so if none has come. A car's
     * questions are answered on the main thread, so with that one frozen the record would
     * otherwise only show a car that asks nothing. On the record's own thread, which never waits.
     */
    private fun askMain() {
        if (record.askMain()) main(Runnable { change { mainAnswered() } })
    }

    /** The export's section, read on the record's own thread. */
    fun section(): String {
        val done = java.util.concurrent.CompletableFuture<String>()
        post { done.complete(CarRecord.section(record.book)) }
        return try { done.get(2, TimeUnit.SECONDS) } catch (_: Exception) { "Car: the record could not be read just now." }
    }

    /** The record as it stands (for the tests). */
    fun book(): CarBook {
        val done = java.util.concurrent.CompletableFuture<CarBook>()
        run(Runnable { done.complete(record.book) })
        return done.get(2, TimeUnit.SECONDS)
    }
}

/** When Android ended the app because it did not answer: the times it still remembers. */
internal fun endedForNotAnswering(context: android.content.Context): List<Long> =
    context.getSystemService(android.app.ActivityManager::class.java)
        .getHistoricalProcessExitReasons(null, 0, 0)
        .filter { it.reason == android.app.ApplicationExitInfo.REASON_ANR }
        .map { it.timestamp }

/** Words for the car record. */
internal object CarRecordWords {
    /**
     * A folder's kind, in fixed words of its own (closing round of P77, Z1): never a class's
     * name, which a minified release build renames. Exhaustive, so a new kind of folder cannot
     * be left out. No id, title or name of the person's goes in.
     */
    fun folderWords(node: CarNode): String = when (node) {
        CarNode.Root -> "the top"
        CarNode.Home -> "Home"
        CarNode.Playlists -> "Playlists"
        CarNode.Library -> "Library"
        CarNode.Albums -> "Albums"
        CarNode.Artists -> "Artists"
        CarNode.Genres -> "Genres"
        CarNode.Radio -> "Radio"
        CarNode.Liked -> "Liked songs"
        is CarNode.AlbumLetter -> "albums by letter"
        is CarNode.ArtistLetter -> "artists by letter"
        is CarNode.Album -> "an album"
        is CarNode.Artist -> "an artist"
        is CarNode.Playlist -> "a playlist"
        is CarNode.Genre -> "a genre"
        is CarNode.Track -> "a song"
        is CarNode.Shuffle -> "Shuffle"
        is CarNode.PlayAll -> "Play all"
        is CarNode.Order -> "the order menu"
        is CarNode.OrderChoice -> "an order chosen"
        is CarNode.AlbumsBy -> "albums in the server's order"
        is CarNode.Part -> "part of " + folderWords(node.parent)
        CarNode.Downloads -> "Downloads"
        CarNode.DownloadedSongs -> "downloaded songs"
        is CarNode.DownloadedAlbum -> "a downloaded album"
        is CarNode.DownloadedList -> "a downloaded list"
        is CarNode.Mix -> "a mix"
    }

    /** What a media id names, in words: a folder's kind, "tap to try again", or "unknown". */
    fun folderWords(parentId: String): String =
        CarIds.parse(parentId)?.let(::folderWords) ?: if (CarIds.retryOf(parentId) != null) "tap to try again" else "unknown"

    /** The kind of trouble a car was told of, in fixed words (not the enum's name). */
    fun troubleWords(kind: CarTrouble): String = when (kind) {
        CarTrouble.LOCAL_NETWORK -> "local network not allowed"
        CarTrouble.UNREACHABLE -> "server out of reach"
        CarTrouble.SIGN_IN -> "sign-in refused"
        CarTrouble.NOT_ALLOWED -> "not allowed"
        CarTrouble.NOT_FOUND -> "not found"
        CarTrouble.REFUSED -> "refused by the server"
        CarTrouble.NOT_UNDERSTOOD -> "answer not understood"
    }

    /**
     * Records `answer` with `record` and gives back that same answer, whatever recording
     * throws (closing round of P77, Z3): the car gets what it would have got with no record.
     */
    fun <T> recorded(answer: T, record: (T) -> Unit): T {
        try {
            record(answer)
        } catch (_: Throwable) {
            // The record is the loser, never the car.
        }
        return answer
    }

    /** Runs `what`, and nothing it throws goes further. */
    inline fun quietly(what: () -> Unit) {
        try {
            what()
        } catch (_: Throwable) {
        }
    }

    /** What the slowest call of `kind` under way since `since` (a [MusicCalls.clock] time) waited
     *  on, as of `at`; or that there was none. Read on the record's own thread. */
    fun waits(calls: List<MusicCalls.Call>, at: Long): String {
        val begun = calls.filter { it.began <= at }
        val worst = begun.maxByOrNull { it.tookMs(at) } ?: return "no call to the music server"
        return worst.words(at) + if (begun.size > 1) " (the slowest of ${begun.size})" else ""
    }

    /** Whether a caller counts as a car app for the car record: Android Auto, a car's own media
     *  centre, or the debug stand-in, and never this app itself (same uid). */
    fun isCarApp(packageName: String?, uid: Int, ownUid: Int): Boolean =
        uid != ownUid && (
            packageName == CarPresence.ANDROID_AUTO ||
                packageName == "com.android.car.media" ||
                CarPresence.isAndroidAuto(packageName)
            )

    /** A folder answered only after the car's `limit` with a lone "Tap to try again" (`onlyId`). */
    fun gaveUp(ms: Long, limit: Long, onlyId: String?): Boolean = ms >= limit && onlyId?.let { CarIds.retryOf(it) } != null

    /** A library or session error's code, as a kind in words. */
    fun errorWords(code: Int?): String = when (code) {
        null -> "no answer"
        androidx.media3.session.SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED -> "sign-in needed or to be renewed"
        androidx.media3.session.SessionError.ERROR_BAD_VALUE -> "not a folder it knows"
        androidx.media3.session.SessionError.ERROR_PERMISSION_DENIED -> "not allowed"
        androidx.media3.session.SessionError.ERROR_IO -> "the server could not help"
        androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED -> "not supported"
        androidx.media3.session.SessionError.ERROR_INVALID_STATE -> "not now"
        androidx.media3.session.SessionError.ERROR_SESSION_DISCONNECTED -> "disconnected"
        androidx.media3.session.SessionError.ERROR_UNKNOWN -> "unknown"
        else -> "code $code"
    }
}
