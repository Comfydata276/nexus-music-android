package org.medianexus.music.playback

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
    fun theMediaSessionReadsTheTargetFromTheSameLiveSnapshot() {
        val wire = Json.decodeFromString(JsonObject.serializer(), """
            {"controls_remote":true,"steering":"Desk","remote":{
                "handle":1,"view":{"against":{"at":{"generation":13},"queue_number":42},
                "stale":false,"player":{"full":{"now":{"id":"song","title":"North Arcade"}}}}
            }}
        """.trimIndent())
        val shown = PhoneLink.Snapshot(wire, note = null)
        assertEquals("Desk", shown.media?.device)
        assertEquals("North Arcade", shown.media?.song?.title)
        assertEquals(shown.remote?.song, shown.media?.song)
        assertNull(shown.copy(live = false).media)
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
    fun theReleasedAndTrialKeysCannotEnableNexusLinking() {
        val released = Json.decodeFromString(Settings.serializer(), """{"linkDevices":true,"jamRelay":"https://example.invalid/"}""")
        assertFalse(released.linkMyDevices)
        val optedIn = Json.decodeFromString(Settings.serializer(), """{"linkDevices":false,"linkMyDevices":true}""")
        assertTrue(optedIn.linkMyDevices)
    }

    private fun view(stale: Boolean): JsonObject = Json.decodeFromString(
        JsonObject.serializer(),
        """{"handle":1,"position_ms":1200,"view":{"against":{"at":{"generation":13},"queue_number":42},"stale":$stale,"pending":true,"confirmed_playing":false,"can_set_volume":true,"player":{"playing":true,"full":{"volume":0.5,"queue":[]}}}}""",
    )
}
