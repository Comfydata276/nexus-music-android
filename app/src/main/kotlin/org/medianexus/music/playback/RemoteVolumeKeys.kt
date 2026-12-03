package org.medianexus.music.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Collects volume input on the player looper. One interval can advance by one key step,
 * even if Android repeats the key many times before the next remote state arrives. */
internal class RemoteVolumeKeys(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val target: () -> Target?,
    private val send: (row: Long, level: Double) -> Boolean,
) {
    /** No timestamp means the remote view is projecting a command. */
    data class Target(val row: Long, val level: Double, val heardAt: Long? = 0L)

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

        fun read(row: Long?, level: Double?, heardAt: Long? = 0L): Target? {
            if (row == null) return null
            val held = last?.takeIf { it.row == row }
            if (level != null) return Target(row, level, heardAt).also {
                if (heardAt != null || held == null) last = it
            }
            if (held == null) return null
            val sent = sentAt(row) ?: return null
            val left = HELD_MILLIS - (now() - sent)
            if (left < 0) return null
            expires(left + 1)
            return held
        }
    }

    /** When a press to this device was last sent, if one was. */
    fun sentAt(row: Long): Long? = last?.takeIf { it.target.row == row }?.at
    private data class Asked(val target: Target, val reading: Target, val at: Long)
    private var last: Asked? = null
    private var pending: Target? = null
    private var timer: Job? = null

    /** Distinct key downs retain each step. An Android autorepeat can wait for the pending write. */
    fun adjust(by: Double, distinctPress: Boolean = false): Double? {
        val here = target() ?: return null
        val base = level(here)
        val queued = pending?.takeIf { it.row == here.row }
        if (!distinctPress && queued != null) return queued.level
        val goal = ((queued?.level ?: base) + by).coerceIn(0.0, 100.0)
        return request(here, base, goal)
    }

    private fun level(here: Target): Double {
        val asked = last?.takeIf { it.target.row == here.row && now() - it.at <= HELD_MILLIS }
            ?: return here.level
        val heardAt = here.heardAt ?: return asked.target.level
        val before = asked.reading
        if (before.heardAt != null && heardAt < before.heardAt) return asked.target.level
        if (heardAt == before.heardAt && here.level == before.level) return asked.target.level

        // A newly heard level wins. If it confirms our own write, keep the fast keys
        // already queued behind it. An outside change supersedes those unsent levels.
        val matches = abs(here.level - asked.target.level) <= 0.00001
        if (!matches && pending?.row == here.row) pending = null
        last = asked.copy(target = here, reading = here)
        return here.level
    }

    private fun request(here: Target, base: Double, goal: Double): Double {
        pending = if (goal == base) null else Target(here.row, goal)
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
        val queued = pending ?: return
        val here = target()?.takeIf { it.row == queued.row }
        val base = here?.let(::level)
        val press = pending
        pending = null
        if (here != null && press != null && press.level != base && send(press.row, press.level)) {
            val lastReading = last?.reading?.takeIf { it.row == here.row }
            val reading = here.takeIf { it.heardAt != null && it.heardAt >= (lastReading?.heardAt ?: 0L) }
                ?: lastReading ?: here
            last = Asked(press, reading, now())
        }
    }

    companion object {
        const val SEND_EVERY_MILLIS = 250L
        // Full can take five seconds. Give it another second to arrive while the same
        // reading or a projection is showing, then use the reported level.
        const val HELD_MILLIS = 6_000L
    }
}
