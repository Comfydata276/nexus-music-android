package org.medianexus.music.playback

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.FakeRenderer
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.BackendStandIn
import org.medianexus.music.nexus.LiveDriverTest
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SteeredReplyTest {
    @Test
    fun theStartGateRequiresNoCallAndAnEligiblePlaceToStart() {
        for (bits in 0 until 16) {
            val call = bits and 1 != 0
            assertEquals(!call && bits > 1, canStartLinkedPlayback(
                inCall = call, visible = bits and 2 != 0,
                foregroundPlayback = bits and 4 != 0, heldPeerPause = bits and 8 != 0,
            ))
        }
    }

    @Test
    fun aLockedPauseWritesItsReplyDuringThePlayerApply() = aLockedPause(serviceForeground = false)

    @Test
    fun aPeerPauseWithAForegroundServiceLetsThatLinePlayAfterTenSeconds() = aLockedPause(serviceForeground = true)

    @Test
    fun aOneHostPeerPauseCanResumeThePhoneWhileTheServiceIsStillForeground() {
        aLockedPause(serviceForeground = true, oneHost = true)
    }

    @Test
    fun anAppliedPeerPauseCanArmTheHostAfterItsSocketCloses() {
        aLockedPause(serviceForeground = true, oneHost = true, loseLine = true)
    }

    private fun aLockedPause(serviceForeground: Boolean, oneHost: Boolean = false, loseLine: Boolean = false) {
        BackendStandIn.trust()
        val backend = BackendStandIn(BackendStandIn.Broken.ABSENT)
        backend.start()
        val exo = madeUpClockPlayer(
            RuntimeEnvironment.getApplication(), FakeMediaSourceFactory(), FakeRenderer(C.TRACK_TYPE_VIDEO),
        )
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
        try {
            LiveDriverTest.ReplyWire(backend, oneHost = oneHost).use { rig ->
                lateinit var side: LinkSide
                side = LinkSide(
                    player, exo, revision = { 0 }, ready = { true },
                    canStart = {
                        if (oneHost) rig.live.canStartHostPause()
                        else side.steeredStartLine?.let(rig.live::canStartSteeredPause) == true
                    },
                    canSetVolume = { false }, volume = { 1.0 }, setVolume = { false },
                    changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
                    choice = { command, apply ->
                        val result = apply()
                        rig.playing(exo.playWhenReady)
                        if (command.command["do"] == JsonPrimitive("pause")) {
                            assertFalse(exo.playWhenReady)
                            if (loseLine) {
                                // The player has changed. LinkSide has yet to arm the pause.
                                rig.live.cancelSocket()
                            } else {
                                // The writer must pass its eligibility check before this apply returns.
                                rig.sendReply()
                                assertEquals(rig.answer, rig.heard.poll(5, TimeUnit.SECONDS))
                            }
                        }
                        result
                    },
                    oneHost = oneHost,
                    answerSteered = { line, apply -> rig.live.withSteeredReply(line, rig::configure, apply) },
                    peerPaused = { line -> rig.live.peerPaused(line, { serviceForeground }, inCall = { false }) },
                )
                player.play(listOf(Song(id = "north", title = "North Arcade")), 0, "Fixture list")
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(exo.playWhenReady)
                rig.open()
                val captured = side.capture()
                val pause = LinkSide.PlayerCommand(
                    buildJsonObject { put("do", "pause") },
                    JsonNull, "elsewhere", captured.revision, claim = false, replyLine = rig.line,
                )
                assertEquals(LinkSide.CHANGED, side.apply(pause, captured.revision, emptyMap()))
                if (oneHost) rig.configure()
                assertEquals(
                    if (serviceForeground) "18446744073709551615" else (rig.now + 10_000).toString(),
                    rig.deadline().toString(),
                )
                rig.now += if (oneHost) 65_000 else 10_000
                rig.configure()
                if (loseLine) {
                    assertEquals(rig.line, rig.closed.poll(5, TimeUnit.SECONDS))
                    rig.open(2, startPlaying = false)
                }
                val playAt = side.capture().revision
                val play = pause.copy(command = buildJsonObject { put("do", "play") }, revision = playAt, replyLine = rig.line)
                assertEquals(
                    if (serviceForeground) LinkSide.CHANGED else LinkSide.REFUSED,
                    side.apply(play, playAt, emptyMap()),
                )
                assertEquals(serviceForeground, exo.playWhenReady)
                assertNull(side.steeredStartLine)
            }
        } finally {
            player.release()
            exo.release()
            backend.stop()
        }
    }
}
