package org.medianexus.music.nexus

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.playback.LinkSide
import org.medianexus.music.playback.Queue
import org.medianexus.music.playback.QueuePlayer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class FollowingLifecycleTest {
    @Test fun followingKeepsTheCurrentSongAfterAQuickStop() =
        resumes(oneHost = true, stoppedForMs = 5_000, songChanges = false)

    @Test fun followingShowsTheLatestSongAfterALongStop() =
        resumes(oneHost = true, stoppedForMs = 70_000, songChanges = true)

    @Test fun steeringKeepsTheCurrentSongAfterAQuickStop() =
        resumes(oneHost = false, stoppedForMs = 5_000, songChanges = false)

    @Test fun steeringShowsTheLatestSongAfterALongStop() =
        resumes(oneHost = false, stoppedForMs = 70_000, songChanges = true)

    @Test fun aCommandOnTheOldFollowingPortCannotReachTheReplacement() = oldPortRefuses(oneHost = true)

    @Test fun aCommandOnTheOldSteeringPortCannotReachTheReplacement() = oldPortRefuses(oneHost = false)

    private fun oldPortRefuses(oneHost: Boolean) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val first = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        val replacement = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            var appliedByFirst = 0
            var appliedByReplacement = 0
            val firstSide = side(first, oneHost) { appliedByFirst++ }
            val nextSide = side(replacement, oneHost) { appliedByReplacement++ }
            firstSide.publishSteered()
            nextSide.publishSteered()
            var applyCaptured: (() -> JsonElement)? = null
            val link = PhoneLink(
                backgroundScope, { true }, {}, { emptyMap() },
                clock = { testScheduler.currentTime }, dispatcher = StandardTestDispatcher(testScheduler),
                oneHost = oneHost,
                nativeTurn = { input, port ->
                    input.getValue("player").jsonObject["revision"]?.let { revision ->
                        val request = """{"command":{"do":"shuffle","with":{"on":true}},
                            "ready":null,"who":"here","revision":$revision,"claim":false}""".encodeToByteArray()
                        val apply = port.javaClass.getMethod("applyLinkCommand", ByteArray::class.java)
                        applyCaptured = {
                            val answer = apply.invoke(port, request) as ByteArray
                            json(answer.decodeToString()).getValue("changed")
                        }
                    }
                    bridgeView("Den's song", oneHost)
                },
            )
            link.open(1, {}, {})
            link.ingress(ready())
            link.attach(firstSide)
            runCurrent()
            val oldCommand = checkNotNull(applyCaptured)

            link.detach(firstSide)
            link.attach(nextSide)
            runCurrent()
            assertEquals(JsonPrimitive(LinkSide.REFUSED), oldCommand())
            assertEquals(0, appliedByFirst)
            assertEquals(0, appliedByReplacement)
            assertEquals(JsonPrimitive(LinkSide.CHANGED), checkNotNull(applyCaptured)())
            assertEquals(1, appliedByReplacement)
        } finally {
            replacement.release()
            first.release()
            Dispatchers.resetMain()
        }
    }

    private fun resumes(oneHost: Boolean, stoppedForMs: Long, songChanges: Boolean) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val first = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        val replacement = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            val startedSide = side(first, oneHost)
            val restartedSide = side(replacement, oneHost)
            val events = mutableListOf<JsonElement?>()
            var selected = true
            var title = "First song"
            val link = PhoneLink(
                backgroundScope, { true }, {}, { emptyMap() },
                clock = { testScheduler.currentTime }, dispatcher = dispatcher, oneHost = oneHost,
                nativeTurn = { input, _ ->
                    val event = input["event"]
                    events += event
                    // A leave clears an explicit steer selection. In one-host the judge's
                    // current host remains the same, even if the follower says leave.
                    if (!oneHost && event == JsonPrimitive("leave")) selected = false
                    bridgeView(title.takeIf { selected }, oneHost)
                },
            )
            link.open(1, {}, {})
            link.ingress(ready())
            link.attach(startedSide)

            val screen = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry.createUnsafe(this)
            }
            val painted = mutableListOf<String?>()
            backgroundScope.launch {
                screen.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    link.state.collect { painted += it?.remote?.song?.title }
                }
            }
            screen.lifecycle.currentState = Lifecycle.State.STARTED
            runCurrent()
            assertEquals("First song", painted.last())

            screen.lifecycle.currentState = Lifecycle.State.CREATED
            runCurrent()
            val paintsBeforeStop = painted.toList()
            // The bound playback service goes away and later supplies a new player port.
            // The account link stays open and its worker can still consume a newer Full.
            link.detach(startedSide)
            runCurrent()
            advanceTimeBy(stoppedForMs)
            if (songChanges) {
                title = "Next song"
                link.wake()
                runCurrent()
            }
            assertEquals(paintsBeforeStop, painted)
            link.attach(restartedSide)
            screen.lifecycle.currentState = Lifecycle.State.STARTED
            runCurrent()
            assertEquals(title, painted.last())
            assertFalse(events.contains(JsonPrimitive("leave")))
            screen.lifecycle.currentState = Lifecycle.State.DESTROYED
        } finally {
            replacement.release()
            first.release()
            Dispatchers.resetMain()
        }
    }

    private fun side(exo: ExoPlayer, oneHost: Boolean, applying: () -> Unit = {}): LinkSide {
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {})
        return LinkSide(
            player, exo, revision = { 0 }, ready = { true }, canStart = { true },
            canSetVolume = { false }, volume = { 1.0 }, setVolume = { false }, changed = {},
            markQueue = { _, _ -> null }, acceptedMark = {}, choice = { _, run -> applying(); run() },
            oneHost = oneHost,
        )
    }

    private fun ready() = json(
        """{"line":{"effects":[{"ready":{"line":{"account_generation":1,"line_generation":2},"ready":{"places":[]}}}]},"link_ready":true}""",
    )

    private fun bridgeView(title: String?, oneHost: Boolean): JsonObject {
        if (title == null) return json("""{"effects":[],"snapshot":{}}""")
        val host = if (oneHost) """"host":{"judging":"yes","shown":{"there":{"device":2,"car":false}},"host_name":"Den"},""" else ""
        return json(
            """{"effects":[],"snapshot":{$host"steering":"Den","routing":{"steering":true},"route_handle":3,
            "route_actions":[],"controls_remote":true,"remote":{"handle":4,"view":{"against":{"queue_number":1},
            "player":{"playing":true,"full":{"now":{"id":"song","title":"$title"}}}}}}}""",
        )
    }

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
}
