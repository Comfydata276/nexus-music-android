package org.medianexus.music.ui.stats

import kotlin.math.abs
import kotlin.math.floor
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin/JVM geometry and contract tests for PHONE-S6A (no Android framework or native library).
 */
class HabitLayoutTest {
    private val json = Json { ignoreUnknownKeys = false }

    @Test
    fun slotsCoverWidthAndHitLastPixel() {
        val counts = listOf(1, 2, 7, 24, 31)
        val densities = listOf(1.0f, 1.33f, 1.5f, 2.0f, 2.625f, 2.75f, 3.0f)
        val dpWidths = listOf(328f, 528f)

        for (dpWidth in dpWidths) {
            for (density in densities) {
                val widthPx = dpWidth * density
                val maxBarPx = HABIT_BAR_MAX_WIDTH_DP * density
                for (count in counts) {
                    val slots = layoutSlots(widthPx, count, maxBarWidth = maxBarPx, minBarWidth = 1f)
                    assertEquals("slot count for $count at ${dpWidth}dp@${density}x", count, slots.size)
                    assertEquals(0f, slots.first().left, 0f)
                    assertEquals(widthPx, slots.last().right, 0f)

                    for (i in slots.indices) {
                        val slot = slots[i]
                        assertEquals(i, slot.index)
                        assertTrue("positive width at $i", slot.width > 0f)
                        assertTrue("bar inside slot at $i", slot.barLeft >= slot.left && slot.barRight <= slot.right)
                        assertEquals("bar centred at $i", slot.center, (slot.barLeft + slot.barRight) / 2f, 1e-3f)
                        if (i + 1 < slots.size) {
                            assertEquals("no gap between $i and ${i + 1}", slot.right, slots[i + 1].left, 0f)
                        }
                        assertEquals("slot centre hits index $i", i, slotIndexAt(slot.center, slots))
                        assertEquals("slot left hits index $i", i, slotIndexAt(slot.left, slots))
                    }

                    // Every integer pixel across the width hits the exact slot whose bounds contain it.
                    val lastWholePixel = floor(widthPx).toInt()
                    for (px in 0..lastWholePixel) {
                        val x = px.toFloat()
                        val hit = slotIndexAt(x, slots)
                        assertTrue("hit in range at x=$x", hit in slots.indices)
                        val slot = slots[hit]
                        if (hit == slots.lastIndex) {
                            assertTrue("x=$x inside last slot [${slot.left}, ${slot.right}]", x >= slot.left && x <= slot.right)
                        } else {
                            assertTrue("x=$x inside slot $hit [${slot.left}, ${slot.right})", x >= slot.left && x < slot.right)
                        }
                    }

                    // Last pixel and exact right edge both select the final slot (even if its bar is zero).
                    assertEquals(count - 1, slotIndexAt(widthPx - 1f, slots))
                    assertEquals(count - 1, slotIndexAt(widthPx - 0.01f, slots))
                    assertEquals(count - 1, slotIndexAt(widthPx, slots))
                    assertEquals(0, slotIndexAt(0f, slots))
                }
            }
        }
        assertEquals(-1, slotIndexAt(10f, emptyList()))
    }

    @Test
    fun thirtyOneSlotsAtPhoneWidthAndFortyDpBarCap() {
        // 360 dp portrait minus 16 dp padding each side = 328 dp plot width.
        val slots31 = layoutSlots(width = 328f, count = 31)
        assertEquals(31, slots31.size)
        assertEquals(328f / 31f, slots31[0].width, 0.01f)
        assertEquals(7.05f, slots31[0].barWidth, 0.1f)

        // Single-slot and 2-slot charts cap bars at 40 dp and centre them.
        val slot1 = layoutSlots(width = 328f, count = 1).single()
        assertEquals(40f, slot1.barWidth, 0.001f)
        assertEquals(164f, slot1.center, 0.001f)
        assertEquals(144f, slot1.barLeft, 0.001f)
        assertEquals(184f, slot1.barRight, 0.001f)

        val slots2 = layoutSlots(width = 328f, count = 2)
        for (slot in slots2) {
            assertEquals(40f, slot.barWidth, 0.001f)
            assertEquals(slot.center, (slot.barLeft + slot.barRight) / 2f, 0.001f)
        }

        // Wide landscape 7-slot weekday chart also caps bars at 40 dp.
        val landscape7 = layoutSlots(width = 528f, count = 7)
        for (slot in landscape7) {
            assertEquals(40f, slot.barWidth, 0.001f)
            assertEquals(slot.center, (slot.barLeft + slot.barRight) / 2f, 0.001f)
        }
    }

