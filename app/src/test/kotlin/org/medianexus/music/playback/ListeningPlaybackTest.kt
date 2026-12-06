package org.medianexus.music.playback

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.DiagnosticFault
import org.medianexus.music.nexus.DiagnosticPlace
import org.medianexus.music.nexus.DiagnosticShape
import org.medianexus.music.nexus.EventId
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.Listening
import org.medianexus.music.nexus.PlayBegan
import org.medianexus.music.nexus.PlayOrigin
import org.medianexus.music.nexus.PlaySound
import org.medianexus.music.nexus.StopReason

class ListeningPlaybackTest {
    private val one = JournalScope(JsonPrimitive("01".repeat(16)), JsonPrimitive(1), JsonPrimitive(1))
    private val two = one.copy(number = JsonPrimitive(2))
    private val song = Song(id = "first", title = "First", artist = "Artist", album = "Album")
    private var time = 1_000L
    private val events = mutableListOf<Pair<JournalScope, Listening>>()
    private val playback = ListeningPlayback({ time }) { event, scope ->
        events.add(scope to event)
        EventId(0, events.size.toLong())
    }

    @Test fun reopeningTheSamePlayAtZeroOrItsCheckpointRecordsOneStart() {
        val id = EventId(0, 1)
        playback.sounding(one, 10, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, 12_000, 10)
        for ((entry, position) in listOf(20L to 0L, 30L to 5_000L)) {
            val reopened = ListeningPlayback({ time }) { event, scope ->
                events.add(scope to event)
                EventId(0, events.size.toLong())
            }
            val beforeSound = events.size
            reopened.restore(one, entry, id, position)
            reopened.running(true)
            reopened.resumeAlreadySounded(entry, position)
            assertEquals(beforeSound, events.size)
            reopened.sounding(one, entry, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, position, 12_000, entry)
        }
        assertEquals(1, events.count { it.second is Listening.Start })
        assertEquals(listOf(Listening.Resume(id, 0), Listening.Resume(id, 5_000)),
            events.map { it.second }.filterIsInstance<Listening.Resume>())
    }

    @Test fun unheardSkipChoiceOrErrorLeavesTheRestoredPlayAvailable() {
        val id = EventId(0, 4)
        playback.restore(one, 10, id, 5_000)
        for (reason in listOf(StopReason.NEXT, StopReason.CHOICE, StopReason.ERROR)) {
            playback.stop(10, 5_000, reason)
        }
        assertTrue(events.isEmpty())
        playback.sounding(one, 10, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, 12_000, 10)
        assertEquals(Listening.Resume(id, 0), events.single().second)
    }

    @Test fun anotherSongSoundingMakesTheReturnANewPlayEvenWhenItsStartCouldNotBeRecorded() {
        for (recordOther in listOf(true, false)) {
            events.clear()
            val reopened = ListeningPlayback({ time }) { event, scope ->
                if (!recordOther && event is Listening.Start && event.songId == "other") null
                else {
                    events.add(scope to event)
                    EventId(0, events.size.toLong())
                }
            }
            reopened.restore(one, 10, EventId(0, 4), 5_000)
            reopened.sounding(one, 20, song.copy(id = "other"), PlayOrigin.from(""), PlayBegan.NEXT, PlaySound.STREAM, 0, 12_000, 20)
            reopened.sounding(one, 10, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, 12_000, 10)
            val expected = if (recordOther) listOf("other", "first") else listOf("first")
            assertEquals(expected, events.map { it.second }.filterIsInstance<Listening.Start>().map { it.songId })
            assertFalse(events.any { it.second is Listening.Resume })
        }
    }

