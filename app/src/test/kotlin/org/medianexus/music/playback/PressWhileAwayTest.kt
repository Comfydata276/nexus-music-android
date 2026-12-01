package org.medianexus.music.playback

import android.os.Looper
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.PhoneLink
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** X6 fault 1: a Play pressed here while the phone's line is away (a media key, the car, a tap
 *  while the server restarts) reaches the bridge on the first turn after the line is back, with
 *  the time it was pressed, so it becomes this phone's activation (design D2 4.1). */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class PressWhileAwayTest {
    private val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob())
    private val inputs = mutableListOf<JsonObject>()
    private var wanted = true
    private val link = PhoneLink(
        scope, { wanted }, {}, { emptyMap() },
        clock = { scheduler.currentTime }, dispatcher = StandardTestDispatcher(scheduler),
        nativeTurn = { input, _ -> inputs += input; JsonObject(emptyMap()) },
        oneHost = true,
    )

    @After
    fun release() {
        scope.cancel()
        exo.release()
    }

    private var canStart = true

    private fun side(): LinkSide {
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
        return LinkSide(
            player, exo, revision = { 0 }, ready = { true }, canStart = { canStart }, canSetVolume = { false },
            volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
            choice = { _, run -> run() }, oneHost = true,
        )
    }

    private fun line(n: Int) = """{"account_generation":1,"line_generation":$n}"""

    private fun settle() {
        shadowOf(Looper.getMainLooper()).idle()
        scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun read(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun aPressMadeWhileTheLineIsAwayReachesTheBridgeWithItsTime() {
        val side = side()
        link.open(1, {}, {})
        link.attach(side)
        link.ingress(read("""{"line":{"effects":[{"ready":{"line":${line(1)},"ready":{"places":[]}}}]},"link_ready":true}"""))
        settle()
        assertEquals(JsonArray(emptyList()), inputs.last()["choices"])

        // The line drops (a server restart).
        link.ingress(read("""{"line":{"effects":[{"cancel":{"line":${line(1)}}}]},"link_ready":true}"""))
        settle()
        val dropped = inputs.size

        // A media key's Play, while the line is away.
        scheduler.advanceTimeBy(300)
        side.localPress(PlaybackPress(PlaybackPress.Kind.Transport(1), PlaybackPress.Origin.MEDIA_KEY))
        val pressed = android.os.SystemClock.elapsedRealtime()

        // The line is back: the press has been named, once, with its time.
        link.ingress(read("""{"line":{"effects":[{"ready":{"line":${line(2)},"ready":{"places":[]}}}]},"link_ready":true}"""))
        settle()
        val choices = inputs.drop(dropped).flatMap { (it["choices"] as JsonArray).map { c -> c.jsonObject } }
        val choice = choices.single()
        assertEquals(JsonPrimitive("here"), choice["who"])
        assertEquals(JsonPrimitive("media_key"), choice["origin"])
        assertEquals(JsonPrimitive(pressed), choice["at_ms"])
    }

    @Test
    fun goingToTheBackgroundTellsTheOthersAtOnceThatThePhoneCannotBeStarted() {
        // X6 fault 4: a paused phone put in the background can no longer be started from
        // elsewhere (Android 12+). That fact goes out when it changes, so another device says
        // "can't be started from here" without sending a Play that is refused.
        val side = side()
        link.open(1, {}, {})
        link.attach(side)
        link.ingress(read("""{"line":{"effects":[{"ready":{"line":${line(1)},"ready":{"places":[]}}}]},"link_ready":true}"""))
        settle()
        assertEquals(JsonPrimitive(true), inputs.last()["player"]!!.jsonObject["can_start"])
        canStart = false
        link.frontChanged()
        settle()
        assertEquals(JsonPrimitive(false), inputs.last()["player"]!!.jsonObject["can_start"])
    }

    @Test
    fun whileTheLineIsAwayEachChangeIsHandedOverWithThePlayerAtOnceAndOnlyOnce() {
        // Review of P28, MUST 1 (as Windows does): the bridge is given the player's facts at each
        // change while the line is away, so a start becomes core's activation when it happens,
        // with its own press time; nothing is put together afterwards, and it is told once.
        val side = side()
        link.open(1, {}, {})
        link.attach(side)
        link.ingress(read("""{"line":{"effects":[{"ready":{"line":${line(1)},"ready":{"places":[]}}}]},"link_ready":true}"""))
        settle()
        link.ingress(read("""{"line":{"effects":[{"cancel":{"line":${line(1)}}}]},"link_ready":true}"""))
        settle()
        assertTrue("the turn on the drop has the player", inputs.last()["player"]!!.jsonObject.isNotEmpty())

        scheduler.advanceTimeBy(300)
        side.localPress(PlaybackPress(PlaybackPress.Kind.Transport(1), PlaybackPress.Origin.MEDIA_KEY))
        val pressed = android.os.SystemClock.elapsedRealtime()
        link.wake()
        settle()
        val away = inputs.last()
        assertTrue("handed the player while away", away["player"]!!.jsonObject.isNotEmpty())
        assertEquals(JsonPrimitive(pressed), (away["choices"] as JsonArray).single().jsonObject["at_ms"])

        val told = inputs.size
        link.ingress(read("""{"line":{"effects":[{"ready":{"line":${line(2)},"ready":{"places":[]}}}]},"link_ready":true}"""))
        settle()
        assertTrue(inputs.size > told)
        assertTrue("told once", inputs.drop(told).all { (it["choices"] as JsonArray).isEmpty() })
    }

    @Test
    fun aPressAfterTheAccountIsRetiredIsToldAtOnceWithItsTime() {
        // Brief P34, R1 and R4 (in place of round 2's test, which checked that such a press was
        // held back: the re-check's finding 3). The retired account's turn tells the bridge to
        // forget, with the player; a press before the next account's Ready is told on its own
        // turn, with its time, and not again after the Ready.
        val side = side()
        link.open(1, {}, {})
        link.attach(side)
        link.ingress(read("""{"line":{"effects":[{"ready":{"line":${line(1)},"ready":{"places":[]}}}]},"link_ready":true}"""))
        settle()
        link.retireAccount()
        settle()
        assertEquals(JsonPrimitive(true), inputs.last()["forget_host"])
        assertTrue("the retired turn has the player", inputs.last()["player"]!!.jsonObject.isNotEmpty())
        scheduler.advanceTimeBy(300)
        side.localPress(PlaybackPress(PlaybackPress.Kind.Transport(1), PlaybackPress.Origin.MEDIA_KEY))
        val pressed = android.os.SystemClock.elapsedRealtime()
        link.wake()
        settle()
        assertEquals(JsonPrimitive(pressed), (inputs.last()["choices"] as JsonArray).single().jsonObject["at_ms"])
        val told = inputs.size
        link.ingress(read("""{"line":{"effects":[{"ready":{"line":${line(2)},"ready":{"places":[]}}}]},"link_ready":true}"""))
        settle()
        assertTrue(inputs.size > told)
        assertTrue("told once", inputs.drop(told).all { (it["choices"] as JsonArray).isEmpty() })
        assertTrue(inputs.drop(told).none { it["forget_host"] != null })
    }

    @Test
    fun inOfflineTheLineIsLeftOnceAndEveryTurnStillHasThePlayer() {
        // Brief P34, R1: Offline leaves the line on one turn; the turns after it hand the bridge
        // the player, and a press then is told with its time.
        val side = side()
        link.open(1, {}, {})
        link.attach(side)
        link.ingress(read("""{"line":{"effects":[{"ready":{"line":${line(1)},"ready":{"places":[]}}}]},"link_ready":true}"""))
        settle()
        val before = inputs.size
        wanted = false
        link.wantedChanged()
        settle()
        scheduler.advanceTimeBy(300)
        side.localPress(PlaybackPress(PlaybackPress.Kind.Transport(1), PlaybackPress.Origin.APP))
        val pressed = android.os.SystemClock.elapsedRealtime()
        link.wake()
        settle()
        val offline = inputs.drop(before)
        assertEquals(1, offline.count { it["event"] == JsonPrimitive("leave") })
        assertTrue(offline.all { it["player"]!!.jsonObject.isNotEmpty() })
        assertEquals(JsonPrimitive(pressed), (offline.last()["choices"] as JsonArray).single().jsonObject["at_ms"])
    }

    @Test
    fun withTheSwitchOffRetiringAnAccountWithNoLineTakesNoTurn() {
        // P28 LATER 4: with "Link my devices" off, no turn is taken at sign-out unless there is a
        // line to leave.
        val off = mutableListOf<JsonObject>()
        val plain = PhoneLink(
            scope, { true }, {}, { emptyMap() },
            clock = { scheduler.currentTime }, dispatcher = StandardTestDispatcher(scheduler),
            nativeTurn = { input, _ -> off += input; JsonObject(emptyMap()) },
        )
        plain.open(1, {}, {})
        settle()
        val before = off.size
        plain.retireAccount()
        settle()
        assertEquals(before, off.size)
    }
}
