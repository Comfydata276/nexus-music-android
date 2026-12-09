package org.medianexus.music.ui.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.PhoneLink

/**
 * P79-2 (X18 B4): the heart on Now Playing takes a press at any moment after a Next, and the like
 * is for the song shown at the press. The states are the bridge's own for a Next pressed here
 * while following (or steering), with the new song's Full held back (`p74-followed-next.json`,
 * written by `a_next_with_a_slow_full_paints_the_new_song_over_the_last_full`).
 * - Before the PC has carried the Next out, the song before is shown: the like is for it.
 * - Once it has, the new song is painted from core's summary before its Full: the like is for the
 *   new song, by the ID core saw the PC play at that version.
 * - Its Full in: the new song.
 */
class LikeTargetTest {
    @Test
    fun aLikeAfterNextIsForTheSongShownAtThePress() {
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-next.json")).readText()
        for ((mode, states) in Json.parseToJsonElement(text).jsonObject) {
            var held = 0
            for (state in (states as JsonArray).map { it.jsonObject }) {
                val name = "$mode, ${state.getValue("state").jsonPrimitive.content}"
                val snapshot = PhoneLink.Snapshot(state.getValue("snapshot").jsonObject)
                val preview = snapshot.previewSong
                // (As Now Playing paints it: the preview, else the Full's song.)
                val now = checkNotNull(preview ?: snapshot.remote?.song) { name }
                val previewing = preview != null && snapshot.remote != null
                val target = likeTarget(now, preview != null, snapshot.previewEntry)
                val shownTitle = now.title
                when (shownTitle) {
                    "North Arcade" -> assertEquals("$name: the song shown, A", "song-184", target?.id)
                    "Harbour Road" -> assertEquals("$name: the song shown, B", "song-201", target?.id)
                    else -> error("$name: $shownTitle")
                }
                if (previewing) held++
            }
            assertTrue("$mode: the states include B painted before its Full", held >= 2)
        }
    }

    @Test
    fun aNewSongNotYetKnownByItsIdIsNotLikedAsTheSongBefore() {
        // (The app reads the song's ID from the player's facts for its cover; they may still be the
        // song before's. The like waits for the bridge's ID, and is said not to have been made.)
        val shown = Song(id = "song-184", title = "Harbour Road", artist = "Fable")
        assertNull(likeTarget(shown, previewDrawn = true, previewEntry = null))
        assertEquals("song-201", likeTarget(shown, previewDrawn = true, previewEntry = "song-201")?.id)
        assertEquals("song-184", likeTarget(shown, previewDrawn = false, previewEntry = null)?.id)
    }

    @Test
    fun aNewSongDrawnWithNoFullBeforeItIsNotLikedByTheIdItsFactsStillGive() {
        // P76 R1: a followed player's new song drawn ahead of any Full (just linked): the press is
        // for the bridge's id or refused in words, never the song's own field, which may still
        // name the song before.
        val drawn = Song(id = "song-184", title = "Harbour Road", artist = "Fable")
        assertNull(likeTarget(drawn, previewDrawn = true, previewEntry = null))
        assertEquals("song-201", likeTarget(drawn, previewDrawn = true, previewEntry = "song-201")?.id)
    }

    @Test
    fun aLikeIsForTheSongShownAsTheFingerWentDownWhenTheNewSongLandsInTheTap() {
        // (The walk: the PC's "done" for a Next names the new song a few ms after the Next reaches
        // it, so a heart tapped just after Next can see the new song painted before the finger
        // lifts. The person saw the song before.)
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-next.json")).readText()
        val states = Json.parseToJsonElement(text).jsonObject.getValue("one_host") as JsonArray
        val shown = states.map { it.jsonObject }.map { state ->
            val snapshot = PhoneLink.Snapshot(state.getValue("snapshot").jsonObject)
            val preview = snapshot.previewSong
            val now = checkNotNull(preview ?: snapshot.remote?.song)
            likeTarget(now, preview != null, snapshot.previewEntry)
        }
        val a = shown.first { it?.id == "song-184" }
        val b = shown.first { it?.id == "song-201" }
        val press = TakenAtPress<Song?>()
        press.down(a, atMs = 10_000)
        assertEquals("down on A, B painted before the lift", "song-184", press.take(b, nowMs = 10_040)?.id)
        // A click with no finger just before it (a screen reader's): the song shown at the click.
        assertEquals("song-201", press.take(b, nowMs = 10_100)?.id)
        // A touch that never became a press, long before: not this click's.
        press.down(a, atMs = 10_000)
        assertEquals("song-201", press.take(b, nowMs = 20_000)?.id)
    }

    /** P76 S3: a station playing on a followed device. Its linked Full says so only by the id
     *  (`radio:…`); the song made of it has no radio address. No heart is drawn for it, a press
     *  has no target, and the heart reader is never given it. */
    @Test
    fun aStationOnTheFollowedDeviceIsAStationHereToo() {
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-next.json")).readText().replace("\"song-184\"", "\"radio:st-7\"")
        val states = Json.parseToJsonElement(text).jsonObject.getValue("one_host") as JsonArray
        val station = states.map { PhoneLink.Snapshot(it.jsonObject.getValue("snapshot").jsonObject) }
            .mapNotNull { it.remote?.song }.first { it.id == "radio:st-7" }
        assertEquals("", station.radioUrl)
        assertTrue(station.isStation)
        assertNull(likeTarget(station, previewDrawn = false, previewEntry = null))
        // Drawn ahead of its Full by the bridge's id for it: the same.
        assertNull(likeTarget(Song(id = "song-201", title = "Harbour Road"), previewDrawn = true, previewEntry = "radio:st-7"))
    }
}
