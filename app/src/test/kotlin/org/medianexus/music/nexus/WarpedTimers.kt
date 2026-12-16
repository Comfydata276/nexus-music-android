package org.medianexus.music.nexus

import java.util.concurrent.Callable
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.medianexus.music.fastTestClocks

/** How many times faster than the wall [LiveDriverSeriesTest] runs the driver's clock and timers.
 *  Each pause and onTheWall interval divides exactly by eight. The 3 s press bound
 *  is then 375 ms on the wall.
 *  The real-time live driver and both socket oracles still use their plain executors. */
val WARP = if (fastTestClocks) 8L else 4L

/**
 * A timer thread whose delays are `warp` times shorter than asked (PL1): with a clock running
 * `warp` times faster (`LiveDriverRig.elapsed`), the driver's timers fall due on that clock just as
 * they fall due on the wall in the app. Everything else is the thread as it is.
 */
class WarpedTimers(private val timer: ScheduledExecutorService, private val warp: Long) : ScheduledExecutorService by timer {
    private fun scaled(delay: Long, unit: TimeUnit) = unit.toNanos(delay) / warp

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
        timer.schedule(command, scaled(delay, unit), TimeUnit.NANOSECONDS)

    override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
        timer.schedule(callable, scaled(delay, unit), TimeUnit.NANOSECONDS)

    override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
        timer.scheduleAtFixedRate(command, scaled(initialDelay, unit), scaled(period, unit).coerceAtLeast(1), TimeUnit.NANOSECONDS)

    override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
        timer.scheduleWithFixedDelay(command, scaled(initialDelay, unit), scaled(delay, unit).coerceAtLeast(1), TimeUnit.NANOSECONDS)
}
