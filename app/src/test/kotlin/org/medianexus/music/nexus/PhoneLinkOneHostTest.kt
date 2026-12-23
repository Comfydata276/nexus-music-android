package org.medianexus.music.nexus

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.ui.link.HostUi

/** One-host mode in the phone's link worker (design D2 3.1, 4.4): what it hands the line and
 * what it gives the screens, from the bridge's turn. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneLinkOneHostTest {
    /** The fence is the process's: reopened for the suites that run after. */
    @org.junit.After
    fun reopenTheFence() = HostFence.chosen()

    private val line = """{"account_generation":1,"line_generation":2}"""
    private val report = Json.parseToJsonElement(
        """{"act":77,"sounding":true,"holding":false,"car":false,"deliberate":false,"leaving":false,"started_at_ms":940}""",
    )
    private val view = Json.parseToJsonElement("""{"judging":"yes","shown":{"there":{"device":2,"car":false}},
        "host_name":"Den","line":"Playing on Den","dim":false,
        "playing_on":{"peer":{},"name":"Den","about":"North Arcade","tappable":false,"update":"","handle":4,"kind":"pc"},
        "nothing_playing":"","plays_here":"",
        "play_on":[{"peer":{},"name":"Tablet","about":"","tappable":false,"update":"","handle":5,"kind":"phone"}],
        "not_here":[{"peer":{},"name":"Study PC","about":"","tappable":false,"update":"","handle":6,"kind":"pc"}],
        "trouble":"Den isn't answering.","offer":"Play on this phone","settings":"","trouble_press":"0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b",
        "act":null,"this_name":"This phone","may_take":true,"this_about":"","host_kind":"pc"}""")

    private fun out(vararg effects: JsonElement) = buildJsonObject {
        put("effects", JsonArray(effects.toList()))
        put("snapshot", buildJsonObject { put("host", view) })
    }

    @Test
    fun handsTheLineItsReportsAndTheScreensCoresView() = runTest {
        val reports = mutableListOf<JsonObject>()
        val events = mutableListOf<JsonElement?>()
        var fenced = false
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, port ->
                events += input["event"]
                // The bridge calls this by name, before it stops the player.
                port.javaClass.getMethod("fenceActivation", Long::class.javaPrimitiveType).invoke(port, 91L)
                fenced = HostFence.retired(91)
                out(buildJsonObject { put("host_report", report) })
            },
            oneHost = true)
        link.open(1, {}, {}, report = { reports += it })
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(listOf(report), reports)
        assertTrue(fenced)
        // (The fence is the process's: reopened for the other suites.)
        HostFence.chosen()

        val ui = link.host.value!!
        assertEquals(HostUi.Shown.THERE, ui.shown)
        assertEquals("Den", ui.hostName)
        assertFalse(ui.hostPhone)
        assertEquals("Playing on Den", ui.line)
        assertEquals(HostUi.Row(4, "Den", about = "North Arcade"), ui.playingOn)
        assertEquals(listOf(HostUi.Row(5, "Tablet", phone = true)), ui.playOn)
        assertEquals(listOf(6L), ui.notHere.map { it.key })
        assertEquals(HostUi.Row(HostUi.HERE, "This phone", phone = true, tappable = true), ui.thisPhone)
        val offer = "0b".repeat(16)
        assertEquals(HostUi.Trouble("Den isn't answering.", "Play on this phone", offer), ui.trouble)

        // A row tapped: core picks; the row shows it is moving until the music has moved.
        link.choose(5, ui.transportDevice)
        assertEquals(5L, link.host.value?.moving)
        runCurrent()
        assertEquals(buildJsonObject { put("choose", buildJsonObject { put("row", 5) }) }, events.last())
        // This phone's own row is a take.
        link.choose(HostUi.HERE, ui.transportDevice)
        assertEquals(HostUi.HERE, link.host.value?.moving)
        runCurrent()
        assertEquals(Json.parseToJsonElement("""{"host_control":{"device":2,"action":"take_here"}}"""), events.last())
        assertNull(link.host.value?.moving)

        // The worker gets the exact offer that was tapped, even after the next paint arrives.
        val older = "0a".repeat(16)
        link.takeOffer(older)
        runCurrent()
        assertEquals(PhoneLink.effect("take_offer") { put("press", older) }, events.last())
        link.takeOffer(offer)
        runCurrent()
        assertEquals(PhoneLink.effect("take_offer") { put("press", offer) }, events.last())
    }

    /** PH1: with nobody the host, "This phone" is aimed at the device whose music was left here
     *  (core's `take_from`), so the take reaches core aimed as a take from a host is. */
    @Test
    fun thisPhoneIsAimedAtTheMusicLeftHere() = runTest {
        val events = mutableListOf<JsonElement?>()
        val left = Json.parseToJsonElement("""{"judging":"yes","shown":"nobody","line":"","dim":false,
            "playing_on":{"peer":{},"name":"Den","about":"Paused \u00b7 North Arcade \u2014 Fable","tappable":true,"update":"","handle":4,"kind":"pc"},
            "nothing_playing":"","plays_here":"","play_on":[],"not_here":[],"trouble":"","offer":"","settings":"",
            "act":null,"this_name":"This phone","may_take":true,"take_from":2,"this_about":"","host_kind":null}""")
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                events += input["event"]
                buildJsonObject { put("snapshot", buildJsonObject { put("host", left) }) }
            },
            oneHost = true)
        link.open(1, {}, {}, report = {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        val ui = link.host.value!!
        assertEquals(HostUi.Shown.NOBODY, ui.shown)
        assertNull("nobody is the host", ui.transportDevice)
        assertEquals(HostUi.Row(4, "Den", about = "Paused \u00b7 North Arcade \u2014 Fable", tappable = true), ui.playingOn)
        assertTrue(ui.thisPhone.tappable)
        link.choose(HostUi.HERE, ui.takeAim)
        runCurrent()
        assertEquals(Json.parseToJsonElement("""{"host_control":{"device":2,"action":"take_here"}}"""), events.last())
    }

    @Test
    fun settingsLineComesFromCoreEvenWithNoLine() = runTest {
        // X6 fault 6: linking switched off at the server, so no line ever opens; the status the
        // driver shows still reaches core, and Settings shows core's words.
        val inputs = mutableListOf<JsonObject>()
        val off = "Your Nexus server has device linking switched off. Each device plays by itself."
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                inputs += input
                buildJsonObject { put("snapshot", buildJsonObject {
                    put("host", buildJsonObject { put("settings", if (input["line_status"] == JsonPrimitive("unsupported")) off else "") })
                }) }
            },
            oneHost = true)
        link.open(1, {}, {})
        link.lineStatus("unsupported")
        runCurrent()
        assertEquals(JsonPrimitive("unsupported"), inputs.last()["line_status"])
        assertEquals(off, link.settingsLine.value)
        assertNull(link.host.value)
        link.lineStatus("ready")
        runCurrent()
        assertEquals("", link.settingsLine.value)
    }

    @Test
    fun aReplacementLostWithoutJudgementKeepsTheNoticeAndDoesNotExtendTheHold() = runTest {
        val replacement = """{"account_generation":1,"line_generation":3}"""
        val words = mutableListOf<String>()
        val inputs = mutableListOf<JsonElement?>()
        var dropTime: Long? = null
        val link = PhoneLink(backgroundScope, { true }, { words += it }, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                inputs += input["event"]
                val deadline = dropTime?.plus(10_000)
                val held = deadline != null && testScheduler.currentTime < deadline
                val shown = when {
                    held -> Json.parseToJsonElement("""{"held":{"device":2}}""")
                    deadline == null -> view.jsonObject.getValue("shown")
                    else -> JsonPrimitive("nobody")
                }
                buildJsonObject {
                    val press = (input["event"] as? JsonObject)?.get("host_control")
                    val result = if (held && press != null) buildJsonObject { put("app_transport", "held") } else null
                    put("effects", JsonArray(listOfNotNull(result)))
                    put("snapshot", buildJsonObject {
                        put("host", JsonObject(view.jsonObject + mapOf("shown" to shown, "dim" to JsonPrimitive(held))))
                    })
                    if (held && deadline != null) put("next_ms", deadline)
                }
            },
            oneHost = true)
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(HostUi.Shown.THERE, link.host.value?.shown)

        dropTime = testScheduler.currentTime
        link.transportLost(Json.parseToJsonElement(line).jsonObject)
        runCurrent()
        assertEquals(HostUi.Shown.HELD, link.host.value?.shown)
        advanceTimeBy(3_000)
        link.ingress(wire("""{"ready":{"line":$replacement,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(HostUi.Shown.HELD, link.host.value?.shown)
        link.transportLost(Json.parseToJsonElement(replacement).jsonObject)
        runCurrent()
        val beforePress = inputs.size
        assertTrue(link.control(JsonPrimitive("toggle"), paintedHost(link)))
        runCurrent()
        assertEquals(listOf("Waiting to reconnect to Den. Try again shortly."), words)
        assertEquals(beforePress + 1, inputs.size)

        advanceTimeBy(6_999)
        runCurrent()
        assertEquals(HostUi.Shown.HELD, link.host.value?.shown)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(HostUi.Shown.NOBODY, link.host.value?.shown)
    }

    @Test
    fun aSeekAfterTheHeldLineExpiresStaysOnTheLocalPlayer() = localSeekWithoutATurn("nobody", down = true)

    @Test
    fun aSeekOnAHealthyLineWithNobodyHostingStaysOnTheLocalPlayer() = localSeekWithoutATurn("nobody")

    @Test
    fun aSeekOnAHealthyLineWithThePhoneHostingStaysOnTheLocalPlayer() = localSeekWithoutATurn("here")

    private fun localSeekWithoutATurn(host: String, down: Boolean = false) = runTest {
        var verdict: JsonElement = if (down) view.jsonObject.getValue("shown") else JsonPrimitive(host)
        var turns = 0
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            oneHost = true, nativeTurn = { _, _ ->
                turns++
                buildJsonObject {
                    put("snapshot", buildJsonObject {
                        put("host", JsonObject(view.jsonObject + ("shown" to verdict)))
                    })
                }
            })
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        if (down) {
            link.transportLost(Json.parseToJsonElement(line).jsonObject)
            verdict = Json.parseToJsonElement("""{"held":{"device":2}}""")
            runCurrent()
            advanceTimeBy(10_000)
            verdict = JsonPrimitive(host)
            link.wake()
            runCurrent()
        }
        assertEquals(if (host == "here") HostUi.Shown.HERE else HostUi.Shown.NOBODY, link.host.value?.shown)
        val before = turns
        var position = 0
        if (!link.control(PhoneLink.press("seek", JsonPrimitive(45)),
                org.medianexus.music.playback.PlayerAim.Here(org.medianexus.music.playback.UpNext()))
        ) position = 45
        assertEquals("the local seek reaches the player at once", 45, position)
        runCurrent()
        assertEquals("no link turn was used for the seek", before, turns)
    }

    @Test
    fun aPressQueuedBeforeHeldGetsTheWordsFromItsOwnTurn() = transportAcrossAChange("loss")

    @Test
    fun aPressBeforeTheDeadlineWakeUsesTheCurrentClock() = transportAcrossAChange("deadline")

    @Test
    fun aSeekOnTheOldRailGetsTheWordsFromItsOwnTurn() =
        transportAcrossAChange("loss", PhoneLink.press("seek", JsonPrimitive(53)), captured = 4)

    private fun transportAcrossAChange(change: String, press: JsonElement = JsonPrimitive("toggle"),
        captured: Long? = null,
    ) = runTest {
        val words = mutableListOf<String>()
        val presses = mutableListOf<JsonObject>()
        var now = 0L
        var lost = false
        val link = PhoneLink(backgroundScope, { true }, { words += it }, { emptyMap() },
            clock = { now }, dispatcher = StandardTestDispatcher(testScheduler), oneHost = true,
            nativeTurn = { input, _ ->
                val held = lost && now < 10_000
                val press = (input["event"] as? JsonObject)?.get("host_control")
                if (press != null) presses += input
                val shown = if (held) Json.parseToJsonElement("""{"held":{"device":2}}""")
                    else if (lost) JsonPrimitive("nobody") else view.jsonObject.getValue("shown")
                buildJsonObject {
                    put("effects", JsonArray(if (press == null) emptyList() else listOf(
                        buildJsonObject { put("app_transport", if (held) "held" else "changed") },
                    )))
                    put("snapshot", buildJsonObject {
                        put("host", JsonObject(view.jsonObject + mapOf("shown" to shown, "dim" to JsonPrimitive(held), "held_until_ms" to JsonPrimitive(if (held) 10_000 else null))))
                    })
                    if (held) put("next_ms", 10_000)
                }
            })
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(HostUi.Shown.THERE, link.host.value?.shown)

        lost = true
        link.transportLost(Json.parseToJsonElement(line).jsonObject)
        if (change != "loss") {
            runCurrent()
            assertEquals(HostUi.Shown.HELD, link.host.value?.shown)
        }
        if (change == "deadline") now = 10_001

        assertTrue(link.control(press, paintedHost(link, captured)))
        assertTrue(words.isEmpty())
        runCurrent()
        assertEquals(1, presses.size)
        assertEquals(listOf(if (change == "loss") "Waiting to reconnect to Den. Try again shortly."
            else "Playback devices changed. Try again."), words)
    }

    private fun paintedHost(link: PhoneLink, view: Long? = null) =
        org.medianexus.music.playback.PlayerAim.Host(link.host.value?.transportDevice, view ?: link.host.value?.transportView)

    @Test
    fun aCarConnectionDoesNotReaimAControlPaintedForTheHeldHost() = runTest {
        val words = mutableListOf<String>()
        var lost = false
        var car: org.medianexus.music.playback.CarPresence.Seen? = null
        val link = PhoneLink(backgroundScope, { true }, { words += it }, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            oneHost = true, car = { car }, nativeTurn = { input, _ ->
                val shown = if (lost) Json.parseToJsonElement("""{"held":{"device":2}}""")
                    else view.jsonObject.getValue("shown")
                buildJsonObject {
                    val pressed = (input["event"] as? JsonObject)?.containsKey("host_control") == true
                    put("effects", if (pressed && car != null) Json.parseToJsonElement("""[{"app_transport":"changed"}]""")
                        else JsonArray(emptyList()))
                    put("snapshot", buildJsonObject {
                        put("host", JsonObject(view.jsonObject + mapOf("shown" to shown, "dim" to JsonPrimitive(lost))))
                    })
                }
            })
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        lost = true
        link.transportLost(Json.parseToJsonElement(line).jsonObject)
        runCurrent()
        assertEquals(HostUi.Shown.HELD, link.host.value?.shown)

        // The car connects before this still-dimmed screen gets its next view.
        val aim = paintedHost(link)
        car = org.medianexus.music.playback.CarPresence.Seen(true, testScheduler.currentTime, 1)
        assertTrue(link.control(JsonPrimitive("toggle"), aim))
        runCurrent()
        assertEquals(listOf("Playback devices changed. Try again."), words)
    }


    @Test
    fun withItsLineAwayThePhoneShowsTheHeldHostThenNobody() = runTest {
        // X6 fault 1, a tap while the line is away: core holds the last host for the server's
        // ten seconds and then shows nobody, so a Play pressed here then plays here. The view
        // goes on being published, and core's deadlines kept, while the line is away.
        var shown: JsonElement = Json.parseToJsonElement("""{"there":{"device":2,"car":false}}""")
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                buildJsonObject {
                    put("effects", JsonArray(emptyList()))
                    put("snapshot", buildJsonObject {
                        put("host", JsonObject(view.jsonObject + ("shown" to shown)))
                    })
                    put("next_ms", testScheduler.currentTime + 10_000)
                }
            },
            oneHost = true)
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(HostUi.Shown.THERE, link.host.value?.shown)

        shown = Json.parseToJsonElement("""{"held":{"device":2}}""")
        link.transportLost(Json.parseToJsonElement(line).jsonObject)
        runCurrent()
        assertEquals(HostUi.Shown.HELD, link.host.value?.shown)

        shown = JsonPrimitive("nobody")
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(HostUi.Shown.NOBODY, link.host.value?.shown)
    }

    @Test
    fun offlineLeavesThePhoneOnItsOwnAtOnceAndOffBringsFollowingBack() = runTest {
        // X6 fault 3: Offline switched on while following. Nothing is shown as the host and
        // every press is local at once; switched off, the line's view comes back.
        var offline = false
        val events = mutableListOf<JsonElement?>()
        val link = PhoneLink(backgroundScope, { !offline }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ -> events += input["event"]; out() },
            oneHost = true)
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(HostUi.Shown.THERE, link.host.value?.shown)
        assertTrue(link.state.value != null)

        offline = true
        link.wantedChanged()
        assertNull(link.host.value)
        assertNull(link.state.value)
        runCurrent()
        assertEquals(JsonPrimitive("leave"), events.last())
        assertNull(link.host.value)

        offline = false
        link.wantedChanged()
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(HostUi.Shown.THERE, link.host.value?.shown)
    }

    @Test
    fun theRostersNamesNameTheQuietRowsDeviceOnlyForItsOwnAccount() = runTest {
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ -> out() }, oneHost = true)
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[{"device":81,"place":"aa","name":"Study PC"}]}}}"""))
        link.ingress(wire("""{"places":{"line":$line,"places":[]}}"""))
        // Kept after the device leaves the roster, for this account.
        assertEquals("Study PC", HostNames.of("1", 81))
        assertEquals("Study PC", org.medianexus.music.sync.Elsewhere(
            org.medianexus.music.net.PlayQueue(changedBy = HostNames.of("1", 81).orEmpty()), "", "").by)
        // Signed out, then another account (another server's device 81 is another device).
        link.retireAccount()
        assertNull(HostNames.of("1", 81))
        val second = """{"account_generation":2,"line_generation":1}"""
        link.ingress(wire("""{"ready":{"line":$second,"ready":{"places":[{"device":82,"place":"bb","name":"Hall PC"}]}}}"""))
        assertNull(HostNames.of("2", 81))
        assertEquals("Hall PC", HostNames.of("2", 82))
        link.retireAccount()
    }

    @Test
    fun aTurnInFlightAcrossSignOutDoesNotBringTheOldHostViewBack() = runTest {
        lateinit var link: PhoneLink
        var signedOut = false
        link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                // Sign-out lands while the bridge is working on this turn.
                if (!signedOut) { signedOut = true; link.retireAccount() }
                out()
            },
            oneHost = true)
        link.open(1, {}, {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertTrue(signedOut)
        assertNull(link.host.value)
    }

    @Test
    fun theSwitchOffShowsNothingAndSendsNothingNew() = runTest {
        val events = mutableListOf<JsonElement?>()
        val reports = mutableListOf<JsonObject>()
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                events += input["event"]
                out()
            })
        link.open(1, {}, {}, report = { reports += it })
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertNull(link.host.value)
        var started = 0
        link.startHere = { started++ }
        link.choose(5, null)
        link.takeOffer("01".repeat(16))
        link.clearTrouble()
        runCurrent()
        assertEquals(0, started)
        assertEquals(listOf<JsonElement?>(JsonPrimitive("ingress")), events)
        assertTrue(reports.isEmpty())
        // Steer mode learns no names for the quiet row.
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[{"device":91,"place":"bb","name":"Den"}]}}}"""))
        assertNull(HostNames.of("1", 91))
    }

    @Test
    fun eachTurnHandsCoreTheCarRawAndAChangeTakesATurnAtOnce() = runTest {
        val cars = mutableListOf<JsonElement?>()
        var seen = org.medianexus.music.playback.CarPresence.Seen(false, 0, 0)
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                cars += input["car"]
                out()
            },
            oneHost = true, car = { seen })
        link.open(1, {}, {}, report = {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        assertEquals(Json.parseToJsonElement("""{"connected":false,"at_ms":0,"changes":0}"""), cars.last())
        seen = org.medianexus.music.playback.CarPresence.Seen(true, 1_234, 1)
        val turns = cars.size
        link.carChanged()
        runCurrent()
        assertEquals(turns + 1, cars.size)
        assertEquals(Json.parseToJsonElement("""{"connected":true,"at_ms":1234,"changes":1}"""), cars.last())
    }

    /** JAM-P2, in both of linking's modes: joining and leaving each take a turn at once, and only
     *  a turn taken in a Jam says so. */
    @Test
    fun eachTurnSaysWhetherThisPersonIsInAJamAndAChangeTakesATurnAtOnce() {
        for (oneHost in listOf(true, false)) runTest {
            val said = mutableListOf<JsonElement?>()
            var inJam = false
            val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
                clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
                nativeTurn = { input, _ ->
                    said += input["in_jam"]
                    out()
                },
                oneHost = oneHost, inJam = { inJam })
            link.jamChanged()
            runCurrent()
            assertEquals("nothing to tell", 0, said.size)
            link.open(1, {}, {}, report = {})
            link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
            runCurrent()
            assertEquals(listOf<JsonElement?>(null), said)
            inJam = true
            link.jamChanged()
            runCurrent()
            assertEquals(listOf<JsonElement?>(null, JsonPrimitive(true)), said)
            inJam = false
            link.jamChanged()
            runCurrent()
            assertEquals(listOf<JsonElement?>(null, JsonPrimitive(true), null), said)
        }
    }

    @Test
    fun withTheSwitchOffTheCarIsNeitherHandedOverNorWakesATurn() = runTest {
        val cars = mutableListOf<JsonElement?>()
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { input, _ ->
                cars += input["car"]
                out()
            },
            car = { org.medianexus.music.playback.CarPresence.Seen(true, 1, 1) })
        link.open(1, {}, {}, report = {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[]}}}"""))
        runCurrent()
        link.carChanged()
        runCurrent()
        assertEquals(listOf<JsonElement?>(null), cars)
    }

    @Test
    fun inTheCarThePhoneFollowsNobodyFromTheMomentItIsKnownBeforeCoresTurn() = runTest {
        var seen = org.medianexus.music.playback.CarPresence.Seen(false, 0, 0)
        val place = """{"place":"0101","device":2}"""
        val link = PhoneLink(backgroundScope, { true }, {}, { emptyMap() },
            clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
            nativeTurn = { _, _ ->
                // Following Den: the app's starts and transport go to it.
                Json.parseToJsonElement("""{"effects":[],"snapshot":{
                    "routing":{"steering":true,"displayed_playing":true},"route_handle":3,"route_target":4,
                    "route_actions":[[1,1,1,1,1,2,2,1,1,1,1,1,1,1,1]],"stale_route_actions":[[4,4,4,4,4,0,0,4,4,4,4,4,4,4,4]],
                    "controls_remote":true,"selected":{"line":$line,"place":"0101","device":2},"selected_row":4}}""") as JsonObject
            },
            oneHost = true, car = { seen })
        link.open(1, {}, {}, report = {})
        link.ingress(wire("""{"ready":{"line":$line,"ready":{"places":[$place]}}}"""))
        runCurrent()
        assertEquals(4L, link.target())
        assertEquals(4L, link.startTarget())
        assertFalse(link.inCar)
        // The car is known: no turn has run yet, and the phone already follows nobody.
        seen = org.medianexus.music.playback.CarPresence.Seen(true, 10, 1)
        assertTrue(link.inCar)
        assertNull(link.target())
        assertNull(link.startTarget())
    }

    private fun wire(effect: String) = Json.decodeFromString(
        JsonObject.serializer(), """{"line":{"effects":[$effect]},"link_ready":true}""",
    )
}
