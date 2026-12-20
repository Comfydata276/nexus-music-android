package org.medianexus.music.ui.stats

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.parts.CardKind

/** Reserved for PHONE-S6: one month navigation link from core's `habits::MonthLink`. */
internal data class MonthLink(val label: String, val token: String)

/** Reserved for PHONE-S6: one bar slot from core's `habits::HabitBar`. */
internal data class HabitBar(val tick: String, val text: String, val height: Int, val today: Boolean)

/** Reserved for PHONE-S6: one distribution/daily chart from core's `habits::HabitChart`. */
internal data class HabitChart(
    val title: String,
    val range: String,
    val scale: String,
    val previous: MonthLink?,
    val next: MonthLink?,
    val bars: List<HabitBar>,
)

/**
 * Ready-to-place runs for the "First song …" block under the six look-back figures, supplied by
 * core. Kotlin joins and punctuates nothing: only [title] may be shortened (to at most two lines'
 * worth with an ellipsis), while [artist] and [time] wrap freely with no overall line cap so the
 * clock is never lost. [sentence] is the complete accessible sentence read by TalkBack.
 */
internal data class FirstSongRuns(
    /** Lead-in including its colon and trailing space, e.g. `"First song today: "`. */
    val leadIn: String,
    /** Song title run (the only run that may be shortened). */
    val title: String,
    /** Ready-to-place artist run including its leading separator, e.g. `" by Juniper Static"`, or null when absent. */
    val artist: String?,
    /** Ready-to-place date/time run including its leading separator, e.g. `", 9:16 am"` or `", Sat 19 Dec 2026, about 9:16 am"`. */
    val time: String,
    /** Complete accessible sentence from core for TalkBack. */
    val sentence: String,
)

/**
 * One section of "Your stats", in the order given by the view: either a horizontal shelf of
 * ranked cards or the numbered list of top songs.
 */
internal sealed interface StatsSection {
    val id: String
    val title: String

    data class Shelf(
        override val id: String,
        override val title: String,
        val kind: CardKind,
        val rows: List<StatsView.Rank>,
    ) : StatsSection

    data class Songs(
        override val id: String,
        override val title: String,
        val rows: List<StatsView.Rank>,
    ) : StatsSection
}

/**
 * What the "Your stats" page renders for one period, whether backed by legacy `/events/overview`
 * (4 figures, optional partial-cap notice, no first-song runs, legacy About text and name-matching)
 * or `/events/lookback` (6 figures, optional ready-to-place first-song runs, core About text with
 * the 30-second note, final names/subtitles/section order from core, ID-only library matching).
 *
 * Stage 1 renders look-back views from a small fake in tests; Stage 2 maps core's real view
 * directly into this type without changing page layout.
 */
