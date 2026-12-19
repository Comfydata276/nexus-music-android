package org.medianexus.music.ui.stats

import org.medianexus.music.nexus.ListeningOverview
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.parts.CardKind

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
 * (4 figures, optional partial-cap notice, no first-song line, legacy name-matching) or
 * `/events/lookback` (6 figures, optional first-song line, final names/subtitles/section order
 * from core, ID-only library matching).
 *
 * Stage 1 renders look-back views from a small fake in tests; Stage 2 maps core's real view
 * directly into this type without changing page layout.
 */
internal data class StatsView(
    val starts: Long,
    val firstMs: Long?,
    val figures: List<Pair<String, String>>,
    val firstSongLine: String? = null,
    val partial: String? = null,
    val sections: List<StatsSection> = emptyList(),
    /** True only for legacy `/events/overview` responses that carry blank artist/album IDs and
     *  blank playlist names and therefore keep today's existing name-matching path untouched. */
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
    )

    val songs: List<Rank>
        get() = sections.filterIsInstance<StatsSection.Songs>().firstOrNull()?.rows.orEmpty()

    val hasPlaylists: Boolean
        get() = sections.any { it is StatsSection.Shelf && it.kind == CardKind.PLAYLIST && it.rows.isNotEmpty() }

    companion object {
        val empty = StatsView(starts = 0, firstMs = null, figures = emptyList(), legacyOverview = true)

        fun fromOverview(
            overview: ListeningOverview,
            groups: List<String> = StatsWords.groups,
            topGenresTitle: String = StatsWords["top_genres"],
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
                firstSongLine = null,
                partial = overview.partial,
                sections = sections,
                legacyOverview = true,
            )
        }
    }
}
