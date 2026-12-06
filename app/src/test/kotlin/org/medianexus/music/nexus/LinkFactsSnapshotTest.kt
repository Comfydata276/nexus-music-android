package org.medianexus.music.nexus

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** C48 (P64 Part B): what the screens read of another player's facts from the bridge's snapshot. */
class LinkFactsSnapshotTest {
    private fun wire(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun remote(extra: String = "") = """
        {"handle": 4, "position_ms": 1000 $extra, "view": {"peer": {"device": 2}, "stale": false, "pending": false,
          "confirmed_playing": true, "can_set_volume": true,
          "against": {"at": {"generation": 1, "minute": 1}, "queue_number": 9},
          "player": {"playing": true, "full": {"now": {"id": "song-184", "title": "North Arcade", "duration": 230}, "queue": []}}}}
    """.trimIndent()

    private val facts = """{"song": "song-184", "sound": "stalled", "words": "Playback stalled", "list": "album:al-north", "muted": true, "play_wanted": false}"""

    @Test
    fun theFactsGiveTheWordsTheListTheSongAndTheMute() {
        val snapshot = PhoneLink.Snapshot(wire("""{"remote_facts": $facts}"""))
        assertEquals("Playback stalled", snapshot.remoteWords)
        assertEquals("album:al-north", snapshot.remoteList)
        assertEquals("song-184", snapshot.remoteSong)
        assertEquals(false, snapshot.remotePlayWanted)
        assertTrue(snapshot.remoteMuted)
    }

    @Test
    fun withoutFactsOrWordsNothingIsPainted() {
        val none = PhoneLink.Snapshot(wire("""{}"""))
        assertNull(none.remoteWords)
        assertNull(none.remoteList)
        assertNull(none.remotePlayWanted)
        assertFalse(none.remoteMuted)
        val playing = PhoneLink.Snapshot(wire("""{"remote_facts": {"song": null, "sound": "playing", "words": "", "list": null, "muted": false}}"""))
        assertNull(playing.remoteWords)
        assertNull(playing.remoteList)
        assertNull(playing.remoteSong)
    }

    @Test
    fun aSnapshotNoLongerLivePaintsNoFacts() {
        val gone = PhoneLink.Snapshot(wire("""{"remote_facts": $facts}"""), live = false)
        assertNull(gone.remoteWords)
        assertNull(gone.remoteList)
        assertFalse(gone.remoteMuted)
    }

    @Test
    fun aPushThatNamesNoSongTakesTheSongIdForItsCover() {
        val snapshot = PhoneLink.Snapshot(wire("""{"remote_preview": {"title": "North Arcade", "artist": "Fable"}, "remote_facts": $facts}"""))
        assertEquals("song-184", snapshot.previewSong?.id)
        assertEquals("song-184", snapshot.previewSong?.coverArt)
        val unknown = PhoneLink.Snapshot(wire("""{"remote_preview": {"title": "North Arcade", "artist": "Fable"}}"""))
        assertEquals("", unknown.previewSong?.coverArt)
    }

    @Test
    fun aSoundStatusSaysPlayWantedApartFromSounding() {
        val starting = PhoneLink.Snapshot(wire("""{"remote": ${remote(""", "play_wanted": true, "sounding": false""")}}""")).remote!!
        assertTrue(starting.playButtonShowsPause)
        assertFalse(starting.playing)
        val stalled = PhoneLink.Snapshot(wire("""{"remote": ${remote(""", "play_wanted": false, "sounding": false""")}}""")).remote!!
        assertFalse(stalled.playButtonShowsPause)
        // Without a status, the legacy projection stands, as for a released player.
        val legacy = PhoneLink.Snapshot(wire("""{"remote": ${remote()}}""")).remote!!
        assertTrue(legacy.playButtonShowsPause)
        assertTrue(legacy.playing)
    }

    /** P64 read round, ruling 2: with Full A still the view, core's summary for B (the bridge's
     *  `remote_preview` and `remote_summary`) is what the players paint: B, its cover from the
     *  song the facts name, its Starting words, and its play button; the actions that need a
     *  Full wait (`awaitingFull`). */
    @Test
    fun coresSummaryOfTheNextSongIsPaintedOverTheOldFull() {
        val snapshot = PhoneLink.Snapshot(wire("""{"remote": ${remote()}, "controls_remote": true, "steering": "Den",
            "remote_preview": {"title": "Harbour Road", "artist": "Fable"}, "remote_summary": {"playing": true},
            "remote_facts": {"song": "song-201", "sound": "starting", "words": "Starting\u2026", "list": null, "muted": false, "play_wanted": true}}"""))
        val painted = checkNotNull(snapshot.previewSong)
        assertEquals("Harbour Road", painted.title)
        assertEquals("song-201", painted.coverArt)
        assertEquals("Starting\u2026", snapshot.remoteWords)
        assertTrue(snapshot.previewPlaying)
        assertTrue(snapshot.awaitingFull)
        // Its sound unknown, core's summary says whether it plays.
        val quiet = PhoneLink.Snapshot(wire("""{"remote": ${remote()}, "controls_remote": true,
            "remote_preview": {"title": "Harbour Road", "artist": "Fable"}, "remote_summary": {"playing": false},
            "remote_facts": {"song": null, "sound": null, "words": "", "list": null, "muted": null, "play_wanted": null}}"""))
        assertFalse(quiet.previewPlaying)
    }

    /** Ruling 3: while a press waits, the bridge leaves out the sound measured before it, so the
     *  play button is the press's projection and no old words are read. */
    @Test
    fun aWaitingPressShowsItsProjectionNotTheOldSound() {
        val pending = remote().replace("\"pending\": false", "\"pending\": true").replace("\"playing\": true, \"full\"", "\"playing\": false, \"full\"")
        val snapshot = PhoneLink.Snapshot(wire("""{"remote": $pending, "controls_remote": true, "steering_status": "",
            "remote_facts": {"song": "song-184", "sound": null, "words": "", "list": null, "muted": false, "play_wanted": null}}"""))
        val shown = checkNotNull(snapshot.remote)
        assertFalse("the Pause's projection", shown.playButtonShowsPause)
        assertTrue(snapshot.transportWaiting)
        assertNull(snapshot.remoteWords)
        assertEquals("", snapshot.steeringStatus)
    }
}
