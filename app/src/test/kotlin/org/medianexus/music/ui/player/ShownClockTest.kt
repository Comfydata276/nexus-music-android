package org.medianexus.music.ui.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.playback.Steered

/**
 * P74 second closing round (S-A): what Now Playing's bar and the small player's line draw while
 * this phone follows another device. The states are the bridge's own for a seek pressed here on
 * the followed player and what may happen inside its hold (`link_steer_tests.rs`,
 * `a_seek_on_the_followed_player_shows_the_bridges_hold_on_every_path`): the seek answered
 * "done, buffering, no position" (the stray frame of the R8 walk), a refused seek, the PC paused,
 * the PC's own seek and its own Next inside the hold.
 */
class ShownClockTest {
    private val ownPlayer = 7_000L // this phone's own player, paused at 0:07

    @Test
    fun theSurfacesDrawTheBridgesBarOnEveryPathOfASeekOnTheFollowedPlayer() {
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-seek.json")).readText()
        var count = 0
        for ((mode, cases) in Json.parseToJsonElement(text).jsonObject) {
            for ((case, states) in cases.jsonObject) {
                val clock = ShownClock()
                for (state in (states as JsonArray).map { it.jsonObject }) {
                    val name = "$mode $case, ${state.getValue("state").jsonPrimitive.content}"
                    val snapshot = state.getValue("snapshot").jsonObject
                    val preview = snapshot["remote_preview"] is JsonObject
                    val remote = (snapshot["remote"] as? JsonObject)?.takeUnless { preview }?.let(Steered::read)
                    val shown = clock.read(remote, following = true, ownPlayer, 600_000).positionMs
                    val expect = state.getValue("expect")
                    when {
                        expect is JsonPrimitive && expect.content == "new_song" -> assertTrue("$name: the new song, painted at 0:00", preview)
                        expect is JsonPrimitive && expect.content == "not_held" ->
                            assertTrue("$name: a refused seek is not shown where it was let go: $shown", shown < 170_000)
                        else -> {
                            val at = checkNotNull(expect.jsonObject.getValue("at_ms").jsonPrimitive.longOrNull)
                            assertTrue("$name: the bar at $shown, not $at", kotlin.math.abs(shown - at) <= 100)
                        }
                    }
                    assertTrue("$name: never this phone's own player", shown != ownPlayer)
                    count++
                }
            }
        }
        assertTrue("every state read: $count", count > 30)
    }

    @Test
    fun whileFollowingAFrameWithNoPositionKeepsTheLastFollowedOneNeverThisPhonesOwn() {
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-seek.json")).readText()
        val pressed = Json.parseToJsonElement(text).jsonObject.getValue("one_host").jsonObject.getValue("Nothing").jsonArray()
            .first { it.getValue("state").jsonPrimitive.content == "seek pressed" }
        val remote = checkNotNull(Steered.read(pressed.getValue("snapshot").jsonObject.getValue("remote").jsonObject))
        val clock = ShownClock()
        assertEquals(180_000L, clock.read(remote, following = true, ownPlayer, 600_000).positionMs)
        assertEquals("a frame with none: the last followed", 180_000L, clock.read(null, following = true, ownPlayer, 600_000).positionMs)
        assertEquals("not following: this phone's own", ownPlayer, clock.read(null, following = false, ownPlayer, 600_000).positionMs)
    }

    /**
     * P79 (X18 B3): the seek bar is keyed on the clock's entry, and a drag lives only as long as
     * the key. Through a seek pressed here and carried out (the player's generation moving for it,
     * the Full after it) the entry stays, so a second drag under way when that Full comes is not
     * thrown away; on the new song after the PC's own Next it moves.
     */
    @Test
    fun theBarsEntryHoldsThroughASeekCarriedOutAndMovesForAnotherSong() {
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-seek.json")).readText()
        val cases = Json.parseToJsonElement(text).jsonObject.getValue("one_host").jsonObject
        var generationsMoved = false
        for ((case, states) in cases) {
            val clock = ShownClock()
            val read = states.jsonArray().map { state ->
                val snapshot = state.getValue("snapshot").jsonObject
                val preview = snapshot["remote_preview"] is JsonObject
                val remote = (snapshot["remote"] as? JsonObject)?.takeUnless { preview }?.let(Steered::read)
                Triple(preview, remote?.generation, clock.read(remote, following = true, ownPlayer, 600_000).entry)
            }
            val beforeAnotherSong = read.takeWhile { !it.first }
            val generations = beforeAnotherSong.mapNotNull { it.second }.toSet()
            if (generations.size > 1) generationsMoved = true
            assertEquals("$case: one entry for the bar while the same song plays, through generations $generations",
                1, beforeAnotherSong.map { it.third }.toSet().size)
            val after = read.drop(beforeAnotherSong.size).lastOrNull { it.second != null }
            if (after != null) assertTrue("$case: the new song is another entry", after.third != beforeAnotherSong.first().third)
        }
        assertTrue("the seek moved the player's generation in some case (else this proves nothing)", generationsMoved)
    }

    private fun kotlinx.serialization.json.JsonElement.jsonArray() = (this as JsonArray).map { it.jsonObject }
}
