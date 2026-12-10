package org.medianexus.music.nexus

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit.MILLISECONDS

/**
 * P44 (C37's review, "what the phone's driver must do"; Windows' M8): **the backstop of a driver's
 * own clock.** Core says when it is to be woken next. A wake at or before the time of the very
 * step that produced it ("due at its own step") is work core left due: it is driven once at once.
 * If the step after that leaves it due again, core is not moving it on, and driving it at once
 * again and again would be a spin taking core's lock without end. So from then on each such wake
 * waits [HELD_MS], and is counted ([held]: Diagnostics' own log). A fault of this kind then shows
 * as a slow line and a count, never as a busy loop.
 *
 * One per clock; not thread-safe (each clock keeps its own on its own thread).
 */
internal class WakeBackstop(private val held: () -> Unit = {}) {
    /** The last wake was due at its own step, and was driven at once. */
    private var drivenAtOnce = false

    /** How long to wait before driving a wake at [next], told by a step driven at [drivenAt];
     *  [now] on the same clock. */
    fun wait(next: Long, drivenAt: Long, now: Long): Long {
        if (next > drivenAt) {
            drivenAtOnce = false
            // (Ahead of its step: when due, which is at once if it passed during the step.)
            return (next - now).coerceAtLeast(0)
        }
        if (!drivenAtOnce) {
            drivenAtOnce = true
            return 0
        }
        held()
        return HELD_MS
    }

    /** No wake was asked for: the next one starts afresh. */
    fun clear() {
        drivenAtOnce = false
    }

    companion object {
        const val HELD_MS = 250L
    }
}

/** A deadline belongs to the latest account turn, even when that turn has no line block. */
internal class WakeTimer(
    private val worker: ScheduledExecutorService,
    private val now: () -> Long,
    private val onWake: ((Long, Boolean) -> Unit)? = null,
    heldBack: () -> Unit,
) {
    private val backstop = WakeBackstop(heldBack)
    private var timer: ScheduledFuture<*>? = null; private var due: Long? = null; private var ran = true

    fun replace(next: Long?, at: Long, wake: (() -> Unit)?) {
        val prevDue = due; val prevRan = ran
        timer?.cancel(false)
        if (next == null || wake == null) {
            timer = null; due = null; ran = true; backstop.clear()
        } else {
            val t = now(); val wait = backstop.wait(next, at, t)
            if (onWake == null) { due = null; ran = true; timer = worker.schedule(wake, wait, MILLISECONDS) }
            else {
                val expected = t + wait; due = expected; ran = false
                timer = worker.schedule({ ran = true; try { onWake.invoke((now() - expected).coerceAtLeast(0L), false) } catch (_: Throwable) {}; wake() }, wait, MILLISECONDS)
            }
        }
        if (onWake != null && !prevRan && prevDue != null && at > prevDue) try { onWake.invoke(at - prevDue, true) } catch (_: Throwable) {}
    }
}
