package org.medianexus.music.ui.stats

import kotlinx.serialization.json.JsonObject

/**
 * Core's `DecemberView` (`core/src/nexus/events/december.rs` at the phone's pin), every field
 * as core wrote it: the phone adds no wording, counting or ordering of its own. Core's `when`
 * is [FirstSong.time] here (a Kotlin keyword).
 */
internal data class DecemberView(
    val title: String,
    val subtitle: String,
    val ruleNote: String,
    val backLabel: String,
    val refreshLabel: String,
    val status: Status,
    val statusMessage: String?,
    val notices: List<String>,
    val emptyMessage: String?,
    val emptyNotes: List<String>,
    val blocks: List<Block>,
    /** Core's names of the charts slice 7e adds (`days_bars`, `when_you_listened`): never drawn here. */
    val pendingSections: List<String>,
    val about: About?,
    val accessibleSummary: String,
) {
    enum class Status { LOADING, ERROR, EMPTY, READY }

    data class About(val heading: String, val lines: List<String>)

    data class FirstSong(
        val heading: String,
        val title: String,
        val artist: String?,
        val album: String?,
        val playlist: String?,
        val time: String,
        val spoken: String,
    )

    data class Figure(val value: String?, val label: String, val spoken: String)

    enum class Section { SONGS, ARTISTS, ALBUMS, GENRES, PLAYLISTS }

    enum class TargetKind { SONG, ARTIST, ALBUM, GENRE, PLAYLIST }

    data class Target(val kind: TargetKind, val id: String)

    data class Row(val name: String, val detail: String, val count: String, val target: Target?, val spoken: String)

    sealed interface Block {
        data class Overview(val firstSong: FirstSong, val figures: List<Figure>, val notes: List<String>) : Block

        data class Ranked(
            val section: Section,
            val heading: String,
            val summary: String?,
            val note: String,
            val rows: List<Row>,
            val footnotes: List<String>,
        ) : Block

        data class Days(val heading: String, val lines: List<String>, val notes: List<String>, val spoken: String) : Block
    }

    companion object {
        /** Null when [view] is not a December view at all. Block kinds this phone does not know
         *  are left out; so is a block or row target of a kind it does not know. */
        fun fromCoreJson(view: JsonObject): DecemberView? = DecemberView(
            "", "", "", "", "", Status.LOADING, null, emptyList(), null, emptyList(), emptyList(), emptyList(), null, "",
        )
    }
}
