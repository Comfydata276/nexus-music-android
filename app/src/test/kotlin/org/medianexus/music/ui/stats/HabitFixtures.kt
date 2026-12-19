package org.medianexus.music.ui.stats

/**
 * Made-up Kotlin and JSON fixtures mirroring core's `habits::tests` cases across every period
 * and edge case: single start, 31-day month, mid-month starts, quiet month, empty today,
 * 2-out-of-3 rounding (43 steps), warnings, and legacy overview empty view.
 */
internal object HabitFixtures {
    const val ESTIMATE_NOTE = "Some listening times are estimates."
    const val UNREADABLE_NOTE = "Some records couldn’t be read. These figures may be incomplete."
    const val BOTH_NOTES = "$ESTIMATE_NOTE $UNREADABLE_NOTE"

    private fun clockLabel(hour: Int): String {
        val number = (hour + 11) % 12 + 1
        return "$number ${if (hour < 12) "am" else "pm"}"
    }

    fun hourChart(
        scale: String = "Full height · 1 start",
        heights: Map<Int, Int> = mapOf(0 to 64),
        counts: Map<Int, String> = mapOf(0 to "1 start"),
    ): HabitChart = HabitChart(
        title = "Song starts by hour",
        range = "",
        scale = scale,
        previous = null,
        next = null,
        bars = List(24) { hour ->
            val start = clockLabel(hour)
            val end = clockLabel((hour + 1) % 24)
            HabitBar(
                tick = if (hour % 6 == 0) start else "",
                text = "$start to $end · ${counts[hour] ?: "0 starts"}",
                height = heights[hour] ?: 0,
                today = false,
            )
        },
    )

    fun weekdayChart(
        scale: String = "Full height · 2 starts",
        heights: List<Int> = listOf(0, 0, 0, 32, 0, 0, 64),
        counts: List<String> = listOf("0 starts", "0 starts", "0 starts", "1 start", "0 starts", "0 starts", "2 starts"),
    ): HabitChart {
        val names = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        return HabitChart(
            title = "Song starts by weekday",
            range = "",
            scale = scale,
            previous = null,
            next = null,
            bars = names.mapIndexed { i, name ->
                HabitBar(
                    tick = name.take(3),
                    text = "$name · ${counts[i]}",
                    height = heights[i],
                    today = false,
                )
            },
        )
    }

    /** Today chip: 24-slot hour chart with a single start filling its bar. */
    val todayView = HabitsView(
        habits = listOf(hourChart()),
        habitsNote = "",
    )

    /** This week crossing New Year: 4 slots Mon–Thu, no month links. */
    val weekCrossingNewYearChart = HabitChart(
        title = "Song starts by day",
        range = "29 Dec 2025 – 1 Jan 2026",
        scale = "Full height · 1 start",
        previous = null,
        next = null,
        bars = listOf(
            HabitBar("Mon", "Mon 29 Dec 2025 · 0 starts", 0, today = false),
            HabitBar("Tue", "Tue 30 Dec 2025 · 0 starts", 0, today = false),
            HabitBar("Wed", "Wed 31 Dec 2025 · 0 starts", 0, today = false),
            HabitBar("Thu", "Today, Thu 1 Jan 2026 · 1 start", 64, today = true),
        ),
    )

    /** This month (1–20 Dec 2026): empty today at slot 19, heights 32 and 64. */
    val thisMonthDayChart = HabitChart(
        title = "Song starts by day",
        range = "1–20 Dec 2026",
        scale = "Full height · 2 starts",
        previous = null,
        next = null,
        bars = List(20) { index ->
            val day = index + 1
            val tick = if (day in setOf(1, 8, 15, 20)) day.toString() else ""
            val (height, starts) = when (day) {
                3 -> 32 to "1 start"
                17 -> 64 to "2 starts"
                else -> 0 to "0 starts"
            }
            val lead = if (day == 20) "Today, " else ""
            HabitBar(
                tick = tick,
                text = "${lead}Day $day Dec 2026 · $starts",
                height = height,
                today = day == 20,
            )
        },
    )

