package org.medianexus.music.ui.stats

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.medianexus.music.ui.stats.DecemberView.Block
import org.medianexus.music.ui.stats.DecemberView.Figure
import org.medianexus.music.ui.stats.DecemberView.FirstSong
import org.medianexus.music.ui.stats.DecemberView.Row
import org.medianexus.music.ui.stats.DecemberView.Section
import org.medianexus.music.ui.stats.DecemberView.Status
import org.medianexus.music.ui.stats.DecemberView.Target
import org.medianexus.music.ui.stats.DecemberView.TargetKind

/** Core's December views (december.rs at the pin 86517f82, its own strings), each as the Kotlin
 *  model and as core's serialized JSON. Fixture words are core's or made up for the test. */
internal object DecemberFixtures {
    const val TITLE = "Your December 2026"
    private const val SUBTITLE = "1–31 December · Plays recorded on this account"
    private const val RULE = "A play counts once you've heard 30 seconds. Your stats counts every start."
    const val LOADING = "Getting your December plays…"
    const val ERROR = "Couldn't get your December plays. Choose Refresh to try again."
    const val UNREADABLE = "Some history couldn't be read. These figures may be incomplete."
    val ABOUT = DecemberView.About("About these figures", listOf(
        "This uses the history your devices have sent. Plays made offline can arrive later.",
        "Where local time is missing, we estimate it. This can change which plays fall in December.",
    ))
    val LONG_TITLE = List(20) { "Glass Lantern" }.joinToString(" ")
    const val WHEN = "Tue 1 Dec, about 7:42 am"

    fun view(
        status: Status,
        message: String? = null,
        notices: List<String> = emptyList(),
        empty: String? = null,
        emptyNotes: List<String> = emptyList(),
        blocks: List<Block> = emptyList(),
        pending: List<String> = emptyList(),
        summary: String = "$TITLE. ${message ?: empty ?: "3 plays, 2 minutes listened."}",
    ) = DecemberView(
        TITLE, SUBTITLE, RULE, "Back", "Refresh", status, message, notices, empty, emptyNotes, blocks, pending,
        about = ABOUT.takeIf { status == Status.EMPTY || status == Status.READY }, accessibleSummary = summary,
    )

    fun overview(title: String = "Glass Lantern", plays: Int = 3) = Block.Overview(
        FirstSong("First song", title, "Juniper Static", "Paper Tracks", null, WHEN,
            "First song: $title by Juniper Static, on Paper Tracks, $WHEN"),
        listOf(
            Figure("$plays", "plays", "$plays plays"), Figure("2", "minutes listened", "2 minutes listened"),
            Figure("2", "different songs", "2 different songs"), Figure("1,234,567", "artists", "1,234,567 artists"),
            Figure(null, "No album details", "No album details"), Figure("1", "playlist", "1 playlist"),
        ),
        listOf("Listening time is approximate and includes only these plays."),
    )

    private fun row(name: String, count: String, target: Target?, detail: String = "") =
        Row(name, detail, count, target, listOf(name, detail, count).filter(String::isNotEmpty).joinToString(", "))

    val songs = Block.Ranked(Section.SONGS, "Songs", "3 songs", "Separate copies in your library can count as different songs.", listOf(
        row("Glass Lantern", "3 plays", Target(TargetKind.SONG, "s1"), "Juniper Static"),
        row("Night Drive", "2 plays", null, "Pale Ferry"),
        row("Hour Two", "1 play", Target(TargetKind.SONG, "s3"), "Pale Ferry"),
    ), listOf("More entries had the same count."))
    val artists = Block.Ranked(Section.ARTISTS, "Artists", null, "A play can count for several artists.", listOf(
        row("Juniper Static", "5 plays", Target(TargetKind.ARTIST, "ar1")),
    ), emptyList())
    val genres = Block.Ranked(Section.GENRES, "Genres", "1 genre", "Only saved tags count. One song can have several.", listOf(
        row("Ambient", "6 plays", Target(TargetKind.GENRE, "Ambient")),
    ), emptyList())
    val days = Block.Days("Days you listened", listOf("2 days", "1 play on each of those days."),
        listOf("A gap means no play was recorded for that day."),
        "Days you listened. 2 days. 1 play on each of those days. A gap means no play was recorded for that day.")

    fun several(title: String = "Glass Lantern") = view(Status.READY, notices = listOf(UNREADABLE),
        blocks = listOf(overview(title), songs, artists, genres, days), pending = listOf("days_bars", "when_you_listened"),
        summary = "$TITLE. 3 plays, 2 minutes listened. First song: $title by Juniper Static, on Paper Tracks, $WHEN")

    /** Core's JSON for [view], with [extra] blocks (kinds this phone does not know) after its own. */
    fun json(view: DecemberView, extra: List<JsonObject> = emptyList()): JsonObject = buildJsonObject {
        put("title", view.title); put("subtitle", view.subtitle); put("rule_note", view.ruleNote)
        put("back_label", view.backLabel); put("refresh_label", view.refreshLabel)
        put("status", view.status.name.lowercase()); put("status_message", view.statusMessage)
        put("notices", strings(view.notices)); put("empty_message", view.emptyMessage)
        put("empty_notes", strings(view.emptyNotes))
        put("blocks", JsonArray(view.blocks.map(::block) + extra))
        put("pending_sections", strings(view.pendingSections))
        put("about", view.about?.let { about -> buildJsonObject { put("heading", about.heading); put("lines", strings(about.lines)) } } ?: JsonNull)
        put("accessible_summary", view.accessibleSummary)
    }

    private fun strings(list: List<String>) = JsonArray(list.map(::JsonPrimitive))

    private fun block(block: Block): JsonElement = when (block) {
        is Block.Overview -> buildJsonObject {
            put("kind", "overview")
            put("first_song", buildJsonObject {
                val song = block.firstSong
                put("heading", song.heading); put("title", song.title); put("artist", song.artist)
                put("album", song.album); put("playlist", song.playlist); put("when", song.time); put("spoken", song.spoken)
            })
            put("figures", JsonArray(block.figures.map { figure ->
                buildJsonObject { put("value", figure.value); put("label", figure.label); put("spoken", figure.spoken) }
            }))
            put("notes", strings(block.notes))
        }
        is Block.Ranked -> buildJsonObject {
            put("kind", "list"); put("section", block.section.name.lowercase()); put("heading", block.heading)
            put("summary", block.summary); put("note", block.note)
            put("rows", JsonArray(block.rows.map { row ->
                buildJsonObject {
                    put("name", row.name); put("detail", row.detail); put("count", row.count)
                    put("target", row.target?.let { target ->
                        buildJsonObject { put("kind", target.kind.name.lowercase()); put("id", target.id) }
                    } ?: JsonNull)
                    put("spoken", row.spoken)
                }
            }))
            put("footnotes", strings(block.footnotes))
        }
        is Block.Days -> buildJsonObject {
            put("kind", "days"); put("heading", block.heading); put("lines", strings(block.lines))
            put("notes", strings(block.notes)); put("spoken", block.spoken)
        }
    }
}