    @Test
    fun stepsDrawZeroOneFortyThreeAndSixtyFour() {
        // 1:1 dp/px plot of 64 px: 1 step = 1 px, 43 steps = 43 px, 64 steps = 64 px, 0 = 0 px.
        assertEquals(0f, barHeightPx(0, 64f), 0f)
        assertEquals(1f, barHeightPx(1, 64f), 0.001f)
        assertEquals(43f, barHeightPx(43, 64f), 0.001f)
        assertEquals(64f, barHeightPx(64, 64f), 0.001f)

        // High fractional density (2.625x): proportional heights, 0 stays 0.
        val hiPlot = 64f * 2.625f
        assertEquals(0f, barHeightPx(0, hiPlot), 0f)
        assertEquals(2.625f, barHeightPx(1, hiPlot), 0.001f)
        assertEquals(43f * 2.625f, barHeightPx(43, hiPlot), 0.001f)
        assertEquals(hiPlot, barHeightPx(64, hiPlot), 0.001f)

        // Sub-1.0 density (0.75x): 1 step must still draw at least 1 physical pixel (never vanishes).
        assertTrue("1 step at 0.75x draws >= 1 px", barHeightPx(1, 48f) >= 1f)
        assertEquals(0f, barHeightPx(0, 48f), 0f)

        // Baseline, zero slot keeping its place, and today marker below plot even at height 0.
        val bars = listOf(
            HabitBar("1", "Day 1 · 0 starts", height = 0, today = true),
            HabitBar("2", "Day 2 · 1 start", height = 1, today = false),
            HabitBar("3", "Day 3 · 2 starts", height = 43, today = false),
            HabitBar("4", "Day 4 · 3 starts", height = 64, today = false),
        )
        val slots = layoutSlots(width = 328f, count = bars.size)
        val placed = layoutBars(bars, slots, plotHeightPx = 64f, todayGapPx = 4f, todayHeightPx = 2f)
        assertEquals(4, placed.size)

        // Slot 0: zero height, keeps its slot, has today marker below plot with 4 dp gap and 2 dp height.
        assertFalse(placed[0].hasBar)
        assertEquals(0f, placed[0].barHeight, 0f)
        assertEquals(64f, placed[0].barBottom, 0f)
        assertEquals(slots[0], placed[0].slot)
        assertEquals(68f, placed[0].todayMarkerTop)
        assertEquals(70f, placed[0].todayMarkerBottom)

        // Slots 1, 2, 3: rise upward from baseline y = 64, no today marker.
        assertTrue(placed[1].hasBar)
        assertEquals(63f, placed[1].barTop, 0.001f)
        assertEquals(64f, placed[1].barBottom, 0f)
        assertNull(placed[1].todayMarkerTop)

        assertTrue(placed[2].hasBar)
        assertEquals(21f, placed[2].barTop, 0.001f)
        assertEquals(43f, placed[2].barHeight, 0.001f)

        assertTrue(placed[3].hasBar)
        assertEquals(0f, placed[3].barTop, 0.001f)
        assertEquals(64f, placed[3].barHeight, 0.001f)

        // Quiet month keeps all 31 slots with zero coloured height.
        val quietSlots = layoutSlots(width = 328f, count = HabitFixtures.quietMonthChart.bars.size)
        val quietPlaced = layoutBars(HabitFixtures.quietMonthChart.bars, quietSlots, 64f, 4f, 2f)
        assertEquals(31, quietPlaced.size)
        assertTrue(quietPlaced.none { it.hasBar })
    }

