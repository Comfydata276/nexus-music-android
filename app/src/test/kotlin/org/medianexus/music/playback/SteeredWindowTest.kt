package org.medianexus.music.playback

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P74 R9 and R12, on the bridge's own states (`p74-followed-pause-play.json`): in the window
 * between a Pause or Play carried out and the player's next Full, the painted view is in the
 * window (its lines current, core still holding it as out of date), and what it says the player
 * is doing is core's summary's: paused after a Pause carried out (the queue sheet's playing
 * mark), playing after a Play. Outside the window it is never in it.
 */
class SteeredWindowTest {
    @Test
    fun inTheWindowThePlayingMarkIsTheSummarysAndTheViewSaysItIsInTheWindow() {
        val text = checkNotNull(javaClass.getResource("/link/p74-followed-pause-play.json")).readText()
        val modes = Json.parseToJsonElement(text).jsonObject
        var windows = 0
        for (mode in listOf("one_host", "steer")) {
            for (state in modes.getValue(mode) as JsonArray) {
                val name = state.jsonObject.getValue("state").jsonPrimitive.content
                val remote = state.jsonObject.getValue("snapshot").jsonObject["remote"] as? JsonObject ?: continue
                val steered = Steered.read(remote) ?: continue
                if (name.contains("carried out")) {
                    windows++
                    assertTrue("$mode, $name: in the window", steered.window)
                    assertFalse("$mode, $name: its lines are not drawn as out of date", steered.stale)
                    assertEquals("$mode, $name: the playing mark is the summary's", name.startsWith("play"), steered.playing)
                } else {
                    assertFalse("$mode, $name: not in the window", steered.window)
                }
            }
        }
        assertTrue("the states include the window", windows >= 4)
    }
}
