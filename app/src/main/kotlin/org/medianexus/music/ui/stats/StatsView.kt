package org.medianexus.music.ui.stats

import kotlinx.serialization.json.JsonObject
import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.parts.CardKind

/** S6-reserved month link for a habit bar chart, decoded verbatim from core's StatsView. */
internal data class MonthLink(val label: String, val token: String)

/** S6-reserved bar in a habit bar chart, decoded verbatim from core's StatsView. */
internal data class HabitBar(val tick: String, val text: String, val height: Int, val today: Boolean)

/** S6-reserved habit bar chart, decoded verbatim from core's StatsView. */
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
    /** S6-reserved habit charts decoded verbatim from core (empty on Stage 2 / legacy). */
    val habits: List<HabitChart> = emptyList(),
    /** S6-reserved habits note decoded verbatim from core (may be non-empty even when starts == 0). */
    val habitsNote: String = "",
    /** True only for legacy `/events/overview` responses that carry blank artist/album IDs and
     *  blank playlist names and therefore keep today's existing name-matching and four-figure
     *  sizing untouched. */
    val legacyOverview: Boolean = false,
) {
    data class Rank(
        val key: String,
        val name: String,
        val subtitle: String = "",
        val starts: String = "",
        /** Kept only for legacy overview matching (album artistLabel). */
        val detail: String = "",
        val album: String = "",
        /** Core's resolved navigation target ID (or genre name for GENRE), separate from the
         *  recorded [key]. Null means the item is not openable and must remain inert. */
        val openId: String? = key.takeIf { it.isNotEmpty() },
    )

    val songs: List<Rank>
        get() = sections.filterIsInstance<StatsSection.Songs>().firstOrNull()?.rows.orEmpty()

    val hasPlaylists: Boolean
        get() = sections.any { it is StatsSection.Shelf && it.kind == CardKind.PLAYLIST && it.rows.isNotEmpty() }

    companion object {
        val empty = StatsView(starts = 0, firstMs = null, figures = emptyList(), legacyOverview = true)

        /** Decodes core's `lookback::StatsView` JSON verbatim (Stage 2 implementation replaces stub). */
        fun fromCoreJson(raw: JsonObject, legacyOverview: Boolean): StatsView = empty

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
                        Rank(key = it.key, name = it.name, subtitle = it.starts, starts = it.starts)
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