    @Test
    fun midMonthFirstSlotIsFirstReturnedBar() {
        // Single-day first month ("31 Aug 2026"): slot 0 is day 31, never padded to day 1.
        val oneDay = HabitFixtures.oneDayFirstMonthChart
        val oneSlots = layoutSlots(width = 328f, count = oneDay.bars.size)
        assertEquals(1, oneSlots.size)
        assertEquals("31", oneDay.bars[0].tick)
        val oneTicks = layoutTicks(listOf(TickInput(0, "31", 16f)), oneSlots, 328f)
        assertEquals(1, oneTicks.ticks.size)
        assertEquals(164f, (oneTicks.ticks[0].left + oneTicks.ticks[0].right) / 2f, 0.01f)

        // Leap-day first month ("29 Feb 2024"): 1 slot, full height 64.
        val leap = HabitFixtures.leapDayChart
        val leapSlots = layoutSlots(width = 328f, count = leap.bars.size)
        val leapBars = layoutBars(leap.bars, leapSlots, 64f, 4f, 2f)
        assertEquals(1, leapBars.size)
        assertEquals(64f, leapBars[0].barHeight, 0.001f)

        // Partial first month ("4–31 Jan 1970"): 28 slots, slot 0 is day 4.
        val partial = HabitFixtures.midMonthPartialChart
        val partialSlots = layoutSlots(width = 328f, count = partial.bars.size)
        assertEquals(28, partialSlots.size)
        assertEquals("4", partial.bars[0].tick)
        assertEquals(0f, partialSlots[0].left, 0f)
    }

