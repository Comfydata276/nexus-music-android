package org.medianexus.music.playback

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.store.Settings

class SteeredProjectionTest {
    @Test
    fun previewDisablesTrackSpecificControlsEvenWhenAnEarlierFullIsKept() {
        val base = mapOf("controls_remote" to JsonPrimitive(true), "remote" to view(stale = false))
        val preview = JsonObject(mapOf("id" to JsonPrimitive("next"), "title" to JsonPrimitive("Next track")))
        assertFalse(PhoneLink.Snapshot(JsonObject(base), null).awaitingFull)
        assertTrue(PhoneLink.Snapshot(JsonObject(base + ("remote_preview" to preview)), null).awaitingFull)
        assertTrue(PhoneLink.Snapshot(JsonObject(base - "remote"), null).awaitingFull)
        assertFalse(PhoneLink.Snapshot(JsonObject(emptyMap()), null).awaitingFull)
    }

    @Test
    fun thePendingPlayButtonAndConfirmedSoundAreIndependent() {
        val state = requireNotNull(Steered.read(view(stale = false)))
        assertTrue(state.playButtonShowsPause)
        assertFalse(state.playing)
        assertTrue(state.pending)
        assertEquals(42L, state.queueNumber)
        assertEquals(13L, state.generation)
        assertNotNull(state.volume)
        val stale = requireNotNull(Steered.read(view(stale = true)))
        assertFalse(stale.playing)
        assertFalse(stale.playButtonShowsPause)
        assertNull(stale.volume)
    }

    @Test
    fun aClearQuestionSurvivesViewRefreshAndChecksThePeerAndQueueRevision() {
        val asked = requireNotNull(Steered.read(view(stale = false)))
        val refreshed = asked.copy(handle = 2, positionMs = 2_300)
        assertTrue(asked.sameQueueAs(refreshed))
        assertFalse(asked.sameQueueAs(refreshed.copy(queueNumber = 43)))
        assertFalse(asked.sameQueueAs(refreshed.copy(generation = 14)))
        val otherPeer = JsonObject(mapOf("device" to JsonPrimitive(3), "place" to JsonPrimitive(1)))
        assertFalse(asked.sameQueueAs(refreshed.copy(peer = otherPeer)))
        assertFalse(asked.sameQueueAs(refreshed.copy(peer = null)))
    }

    @Test
    fun audioProofAndMedia3AcknowledgementsDoNotOvertakeAnAcceptedStart() {
        val loaded = LinkSide.Gate(
            serviceRevision = 3, intent = 4, whole = 5, queueRevision = 6, current = 7,
            playing = true, sounds = false, shuffle = false, repeat = 0, volume = 0.5,
            control = true, volumeAllowed = true, choosing = null, press = null,
        )
        val sounding = loaded.copy(serviceRevision = 4, sounds = true)
        assertEquals(loaded.choice(), sounding.choice())
        assertFalse(loaded.choice() == sounding.copy(intent = 5).choice())
        assertFalse(loaded.choice() == sounding.copy(current = 8).choice())
    }

    @Test
    fun expiredStartHoldsItsPositionAcrossLaterCapturesUntilAudioStarts() {
        val gate = LinkSide.Gate(
            serviceRevision = 3, intent = 4, whole = 5, queueRevision = 6, current = 7,
            playing = true, sounds = false, shuffle = false, repeat = 0, volume = 0.5,
            control = true, volumeAllowed = true, choosing = null, press = null,
        )
        val sample = LinkSide.SteeredSample(
            SteeredPlayback.State(6_000, advancing = true), at = 5_000, speed = 1f, duration = null, audioStart = 0,
        )
        val waiting = LinkSide.Capture(1, 2, gate, 4.0, "", LinkSide.CapturedQueue { emptyList() }, sample)
        fun position(capture: LinkSide.Capture, now: Long): Double =
            capture.wire(now).getValue("full").jsonObject.getValue("position").jsonPrimitive.double

        assertEquals(4.5, position(waiting, 5_500), 0.0)
        assertFalse(waiting.wire(6_000).getValue("steer_playing").jsonPrimitive.boolean)
        assertEquals(5.0, position(waiting, 9_000), 0.0)
        val late = waiting.copy(position = 7.0, steer = sample.copy(at = 8_000)).holdExpiredPosition(waiting)
        val later = late.copy(position = 8.0, steer = sample.copy(at = 9_000)).holdExpiredPosition(late)
        assertEquals(5.0, position(later, 9_000), 0.0)

        val started = later.copy(
            position = 9.0,
            steer = sample.copy(state = SteeredPlayback.State(Long.MAX_VALUE, advancing = true), at = 10_000, audioStart = 1),
        ).holdExpiredPosition(later)
        assertEquals(9.5, position(started, 10_500), 0.0)
    }

    @Test
    fun theReleasedAndTrialKeysCannotEnableNexusLinking() {
        val released = Json.decodeFromString(Settings.serializer(), """{"linkDevices":true,"jamRelay":"https://example.invalid/"}""")
        assertFalse(released.linkMyDevices)
        val optedIn = Json.decodeFromString(Settings.serializer(), """{"linkDevices":false,"linkMyDevices":true}""")
        assertTrue(optedIn.linkMyDevices)
    }

    private fun view(stale: Boolean): JsonObject = Json.decodeFromString(
        JsonObject.serializer(),
        """{"handle":1,"position_ms":1200,"view":{"peer":{"device":2,"place":1},"against":{"at":{"generation":13},"queue_number":42},"stale":$stale,"pending":true,"confirmed_playing":false,"can_set_volume":true,"player":{"playing":true,"full":{"volume":0.5,"queue":[]}}}}""",
    )
}
