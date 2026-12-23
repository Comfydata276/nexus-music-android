package org.medianexus.music.playback

import android.app.Application
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.ui.link.HostUi
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P64 second closing round, rule D: every choice the person makes about where sound should be
 * advances one order ([Choices.chooseWhere], and [Choices.take], which advances it too), and a
 * lapsed press's page action runs only if nothing has advanced it since its own press.
 *
 * The choice sites, as the report lists them, reach the order in one of three ways: a start
 * through the player connection or the player (each takes a place with [Choices.take]); a press
 * or choice handed to the link (each of the link's entries below advances the order itself); and
 * the two the app makes outside both (sign-out in `Graph.signOutPressed`, and the swipe-away in
 * `PlaybackService.onTaskRemoved`, which takes a place).
 *
 * **The source half** pins the link's side: every entry of `PhoneLink` is classified here, so a
 * new one fails until someone says whether it is such a choice, and every entry that is one is
 * held to advancing the order. The link's let-go without a choice (`detachLocal()`) may be
 * called from outside the link only where a choice has just been taken, and Connect's Stop
 * steering goes through [PhoneLink.stopSteering]. **The behaviour half** makes each entry and
 * checks the order moved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WhereSoundChoicesTest {
    private val main = File("src/main/kotlin/org/medianexus/music")
    private val phoneLink = File(main, "nexus/PhoneLink.kt").readText()

    /** The link's entries that are a choice about where sound should be: each advances the
     *  order in its own body (directly, or through `aimedTurn`, which every aimed press uses). */
    private val choices = setOf(
        "control", "queueSongs", "checkQueueLookup", // aimed controls (screenPress / aimedTurn)
        "playHere", // Connect's "Play here" (steer mode)
        "choose", // one-host: a device chosen in Devices, or this phone ("take here")
        "takeOffer", // one-host: "Play on this phone"
        "post", // Connect's row chosen and a row's Pause (either mode)
        "stopSteering", // Connect's Stop steering
        "wantedChanged", // Offline switched on, this phone's "Link my devices" off
    )

    /** Entries reached only after a choice has taken its place elsewhere, and the place. */
    private val afterATake = mapOf(
        "continueFrom" to "NexusQueue.continueHere takes a place first (\"Continue here\", \"Play here\" rows)",
        "detachLocal" to "the player's take-over after a start, and the callers pinned below",
        "startTarget" to "asked while a start that has taken its place is routed",
    )

    /** Entries that are not a choice about where sound should be. */
    private val notChoices = setOf(
        "attach", "detach", "open", "retireAccount", "accountIs", "shut", "reducing", "reduced",
        "playerCommandFence", "transportLost", "whenReaderHasRoom", "ingress", "wake", "lineStatus",
        "frontChanged", "carChanged", "displayedMuted", "displayedVolume", "hardwareVolume",
        "queueViewChanged", "target", "clearTrouble", "anotherPlayerForScreen", "appTransportChanged",
        "likeSettled", "playlistSettled",
        "jamChanged", // the news that a Jam was joined or left; joining takes its place in `PlayerConnection.pauseOwn`
    )

    /** `PhoneLink`'s own entries (members at the class's indent that are not private). */
    private fun entries(): Set<String> =
        Regex("""(?m)^    (?:internal |override |public )?(?:suspend )?fun (\w+)""").findAll(phoneLink)
            .map { it.groupValues[1] }.toSet()

    /** The text of the class member `fun name` (to its next member). */
    private fun body(name: String, text: String = phoneLink): String {
        val start = Regex("""(?m)^    (?:internal |override |private |public )?(?:suspend )?fun $name\b""").find(text)
            ?: throw AssertionError("no fun $name")
        val rest = text.substring(start.range.last)
        val end = Regex("""(?m)^    (?:/\*\*|@|(?:internal |override |private |public )?(?:suspend )?fun |(?:private )?val |(?:private )?var |\}$)""")
            .find(rest)?.range?.first ?: rest.length
        return rest.substring(0, end)
    }

    @Test
    fun everyLinkEntryIsClassifiedAndEveryChoiceAdvancesTheOrder() {
        val unclassified = entries() - choices - afterATake.keys - notChoices
        assertTrue(
            "new PhoneLink entries: say whether each is a choice about where sound should be " +
                "(rule D), and if so make it advance Choices.chooseWhere: $unclassified",
            unclassified.isEmpty(),
        )
        assertEquals("a classified entry no longer exists", emptySet<String>(), (choices + afterATake.keys + notChoices) - entries())
        val advances = Regex("""chooseWhere\(\)|\baimedTurn\b|\bscreenPress\(""")
        for (name in choices) {
            assertTrue("PhoneLink.$name is a choice about where sound should be but does not advance the order", advances.containsMatchIn(body(name)))
        }
        // `aimedTurn` advances it, and a lapsed press's page action asks it.
        val aimed = body("aimedTurn")
        assertTrue(aimed.contains("chooseWhere()") && aimed.contains("whereStands("))
        assertTrue("screenPress goes through aimedTurn", body("screenPress").contains("aimedTurn("))
        // `post` advances it for a row chosen and a row's Pause.
        val post = body("post")
        assertTrue(post.contains("\"choose\"") && post.contains("\"pause_row\"") && post.contains("chooseWhere()"))
        // `choose` posts "choose" (one-host Devices row) or goes through aimedTurn ("take here").
        assertTrue(body("choose").contains("aimedTurn(") && body("choose").contains("post(effect(\"choose\")"))
    }

    @Test
    fun theLinksLetGoIsCalledFromOutsideOnlyWhereAChoiceHasJustBeenTaken() {
        val outside = main.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "PhoneLink.kt" }
        val found = mutableListOf<String>()
        for (file in outside) {
            val text = file.readText()
            if (Regex("""::detachLocal\b""").containsMatchIn(text)) found += "${file.name}: ::detachLocal"
            for (call in Regex("""\.detachLocal\(\)""").findAll(text)) {
                // Allowed only in a function that has taken a place in the order just before.
                val before = text.substring(maxOf(0, call.range.first - 400), call.range.first)
                if (!before.contains("Choices.take()") && !before.contains("chooseWhere()")) found += "${file.name}: detachLocal()"
            }
            // Every link effect posted from outside is a choice the link's post advances, or
            // a start that has taken its place (PlayerConnection's "play").
            for (posted in Regex("""\.post\(PhoneLink\.effect\("(\w+)"\)""").findAll(text)) {
                val name = posted.groupValues[1]
                if (name !in setOf("choose", "pause_row", "play")) found += "${file.name}: post(\"$name\")"
            }
        }
        assertEquals("a choice site lets go of the steered player without advancing the order", emptyList<String>(), found)
        val connect = File(main, "ui/link/Connect.kt").readText()
        assertTrue("Stop steering goes through stopSteering", connect.contains("link_stop_steering), onClick = link::stopSteering)"))
        val graph = File(main, "Graph.kt").readText()
        assertTrue("signing out advances the order", body("signOutPressed", graph).contains("Choices.chooseWhere()"))
        val service = File(main, "playback/PlaybackService.kt").readText()
        assertTrue("the swipe-away takes a place", body("onTaskRemoved", service).contains("Choices.take()"))
    }

    @Test
    fun eachChoiceAdvancesTheOrder() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var wanted = true
        val idle: (JsonObject, Any) -> JsonObject = { _, _ -> JsonObject(emptyMap()) }
        try {
            val steer = PhoneLink(scope, { wanted }, {}, { emptyMap() }, nativeTurn = idle)
            val host = PhoneLink(scope, { wanted }, {}, { emptyMap() }, nativeTurn = idle, oneHost = true)
            val made = linkedMapOf<String, () -> Unit>(
                "a song or list started (take)" to { Choices.take() },
                "a row chosen" to { steer.post(PhoneLink.effect("choose") { put("row", 1) }) },
                "a row's Pause" to { steer.post(PhoneLink.effect("pause_row") { put("row", 1) }) },
                "Stop steering" to { steer.stopSteering() },
                "Play here" to { steer.playHere(null) },
                "an aimed control" to { steer.control(JsonPrimitive("next"), PlayerAim.Steered(1, 11)) },
                "songs queued on the other device" to { steer.queueSongs(listOf(Song(id = "s")), true, PlayerAim.Steered(1, 11)) },
                "a queue lookup on the host" to { host.checkQueueLookup(PlayerAim.Host(JsonPrimitive(8), null)) {} },
                "a device chosen (one-host)" to { host.choose(5, JsonPrimitive(8)) },
                "this phone chosen (one-host)" to { host.choose(HostUi.HERE, JsonPrimitive(8)) },
                "Play on this phone" to { host.takeOffer("p") },
                "Offline switched on" to { wanted = false; steer.wantedChanged() },
            )
            for ((what, choice) in made) {
                val before = Choices.latestWhere
                choice()
                assertTrue("$what advances the order of choices about where sound should be", Choices.latestWhere > before)
                wanted = true
            }
            // A press for this phone's own player goes to the player, which takes the place.
            val before = Choices.latestWhere
            steer.control(JsonPrimitive("next"), PlayerAim.Here(UpNext()))
            assertEquals(before, Choices.latestWhere)
        } finally {
            scope.cancel()
        }
    }
}
