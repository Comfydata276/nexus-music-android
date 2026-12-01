package org.medianexus.music.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Collects volume input on the player looper. One interval can advance by one key step,
 * even if Android repeats the key many times before the next remote state arrives. */
internal class RemoteVolumeKeys(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val target: () -> Target?,
    private val send: (row: Long, level: Int) -> Boolean,
) {
    data class Target(val row: Long, val level: Int)

    /** The device the keys move and its level, held through the moment a press is out: the
     *  remote's level reads as unknown then, and the keys losing their target for it made
     *  Android give a press landing in it to the phone's own volume (X6). */
    class Steady(private val now: () -> Long) {
        @Volatile private var last: Pair<Target, Long>? = null

        fun read(row: Long?, level: Int?): Target? {
            if (row == null) return null
            if (level != null) return Target(row, level).also { last = it to now() }
            val (held, at) = last ?: return null
            return held.takeIf { it.row == row && now() - at <= HELD_MILLIS }
        }
    }
    private data class Asked(val target: Target, val at: Long)
    private var last: Asked? = null
    private var pending: Target? = null
    private var timer: Job? = null

    fun adjust(by: Int) {
        val here = target() ?: return
        request(here, level(here) + by)
    }

    fun set(to: Int) {
        val here = target() ?: return
        request(here, to)
    }

    private fun level(here: Target): Int =
        last?.takeIf { it.target.row == here.row && now() - it.at < FEEDBACK_MILLIS }?.target?.level ?: here.level

    private fun request(here: Target, to: Int) {
        val goal = to.coerceIn(0, 100)
        pending = if (goal == level(here)) null else Target(here.row, goal)
        val previous = last?.takeIf { it.target.row == here.row }
        val wait = previous?.let { SEND_EVERY_MILLIS - (now() - it.at) } ?: 0L
        if (wait <= 0) {
            timer?.cancel()
            timer = null
            flush()
        } else if (pending != null && timer?.isActive != true) {
            timer = scope.launch {
                delay(wait)
                timer = null
                flush()
            }
        }
    }

    private fun flush() {
        val press = pending ?: return
        pending = null
        val here = target()?.takeIf { it.row == press.row } ?: return
        if (press.level != level(here) && send(press.row, press.level)) last = Asked(press, now())
    }

    companion object {
        const val SEND_EVERY_MILLIS = 250L
        const val HELD_MILLIS = 5_000L
        const val FEEDBACK_MILLIS = 2_000L
    }
}
