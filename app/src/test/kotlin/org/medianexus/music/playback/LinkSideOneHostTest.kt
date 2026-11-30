package org.medianexus.music.playback

import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Review MUST 3: another device gives its music to this phone while the phone follows it.
 *  Core has admitted the `adopt`; the player's guard against starts while following must let
 *  that one start through, and the answer says whether the player really started. */
@RunWith(RobolectricTestRunner::class)
class LinkSideOneHostTest {
    private val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
    private val songs = List(3) { Song(id = "give$it", title = "Give $it") }.associateBy { it.id }

    @After
    fun release() = exo.release()

    private fun side(oneHost: Boolean, startAllowed: (LinkSide) -> Boolean): LinkSide {
        lateinit var side: LinkSide
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { startAllowed(side) })
        side = LinkSide(
            player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
            volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
            choice = { _, run -> run() }, oneHost = oneHost,
        )
        return side
    }

    private fun give(paused: Boolean = false) = LinkSide.PlayerCommand(
        command = Json.parseToJsonElement(
            """{"do":"adopt","with":{"songs":["give0","give1","give2"],"index":1,"queued":0,"position":0.0,"context":"Fixture list"${if (paused) ",\"paused\":true" else ""}}}""",
        ).jsonObject,
        ready = Json.parseToJsonElement("""{"queue":[[["give0",false],["give1",false],["give2",false]],1]}"""),
        who = "elsewhere", revision = 0, claim = false,
    )

    private fun apply(side: LinkSide, command: LinkSide.PlayerCommand): Int {
        val capture = side.capture()
        return side.apply(command, capture.revision, songs)
    }

    @Test
    fun aGiveWhileFollowingStartsAndIsDone() {
        // The service's guard while following: only a start that passes it may play.
        val side = side(oneHost = true) { it.startPasses(following = true) }
        assertEquals(LinkSide.CHANGED, apply(side, give()))
        assertTrue(exo.playWhenReady)
    }

    @Test
    fun aGiveWhoseStartIsRefusedIsNotDone() {
        val side = side(oneHost = true) { false }
        assertEquals(LinkSide.REFUSED, apply(side, give()))
        assertFalse(exo.playWhenReady)
    }

    @Test
    fun aPausedGiveIsHeldPausedAndDone() {
        val side = side(oneHost = true) { it.startPasses(following = true) }
        assertEquals(LinkSide.CHANGED, apply(side, give(paused = true)))
        assertFalse(exo.playWhenReady)
    }

    @Test
    fun mayBeStartedFromElsewhereIsWrittenOnlyInOneHostMode() {
        val oneHost = side(oneHost = true) { true }
        assertEquals("true", oneHost.capture().wire()["can_start"].toString())
        assertEquals(null, side(oneHost = false) { true }.capture().wire()["can_start"])
    }

    @Test
    fun steerModeKeepsTodaysAnswerAndGuard() {
        val side = side(oneHost = false) { it.startPasses(following = true) }
        assertFalse(side.startPasses(following = true))
        assertEquals(LinkSide.CHANGED, apply(side, give()))
        assertFalse(exo.playWhenReady)
    }
}
