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
     *
     * **What classifies:** a 429, always; a 403 only with `x-ratelimit-remaining: 0` (the
     * primary limit) or with a `retry-after` (a secondary limit). `x-ratelimit-reset` alone does
     * not (GitHub sends it on every answer), nor any other status.
     *
     * **How long:** `retry-after` first (seconds, or an HTTP date), then `x-ratelimit-reset`
     * (epoch seconds), else [FALLBACK_MS]. Every number is brought within one second and
     * [LONGEST_MS] of `now` *before* any arithmetic, so no header, however large, overflows.
     */
    fun of(status: Int, header: (String) -> String?, now: Long): Long? {
        if (status != 403 && status != 429) return null
        val remaining = header("x-ratelimit-remaining")?.trim()
        val retryAfter = header("retry-after")?.trim()?.takeIf { it.isNotEmpty() }
        val limited = status == 429 || remaining == "0" || retryAfter != null
        if (!limited) return null
        val longestS = LONGEST_MS / 1_000
        val waitMs = retryAfter?.let { text ->
            text.toBigIntegerOrNull()?.let { seconds -> seconds.coerceIn(0.toBigInteger(), longestS.toBigInteger()).toLong() * 1_000 }
                ?: httpDate(text)?.let { at -> (at.coerceIn(now - LONGEST_MS, now + LONGEST_MS)) - now }
        } ?: header("x-ratelimit-reset")?.trim()?.toBigIntegerOrNull()?.let { reset ->
            val nowS = now / 1_000
            reset.coerceIn((nowS - longestS).toBigInteger(), (nowS + longestS).toBigInteger()).toLong() * 1_000 - now
        } ?: FALLBACK_MS
        return now + waitMs.coerceIn(1_000, LONGEST_MS)
    }

    private fun httpDate(text: String): Long? = try {
        java.time.ZonedDateTime.parse(text, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    } catch (_: java.time.format.DateTimeParseException) {
        null
    }

    /** Whether GitHub may be asked at `now`, given the time it last said to wait until. A time
     *  further off than [LONGEST_MS] can only be a clock set back since: it is not waited for. */
    fun mayAsk(limitedUntil: Long, now: Long): Boolean = now >= limitedUntil || limitedUntil - now > LONGEST_MS
}
