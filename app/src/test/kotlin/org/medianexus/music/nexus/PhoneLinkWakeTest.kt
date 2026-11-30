package org.medianexus.music.nexus

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneLinkWakeTest {
    @Test
    fun startsTheWorkerOnlyForAReadyLineAndSleepsUntilItsDeadline() = runTest {
        var wanted = false
        var deadline: Long? = null
        val turns = mutableListOf<Long>()
        val link = PhoneLink(backgroundScope, { wanted }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                turns.add(testScheduler.currentTime)
                buildJsonObject {
                    put("next_ms", deadline?.let(::JsonPrimitive) ?: JsonNull)
                    deadline = null
                }
            })
        link.open(1, {}, {})

        repeat(60) { link.wake(); advanceTimeBy(1_000) }
        assertEquals(emptyList<Long>(), turns)
        wanted = true
        repeat(60) { link.wake(); advanceTimeBy(1_000) }
        assertEquals(emptyList<Long>(), turns)

        val line = """{"account_generation":1,"line_generation":2}"""
        deadline = 150_000
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals(listOf(120_000L, 150_000L), turns)

        wanted = false
        link.ingress(wire("""{"cancel":{"line":$line}}"""))
        runCurrent()
        repeat(60) { link.wake(); advanceTimeBy(1_000) }
        assertEquals(listOf(120_000L, 150_000L, 180_000L), turns)
    }

    @Test
    fun aFullInboxHoldsTheReaderAndATurnFaultReportsOnlyItsOwnLine() = runTest {
        var resume = false
        var failed = false
        var turns = 0
        val first = """{"account_generation":1,"line_generation":2}"""
        val second = """{"account_generation":1,"line_generation":3}"""
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                if (turns++ == 0) error("Bridge fixture")
                JsonObject(emptyMap())
            })
        link.open(1, {}, { line ->
            assertEquals(kotlinx.serialization.json.Json.decodeFromString(JsonObject.serializer(), first), line)
            failed = true
        })
        link.ingress(wire("""{"ready":{"line":$first,"ready":{"places":[]}}}""", paused = true))
        link.whenReaderHasRoom { resume = true }
        assertFalse(resume)
        runCurrent()
        assertTrue(failed)
        assertTrue(resume)
        link.ingress(wire("""{"ready":{"line":$second,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(2, turns)
    }

    @Test
    fun continueFromUsesOnlyTheMatchingLivePeerAndWaitsForTheResult() = runTest {
        val events = mutableListOf<JsonObject>()
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                val event = (input["event"] as? JsonObject)?.get("continue_here") as? JsonObject
                if (event == null) JsonObject(emptyMap()) else {
                    events += event
                    buildJsonObject {
                        put("effects", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject {
                            put("continued", buildJsonObject {
                                put("press", event.getValue("press"))
                                put("result", "declined")
                            })
                        })))
                    }
                }
            })
        link.open(1, {}, {})
        val line = """{"account_generation":1,"line_generation":2}"""
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[{"device":8,"place":"fixture"}]}}}"""))
        assertEquals(PhoneLink.ContinueResult.PICKUP, link.continueFrom(JsonPrimitive(7)) { true })
        assertEquals(PhoneLink.ContinueResult.CANCELLED, link.continueFrom(JsonPrimitive(8)) { false })
        val turned = async { link.continueFrom(JsonPrimitive(8)) { true } }
        runCurrent()
        assertEquals(PhoneLink.ContinueResult.DECLINED, turned.await())
        assertEquals(JsonPrimitive(8), events.single()["device"])
        assertEquals(JsonPrimitive("fixture"), events.single()["place"])
    }

    @Test
    fun recoveryIsArmedOnlyForANonLivePhoneInUse() {
        val idle = LiveUse(foreground = false, playing = false, steering = true)
        assertFalse(idle.recoverLink(liveSupported = false))
        val front = idle.copy(foreground = true)
        assertTrue(front.recoverLink(liveSupported = false))
        assertTrue(idle.copy(playing = true).recoverLink(liveSupported = false))
        assertFalse(front.recoverLink(liveSupported = true))
        assertFalse(front.copy(steering = false).recoverLink(liveSupported = false))
    }

    private fun wire(effect: String, paused: Boolean = false) = kotlinx.serialization.json.Json.decodeFromString(
        JsonObject.serializer(), """{"line":{"effects":[$effect]},"link_ready":true,"link_pause_reader":$paused}""",
    )
}
