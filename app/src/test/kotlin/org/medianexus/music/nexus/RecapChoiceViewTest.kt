package org.medianexus.music.nexus

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A2: core's `recap_choice`, read from the bridge as the A2-CORE report gives it. */
class RecapChoiceViewTest {
    private val scope = FakeRecapBridge.SCOPE

    @Test
    fun everyStateIsReadAsCoreGivesIt() {
        val states = listOf(
            FakeRecapBridge.State(scope, null),
            FakeRecapBridge.State(scope, null, unknownLine = "Offline mode is on. Turn it off to change this."),
            FakeRecapBridge.State(scope, "not_told"),
            FakeRecapBridge.State(scope, "not_told", putOff = true),
            FakeRecapBridge.State(scope, "not_told", working = true),
            FakeRecapBridge.State(scope, "not_told", notSaved = true),
            FakeRecapBridge.State(scope, "on"),
            FakeRecapBridge.State(scope, "on", inComparisons = false),
            FakeRecapBridge.State(scope, "accepted"),
            FakeRecapBridge.State(scope, "off"),
            FakeRecapBridge.State(scope, "off", notSaved = true, notSavedLine = FakeRecapBridge.OFFLINE),
            FakeRecapBridge.State(scope, "off", working = true),
        )
        for (state in states) assertEquals(state.toString(), state.view(), RecapChoiceView.read(state.json()))
    }

    /** Core's view has no `form` (gone after R-A2C) and the phone needs none. */
    @Test
    fun theViewCarriesNoForm() {
        val json = FakeRecapBridge.State(scope, "on").json()
        assertNull(json["form"])
        assertEquals(FakeRecapBridge.State(scope, "on").view(), RecapChoiceView.read(json))
    }

    @Test
    fun aViewWithoutItsAccountOrWordsIsNotTaken() {
        val json = FakeRecapBridge.State(scope, "on").json()
        assertNull("no account", RecapChoiceView.read(JsonObject(json - "account")))
        assertNull("no words", RecapChoiceView.read(JsonObject(json - "words")))
        val words = json["words"]!!.jsonObject
        assertNull("a word missing", RecapChoiceView.read(JsonObject(json + ("words" to JsonObject(words - "saving")))))
    }

    /** The bridge's answer carries `recap_choice` beside `recap_status`; the phone hands both on,
     *  after the turn's own effects, and a null when core gives none (a server without choices). */
    @Test
    fun theTurnHandsOnTheChoiceBesideTheStatus() {
        val choice = FakeRecapBridge.State(scope, "not_told").json()
        val out = buildJsonObject {
            put("recap_status", buildJsonObject { put("confirmed", false) })
            put("recap_choice", choice)
        }
        val effects = withRecapEffects(emptyList(), out)
        assertEquals(listOf("recap_status", "recap_choice"), effects.map { it.keys.single() })
        assertEquals(choice, effects.last()["recap_choice"])
        val none = withRecapEffects(emptyList(), buildJsonObject { put("recap_status", JsonNull) })
        assertEquals(JsonNull, none.single { "recap_choice" in it }["recap_choice"])
    }
}