internal data class StatsView(
    val starts: Long,
    val firstMs: Long?,
    val figures: List<Pair<String, String>>,
    val firstSong: FirstSongRuns? = null,
    val partial: String? = null,
    val about: String = "",
    val empty: String = "",
    val sections: List<StatsSection> = emptyList(),
    /** Reserved for PHONE-S6: decoded verbatim from core's `StatsView.habits`. */
    val habits: List<HabitChart> = emptyList(),
    /** Reserved for PHONE-S6: decoded verbatim from core's `StatsView.habits_note` (kept even when `starts == 0`). */
    val habitsNote: String = "",
    /** True only for legacy `/events/overview` responses that keep today's existing four-figure
     *  sizing untouched. */
    val legacyOverview: Boolean = false,
) {
    data class Rank(
        val key: String,
        /** Resolved library/playlist/genre ID to open on tap (null when unmatched/deleted).
         *  Kept distinct from recorded [key] so rank/cover keys stay stable across rematches. */
        val openId: String? = key.takeIf { it.isNotEmpty() },
        val name: String,
        val subtitle: String = "",
        val starts: String = "",
        /** Kept only for legacy overview matching (album artistLabel). */
        val detail: String = "",
        val album: String = "",
    )

    val songs: List<Rank>
        get() = sections.filterIsInstance<StatsSection.Songs>().firstOrNull()?.rows.orEmpty()

    val hasPlaylists: Boolean
        get() = sections.any { it is StatsSection.Shelf && it.kind == CardKind.PLAYLIST && it.rows.isNotEmpty() }

    companion object {
        val empty = StatsView(starts = 0, firstMs = null, figures = emptyList(), legacyOverview = true)

        /** Decodes core's serialized `lookback::StatsView` JSON verbatim, including 2-element
         *  figure arrays, ready-to-place first-song runs, separate `key`/`open_id`, and S6-reserved
         *  `habits` / `habits_note` (retained even when `starts == 0`). */
        fun fromCoreJson(view: JsonObject, legacyOverview: Boolean = false): StatsView {
            val starts = (view["starts"] as? JsonPrimitive)?.longOrNull ?: 0L
            val firstMs = (view["first_ms"] as? JsonPrimitive)?.longOrNull
            val emptyText = (view["empty"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val figures = (view["figures"] as? JsonArray).orEmpty().mapNotNull { item ->
                when (item) {
                    is JsonArray -> if (item.size >= 2) {
                        val value = (item[0] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                        val label = (item[1] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                        value to label
                    } else null
                    is JsonObject -> {
                        val value = (item["first"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                        val label = (item["second"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                        value to label
                    }
                    else -> null
                }
            }
            val firstSong = (view["first_song"] as? JsonObject)?.let { fs ->
                val lead = (fs["lead"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val title = (fs["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val artist = (fs["artist"] as? JsonPrimitive)?.contentOrNull.orEmpty().takeIf { it.isNotEmpty() }
                val time = (fs["time"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val text = (fs["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                FirstSongRuns(leadIn = lead, title = title, artist = artist, time = time, sentence = text)
            }
            val about = (view["about"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val partial = (view["notice"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            val sections = (view["sections"] as? JsonArray).orEmpty().mapNotNull { sectionEl ->
                val section = sectionEl as? JsonObject ?: return@mapNotNull null
                val kind = (section["kind"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val title = (section["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val rows = (section["rows"] as? JsonArray).orEmpty().mapNotNull { rowEl ->
                    val row = rowEl as? JsonObject ?: return@mapNotNull null
                    val key = (row["key"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val openId = (row["open_id"] as? JsonPrimitive)?.contentOrNull
                    val rowTitle = (row["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val subtitle = (row["subtitle"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val countLabel = (row["count_label"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val artist = (row["artist"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val album = (row["album"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    Rank(
                        key = key,
                        openId = openId,
                        name = rowTitle,
                        subtitle = subtitle,
                        starts = countLabel,
                        detail = artist,
                        album = album,
                    )
                }
                when (kind) {
                    "artists" -> StatsSection.Shelf("artists", title, CardKind.ARTIST, rows)
                    "songs" -> StatsSection.Songs("songs", title, rows)
                    "albums" -> StatsSection.Shelf("albums", title, CardKind.ALBUM, rows)
                    "playlists" -> StatsSection.Shelf("playlists", title, CardKind.PLAYLIST, rows)
                    "genres" -> StatsSection.Shelf("genres", title, CardKind.GENRE, rows)
                    else -> null
                }
            }
            val habits = (view["habits"] as? JsonArray).orEmpty().mapNotNull { chartEl ->
                val chart = chartEl as? JsonObject ?: return@mapNotNull null
                fun monthLink(el: kotlinx.serialization.json.JsonElement?): MonthLink? {
                    val obj = el as? JsonObject ?: return null
                    val label = (obj["label"] as? JsonPrimitive)?.contentOrNull ?: return null
                    val token = (obj["token"] as? JsonPrimitive)?.contentOrNull ?: return null
                    return MonthLink(label, token)
                }
                val bars = (chart["bars"] as? JsonArray).orEmpty().mapNotNull { barEl ->
                    val bar = barEl as? JsonObject ?: return@mapNotNull null
                    HabitBar(
                        tick = (bar["tick"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        text = (bar["text"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        height = (bar["height"] as? JsonPrimitive)?.intOrNull ?: 0,
                        today = (bar["today"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    )
                }
                HabitChart(
                    title = (chart["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    range = (chart["range"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    scale = (chart["scale"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    previous = monthLink(chart["previous"]),
                    next = monthLink(chart["next"]),
                    bars = bars,
                )
            }
            val habitsNote = (view["habits_note"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            return StatsView(
                starts = starts,
                firstMs = firstMs,
                figures = figures,
                firstSong = firstSong,
                partial = partial,
                about = about,
                empty = emptyText,
                sections = sections,
                habits = habits,
                habitsNote = habitsNote,
                legacyOverview = legacyOverview,
            )
        }

        fun fromOverview(
            overview: ListeningOverview,
            groups: List<String> = StatsWords.groups,
            topGenresTitle: String = StatsWords["top_genres"],
            about: String = StatsWords["about"],
        ): StatsView {
            val sections = buildList {
                if (overview.artists.isNotEmpty()) {
                    add(StatsSection.Shelf("artists", groups[1], CardKind.ARTIST, overview.artists.map {
                        Rank(key = it.key, name = it.name, subtitle = it.starts, starts = it.starts)
                    }))
                }
                if (overview.songs.isNotEmpty()) {
                    add(StatsSection.Songs("songs", groups[0], overview.songs.map {
                        Rank(
                            key = it.key,
                            name = it.name,
                            subtitle = listOf(it.detail, it.album).filter(String::isNotBlank).joinToString(" • "),
                            starts = it.starts,
                            detail = it.detail,
                            album = it.album,
                        )
                    }))
                }
                if (overview.albums.isNotEmpty()) {
                    add(StatsSection.Shelf("albums", groups[2], CardKind.ALBUM, overview.albums.map {
                        Rank(
                            key = it.key,
                            name = it.name,
                            subtitle = if (it.detail.isBlank()) it.starts else "${it.starts} • ${it.detail}",
                            starts = it.starts,
                            detail = it.detail,
                        )
                    }))
                }
                if (overview.playlists.isNotEmpty()) {
                    add(StatsSection.Shelf("playlists", groups[3], CardKind.PLAYLIST, overview.playlists.map {
                        Rank(key = it.key, name = it.name, subtitle = it.starts, starts = it.starts)
                    }))
                }
                if (overview.genres.isNotEmpty()) {
                    add(StatsSection.Shelf("genres", topGenresTitle, CardKind.GENRE, overview.genres.map {
                        Rank(key = it.key, openId = it.name.takeIf { n -> n.isNotEmpty() }, name = it.name, subtitle = it.starts, starts = it.starts)
                    }))
                }
            }
            return StatsView(
                starts = overview.starts,
                firstMs = overview.firstMs,
                figures = overview.figures,
                firstSong = null,
                partial = overview.partial,
                about = about,
                sections = sections,
                legacyOverview = true,
            )
        }
    }
}
