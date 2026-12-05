package org.medianexus.music.nexus

import android.app.Application
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.playback.LinkSide
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.playback.Queue
import org.medianexus.music.playback.QueuePlayer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * P64 closing round, P68 across a press: a waiting press is held while the playback service
 * goes (the turns hand the bridge no player), its answer arrives meanwhile, and a new service
 * attaches. The press goes to the bridge once and is never replayed; the resumed surface paints
 * the bridge's latest snapshot, its summary and its sound words, not the waiting look or the
 * words from before the press. (The native test `a_waiting_press_is_settled_across_the_service_
 * going_and_coming_back` holds the same press in the real bridge.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class FollowingAcrossAPressTest {
    @Test fun aFollowedHostsPressIsSettledAcrossTheServiceGoingAndComingBack() = across(oneHost = true)

    @Test fun aSteeredPressIsSettledAcrossTheServiceGoingAndComingBack() = across(oneHost = false)

    private enum class Stage { BEFORE, WAITING, ANSWERED }

    private fun across(oneHost: Boolean) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val first = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        val replacement = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            var stage = Stage.BEFORE
            val presses = mutableListOf<JsonObject>()
            val playersWhileWaiting = mutableListOf<JsonObject>()
            val link = PhoneLink(
                backgroundScope, { true }, {}, { emptyMap() },
                clock = { testScheduler.currentTime }, dispatcher = dispatcher, oneHost = oneHost,
                nativeTurn = { input, _ ->
                    val event = input["event"] as? JsonObject
                    if (event != null && ("host_control" in event || "steer_control" in event)) {
                        presses += event
                        stage = Stage.WAITING
                    } else if (stage == Stage.WAITING) {
                        (input["player"] as? JsonObject)?.let(playersWhileWaiting::add)
                    }
                    bridge(stage, oneHost)
                },
            )
            link.open(1, {}, {})
            link.ingress(json("""{"line":{"effects":[{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}]},"link_ready":true}"""))
            val firstSide = side(first, oneHost)
            link.attach(firstSide)
            val painted = mutableListOf<PhoneLink.Snapshot?>()
            backgroundScope.launch { link.state.collect { painted += it } }
            runCurrent()
            assertEquals("Buffering…", painted.last()?.remoteWords)

            val aim = if (oneHost) PlayerAim.Host(JsonPrimitive(2), 4) else PlayerAim.Steered(3, 4)
            link.control(PhoneLink.press("play", JsonPrimitive(false)), aim)
            runCurrent()
            assertEquals(1, presses.size)
            assertEquals("the press's projection", false, painted.last()?.remote?.playing)
            assertEquals(null, painted.last()?.remoteWords)

            // The service goes; the answer arrives while it is gone.
            link.detach(firstSide)
            runCurrent()
            stage = Stage.ANSWERED
            link.wake()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue("a turn ran while the service was gone", playersWhileWaiting.isNotEmpty())
            assertTrue("no player is handed over while it is gone", playersWhileWaiting.last().isEmpty())

            // A new service attaches: the surface resumes on the bridge's latest snapshot.
            link.attach(side(replacement, oneHost))
            runCurrent()
            val resumed = checkNotNull(painted.last())
            assertEquals("Harbour Road", resumed.previewSong?.title)
            assertEquals("Starting…", resumed.remoteWords)
            assertFalse(resumed.previewPlaying)
            assertEquals("the press was replayed", 1, presses.size)
        } finally {
            replacement.release()
            first.release()
            Dispatchers.resetMain()
        }
    }

    private fun side(exo: ExoPlayer, oneHost: Boolean): LinkSide {
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {})
        return LinkSide(
            player, exo, revision = { 0 }, ready = { true }, canStart = { true },
            canSetVolume = { false }, volume = { 1.0 }, setVolume = { false }, changed = {},
            markQueue = { _, _ -> null }, acceptedMark = {}, choice = { _, run -> run() },
            oneHost = oneHost,
        )
    }

    /** The bridge's snapshot at each stage: Den buffering on A; a Pause waiting (its projection,
     *  the old words withheld); answered, with Den's next song B painted from core's summary. */
    private fun bridge(stage: Stage, oneHost: Boolean): JsonObject {
        val host = if (oneHost) """"host":{"judging":"yes","shown":{"there":{"device":2,"car":false}},"host_name":"Den"},""" else ""
        val pending = stage == Stage.WAITING
        val playing = stage == Stage.BEFORE
        val facts = when (stage) {
            Stage.BEFORE -> """"remote_facts":{"song":"song-184","words":"Buffering…","play_wanted":true},"""
            Stage.WAITING -> """"remote_facts":{"song":"song-184","words":""},"""
            Stage.ANSWERED -> """"remote_facts":{"song":"song-201","words":"Starting…","play_wanted":false},
                "remote_preview":{"title":"Harbour Road","artist":"Fable"},"remote_summary":{"handle":5,"playing":false},"""
        }
        return json(
            """{"effects":[],"snapshot":{$host$facts"steering":"Den","routing":{"steering":true},"route_handle":3,
            "route_actions":[],"controls_remote":true,"remote":{"handle":4,"view":{"against":{"queue_number":9},
            "pending":$pending,"player":{"playing":$playing,"full":{"now":{"id":"song-184","title":"North Arcade"}}}}}}}""",
        )
    }

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
}
