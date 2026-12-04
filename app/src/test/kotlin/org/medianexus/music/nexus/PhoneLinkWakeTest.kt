package org.medianexus.music.nexus

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneLinkWakeTest {
    @Test
    fun harmlessAccountWakeLetsAQueuedNextReachThePlayer() = accountWakeAcrossPlayerTurn(cancelLine = false)

    @Test
    fun anAccountReductionThatCancelsTheLineStillRefusesTheQueuedNext() = accountWakeAcrossPlayerTurn(cancelLine = true)

    @Test
    fun aHeartbeatOnTheSameLineDoesNotRefuseAQueuedNext() =
        accountWakeAcrossPlayerTurn(cancelLine = false, heartbeat = true)

    private fun accountWakeAcrossPlayerTurn(cancelLine: Boolean, heartbeat: Boolean = false) = runTest {
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            dispatcher = StandardTestDispatcher(testScheduler), nativeTurn = { _, _ -> JsonObject(emptyMap()) })
        link.open(1, {}, {})
        val line = """{"account_generation":1,"line_generation":2}"""
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        val fence = link.playerCommandFence()
        var song = "Hour One"
        link.reducing()
        val next = async { link.carryOut(fence) { song = "Hour Two"; true } }
        runCurrent()
        assertEquals("Hour One", song)
        if (cancelLine) link.ingress(wire("""{"cancel":{"line":$line}}"""))
        if (heartbeat) {
            // The heartbeat has no Ready, Cancel or Places effect. The queued Next
            // must wait for this ordinary ingress reduction to publish that result.
            link.ingress(wire(""))
            runCurrent()
            assertEquals(fence, link.playerCommandFence())
            assertFalse("Next answered before the heartbeat reduction finished", next.isCompleted)
        }
        link.reduced()
        assertEquals(if (cancelLine) null else true, next.await())
        assertEquals(if (cancelLine) "Hour One" else "Hour Two", song)
    }

    @Test
    fun unrelatedRosterChangeDoesNotRefuseAQueuedNext() = runTest {
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            dispatcher = StandardTestDispatcher(testScheduler), nativeTurn = { _, _ -> JsonObject(emptyMap()) })
        link.open(1, {}, {})
        val line = """{"account_generation":1,"line_generation":2}"""
        val den = """{"device":8,"place":"den"}"""
        val peer = Json.decodeFromString<JsonObject>("""{"line":$line,"device":8,"place":"den"}""")
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[$den]}}}"""))
        runCurrent()
        val fence = link.playerCommandFence()
        link.reducing()
        val title = async { link.carryOut(fence, peer) { "Hour Two" } }
        runCurrent()
        link.ingress(wire("""{"places":{"line":$line,"places":[$den,{"device":9,"place":"annex"}]}}"""))
        link.reduced()
        assertEquals("Hour Two", title.await())
    }

    @Test
    fun transportCannotRetireTheSenderBetweenAuthorizationAndPlayerApply() = runTest {
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            dispatcher = StandardTestDispatcher(testScheduler), nativeTurn = { _, _ -> JsonObject(emptyMap()) })
        link.open(1, {}, {})
        val line = """{"account_generation":1,"line_generation":2}"""
        val den = """{"device":8,"place":"den"}"""
        val current = Json.decodeFromString<JsonObject>(line)
        val peer = Json.decodeFromString<JsonObject>("""{"line":$line,"device":8,"place":"den"}""")
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[$den]}}}"""))
        runCurrent()
        val fence = link.playerCommandFence()
        val retiring = CountDownLatch(1)
        val retired = CountDownLatch(1)
        val other = Thread {
            retiring.countDown()
            link.transportLost(current)
            retired.countDown()
        }
        val retiredBeforeApply = link.carryOut(fence, peer) {
            other.start()
            check(retiring.await(2, TimeUnit.SECONDS))
            retired.await(300, TimeUnit.MILLISECONDS)
        }
        other.join(2_000)
        assertEquals("The line should retire after the player applies", 0L, retired.count)
        assertEquals(false, retiredBeforeApply)
        assertEquals(null, link.carryOut(fence, peer) { "Hour Three" })
    }

    @Test
    fun anAbandonedHardwareKeyReportsItsOutcomeAfterTheRowChanges() = runTest {
        val line = """{"account_generation":1,"line_generation":2}"""
        val den = """{"device":8,"place":"den"}"""
        val annex = """{"device":9,"place":"annex"}"""
        val spoken = mutableListOf<String>()
        val sent = mutableListOf<JsonObject>()
        var selected = 8L
        var level = 0.8
        val link = PhoneLink(backgroundScope, { true }, { spoken += it }, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                val press = (input["event"] as? JsonObject)?.get("hardware_volume") as? JsonObject
                val effects = if (press != null) {
                    sent += press
                    if (sent.size == 1) {
                        selected = 9
                        """[{"volume_step_ended":{"key":${press.getValue("key")},"row":8,"result":"obsolete"}}]"""
                    } else "[]"
                } else "[]"
                val place = if (selected == 8L) "den" else "annex"
                Json.decodeFromString<JsonObject>("""{"effects":$effects,"snapshot":{
                    "controls_remote":true,"selected":{"line":$line,"device":$selected,"place":"$place"},
                    "selected_row":$selected,"volume_reading":{"level":$level}}}""")
            })
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[$den,$annex]}}}"""))
        runCurrent()
        assertTrue(link.hardwareVolume(8L, -1, 15, repeat = false))
        runCurrent()
        assertEquals(9L, link.target())
        assertEquals(1, spoken.size)
        level = 0.4
        selected = 8
        link.queueViewChanged()
        advanceTimeBy(500)
        runCurrent()
        assertTrue(link.hardwareVolume(8L, -1, 15, repeat = false))
        runCurrent()
        assertEquals(2, sent.size)
        for (key in sent) {
            assertEquals(JsonPrimitive(8L), key["row"])
            assertEquals(JsonPrimitive(-1), key["direction"])
            assertEquals(JsonPrimitive(15), key["intervals"])
            assertNull(key["to"])
        }
        assertEquals(1, spoken.size)
    }

    @Test
    fun anAdmittedVolumeKeyShowsItsObsoleteOutcomeAfterSelectionChanges() = runTest {
        val line = """{"account_generation":1,"line_generation":2}"""
        val den = """{"device":8,"place":"den"}"""
        val annex = """{"device":9,"place":"annex"}"""
        val spoken = mutableListOf<String>()
        var selected = 8L
        var key: JsonElement? = null
        fun settled() = """[{"volume_step_ended":{"key":$key,"row":8,"result":"obsolete"}}]"""
        val link = PhoneLink(backgroundScope, { true }, { spoken += it }, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                val event = input["event"] as? JsonObject
                (event?.get("hardware_volume") as? JsonObject)?.let { key = it.getValue("key") }
                if (event?.containsKey("choose") == true) selected = 9L
                val effects = if (selected == 9L) settled() else "[]"
                val place = if (selected == 8L) "den" else "annex"
                Json.decodeFromString<JsonObject>("""{"effects":$effects,"snapshot":{
                    "controls_remote":true,"selected":{"line":$line,"device":$selected,"place":"$place"},
                    "selected_row":$selected,"volume_reading":{"level":0.8}}}""")
            })
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[$den,$annex]}}}"""))
        runCurrent()
        assertTrue(link.hardwareVolume(8L, -1, 15, repeat = false))
        runCurrent()
        assertTrue(key != null)
        assertTrue(spoken.isEmpty())

        link.post(PhoneLink.effect("choose") { put("row", 9L) })
        runCurrent()
        assertEquals(9L, link.target())
        assertEquals(listOf("Couldn't change the other device's volume."), spoken)
        link.wake()
        runCurrent()
        assertEquals("the terminal outcome is shown once", 1, spoken.size)
    }

    @Test
    fun anOrdinaryVolumeKeyTimeoutShowsOnlyCoresNotice() = runTest {
        val line = """{"account_generation":1,"line_generation":2}"""
        val den = """{"device":8,"place":"den"}"""
        val spoken = mutableListOf<String>()
        val words = "Den changed, or didn't answer. Check what is playing before you press again."
        var key: JsonElement? = null
        var timedOut = false
        val link = PhoneLink(backgroundScope, { true }, { spoken += it }, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                val event = input["event"] as? JsonObject
                (event?.get("hardware_volume") as? JsonObject)?.let { key = it.getValue("key") }
                val effects = if (timedOut) {
                    timedOut = false
                    """[{"volume_step_ended":{"key":$key,"row":8,"result":"unknown_reported"}},
                        {"say":${JsonPrimitive(words)}}]"""
                } else "[]"
                Json.decodeFromString<JsonObject>("""{"effects":$effects,"snapshot":{
                    "controls_remote":true,"selected":{"line":$line,"device":8,"place":"den"},
                    "selected_row":8,"volume_reading":{"level":0.8}}}""")
            })
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[$den]}}}"""))
        runCurrent()
        assertTrue(link.hardwareVolume(8L, -1, 15, repeat = false))
        runCurrent()
        assertTrue(key != null)
        assertTrue(spoken.isEmpty())

        timedOut = true
        link.wake()
        runCurrent()
        assertEquals(listOf(words), spoken)
    }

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
        assertEquals(PhoneLink.ContinueResult.CANCELLED, link.continueFrom(JsonPrimitive(8)) { false })
        val turned = async { link.continueFrom(JsonPrimitive(8)) { true } }
        runCurrent()
        assertEquals(PhoneLink.ContinueResult.DECLINED, turned.await())
        assertEquals(JsonPrimitive(8), events.single()["device"])
        assertEquals(setOf("press", "device"), events.single().keys)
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

    /** P43 item 3: a refused move's line from the bridge goes to the account's record, and its
     *  words are said as before; a notice with no refusal records nothing. */
    @Test
    fun aRefusalFromTheBridgeGoesToTheRecordAndItsWordsAreSaid() = runTest {
        val said = mutableListOf<String>()
        val refused = mutableListOf<String>()
        var effects = """[{"say":"Pocket is busy.","refusal":"refused: \"Pocket\"; decided by the other device; cause busy"},{"say":"Plain words."}]"""
        val link = PhoneLink(backgroundScope, { true }, { said += it }, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                kotlinx.serialization.json.Json.decodeFromString(JsonObject.serializer(), """{"effects":$effects,"next_ms":null}""").also { effects = "[]" }
            },
            refused = { line, _ -> refused += line })
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}"""))
        runCurrent()
        advanceTimeBy(1_000)
        assertEquals(listOf("refused: \"Pocket\"; decided by the other device; cause busy"), refused)
        assertTrue("its words said: $said", "Pocket is busy." in said)
    }

    /** Review of P43, 1: a refusal is the account's whose turn made it. The retirement's own
     *  turn (the line left) is still the retired account's; the turn after it is the next one's. */
    @Test
    fun aRefusalIsTheAccountsWhoseTurnMadeItAcrossARetirement() = runTest {
        val refused = mutableListOf<Pair<String, String?>>()
        val made = ArrayDeque(listOf("A", "B", "C"))
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                val refusal = made.removeFirstOrNull()
                val effects = if (refusal == null) "[]" else """[{"say":"Words $refusal.","refusal":"refused: $refusal"}]"""
                kotlinx.serialization.json.Json.decodeFromString(JsonObject.serializer(), """{"effects":$effects,"next_ms":null}""")
            },
            refused = { line, person -> refused += line to person })
        link.accountIs("wren")
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(listOf("refused: A" to "wren"), refused)
        // gannet signs in: the line is left on a turn of its own, still wren's.
        link.retireAccount(next = "gannet")
        runCurrent()
        assertEquals(listOf("refused: A" to "wren", "refused: B" to "wren"), refused)
        link.ingress(wire("""{"ready":{"line":{"account_generation":2,"line_generation":3},"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(listOf("refused: A" to "wren", "refused: B" to "wren", "refused: C" to "gannet"), refused)
    }

    @Test
    fun scopedRefusalsUseOnlyTheCurrentAccountGeneration() = runTest {
        val said = mutableListOf<String>()
        val refused = mutableListOf<Pair<String, String?>>()
        val backend = "01".repeat(16)
        val link = PhoneLink(backgroundScope, { true }, { said += it }, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                kotlinx.serialization.json.Json.decodeFromString(JsonObject.serializer(), """
                    {"effects":[
                       {"scoped_refusal":{"generation":5,"say":"Older notice.","refusal":"older"}},
                       {"scoped_refusal":{"generation":6,"say":"Pocket is busy.","refusal":"Pocket: busy"}}
                    ]}
                """.trimIndent())
            }, refused = { line, person -> refused += line to person })
        val ready = """{"ready":{"line":{"account_generation":6,"line_generation":2},"ready":{"places":[]}}}"""
        fun accountOutput(session: String, effect: String = ""): JsonObject =
            kotlinx.serialization.json.Json.decodeFromString(JsonObject.serializer(), """
                {"is_signing_in":false,$session"line":{"effects":[$effect]},"link_ready":true}
            """.trimIndent())

        link.open(1, {}, {})
        link.ingress(accountOutput("""
            "app_session":{"scope":{"backend":"$backend","account":7,"generation":6}},
        """.trimIndent(), ready))
        runCurrent()
        link.ingress(wire(""))
        runCurrent()
        link.ingress(accountOutput(""))
        runCurrent()
        val person = Folders.personOf(KeptAccount("", backend, "7"))
        assertEquals(listOf("Pocket is busy.", "Pocket is busy."), said)
        assertEquals(listOf("Pocket: busy" to person, "Pocket: busy" to person), refused)
    }

    /** P44: a bridge that leaves its wake due at its own turn, turn after turn (a deadline core
     *  let pass and does not move on), is driven once at once and then every 250 ms, counted:
     *  never a spin of turns on the bridge's lock. Before, every 1 ms. */
    @Test
    fun aWakeLeftDueTurnAfterTurnIsHeldBackNotSpun() = runTest {
        var turns = 0
        var held = 0
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                turns++
                val now = (input["now_ms"] as JsonPrimitive).content.toLong()
                buildJsonObject { put("next_ms", now) }
            },
            heldBack = { held++ })
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}"""))
        runCurrent()
        advanceTimeBy(2_000)
        assertTrue("turns in 2 s: $turns (at once, then every 250 ms)", turns in 8..11)
        assertTrue("held back and counted: $held", held in turns - 3..turns)
    }

    private fun wire(effect: String, paused: Boolean = false) = kotlinx.serialization.json.Json.decodeFromString(
        JsonObject.serializer(), """{"line":{"effects":[$effect]},"link_ready":true,"link_pause_reader":$paused}""",
    )
}
