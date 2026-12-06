package org.medianexus.music.nexus

import java.util.concurrent.Callable
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** How many times faster than the wall [LiveDriverSeriesTest] runs the driver's clock and timers.
 *  Four keeps the series' tightest bound (a press asked within 3 s of the driver's clock) at 750 ms
 *  of the wall, far over the few milliseconds a hello takes to the stand-in. */
const val WARP = 4L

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