    @Test
    fun ticksStayInsideAndNeverCollide() {
        val plotWidth = 328f
        val minGap = 4f

        // 1. Ordinary 31-day ticks at 1.0x fit on one row; first and last clamped inside [0, 328].
        val slots31 = layoutSlots(plotWidth, 31)
        val normalInputs = HabitFixtures.thirtyOneDayMonthChart.bars.mapIndexed { i, b ->
            TickInput(i, b.tick, if (b.tick.isEmpty()) 0f else b.tick.length * 8f)
        }
        val normal = layoutTicks(normalInputs, slots31, plotWidth, minGap)
        assertEquals(listOf("1", "8", "15", "22", "31"), normal.ticks.map { it.label })
        assertEquals(1, normal.rowCount)
        assertTicksValid(normal, plotWidth, minGap)
        // Middle tick ("15" at slot 14) is centred under its slot.
        val tick15 = normal.ticks.first { it.label == "15" }
        assertEquals(slots31[14].center, (tick15.left + tick15.right) / 2f, 0.01f)

        // 2. Awkward final pair ("29" and "31") at large text width: collides on row 0, moves to row 1.
        val awkwardInputs = listOf(
            TickInput(0, "1", 24f),
            TickInput(7, "8", 24f),
            TickInput(14, "15", 36f),
            TickInput(28, "29", 40f),
            TickInput(30, "31", 40f),
        )
        val awkward = layoutTicks(awkwardInputs, slots31, plotWidth, minGap)
        assertEquals(listOf("1", "8", "15", "29", "31"), awkward.ticks.map { it.label })
        assertTrue("awkward final pair spills to second row", awkward.rowCount >= 2)
        assertTicksValid(awkward, plotWidth, minGap)

        // 3. Weekday ticks at 2.0x text scale (wide labels): stagger cleanly, never shortened.
        val slots7 = layoutSlots(plotWidth, 7)
        val wideWeekdays = HabitFixtures.weekdayChart().bars.mapIndexed { i, b ->
            TickInput(i, b.tick, 62f)
        }
        val weekdayLayout = layoutTicks(wideWeekdays, slots7, plotWidth, minGap)
        assertEquals(listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"), weekdayLayout.ticks.map { it.label })
        assertTrue("2.0x weekdays stagger onto >= 2 rows", weekdayLayout.rowCount >= 2)
        assertTicksValid(weekdayLayout, plotWidth, minGap)

        // 4. Hour ticks ("12 am", "6 am", "12 pm", "6 pm"): never shortened, blank ticks ignored.
        val slots24 = layoutSlots(plotWidth, 24)
        val hourInputs = HabitFixtures.hourChart().bars.mapIndexed { i, b ->
            TickInput(i, b.tick, if (b.tick.isEmpty()) 0f else 48f)
        }
        val hourLayout = layoutTicks(hourInputs, slots24, plotWidth, minGap)
        assertEquals(listOf("12 am", "6 am", "12 pm", "6 pm"), hourLayout.ticks.map { it.label })
        assertTicksValid(hourLayout, plotWidth, minGap)

        // 5. All-blank ticks take zero rows and zero ticks.
        val allBlank = layoutTicks(List(7) { TickInput(it, "", 0f) }, slots7, plotWidth, minGap)
        assertEquals(0, allBlank.rowCount)
        assertTrue(allBlank.ticks.isEmpty())
    }

    @Test
    fun monthButtonsRespectMinSizeGapStackingAndStablePositions() {
        val available = 328f

        // Both absent: zero height, both rects null.
        val none = layoutMonthButtons(available, null, null, null, null)
        assertNull(none.previous)
        assertNull(none.next)
        assertFalse(none.stacked)
        assertEquals(0f, none.totalHeight, 0f)

        // Both present and fit side-by-side at 1.0x: >= 48x48, >= 8 dp gap, prev at start, next at end.
        val both = layoutMonthButtons(available, previousWidth = 136f, previousHeight = 40f, nextWidth = 112f, nextHeight = 40f)
        assertFalse(both.stacked)
        val prevBoth = assertNotNullAndGet(both.previous)
        val nextBoth = assertNotNullAndGet(both.next)
        assertTrue(prevBoth.width >= 48f && prevBoth.height >= 48f)
        assertTrue(nextBoth.width >= 48f && nextBoth.height >= 48f)
        assertEquals(0f, prevBoth.left, 0f)
        assertEquals(available, nextBoth.right, 0f)
        assertTrue("gap >= 8 dp", nextBoth.left - prevBoth.right >= 8f)

        // Remaining button keeps its exact position when the other disappears (no slide under a second tap).
        val onlyNext = layoutMonthButtons(available, previousWidth = null, previousHeight = null, nextWidth = 112f, nextHeight = 40f)
        assertNull(onlyNext.previous)
        val nextAlone = assertNotNullAndGet(onlyNext.next)
        assertEquals(nextBoth.left, nextAlone.left, 0f)
        assertEquals(nextBoth.right, nextAlone.right, 0f)
        assertEquals(nextBoth.top, nextAlone.top, 0f)

        val onlyPrev = layoutMonthButtons(available, previousWidth = 136f, previousHeight = 40f, nextWidth = null, nextHeight = null)
        assertNull(onlyPrev.next)
        val prevAlone = assertNotNullAndGet(onlyPrev.previous)
        assertEquals(prevBoth.left, prevAlone.left, 0f)
        assertEquals(prevBoth.right, prevAlone.right, 0f)
        assertEquals(prevBoth.top, prevAlone.top, 0f)

        // Tiny label still enforces 48x48 dp minimum touch area.
        val tiny = layoutMonthButtons(available, previousWidth = 20f, previousHeight = 16f, nextWidth = null, nextHeight = null)
        val tinyPrev = assertNotNullAndGet(tiny.previous)
        assertEquals(48f, tinyPrev.width, 0f)
        assertEquals(48f, tinyPrev.height, 0f)

        // Large text (1.3x / 2.0x) where prev + 8 + next > 328 dp: stack in order with >= 8 dp vertical gap.
        val stacked = layoutMonthButtons(available, previousWidth = 210f, previousHeight = 56f, nextWidth = 180f, nextHeight = 56f)
        assertTrue("must stack when both would clip", stacked.stacked)
        val prevStacked = assertNotNullAndGet(stacked.previous)
        val nextStacked = assertNotNullAndGet(stacked.next)
        assertEquals(0f, prevStacked.top, 0f)
        assertEquals(prevStacked.bottom + 8f, nextStacked.top, 0.001f)
        assertEquals(nextStacked.bottom, stacked.totalHeight, 0.001f)
        assertTrue(prevStacked.right <= available && nextStacked.right <= available)
    }

    @Test
    fun decodeHabitsVerbatim() {
        // 1. Single chart matching core's `habit_words_and_steps`.
        val oneDay = json.decodeFromString<HabitChart>(HabitFixtures.ONE_DAY_CHART_JSON)
        assertEquals(HabitFixtures.oneDayFirstMonthChart, oneDay)

        // 2. Overview empty fragment.
        val overview = json.decodeFromString<HabitsView>(HabitFixtures.OVERVIEW_EMPTY_JSON)
        assertTrue(overview.habits.isEmpty())
        assertEquals("", overview.habitsNote)

        // 3. Empty look-back with unreadable warning (curly apostrophe preserved verbatim).
        val emptyWarning = json.decodeFromString<HabitsView>(HabitFixtures.EMPTY_WARNING_JSON)
        assertTrue(emptyWarning.habits.isEmpty())
        assertEquals(HabitFixtures.UNREADABLE_NOTE, emptyWarning.habitsNote)

        // 4. Multi-chart view with null links, empty range, blank tick, and both notes.
        val multi = json.decodeFromString<HabitsView>(HabitFixtures.HABITS_VIEW_BOTH_NOTES_JSON)
        assertEquals(2, multi.habits.size)
        assertNull(multi.habits[0].previous)
        assertEquals(MonthLink("Next month", "2026-09"), multi.habits[0].next)
        assertEquals("", multi.habits[1].range)
        assertNull(multi.habits[1].previous)
        assertNull(multi.habits[1].next)
        assertEquals(listOf("12 am", ""), multi.habits[1].bars.map { it.tick })
        assertEquals(HabitFixtures.BOTH_NOTES, multi.habitsNote)

        // 5. Deliberately unusual words and opaque tokens copied untouched.
        val unusual = json.decodeFromString<HabitsView>(HabitFixtures.UNUSUAL_WORDS_JSON)
        val chart = unusual.habits.single()
        assertEquals("  Zebra starts — test  ", chart.title)
        assertEquals("29 Feb 2024 – 1 Mar 2024", chart.range)
        assertEquals("Ceiling · 99,999 listens", chart.scale)
        assertEquals(MonthLink("Earlier span", "opaque/token:prev+1"), chart.previous)
        assertEquals(MonthLink("Later span", "opaque/token:next+2"), chart.next)
        assertEquals(2, chart.bars.size)
        assertEquals("Today, Thu 29 Feb 2024 · 0 listens", chart.bars[0].text)
        assertEquals(0, chart.bars[0].height)
        assertTrue(chart.bars[0].today)
        assertEquals("", chart.bars[1].tick)
        assertEquals(1, chart.bars[1].height)
        assertFalse(chart.bars[1].today)
        assertEquals("Custom notice — kept verbatim.", unusual.habitsNote)
    }

    @Test
    fun stackedMonthButtonsKeepSlotWhenEitherHidden() {
        for (available in listOf(328f, 288f)) {
            val prevW = 225f
            val prevH = 54f
            val nextW = 176f
            val nextH = 54f
            val both = layoutMonthButtons(available, prevW, prevH, nextW, nextH, showPrevious = true, showNext = true)
            assertTrue("stacked at $available", both.stacked)
            val prevBoth = assertNotNullAndGet(both.previous)
            val nextBoth = assertNotNullAndGet(both.next)

            // Hide Previous: Next stays on row 2 at the exact same bounds and totalHeight.
            val noPrev = layoutMonthButtons(available, prevW, prevH, nextW, nextH, showPrevious = false, showNext = true)
            assertNull(noPrev.previous)
            assertTrue(noPrev.stacked)
            assertEquals(nextBoth, noPrev.next)
            assertEquals(both.totalHeight, noPrev.totalHeight, 0f)

            // Hide Next: Previous stays on row 1 at the exact same bounds and totalHeight.
            val noNext = layoutMonthButtons(available, prevW, prevH, nextW, nextH, showPrevious = true, showNext = false)
            assertNull(noNext.next)
            assertTrue(noNext.stacked)
            assertEquals(prevBoth, noNext.previous)
            assertEquals(both.totalHeight, noNext.totalHeight, 0f)
        }
    }

    @Test
    fun ticksCarryOriginalInputIndexAcrossBlanks() {
        val slots = layoutSlots(328f, 7)
        val inputs = listOf(
            TickInput(0, "", 0f),
            TickInput(1, "Tue", 24f),
            TickInput(2, "   ", 10f),
            TickInput(99, "OutOfRange", 30f),
            TickInput(6, "Sun", 24f),
        )
        val layout = layoutTicks(inputs, slots, 328f)
        assertEquals(listOf("Tue", "Sun"), layout.ticks.map { it.label })
        assertEquals(listOf(1, 4), layout.ticks.map { it.inputIndex })
    }

    @Test
    fun missingBarsFailsDecoding() {
        val missingBarsJson =
            """{"title":"Song starts by day","range":"31 Aug 2026","scale":"Full height · 2 starts","previous":null,"next":null}"""
        for (decoder in listOf(json, Json { ignoreUnknownKeys = true })) {
            val failed = runCatching { decoder.decodeFromString<HabitChart>(missingBarsJson) }.exceptionOrNull()
            assertTrue("missing 'bars' must fail decoding (got $failed)", failed is SerializationException)
        }
    }

    @Test
    fun fixturesMatchCoreWordingAndLinkRules() {
        val dayPattern = Regex("""^(Today, )?(Mon|Tue|Wed|Thu|Fri|Sat|Sun) [1-9][0-9]? (Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) [0-9]{4} · [0-9,]+ starts?$""")
        val dayCharts = listOf(
            HabitFixtures.weekCrossingNewYearChart,
            HabitFixtures.thisMonthDayChart,
            HabitFixtures.thirtyOneDayMonthChart,
            HabitFixtures.aprilWithBothLinksChart,
            HabitFixtures.oneDayFirstMonthChart,
            HabitFixtures.leapDayChart,
            HabitFixtures.midMonthPartialChart,
            HabitFixtures.quietMonthChart,
            HabitFixtures.twoOutOfThreeChart,
            HabitFixtures.lastMonthChart,
        )
        for (chart in dayCharts) {
            for (bar in chart.bars) {
                assertTrue("core date wording for '${chart.range}': '${bar.text}'", dayPattern.matches(bar.text))
                assertEquals("Today prefix matches bar.today in '${chart.range}': '${bar.text}'", bar.today, bar.text.startsWith("Today, "))
            }
            if (chart.bars.any { it.today }) {
                assertNull("month containing today cannot offer Next link: ${chart.range}", chart.next)
            }
        }
        assertEquals("Thu 3 Dec 2026 · 1 start", HabitFixtures.thisMonthDayChart.bars[2].text)
        assertEquals("Today, Sun 20 Dec 2026 · 0 starts", HabitFixtures.thisMonthDayChart.bars[19].text)
        assertEquals("Today, Tue 31 Aug 2027 · 0 starts", HabitFixtures.thirtyOneDayMonthChart.bars[30].text)
        assertNull(HabitFixtures.thirtyOneDayMonthChart.next)
        assertEquals("Mon 2 Nov 2026 · 2 starts", HabitFixtures.twoOutOfThreeChart.bars[1].text)
        assertNull(HabitFixtures.twoOutOfThreeChart.previous)
        assertEquals("Mon 15 Apr 2024 · 1 start", HabitFixtures.aprilWithBothLinksChart.bars[14].text)
    }

    private fun assertTicksValid(layout: TickLayout, plotWidth: Float, minGap: Float) {
        assertTrue("at least one tick", layout.ticks.isNotEmpty())
        assertTrue("rowCount matches max row", layout.rowCount == layout.ticks.maxOf { it.row } + 1)
        for (tick in layout.ticks) {
            assertTrue("tick '${tick.label}' left >= 0 (${tick.left})", tick.left >= -1e-4f)
            assertTrue("tick '${tick.label}' right <= $plotWidth (${tick.right})", tick.right <= plotWidth + 1e-4f)
            assertTrue("tick '${tick.label}' non-blank", tick.label.isNotBlank())
        }
        // Order preserved by slotIndex.
        val slotIndices = layout.ticks.map { it.slotIndex }
        assertEquals("order preserved", slotIndices.sorted(), slotIndices)
        // No collisions on any row.
        for (row in 0 until layout.rowCount) {
            val rowTicks = layout.ticks.filter { it.row == row }
            for (i in 0 until rowTicks.lastIndex) {
                val a = rowTicks[i]
                val b = rowTicks[i + 1]
                assertTrue(
                    "collision on row $row between '${a.label}' (${a.right}) and '${b.label}' (${b.left})",
                    b.left >= a.right + minGap - 1e-4f,
                )
            }
        }
        // Check tolerance helper unused warning avoidance via abs check on first tick.
        assertTrue(abs(layout.ticks.first().left) >= 0f)
    }

    private fun assertNotNullAndGet(rect: ButtonRect?): ButtonRect {
        assertNotNull(rect)
        return rect!!
    }
}
