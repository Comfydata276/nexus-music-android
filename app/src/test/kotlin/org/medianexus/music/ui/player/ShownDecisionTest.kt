package org.medianexus.music.ui.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.PhoneLink

/**
 * P64 second closing round, rule C: a projection belongs to the song the press was made on.
 * Pause pressed on A waits; the other device starts B and its report arrives before a Full for
 * B. The bridge makes one decision for the painted entry (`shown`: B plays, and no press made on
 * B waits), and the Devices row's words come from that same decision (the native test
 * `a_waiting_pause_on_one_song_is_never_drawn_on_the_next` checks the two together in one
 * snapshot). Here: every player reads that decision (`previewPlaying`, `transportWaiting`), so none offers Play for B, or holds B's
 * button as waiting, because of A's press.
 */
class ShownDecisionTest {
    /** A's Full, its Pause waiting (pending, its sound projected paused), with B painted from
     *  the report that came after, and the bridge's decision for B. */
    private fun bAfterAsPause(shown: String) = PhoneLink.Snapshot(Json.parseToJsonElement("""{
        "remote": {"handle": 11, "position_ms": 1000, "view": {"against": {"queue_number": 9, "at": {"generation": 1, "minute": 1}},
            "pending": true, "stale": false, "player": {"playing": false, "full": {"shuffle": false,
            "now": {"id": "song-a", "title": "Anchor Way", "artist": "Fable", "duration": 200}}}}},
        "remote_facts": {"song": "song-a", "list": "album:al-a", "words": "", "play_wanted": false},
        "remote_preview": {"title": "Harbour Road", "artist": "Fable"},
        "remote_summary": {"handle": 17, "playing": true},
        "transport_waiting": true,
        "controls_remote": true, "steering": "Den", "selected_row": 1,
        $shown
    }""").jsonObject)

    @Test
    fun aWaitingPauseOnOneSongIsNeverDrawnOnTheNext() {
        val snapshot = bAfterAsPause(""""shown": {"playing": true, "waiting": false}""")
        assertEquals("Harbour Road", snapshot.previewSong?.title)
        // The mini players, Now Playing and the page's header all draw B as reported: playing,
        // and its button not held for a press that was made on A.
        assertTrue("B is drawn playing", snapshot.previewPlaying)
        assertFalse("B's button is held for A's press", snapshot.transportWaiting)
    }

    @Test
    fun whileTheEntryPressedOnIsPaintedItsPressWaitsAndItsProjectionShows() {
        // The bridge's decision while A is still the painted entry: A's Pause projected, waiting.
        val snapshot = PhoneLink.Snapshot(Json.parseToJsonElement("""{
            "remote": {"handle": 11, "position_ms": 1000, "view": {"against": {"queue_number": 9, "at": {"generation": 1, "minute": 1}},
                "pending": true, "stale": false, "player": {"playing": false, "full": {"shuffle": false,
                "now": {"id": "song-a", "title": "Anchor Way", "artist": "Fable", "duration": 200}}}}},
            "transport_waiting": true, "controls_remote": true, "steering": "Den", "selected_row": 1,
            "shown": {"playing": false, "waiting": true}
        }""").jsonObject)
        assertTrue(snapshot.transportWaiting)
        assertEquals(false, snapshot.remote?.playButtonShowsPause)
    }
}
