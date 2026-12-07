package org.medianexus.music.playback

import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.medianexus.music.store.writeAtomically

/**
 * The car record ([CarRecord]) in its file: read once as the process starts, written whole or
 * not at all after each change, every change made on one thread of its own, so a binder
 * thread, the main thread and the beat never meet. While a car session is open a beat runs
 * every [CarRecord.TICK_MS] (see [CarRecord.tick]).
 *
 * `run` and `every` are for the tests: run each change at once, and plan no beat.
 */
internal class CarLog(
    private val file: File,
    wall: () -> Long = System::currentTimeMillis,
    since: () -> Long = android.os.SystemClock::elapsedRealtime,
    awake: () -> Long = android.os.SystemClock::uptimeMillis,
    run: ((Runnable) -> Unit)? = null,
    every: ((Long, Runnable) -> ScheduledFuture<*>?)? = null,
) {
    private val thread: ScheduledExecutorService? = if (run == null) Executors.newSingleThreadScheduledExecutor { Thread(it, "car-record").apply { isDaemon = true } } else null
    private val run: (Runnable) -> Unit = run ?: { task -> thread!!.execute(task) }
    private val every: (Long, Runnable) -> ScheduledFuture<*>? = every ?: { ms, task -> thread!!.scheduleWithFixedDelay(task, ms, ms, TimeUnit.MILLISECONDS) }
    private lateinit var record: CarRecord
    private var beat: ScheduledFuture<*>? = null

    init {
        this.run(Runnable {
            val text = try { if (file.exists()) file.readText() else null } catch (_: IOException) { null }
            record = CarRecord(CarRecord.decode(text), wall, since, awake)
        })
    }

    private fun change(what: CarRecord.() -> Boolean) = run(Runnable {
        val changed = try { record.what() } catch (_: RuntimeException) { false }
        if (changed) save()
    })

    private fun save() {
        try {
            writeAtomically(file, CarRecord.encode(record.book).toByteArray())
        } catch (_: IOException) {
            // Still held; written with the next change.
        }
    }

    fun processBegan(startedSince: Long) = change { processBegan(startedSince) }
    fun cause(by: String) = change { cause(by) }
    fun client(pkg: String, outcome: String, car: Boolean, refused: Boolean) = change { client(pkg, outcome, car, refused) }
    fun clientGone(pkg: String, car: Boolean) = change { clientGone(pkg, car) }
    fun root(pkg: String, car: Boolean) = change { root(pkg, car) }
    fun folder(pkg: String, kind: String, ms: Long, items: Int?, error: String?, car: Boolean) = change { folder(pkg, kind, ms, items, error, car) }
    fun errorGiven(pkg: String, kind: String) = change { errorGiven(pkg, kind) }
    fun replaced(version: String) = change { replaced(version) }
    fun opened() = change { opened() }

    /** Android Auto's answer changed: a session begins or ends, and the beat with it. */
    fun car(connected: Boolean) = run(Runnable {
        val changed = try { record.car(connected) } catch (_: RuntimeException) { false }
        if (changed) save()
        if (connected && beat == null) beat = every(CarRecord.TICK_MS, Runnable { change { tick() } })
        if (!connected) {
            beat?.cancel(false)
            beat = null
        }
    })

    /** The beat, by hand (for the tests). */
    fun tick() = change { tick() }

    /** The export's section, read on the record's own thread. */
    fun section(): String {
        val done = java.util.concurrent.CompletableFuture<String>()
        run(Runnable { done.complete(CarRecord.section(record.book)) })
        return try { done.get(2, TimeUnit.SECONDS) } catch (_: Exception) { "Car: the record could not be read just now." }
    }

    /** The record as it stands (for the tests). */
    fun book(): CarBook {
        val done = java.util.concurrent.CompletableFuture<CarBook>()
        run(Runnable { done.complete(record.book) })
        return done.get(2, TimeUnit.SECONDS)
    }
}

/** Words for the car record. */
internal object CarRecordWords {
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