    /** 31-day month from `habit_words_and_steps` with 1-step bar (1 vs 1,200), tied peaks and zeros. */
    val thirtyOneDayMonthChart = HabitChart(
        title = "Song starts by day",
        range = "1–31 Aug 2027",
        scale = "Full height · 1,200 starts",
        previous = MonthLink("Previous month", "2027-07"),
        next = MonthLink("Next month", "2027-09"),
        bars = List(31) { index ->
            val day = index + 1
            val tick = if (day in setOf(1, 8, 15, 22, 31)) day.toString() else ""
            val (height, starts) = when (day) {
                1 -> 1 to "1 start"
                2 -> 64 to "1,200 starts"
                3 -> 64 to "1,200 starts"
                else -> 0 to "0 starts"
            }
            HabitBar(
                tick = tick,
                text = "Day $day Aug 2027 · $starts",
                height = height,
                today = day == 31,
            )
        },
    )

    /** Clipped one-day first month from `habit_words_and_steps`. */
    val oneDayFirstMonthChart = HabitChart(
        title = "Song starts by day",
        range = "31 Aug 2026",
        scale = "Full height · 2 starts",
        previous = null,
        next = MonthLink("Next month", "2026-09"),
        bars = listOf(
            HabitBar("31", "Mon 31 Aug 2026 · 1 start", 32, today = false),
        ),
    )

    /** Single leap day first month from `month_links`. */
    val leapDayChart = HabitChart(
        title = "Song starts by day",
        range = "29 Feb 2024",
        scale = "Full height · 4 starts",
        previous = null,
        next = MonthLink("Next month", "2024-03"),
        bars = listOf(
            HabitBar("29", "Thu 29 Feb 2024 · 4 starts", 64, today = false),
        ),
    )

    /** Mid-month start (`4–31 Jan 1970`) from `month_links`: 28 slots starting on day 4. */
    val midMonthPartialChart = HabitChart(
        title = "Song starts by day",
        range = "4–31 Jan 1970",
        scale = "Full height · 1 start",
        previous = null,
        next = MonthLink("Next month", "1970-02"),
        bars = List(28) { index ->
            val day = index + 4
            val tick = if (day in setOf(4, 8, 15, 22, 31)) day.toString() else ""
            HabitBar(
                tick = tick,
                text = "Day $day Jan 1970 · ${if (day == 4) "1 start" else "0 starts"}",
                height = if (day == 4) 64 else 0,
                today = false,
            )
        },
    )

    /** Quiet middle month (`1–31 Mar 2024`) from `month_links`. */
    val quietMonthChart = HabitChart(
        title = "Song starts by day",
        range = "1–31 Mar 2024",
        scale = "No starts this month.",
        previous = MonthLink("Previous month", "2024-02"),
        next = MonthLink("Next month", "2024-04"),
        bars = List(31) { index ->
            val day = index + 1
            val tick = if (day in setOf(1, 8, 15, 22, 31)) day.toString() else ""
            HabitBar(tick = tick, text = "Day $day Mar 2024 · 0 starts", height = 0, today = false)
        },
    )

    /** Active month with both links (`1–30 Apr 2024`) from core's `month_links` test. */
    val aprilWithBothLinksChart = HabitChart(
        title = "Song starts by day",
        range = "1–30 Apr 2024",
        scale = "Full height · 4 starts",
        previous = MonthLink("Previous month", "2024-03"),
        next = MonthLink("Next month", "2024-05"),
        bars = List(30) { index ->
            val day = index + 1
            val date = java.time.LocalDate.of(2024, 4, day)
            val wd = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")[date.dayOfWeek.value - 1]
            val tick = if (day in setOf(1, 8, 15, 22, 30)) day.toString() else ""
            val (height, starts) = if (day == 15) 16 to "1 start" else 0 to "0 starts"
            HabitBar(tick = tick, text = "$wd $day Apr 2024 · $starts", height = height, today = false)
        },
    )

