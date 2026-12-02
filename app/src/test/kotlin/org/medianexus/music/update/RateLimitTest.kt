package org.medianexus.music.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** GitHub's rate limit read from its answer (update/RateLimit.kt, the seam for core's W33). */
class RateLimitTest {
    private val now = 1_796_000_000_000L
    private fun headers(vararg pairs: Pair<String, String>): (String) -> String? = { name -> pairs.firstOrNull { it.first.equals(name, true) }?.second }

    @Test
    fun github_s_limit_by_its_headers() {
        val reset = now / 1000 + 600
        assertEquals(reset * 1000, RateLimit.of(403, headers("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "$reset"), now))
        assertEquals(now + 120_000, RateLimit.of(403, headers("retry-after" to "120"), now))
        assertEquals(now + 30_000, RateLimit.of(429, headers("Retry-After" to "30"), now))
        assertEquals(now + RateLimit.FALLBACK_MS, RateLimit.of(429, headers(), now))
        assertEquals(now + RateLimit.FALLBACK_MS, RateLimit.of(403, headers("x-ratelimit-remaining" to "0"), now))
    }

    @Test
    fun anything_else_is_not_the_limit() {
        assertNull(RateLimit.of(403, headers("x-ratelimit-remaining" to "12"), now))
        assertNull(RateLimit.of(403, headers(), now))
        assertNull(RateLimit.of(500, headers("retry-after" to "10"), now))
        assertNull(RateLimit.of(200, headers("x-ratelimit-remaining" to "0"), now))
        // GitHub sends the reset time on every answer: alone it says nothing.
        assertNull(RateLimit.of(403, headers("x-ratelimit-reset" to "${now / 1000 + 600}"), now))
    }

    @Test
    fun retry_after_as_an_http_date_and_numbers_too_large_for_arithmetic() {
        assertEquals(now + 300_000, RateLimit.of(429, headers("Retry-After" to java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.Instant.ofEpochMilli(now + 300_000).atZone(java.time.ZoneOffset.UTC))), now))
        assertEquals(now + RateLimit.LONGEST_MS, RateLimit.of(403, headers("retry-after" to "99999999999999999999999"), now))
        assertEquals(now + RateLimit.LONGEST_MS, RateLimit.of(403, headers("retry-after" to "${Long.MAX_VALUE}"), now))
        assertEquals(now + RateLimit.LONGEST_MS, RateLimit.of(403, headers("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "${Long.MAX_VALUE}"), now))
        assertEquals(now + 1_000, RateLimit.of(403, headers("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "-${Long.MAX_VALUE}"), now))
        assertEquals(now + RateLimit.FALLBACK_MS, RateLimit.of(429, headers("retry-after" to "soon"), now))
    }

    @Test
    fun a_clock_set_back_does_not_prolong_the_wait() {
        val until = RateLimit.of(403, headers("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "${now / 1000 + 600}"), now)!!
        assertFalse(RateLimit.mayAsk(until, now + 1_000))
        // The clock goes back a day: the wait is not a day longer.
        assertTrue(RateLimit.mayAsk(until, now - 86_400_000))
    }

    @Test
    fun a_time_far_off_or_past_is_not_believed() {
        assertEquals(now + RateLimit.LONGEST_MS, RateLimit.of(403, headers("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "${now / 1000 + 86_400}"), now))
        assertEquals(now + 1_000, RateLimit.of(403, headers("x-ratelimit-remaining" to "0", "x-ratelimit-reset" to "${now / 1000 - 60}"), now))
        assertFalse(RateLimit.mayAsk(now + 1, now))
        assertTrue(RateLimit.mayAsk(now, now))
    }
}
