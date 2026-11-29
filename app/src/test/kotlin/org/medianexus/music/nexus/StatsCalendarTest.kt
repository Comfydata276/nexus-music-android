package org.medianexus.music.nexus

import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Test

class StatsCalendarTest {
    @Test
    fun corePeriodsUseTheOffsetAtEachBoundary() {
        val calendar = StatsCalendar(Instant.parse("2026-03-09T15:00:00Z"), ZoneId.of("America/New_York"))
        val today = calendar.span(0)
        val week = calendar.span(1)
        val month = calendar.span(2)
        assertEquals(listOf("Today", "This week", "This month", "All time"), StatsWords.periods)
        assertEquals(Instant.parse("2026-03-09T04:00:00Z").toEpochMilli(), today.getValue("from_ms").jsonPrimitive.long)
        assertEquals(today, week)
        assertEquals(Instant.parse("2026-03-01T05:00:00Z").toEpochMilli(), month.getValue("from_ms").jsonPrimitive.long)
        assertEquals(Instant.parse("2026-03-10T04:00:00Z").toEpochMilli(), month.getValue("before_ms").jsonPrimitive.long)
        assertEquals(0, calendar.span(StatsWords.all).getValue("from_ms").jsonPrimitive.long.toInt())
    }
}
