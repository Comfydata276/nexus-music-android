package org.medianexus.music.nexus

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.Toasts

/**
 * P74 item 3 (F16 M6, as Windows' `KeptNotice::plays_here`): core's "nothing was moved" at a
 * take's end (`take_end`, a typed mark the bridge passes on) is not left on screen, or waiting
 * to be, once this phone plays: when the bridge says this phone's player started, or a notice
 * says this phone now plays. Every other notice stays where it was in the line.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TakeEndNoticeTest {
    private val line = """{"account_generation":1,"line_generation":2}"""
    private val ended = "Couldn't get the queue from Den in time, so nothing was moved. It may still be playing."

    private fun wire(effect: String) = Json.decodeFromString(
        JsonObject.serializer(), """{"line":{"effects":[$effect]},"link_ready":true,"link_pause_reader":false}""",
    )

    private fun shownTexts(toasts: Toasts): List<String> {
        val out = mutableListOf<String>()
        while (true) {
            val shown = toasts.presentation.value ?: return out
            out += shown.toast.text
            assertTrue(toasts.painted(shown))
            assertTrue(toasts.finish(shown))
        }
    }

    private fun run(effectsAfter: String, expected: List<String>) = runTest {
        val toasts = Toasts()
        toasts.open(Any(), modal = false)
        var effects = """[{"say":"$ended","take_end":true,"refusal":"refused: \"Den\"; decided by this device; cause timed-out"},
            {"say":"Added to queue"}]"""
        val link = PhoneLink(backgroundScope, { true }, { toasts.show(it) }, { emptyMap() },
            dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                val now = effects
                effects = "[]"
                Json.decodeFromString<JsonObject>("""{"effects":$now,"snapshot":{}}""")
            },
            speakTakeEnd = { toasts.showTakeEnd(it) },
            playsHere = { toasts.playsHere() },
        )
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals("the take's end is shown first", ended, toasts.presentation.value?.toast?.text)
        effects = effectsAfter
        link.wake()
        runCurrent()
        assertEquals(expected, shownTexts(toasts))
        assertNull(toasts.presentation.value)
    }

    @Test
    fun aTakesEndGoesWhenThisPhonesPlayerStarts() =
        run("""[{"plays_here":true}]""", listOf("Added to queue"))

    @Test
    fun aTakesEndGoesWhenANoticeSaysThisPhonePlays() =
        run("""[{"say":"Playing here. Den is paused.","plays_here":true}]""", listOf("Added to queue", "Playing here. Den is paused."))

    @Test
    fun aTakesEndStaysWhileThisPhoneDoesNotPlay() =
        run("""[{"say":"Removed from the queue"}]""", listOf(ended, "Added to queue", "Removed from the queue"))

    /** The same with the line's head shown and waiting: it goes from the screen, not only the line. */
    @Test
    fun aTakesEndOnScreenGoesAtOnce() = runTest {
        val toasts = Toasts()
        toasts.open(Any(), modal = false)
        toasts.showTakeEnd(ended)
        val shown = checkNotNull(toasts.presentation.value)
        assertTrue(toasts.painted(shown))
        toasts.show("Added to queue")
        toasts.playsHere()
        assertEquals("Added to queue", toasts.presentation.value?.toast?.text)
        assertTrue("the old presentation's timer finishes nothing", !toasts.finish(shown))
        assertEquals("Added to queue", toasts.presentation.value?.toast?.text)
    }
}
