package org.medianexus.music.ui.player

import android.app.Application
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.graph
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.playback.PlayingFrom
import org.medianexus.music.ui.shell.Navigator
import org.medianexus.music.ui.shell.Ui
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * P64 read round, ruling 4: a collection page whose list is the host's list shows the host's
 * shuffle as it is, and every press from it ends in exactly one outcome the person can see. A
 * Shuffle tap that has lapsed (the host moved to another list while it waited) settles once, as
 * the button does for a list not playing, and never touches the other list. A lapsed press's
 * page action never takes the place of a later press.
 *
 * The page's own handler ([Ui.toggleListShuffle]) and the player's are used as the page calls
 * them; the bridge's answer for the lapsed aim (`list_lapsed`) is core's, as its native test
 * shows, given here by a stand-in turn.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PageListControlsTest {
    private val north = "album:al-north"
    private val south = "album:al-south"

    private fun snapshot(shuffle: Boolean) = PhoneLink.Snapshot(Json.parseToJsonElement("""{
        "remote": {"handle": 11, "position_ms": 1000, "view": {"against": {"queue_number": 9, "at": {"generation": 1, "minute": 1}},
            "pending": false, "stale": false, "player": {"playing": true, "full": {"shuffle": $shuffle,
            "now": {"id": "song-184", "title": "North Arcade", "artist": "Fable", "duration": 200}}}}},
        "remote_facts": {"song": "song-184", "list": "$north", "words": "", "play_wanted": true},
        "controls_remote": true, "steering": "Den"
    }""").jsonObject)

    @Test
    fun theHostsListPageShowsTheHostsShuffleAsItIs() {
        val aim = PlayerAim.Steered(1, 11)
        for (shuffle in listOf(true, false)) {
            val playback = remoteListPlayback(aim, snapshot(shuffle))
            assertTrue(playback.from.isList(north))
            assertEquals("the host's shuffle", shuffle, playback.shuffle)
            assertEquals(north, (playback.aim as PlayerAim.Steered).list)
        }
    }

    private class Turns {
        val events = java.util.concurrent.LinkedBlockingQueue<JsonObject>()
        @Volatile var hold: CountDownLatch? = null
        val reply: (JsonObject, Any) -> JsonObject = { input, _ ->
            val event = input["event"] as? JsonObject
            if (event != null && ("steer_control" in event || "host_control" in event)) {
                events.add(event)
                hold?.await(5, TimeUnit.SECONDS)
                buildJsonObject {
                    put("effects", JsonArray(listOf(buildJsonObject { put("app_transport", "list_lapsed") })))
                }
            } else JsonObject(emptyMap())
        }
    }

    private fun opened(turns: Turns, scope: CoroutineScope): PhoneLink {
        val link = PhoneLink(scope, { true }, {}, { emptyMap() }, nativeTurn = turns.reply)
        link.open(1, {}, {})
        val line = """{"account_generation":1,"line_generation":2}"""
        link.ingress(Json.parseToJsonElement(
            """{"line":{"effects":[{"ready":{"line":$line,"ready":{"places":[{"device":8,"place":"den"}]}}}]},"link_ready":true,"link_pause_reader":false}""",
        ).jsonObject)
        return link
    }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!check()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() > end) throw AssertionError(what)
            Thread.sleep(10)
        }
    }

    @Test
    @Config(application = App::class)
    fun aLapsedShuffleTapSettlesOnceWithTheListsOwnOptionAndTouchesNoOtherList() {
        val app = RuntimeEnvironment.getApplication()
        val ui = Ui(app.graph, Navigator.fresh())
        val turns = Turns()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            ui.player.phoneLink = opened(turns, scope)
            val before = app.graph.settings.state.value.lists
            assertNull(before[north]?.shuffle?.takeIf { it })
            // The page painted North as the host's list, shuffled; the tap waits while the host
            // moves to South, and the bridge finds the aim lapsed.
            val playback = ListPlayback(PlayerAim.Steered(1, 11, north), PlayingFrom(source = north, songId = "song-184"), shuffle = true)
            ui.toggleListShuffle(north, playback, shown = true)
            val sent = checkNotNull(turns.events.poll(5, TimeUnit.SECONDS)).getValue("steer_control").jsonObject
            assertEquals(JsonPrimitive(north), sent["list"])
            assertEquals(JsonPrimitive("shuffle"), sent.getValue("action").jsonObject["transport"])
            until("the lapsed tap settled") { app.graph.settings.state.value.lists[north]?.shuffle == true }
            // Once: North's own option turned on (it was off), South untouched, nothing else sent.
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(turns.events.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(true, app.graph.settings.state.value.lists[north]?.shuffle)
            assertEquals(before[south], app.graph.settings.state.value.lists[south])
        } finally {
            ui.player.phoneLink = null
            scope.cancel()
        }
    }

    @Test
    fun aLapsedPagePressNeverTakesThePlaceOfALaterPress() {
        val turns = Turns()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val link = opened(turns, scope)
            var instead = 0
            turns.hold = CountDownLatch(1)
            link.control(JsonPrimitive("shuffle"), PlayerAim.Steered(1, 11, north)) { instead++ }
            checkNotNull(turns.events.poll(5, TimeUnit.SECONDS))
            // A later press is made while the first is still being taken.
            link.control(buildJsonObject { put("play", false) }, PlayerAim.Steered(1, 11))
            turns.hold?.countDown()
            checkNotNull(turns.events.poll(5, TimeUnit.SECONDS))
            repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
            assertEquals("the lapsed press's page action ran over a later press", 0, instead)
            // The control: with no later press, the lapsed press's page action runs, once.
            turns.hold = null
            link.control(JsonPrimitive("shuffle"), PlayerAim.Steered(1, 11, north)) { instead++ }
            checkNotNull(turns.events.poll(5, TimeUnit.SECONDS))
            until("the lapsed press's page action") { instead == 1 }
            repeat(10) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
            assertEquals(1, instead)
            assertFalse(turns.events.isNotEmpty())
        } finally {
            scope.cancel()
        }
    }
}