    @Test fun retiringOrExplicitlyStoppingAnUnheardRestoredPlayLetsTheSameSongStartAgain() {
        val id = EventId(0, 4)
        playback.restore(one, 10, id, 5_000)
        playback.retire(two, 20, 0)
        assertTrue(events.isEmpty())
        playback.sounding(one, 10, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, 12_000, 10)
        assertEquals("first", (events.single().second as Listening.Start).songId)
        playback.detach()
        events.clear()
        playback.restore(one, 10, id, 5_000)
        playback.stop(10, 5_000, StopReason.STOPPED)
        assertEquals(id, (events.single().second as Listening.Stop).start)
        playback.sounding(one, 10, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, 12_000, 10)
        assertEquals("first", (events.last().second as Listening.Start).songId)
    }

    @Test fun aRestoredQueueOrStaleAudioCannotRecordAnUnheardEntry() {
        playback.restore(one, 10, EventId(0, 4), 5_000)
        val other = song.copy(id = "other")
        for (evidence in listOf(null, 10L)) {
            playback.sounding(one, 20, other, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, 12_000, evidence)
        }
        assertTrue(events.isEmpty())
        playback.sounding(one, 20, other, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 15, 12_000, 20)
        assertEquals("other", (events.single().second as Listening.Start).songId)
    }

    @Test fun gaplessTransitionPairsEachStartAndExcludesPauseAndBufferingFromHeardTime() {
        playback.sounding(one, 10, song, PlayOrigin.from("album:m"), PlayBegan.HERE, PlaySound.DOWNLOAD, 100, 10_000, evidenceEntry = 10)
        time += 1_000
        playback.running(false) // Buffering: pauses the timer without a Pause event.
        time += 500
        playback.running(true)
        time += 1_000
        playback.pause(10, 2_100)
        time += 1_500
        playback.seek(10, 2_100, 7_000)
        playback.sounding(one, 10, song, PlayOrigin.from("album:m"), PlayBegan.HERE, PlaySound.DOWNLOAD, 7_000, 10_000, evidenceEntry = 10)
        time += 3_000
        playback.stop(10, 10_000, StopReason.FINISHED)
        playback.sounding(one, 11, song.copy(id = "second"), PlayOrigin.from("album:m"), PlayBegan.NEXT, PlaySound.KEPT, 0, 5_000, evidenceEntry = 11)
        val result = events.map { it.second }
        assertEquals(2, result.filterIsInstance<Listening.Start>().size)
        assertEquals(1, result.filterIsInstance<Listening.Pause>().size)
        assertEquals(1, result.filterIsInstance<Listening.Resume>().size)
        val seek = result.filterIsInstance<Listening.Seek>().single()
        assertEquals(2_100L, seek.from)
        assertEquals(7_000L, seek.to)
        val stop = result.filterIsInstance<Listening.Stop>().single()
        assertEquals(EventId(0, 1), stop.start)
        assertEquals(5_000L, stop.heard)
        assertEquals(StopReason.FINISHED, stop.reason)
        assertEquals(PlayBegan.NEXT, result.filterIsInstance<Listening.Start>().last().began)
    }

    @Test fun oneHourOfSteadyPlaybackOffersSixCheckpointsPerMinute() {
        playback.sounding(one, 10, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, null, evidenceEntry = 10)
        for (tick in 1..3_600) {
            time += 1_000
            playback.checkpoint(10, tick * 1_000L)
        }
        val positions = events.mapNotNull { (it.second as? Listening.Position)?.position }
        assertEquals((1_000L..3_600_000L step 10_000L).toList(), positions)
    }

    @Test fun recapCheckpointTracksHeardTimeAndServiceExitClosesTheInterval() {
        val writer = ListeningPlayback({ time }, recaps = { it == one }) { event, scope ->
            events.add(scope to event)
            EventId(0, events.size.toLong())
        }
        writer.sounding(one, 10, song, PlayOrigin.from("album:m"), PlayBegan.HERE, PlaySound.STREAM,
            1_000, null, evidenceEntry = 10)
        time += 1_000
        writer.checkpoint(10, 2_000)
        writer.running(false)
        time += 2_000
        writer.checkpoint(10, 2_000)
        writer.running(true)
        time += 800
        writer.endService(10, 2_800)
        writer.detach()
        val positions = events.map { it.second }.filterIsInstance<Listening.Position>()
        assertEquals(listOf(1_000L, 1_000L), positions.map { it.heard })
        val stop = events.map { it.second }.filterIsInstance<Listening.Stop>().single()
        assertEquals(1_800L, stop.heard)
        assertEquals(2_800L, stop.position)
        assertEquals(StopReason.UNKNOWN, stop.reason)
    }

