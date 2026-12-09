package org.medianexus.music.nexus

import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.core.Core
import org.medianexus.music.playback.LinkSide
import org.medianexus.music.playback.Queue
import org.medianexus.music.playback.QueuePlayer
import org.medianexus.music.playback.madeUpClockPlayer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** P71 slice A, R2: the app hands the bridge its screen and service each turn, and notes the
 *  follower card the real bridge decides, once per change, in words with no names. */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class FollowCardDecidedTest {
    private val exo = madeUpClockPlayer(
        RuntimeEnvironment.getApplication(), androidx.media3.test.utils.FakeMediaSourceFactory(),
        androidx.media3.test.utils.FakeRenderer(androidx.media3.common.C.TRACK_TYPE_VIDEO),
    )
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob())
    private var facts = FollowFacts(visible = true, interactive = true, serviceForeground = false)
    private val inputs = mutableListOf<JsonObject>()
    private val decided = mutableListOf<JsonObject>()
    private val link = PhoneLink(
        scope, { true }, {}, { emptyMap() },
        clock = SystemClock::elapsedRealtime, dispatcher = StandardTestDispatcher(scheduler),
        nativeTurn = { input, port -> inputs += input; Core.nexusLink(input, port) },
        oneHost = true,
        follow = { facts },
        cardDecided = { decided += it },
    )
    private val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
    private val side = LinkSide(
        player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
        volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
        choice = { _, run -> run() }, oneHost = true, person = { "fixture-person" },
    )

    @After
    fun release() {
        scope.cancel()
        exo.release()
    }

    private fun turn() {
        link.wake()
        shadowOf(Looper.getMainLooper()).idle()
        scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun theFactsGoToTheBridgeEachTurnAndEachNewDecisionIsNotedOnce() {
        Core.warm()
        link.open(Core.nexusMachine(link = true, oneHost = true), {}, {}, report = {})
        link.attach(side)
        turn()
        assertEquals(
            buildJsonObject { put("visible", true); put("presenting", true); put("service_foreground", false); put("card_failed", false) },
            inputs.last()["follow"],
        )
        // Nobody is the host: the phone's own face, nothing held, and a hold may begin.
        assertEquals(1, decided.size)
        assertEquals(JsonPrimitive("own"), decided.last()["face"])
        assertEquals(JsonPrimitive(false), decided.last()["hold"])
        turn()
        assertEquals("the same decision is not noted again", 1, decided.size)
        // The screen goes dark: nothing paints, and no hold may begin. Only "may begin" changed,
        // so Diagnostics is not written again (it would be at every screen edge).
        facts = facts.copy(visible = false, interactive = false)
        turn()
        assertEquals(buildJsonObject { put("visible", false); put("presenting", false); put("service_foreground", false); put("card_failed", false) },
            inputs.last()["follow"])
        assertEquals(1, decided.size)
        facts = facts.copy(visible = true, interactive = true)
        turn()
        assertEquals(1, decided.size)
        // On screen with the screen dark (shown when locked) is not presenting either.
        assertFalse(FollowFacts(visible = true, interactive = false, serviceForeground = true).presenting)
    }

    @Test
    fun diagnosticsLineSaysTheDecisionsKindsOnly() {
        val card = buildJsonObject {
            put("face", "host"); put("hold", true); put("may_begin", false); put("controls", false)
            put("line", "reconnecting"); put("ends_at_ms", 121_000); put("ended", null as String?)
        }
        assertEquals(
            "Follower card (decided, not shown): face host, held, line reconnecting, ends 2 minutes after the line went down",
            FollowFacts.note(card),
        )
        val ended = buildJsonObject {
            put("face", "own"); put("hold", false); put("may_begin", true); put("controls", false)
            put("line", null as String?); put("ends_at_ms", null as Long?); put("ended", "car")
        }
        assertEquals("Follower card (decided, not shown): face own, not held, ended: car", FollowFacts.note(ended))
        // A change of "may begin" or the controls alone is the same kinds: not noted again.
        assertEquals(FollowFacts.kinds(ended), FollowFacts.kinds(JsonObject(ended + ("may_begin" to JsonPrimitive(false)) + ("controls" to JsonPrimitive(true)))))
    }

    @Test
    fun frontChangedDoesNothingAfterSignOut() {
        Core.warm()
        link.open(Core.nexusMachine(link = true, oneHost = true), {}, {}, report = {})
        link.accountIs("wren")
        link.attach(side)
        turn()
        link.retireAccount(sameAccount = false, next = null)
        shadowOf(Looper.getMainLooper()).idle()
        scheduler.runCurrent()
        val turnsAfterSignOut = inputs.size
        link.frontChanged()
        shadowOf(Looper.getMainLooper()).idle()
        scheduler.runCurrent()
        assertEquals("screen/visibility edge after sign-out queues zero turns", turnsAfterSignOut, inputs.size)
        assertFalse(link.followingOrHolding)
    }
}
