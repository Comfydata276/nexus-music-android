package org.medianexus.music.ui.stats

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.Album
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Song
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.stats.DecemberFixtures.ERROR
import org.medianexus.music.ui.stats.DecemberFixtures.LOADING
import org.medianexus.music.ui.stats.DecemberFixtures.UNREADABLE
import org.medianexus.music.ui.stats.DecemberFixtures.json
import org.medianexus.music.ui.stats.DecemberFixtures.view
import org.medianexus.music.ui.stats.DecemberView.Status
import org.medianexus.music.ui.stats.DecemberView.Target
import org.medianexus.music.ui.stats.DecemberView.TargetKind

/** PHONE-7D-CONTENT: core's December view read field for field; the phone's row actions. */
class DecemberViewTest {
    /** Every field, in every state core makes (december.rs `view` and `shell_view`). */
    @Test fun decemberDecodesEveryFieldOfEveryStateVerbatim() {
        val cases = listOf(
            "loading" to view(Status.LOADING, message = LOADING),
            "error" to view(Status.ERROR, message = ERROR),
            "empty, no starts" to view(Status.EMPTY, empty = "No December starts were found in your history."),
            "empty, short only" to view(Status.EMPTY, empty = "No recorded play reached 30 seconds.", emptyNotes = listOf("2 plays were shorter than 30 seconds.")),
            "empty, unconfirmed" to view(Status.EMPTY, empty = "We couldn't confirm 30 seconds for any December play.", emptyNotes = listOf("1 play had no time heard.")),
            "unreadable" to view(Status.EMPTY, notices = listOf(UNREADABLE, "Detailed recording is off."), empty = "No December starts were found in your history."),
            "one play" to view(Status.READY, blocks = listOf(DecemberFixtures.overview(plays = 1))),
            "several plays" to DecemberFixtures.several(),
        )
        for ((name, expected) in cases) assertEquals(name, expected, DecemberView.fromCoreJson(json(expected)))
    }

    /** A block or target of a kind this phone does not know is left out; the rest stays in order. */
    @Test fun decemberLeavesOutKindsItDoesNotKnow() {
        val expected = DecemberFixtures.several()
        val habits = buildJsonObject { put("kind", "habits"); put("heading", "When you listened") }
        val podcasts = buildJsonObject { put("kind", "list"); put("section", "podcasts"); put("heading", "Podcasts") }
        val decoded = DecemberView.fromCoreJson(json(expected, listOf(habits, podcasts)))
        assertEquals(expected, decoded)
        val station = Json.parseToJsonElement(json(expected).toString().replace("\"kind\":\"artist\"", "\"kind\":\"station\"")).jsonObject
        val artists = DecemberView.fromCoreJson(station)!!.blocks.filterIsInstance<DecemberView.Block.Ranked>()[1]
        assertEquals("Juniper Static", artists.rows.single().name)
        assertNull("a target of a kind not known is no target", artists.rows.single().target)
        assertNull("not a December view", DecemberView.fromCoreJson(JsonObject(emptyMap())))
        assertNull("a status not known", DecemberView.fromCoreJson(Json.parseToJsonElement(json(expected).toString().replace("\"status\":\"ready\"", "\"status\":\"paused\"")).jsonObject))
    }

    /** One raw block as core writes it (`when`, null optionals), not through the fixture writer. */
    @Test fun decemberReadsCoresOwnFirstSongLine() {
        val raw = """{"kind":"overview","first_song":{"heading":"Your song","title":"Paper Spark","artist":null,"album":null,
            "playlist":"Morning","when":"Tue 1 Dec","spoken":"Your song: Paper Spark, from playlist Morning, Tue 1 Dec"},
            "figures":[{"value":null,"label":"No artist details","spoken":"No artist details"}],"notes":[]}"""
        val view = Json.parseToJsonElement(json(view(Status.READY)).toString().replace("\"blocks\":[]", "\"blocks\":[$raw]")).jsonObject
        val blocks = DecemberView.fromCoreJson(view)?.blocks.orEmpty()
        assertEquals("one block", 1, blocks.size)
        val overview = blocks.single() as DecemberView.Block.Overview
        assertEquals(DecemberView.FirstSong("Your song", "Paper Spark", null, null, "Morning", "Tue 1 Dec",
            "Your song: Paper Spark, from playlist Morning, Tue 1 Dec"), overview.firstSong)
        assertEquals(listOf(DecemberView.Figure(null, "No artist details", "No artist details")), overview.figures)
    }

    /** A song plays its list (the songs of the list still in the library) from that song, as a
     *  Your stats song row does; the library is looked at again at the tap. */
    @Test fun decemberRowsUseYourStatsActionsAndAreCheckedAgainAtTheTap() {
        val one = Song(id = "s1", title = "Glass Lantern", coverArt = "c1")
        val three = Song(id = "s3", title = "Hour Two", coverArt = "c3")
        var library = DecemberLibrary(songs = mapOf("s1" to one, "s3" to three),
            artists = mapOf("ar1" to Artist(id = "ar1", name = "Juniper Static", coverArt = "a1")))
        val played = mutableListOf<Triple<List<Song>, Int, String>>()
        val opened = mutableListOf<Route>()
        val targets = decemberTargets(DecemberFixtures.several(), { library }, { songs, start, context -> played += Triple(songs, start, context) }, { opened += it },
            songState = { song, start -> DecemberSongState(current = song.id == "s3" && start == 1) })

        val found = targets.resolve(Target(TargetKind.SONG, "s3"))
        assertNotNull("Hour Two is in the library", found)
        val hourTwo = found!!
        assertEquals("c3", hourTwo.cover)
        assertEquals("the song itself, for the shared TrackRow", three, hourTwo.song)
        assertTrue("its state asked at its place in its list (1)", hourTwo.state.current)
        hourTwo.run()
        assertEquals(listOf(Triple(listOf(one, three), 1, "Songs")), played)
        targets.resolve(Target(TargetKind.ARTIST, "ar1"))!!.run()
        targets.resolve(Target(TargetKind.GENRE, "Ambient"))!!.run()
        assertEquals(listOf(Route.Artist("ar1", "Juniper Static", "a1"), Route.Genre("Ambient")), opened)
        assertNull("not in the library", targets.resolve(Target(TargetKind.ALBUM, "al9")))

        library = DecemberLibrary(songs = mapOf("s1" to one), albums = mapOf("al9" to Album(id = "al9")))
        hourTwo.run()
        assertEquals("gone from the library by the tap: nothing played", 1, played.size)
        assertNull(targets.resolve(Target(TargetKind.SONG, "s3")))
    }

    @Test fun decemberFigureColumnsFollowTheWidthAndTheTextSize() {
        // Widths inside the page padding: 360 dp -> 328, 640 dp -> 608.
        val cases = listOf(
            Triple(328f, 1.0f, 6) to 2, Triple(328f, 1.3f, 6) to 2, Triple(328f, 2.0f, 6) to 1,
            Triple(608f, 1.0f, 6) to 3, Triple(608f, 1.3f, 6) to 3, Triple(608f, 2.0f, 6) to 1,
            Triple(240f, 1.0f, 6) to 1, Triple(608f, 1.0f, 2) to 2, Triple(328f, 1.0f, 1) to 1, Triple(328f, 1.0f, 0) to 1,
        )
        for ((input, columns) in cases) {
            assertEquals("$input", columns, decemberFigureColumns(input.first, input.second, input.third))
        }
    }
}
