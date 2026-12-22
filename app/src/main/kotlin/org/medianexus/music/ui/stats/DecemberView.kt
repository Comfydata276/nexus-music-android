package org.medianexus.music.ui.stats

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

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
    /** Names of sections core has still to make (it names none at this pin): never drawn. */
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

    /** One of the habit charts; each bar's `text` is core's own words for it, its count included. */
    data class Chart(val heading: String, val summary: String, val bars: List<HabitBar>)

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

        /** The 31 days, a bar for each (none from a core that sends none: the words alone). */
        data class Days(
            val heading: String, val lines: List<String>, val notes: List<String>, val spoken: String,
            val bars: List<HabitBar> = emptyList(),
        ) : Block

        /** "When you listened": a chart of the weekdays and one of the hours. */
        data class Habits(val heading: String, val charts: List<Chart>, val notes: List<String>, val spoken: String) : Block
    }

    companion object {
        /** Null when [view] is not a December view at all. Block kinds this phone does not know
         *  are left out; so is a block or row target of a kind it does not know. */
        fun fromCoreJson(view: JsonObject): DecemberView? {
            val status = Status.entries.firstOrNull { it.name.lowercase() == text(view["status"]) } ?: return null
            return DecemberView(
                title = text(view["title"]) ?: return null,
                subtitle = text(view["subtitle"]).orEmpty(),
                ruleNote = text(view["rule_note"]).orEmpty(),
                backLabel = text(view["back_label"]).orEmpty(),
                refreshLabel = text(view["refresh_label"]).orEmpty(),
                status = status,
                statusMessage = text(view["status_message"]),
                notices = texts(view["notices"]),
                emptyMessage = text(view["empty_message"]),
                emptyNotes = texts(view["empty_notes"]),
                blocks = objects(view["blocks"]).mapNotNull(::block),
                pendingSections = texts(view["pending_sections"]),
                about = (view["about"] as? JsonObject)?.let { About(text(it["heading"]).orEmpty(), texts(it["lines"])) },
                accessibleSummary = text(view["accessible_summary"]).orEmpty(),
            )
        }

        private fun text(element: JsonElement?): String? = (element as? JsonPrimitive)?.contentOrNull
        private fun texts(element: JsonElement?): List<String> = (element as? JsonArray).orEmpty().mapNotNull(::text)
        private fun objects(element: JsonElement?): List<JsonObject> = (element as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        private inline fun <reified T : Enum<T>> kind(element: JsonElement?): T? =
            enumValues<T>().firstOrNull { it.name.lowercase() == text(element) }

        private fun block(block: JsonObject): Block? = when (text(block["kind"])) {
            "overview" -> {
                val song = block["first_song"] as? JsonObject
                song?.let {
                    Block.Overview(
                        FirstSong(
                            text(song["heading"]).orEmpty(), text(song["title"]).orEmpty(), text(song["artist"]),
                            text(song["album"]), text(song["playlist"]), text(song["when"]).orEmpty(), text(song["spoken"]).orEmpty(),
                        ),
                        objects(block["figures"]).map { Figure(text(it["value"]), text(it["label"]).orEmpty(), text(it["spoken"]).orEmpty()) },
                        texts(block["notes"]),
                    )
                }
            }
            "list" -> kind<Section>(block["section"])?.let { section ->
                Block.Ranked(
                    section, text(block["heading"]).orEmpty(), text(block["summary"]), text(block["note"]).orEmpty(),
                    objects(block["rows"]).map { row ->
                        val target = (row["target"] as? JsonObject)?.let { target ->
                            kind<TargetKind>(target["kind"])?.let { Target(it, text(target["id"]).orEmpty()) }
                        }
                        Row(text(row["name"]).orEmpty(), text(row["detail"]).orEmpty(), text(row["count"]).orEmpty(), target, text(row["spoken"]).orEmpty())
                    },
                    texts(block["footnotes"]),
                )
            }
            "days" -> Block.Days(text(block["heading"]).orEmpty(), texts(block["lines"]), texts(block["notes"]), text(block["spoken"]).orEmpty(), bars(block["bars"]))
            // (A chart with nothing to draw is no chart, and a block of none is no block.)
            "habits" -> objects(block["charts"])
                .map { Chart(text(it["heading"]).orEmpty(), text(it["summary"]).orEmpty(), bars(it["bars"])) }.filter { it.bars.isNotEmpty() }
                .takeIf { it.isNotEmpty() }?.let { Block.Habits(text(block["heading"]).orEmpty(), it, texts(block["notes"]), text(block["spoken"]).orEmpty()) }
            else -> null
        }

        private fun bars(element: JsonElement?): List<HabitBar> = objects(element).map { bar ->
            HabitBar(
                tick = text(bar["tick"]).orEmpty(), text = text(bar["spoken"]).orEmpty(), today = false,
                height = (bar["height"] as? JsonPrimitive)?.intOrNull ?: 0, emphasis = (bar["emphasis"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }
    }
}
