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
    fun aLockedPauseWritesItsReplyDuringThePlayerApply() {
        BackendStandIn.trust()
        val backend = BackendStandIn(BackendStandIn.Broken.ABSENT)
        backend.start()
        val exo = madeUpClockPlayer(
            RuntimeEnvironment.getApplication(), FakeMediaSourceFactory(), FakeRenderer(C.TRACK_TYPE_VIDEO),
        )
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
        try {
            LiveDriverTest.ReplyWire(backend).use { rig ->
                val side = LinkSide(
                    player, exo, revision = { 0 }, ready = { true }, canStart = { true },
                    canSetVolume = { false }, volume = { 1.0 }, setVolume = { false },
                    changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
                    choice = { _, apply ->
                        val result = apply()
                        assertFalse(exo.playWhenReady)
                        rig.playing(exo.playWhenReady)
                        // The writer must pass its eligibility check before this apply returns.
                        rig.sendReply()
                        assertEquals(rig.answer, rig.heard.poll(5, TimeUnit.SECONDS))
                        result
                    },
                    oneHost = false,
                    answerSteered = { line, apply -> rig.live.withSteeredReply(line, rig::configure, apply) },
                )
                player.play(listOf(Song(id = "north", title = "North Arcade")), 0, "Fixture list")
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(exo.playWhenReady)
                rig.open()
                val captured = side.capture()
                val pause = LinkSide.PlayerCommand(
                    buildJsonObject { put("do", "pause") },
                    JsonNull, "there", captured.revision, claim = false, replyLine = rig.line,
                )
                assertEquals(LinkSide.CHANGED, side.apply(pause, captured.revision, emptyMap()))
                assertEquals(JsonPrimitive(rig.now + 10_000), rig.deadline())
                rig.now += 10_000
                rig.configure()
                assertEquals(JsonNull, rig.deadline())
            }
        } finally {
            player.release()
            exo.release()
            backend.stop()
        }
    }
}
