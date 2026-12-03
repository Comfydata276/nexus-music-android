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
    private val send: (row: Long, level: Double) -> Boolean,
) {
    data class Target(val row: Long, val level: Double)

    /** The device the keys move and its level, held through the moment a press is out: the
     *  remote's level reads as unknown then, and the keys losing their target for it made
     *  Android give a press landing in it to the phone's own volume (X6). */
    class Steady(
        private val now: () -> Long,
        /** When a volume press to this device was last sent, if one was (review of P28, 5:
         *  held only while a press is out). */
        private val sentAt: (Long) -> Long? = { null },
        /** Read again in this many milliseconds: the hold runs out then, whatever else changes. */
        private val expires: (Long) -> Unit = {},
    ) {
        @Volatile private var last: Target? = null

        fun read(row: Long?, level: Double?): Target? {
            if (row == null) return null
            if (level != null) return Target(row, level).also { last = it }
            val held = last?.takeIf { it.row == row } ?: return null
            val sent = sentAt(row) ?: return null
            val left = HELD_MILLIS - (now() - sent)
            if (left < 0) return null
            expires(left + 1)
            return held
        }
    }

    /** When a press to this device was last sent, if one was. */
    fun sentAt(row: Long): Long? = last?.takeIf { it.target.row == row }?.at
    private data class Asked(val target: Target, val at: Long)
    private var last: Asked? = null
    private var pending: Target? = null
    private var timer: Job? = null

    /** Distinct key downs retain each step. An Android autorepeat can wait for the pending write. */
    fun adjust(by: Double, distinctPress: Boolean = false): Double? {
        val here = target() ?: return null
        val queued = pending?.takeIf { it.row == here.row }
        if (!distinctPress && queued != null) return queued.level
        return request(here, (queued?.level ?: level(here)) + by)
    }

    private fun level(here: Target): Double =
        last?.takeIf { it.target.row == here.row && now() - it.at <= HELD_MILLIS }?.target?.level ?: here.level

    private fun request(here: Target, to: Double): Double {
        val goal = to.coerceIn(0.0, 100.0)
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
        return goal
    }

    private fun flush() {
        val press = pending ?: return
        pending = null
        val here = target()?.takeIf { it.row == press.row } ?: return
        if (press.level != level(here) && send(press.row, press.level)) last = Asked(press, now())
    }

    companion object {
        const val SEND_EVERY_MILLIS = 250L
        // The command answer can move the generation ahead of the volume in the last Full.
        // Core asks for Full every five seconds. Keep the latest request through that interval
        // and give the reply one second to arrive before falling back to the reported level.
        const val HELD_MILLIS = 6_000L
    }
}
