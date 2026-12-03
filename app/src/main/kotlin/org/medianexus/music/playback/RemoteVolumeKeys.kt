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
    private val wasDiscarded: (String) -> Boolean = { false },
    private val send: (row: Long, level: Double, dependsOn: String?) -> String?,
) {
    /** The level in a real Full, with the key command it followed, if any. */
    data class Target(
        val row: Long,
        val level: Double,
        val after: String? = null,
        val answered: String? = null,
        val failed: String? = null,
    )

    private data class Asked(val row: Long, val level: Double, val key: String, val at: Long, var settled: Boolean = false)
    private data class Queued(val row: Long, val level: Double)
    private var last: Asked? = null
    private var pending: Queued? = null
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
        val asked = last?.takeIf { it.row == here.row && !it.settled } ?: return here.level
        if (here.failed == asked.key || wasDiscarded(asked.key)) {
            // A failed command may follow an external write the last Full did not see.
            // Do not retry queued absolute steps derived from that command.
            if (pending?.row == here.row) pending = null
            asked.settled = true
            return here.level
        }
        val readAfter = here.after == asked.key
        val unanswered = here.answered != asked.key
        if (!readAfter && !(unanswered && now() - asked.at > HELD_MILLIS)) return asked.level

        // A Full after the answer wins. Keep the keys waiting behind an exact
        // confirmation. A different level supersedes the unsent absolute request.
        if (abs(here.level - asked.level) > 0.00001 && pending?.row == here.row) pending = null
        asked.settled = true
        return here.level
    }

    private fun request(here: Target, base: Double, goal: Double): Double {
        pending = if (goal == base) null else Queued(here.row, goal)
        val previous = last?.takeIf { it.row == here.row }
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
        if (here != null && press != null && press.level != base) {
            val dependsOn = last?.takeIf { it.row == press.row && !it.settled }?.key
            last = send(press.row, press.level, dependsOn)?.let { key -> Asked(press.row, press.level, key, now()) }
        }
    }

    companion object {
        const val SEND_EVERY_MILLIS = 250L
        // A lost command may never have an outcome. Once applied, wait for a Full
        // rather than expiring an acknowledged write.
        const val HELD_MILLIS = 6_000L
    }
}
