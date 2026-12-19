package org.medianexus.music.ui.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.playback.PlayingFrom

/**
 * MARK-P: with another device the host, the page of the list it plays from marks the row of
 * the song the mini player shows, by the song's id, and only when that id is in the list once
 * (the host's state cannot say which of two places it is). With this phone the host nothing
 * changes: the row is found by its place, as before.
 */
class HostRowMarkTest {
    private val north = "album:al-north"
    private val south = "album:al-south"
    private val aim = PlayerAim.Steered(1, 11)

    /** The host plays [song] from North; [preview] is a new song painted while its Full catches up. */
    private fun snapshot(song: String, preview: String? = null) = PhoneLink.Snapshot(Json.parseToJsonElement("""{
        "remote": {"handle": 11, "position_ms": 1000, "view": {"against": {"queue_number": 9, "at": {"generation": 1, "minute": 1}},
            "pending": false, "stale": false, "player": {"playing": true, "full": {"shuffle": false,
            "now": {"id": "$song", "title": "T", "artist": "Fable", "duration": 200}}}}},
        ${if (preview != null) """"remote_preview": {"id": "$preview", "title": "New", "artist": "Fable"},""" else ""}
        "remote_facts": {"song": "$song", "list": "$north", "words": "", "play_wanted": true},
        "controls_remote": true, "steering": "Den"
    }""").jsonObject)

    private fun marked(from: PlayingFrom, key: String, ids: List<String>): List<Int> {
        val placed = from.placedOnPage(key, ids.size, idAt = ids::get)
        return ids.indices.filter { placed.isRow(key, it, ids[it]) }
    }

    @Test
    fun theHostsSongIsMarkedOnceOnItsListsPage() {
        val ids = listOf("song-a", "song-184", "song-c")
        val from = remoteListPlayback(aim, snapshot("song-184")).from
        assertTrue(from.isList(north))
        assertEquals(listOf(1), marked(from, north, ids))
        // Next on the host: the mark moves with the song.
        assertEquals(listOf(2), marked(remoteListPlayback(aim, snapshot("song-c")).from, north, ids))
    }

    @Test
    fun theMarkFollowsTheSongTheMiniPlayerShows() {
        // A new song painted ahead of its Full: the mini player shows it, so the row is its.
        val ids = listOf("song-a", "song-184", "song-c")
        val from = remoteListPlayback(aim, snapshot("song-184", preview = "song-c")).from
        assertEquals(listOf(2), marked(from, north, ids))
    }

    @Test
    fun aSongListedTwiceAndAnotherListsPageAreNotMarked() {
        val from = remoteListPlayback(aim, snapshot("song-184")).from
        assertEquals(emptyList<Int>(), marked(from, north, listOf("song-184", "song-a", "song-184")))
        assertEquals(emptyList<Int>(), marked(from, south, listOf("song-a", "song-184")))
    }

    @Test
    fun withThisPhoneTheHostTheRowIsStillFoundByItsPlace() {
        // A song listed twice, the second place playing here: that place alone is marked.
        val here = PlayingFrom(source = north, origin = 2, songId = "song-184")
        assertEquals(listOf(2), marked(here, north, listOf("song-184", "song-a", "song-184")))
        assertEquals(here, here.placedOnPage(north, 3) { "song-184" })
    }

    /** PIN-L (core MARK 2, Windows' `taken_song`): a queue taken from the host, or started here
     *  by another device, has its list but no places in it: its row is found by the song's id,
     *  only when listed once. A queue started from a page here keeps its places. */
    @Test
    fun aQueueMovedHereWithItsListIsMarkedBySongIdListedOnce() {
        val moved = org.medianexus.music.playback.Queue()
        val songs = listOf("song-a", "song-184", "song-c").map { org.medianexus.music.net.Song(id = it, title = it) }
        moved.replace(songs, 1, "North")
        moved.linkSource = north
        assertEquals(PlayingFrom.BY_ID, moved.playingPlace())
        val from = PlayingFrom(source = north, origin = moved.playingPlace(), songId = "song-184")
        assertEquals(listOf(1), marked(from, north, listOf("song-a", "song-184", "song-c")))
        assertEquals(emptyList<Int>(), marked(from, north, listOf("song-184", "song-a", "song-184")))
        assertEquals(emptyList<Int>(), marked(from, south, listOf("song-a", "song-184")))
        // Started from a page here: its place; with no list and no place: none.
        val page = org.medianexus.music.playback.Queue()
        page.replace(songs, 2, "North", source = north, origins = listOf(0, 1, 2))
        assertEquals(2, page.playingPlace())
        page.replace(songs, 2, "Queue")
        assertEquals(-1, page.playingPlace())
    }
}