    @Test fun signOutFinishesOldPlayUnderItsOwnAccountAndNewCarPlayIsSeparate() {
        playback.sounding(one, 10, song, PlayOrigin.from("liked"), PlayBegan.HERE, PlaySound.STREAM, 0, 10_000, evidenceEntry = 10)
        time += 1_000
        playback.retire(two, 10, 1_000)
        playback.sounding(two, 20, song.copy(id = "different"), PlayOrigin.from("playlist:b"), PlayBegan.CAR, PlaySound.DOWNLOAD, 0, 10_000, evidenceEntry = 20)
        val fault = DiagnosticFault(DiagnosticPlace.PLAYBACK, DiagnosticShape.DECODE)
        playback.stop(20, 2_000, StopReason.ERROR, fault)
        assertEquals(listOf(one, one, two, two), events.map { it.first })
        assertEquals(StopReason.STOPPED, (events[1].second as Listening.Stop).reason)
        assertEquals(PlayBegan.CAR, (events[2].second as Listening.Start).began)
        assertEquals(fault, (events[3].second as Listening.Stop).fault)
        assertFalse(events.any { it.first == two && (it.second as? Listening.Start)?.songId == "first" })
    }

    @Test fun aMissedStopRetiresTheOldPlayAndKeepsRecording() {
        playback.sounding(one, 10, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, 12_000, evidenceEntry = 10)
        time += 5_000
        playback.checkpoint(10, 4_800)
        playback.sounding(one, 20, song.copy(id = "next"), PlayOrigin.from(""), PlayBegan.NEXT, PlaySound.STREAM, 0, null, evidenceEntry = 20)
        val stop = events.map { it.second }.filterIsInstance<Listening.Stop>().single()
        assertEquals(4_800L, stop.position)
        assertEquals(EventId(0, 1), stop.start)
        assertEquals(StopReason.UNKNOWN, stop.reason)
        assertEquals(JsonPrimitive("unknown"), ((stop.wire()["stop"] as kotlinx.serialization.json.JsonObject)["why"] as kotlinx.serialization.json.JsonObject)["kind"])
        assertEquals(2, events.count { it.second is Listening.Start })
        playback.stop(20, 280, StopReason.NEXT)
        val nextStop = events.last().second as Listening.Stop
        org.junit.Assert.assertNull(nextStop.duration)
        val wire = nextStop.wire()["stop"] as kotlinx.serialization.json.JsonObject
        assertEquals(kotlinx.serialization.json.JsonNull, wire["duration_ms"])
        assertEquals(JsonPrimitive("unknown"), (wire["why"] as kotlinx.serialization.json.JsonObject)["kind"])
    }

    @Test fun aPreviousThatRewindsIsASeekAndAChangedEntryCanStopAsNextOrPrevious() {
        playback.sounding(one, 10, song, PlayOrigin.from(""), PlayBegan.HERE, PlaySound.STREAM, 0, null, evidenceEntry = 10)
        playback.seek(10, 4_000, 0)
        assertTrue(events.any { it.second is Listening.Seek })
        assertFalse(events.any { it.second is Listening.Stop })
        playback.stop(10, 0, StopReason.NEXT)
        playback.sounding(one, 11, song, PlayOrigin.from(""), PlayBegan.NEXT, PlaySound.STREAM, 0, null, evidenceEntry = 11)
        playback.stop(11, 600, StopReason.PREVIOUS)
        assertEquals(listOf(StopReason.NEXT, StopReason.PREVIOUS), events.mapNotNull { (it.second as? Listening.Stop)?.reason })
    }
}
