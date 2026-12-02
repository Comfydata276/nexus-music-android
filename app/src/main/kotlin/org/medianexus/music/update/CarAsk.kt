package org.medianexus.music.update

import java.util.concurrent.Callable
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
 * Bounded caller wait and at most two outstanding provider calls. Concurrent readers share a
 * live query. A timed-out query relinquishes that slot for the next reader, but still occupies
 * its worker until Android returns. If both workers are stuck the answer stays Unknown.
 */
class CarAsk(private val read: () -> Car, private val deadlineMs: Long = DEADLINE_MS) {
    private val threads = java.util.concurrent.ThreadPoolExecutor(
        0, MAX_WORKERS, 30, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
    ) { work -> Thread(work, "update-car").apply { isDaemon = true } }
    private val lock = Any()
    private var latest: Future<Car>? = null

    fun now(): Car {
        val query = synchronized(lock) {
            latest?.takeUnless { it.isDone } ?: try {
                threads.submit(Callable { runCatching(read).getOrDefault(Car.UNKNOWN) }).also { latest = it }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                return Car.UNKNOWN
            }
        }
        return try {
            query.get(deadlineMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            synchronized(lock) { if (latest === query) latest = null }
            Car.UNKNOWN
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Car.UNKNOWN
        } catch (_: java.util.concurrent.ExecutionException) {
            Car.UNKNOWN
        }
    }

    companion object {
        const val DEADLINE_MS = 2_000L
        const val MAX_WORKERS = 2
    }
}
