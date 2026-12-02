package org.medianexus.music.update

/**
 * **GitHub's rate limit** (60 unauthenticated API requests an hour per public address, shared by
 * every device behind the owner's home connection). An answer that is the limit is not a failed
 * check: nothing asks again before the time GitHub gives, by itself or by "Check for updates".
 *
 * **The seam for core (W33):** this object is the whole rule. When core's `update` module has
 * it, [of] and [mayAsk] become calls to core and the words come from core; the updater and the
 * fetch already go through these two and nothing else.
 */
object RateLimit {
    /** When none of GitHub's headers says how long: wait this long rather than ask again. */
    const val FALLBACK_MS = 15 * 60_000L
    /** The longest any wait is taken as (a header far in the future is not believed). */
    const val LONGEST_MS = 2 * 60 * 60_000L

    /**
     * The time before which GitHub must not be asked again, if this answer is its rate limit;
     * null if it is not. `header` gives a header's value by name (any case); `now` in ms.
     * A 403 or 429 counts when `x-ratelimit-remaining` is 0, or `retry-after` or
     * `x-ratelimit-reset` is given; a 429 counts in any case.
     */
    fun of(status: Int, header: (String) -> String?, now: Long): Long? {
        if (status != 403 && status != 429) return null
        val remaining = header("x-ratelimit-remaining")?.trim()
        val retryAfter = header("retry-after")?.trim()?.toLongOrNull()
        val reset = header("x-ratelimit-reset")?.trim()?.toLongOrNull()
        val limited = status == 429 || remaining == "0" || retryAfter != null || (reset != null && remaining == "0")
        if (!limited) return null
        val until = when {
            retryAfter != null -> now + retryAfter * 1_000
            reset != null -> reset * 1_000
            else -> now + FALLBACK_MS
        }
        return until.coerceIn(now + 1_000, now + LONGEST_MS)
    }

    /** Whether GitHub may be asked at `now`, given the time it last said to wait until. */
    fun mayAsk(limitedUntil: Long, now: Long): Boolean = now >= limitedUntil
}