    /** Active month with both links (`1–30 Apr 2024`) and a 2-out-of-3 43-step bar (`1–30 Nov 2026`). */
    val twoOutOfThreeChart = HabitChart(
        title = "Song starts by day",
        range = "1–30 Nov 2026",
        scale = "Full height · 3 starts",
        previous = MonthLink("Previous month", "2026-10"),
        next = MonthLink("Next month", "2026-12"),
        bars = List(30) { index ->
            val day = index + 1
            val tick = if (day in setOf(1, 8, 15, 22, 30)) day.toString() else ""
            val (height, starts) = when (day) {
                1 -> 21 to "1 start"
                2 -> 43 to "2 starts"
                else -> 0 to "0 starts"
            }
            HabitBar(tick = tick, text = "Day $day Nov 2026 · $starts", height = height, today = false)
        },
    )

    /** Month with only Previous link (last month of period). */
    val lastMonthChart = HabitChart(
        title = "Song starts by day",
        range = "1–31 Dec 2024",
        scale = "Full height · 1 start",
        previous = MonthLink("Previous month", "2024-11"),
        next = null,
        bars = List(31) { index ->
            val day = index + 1
            val tick = if (day in setOf(1, 8, 15, 22, 31)) day.toString() else ""
            HabitBar(tick = tick, text = "Day $day Dec 2024 · ${if (day == 2) "1 start" else "0 starts"}", height = if (day == 2) 64 else 0, today = false)
        },
    )

    val emptyWithWarningView = HabitsView(habits = emptyList(), habitsNote = UNREADABLE_NOTE)
    val legacyOverviewEmptyView = HabitsView(habits = emptyList(), habitsNote = "")
    val bothNotesView = HabitsView(habits = listOf(hourChart()), habitsNote = BOTH_NOTES)

    /** Exact JSON from core's `habit_words_and_steps` test. */
    const val ONE_DAY_CHART_JSON =
        """{"title":"Song starts by day","range":"31 Aug 2026","scale":"Full height · 2 starts","previous":null,"next":{"label":"Next month","token":"2026-09"},"bars":[{"tick":"31","text":"Mon 31 Aug 2026 · 1 start","height":32,"today":false}]}"""

    const val OVERVIEW_EMPTY_JSON = """{"habits":[],"habits_note":""}"""

    const val EMPTY_WARNING_JSON =
        """{"habits":[],"habits_note":"Some records couldn’t be read. These figures may be incomplete."}"""

    const val HABITS_VIEW_BOTH_NOTES_JSON =
        """{"habits":[{"title":"Song starts by day","range":"31 Aug 2026","scale":"Full height · 2 starts","previous":null,"next":{"label":"Next month","token":"2026-09"},"bars":[{"tick":"31","text":"Mon 31 Aug 2026 · 1 start","height":32,"today":false}]},{"title":"Song starts by hour","range":"","scale":"Full height · 2 starts","previous":null,"next":null,"bars":[{"tick":"12 am","text":"12 am to 1 am · 2 starts","height":64,"today":false},{"tick":"","text":"1 am to 2 am · 0 starts","height":0,"today":false}]}],"habits_note":"Some listening times are estimates. Some records couldn’t be read. These figures may be incomplete."}"""

    /** Deliberately unusual strings to prove no trimming, rewriting or parsing in Kotlin. */
    const val UNUSUAL_WORDS_JSON =
        """{"habits":[{"title":"  Zebra starts — test  ","range":"29 Feb 2024 – 1 Mar 2024","scale":"Ceiling · 99,999 listens","previous":{"label":"Earlier span","token":"opaque/token:prev+1"},"next":{"label":"Later span","token":"opaque/token:next+2"},"bars":[{"tick":"29","text":"Today, Thu 29 Feb 2024 · 0 listens","height":0,"today":true},{"tick":"","text":"Fri 1 Mar 2024 · 1 listen","height":1,"today":false}]}],"habits_note":"Custom notice — kept verbatim."}"""
}
