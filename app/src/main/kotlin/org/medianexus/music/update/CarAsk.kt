package org.medianexus.music.update

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Android Auto, as the updater knows it (review of P41, round 2, M2). */
enum class Car {
    CONNECTED,
    NOT_CONNECTED,
    /** Its provider could not be read (an error, a null cursor, no row, no answer in time):
     *  never taken as "not connected". The updater waits and looks again. */
    UNKNOWN,
}

/**
 * Android Auto's provider, asked **on a thread of its own and with a deadline**: never on the
 * updater's thread, never without an end. No answer within [deadlineMs] is [Car.UNKNOWN]; a
 * question still stuck is not asked again on top of it (the next asks are [Car.UNKNOWN] until
 * it ends), so a provider that hangs costs one thread, not one per look.
 */
class CarAsk(private val read: () -> Car, private val deadlineMs: Long = DEADLINE_MS) {
    private val threads: ExecutorService = Executors.newCachedThreadPool { Thread(it, "update-car").apply { isDaemon = true } }
    @Volatile private var stuck: Future<Car>? = null

    fun now(): Car {
        stuck?.let { if (!it.isDone) return Car.UNKNOWN }
        stuck = null
        val asked = threads.submit(Callable { runCatching(read).getOrDefault(Car.UNKNOWN) })
        return try {
            asked.get(deadlineMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            stuck = asked
            Car.UNKNOWN
        } catch (_: Exception) {
            Car.UNKNOWN
        }
    }

    companion object {
        const val DEADLINE_MS = 2_000L
    }
}
