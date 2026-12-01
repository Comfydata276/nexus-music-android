package org.medianexus.music.playback

import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.core.Core
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.PhoneLink
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Brief P34, the re-check's three findings, through the real `LinkSide` and the real bridge
 * (the shared library): every start is an activation with the time of the press that made it,
 * whatever the press, in Offline, and between one account's retirement and the next's Ready.
 * The bridge's reports are read as the line client would be handed them (no line needed).
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class OneHostRuleTest {
    // (Media3's made-up songs, so the player plays and is not emptied by a failed load.)
    private val exo = madeUpClockPlayer(
        RuntimeEnvironment.getApplication(), androidx.media3.test.utils.FakeMediaSourceFactory(),
        androidx.media3.test.utils.FakeRenderer(androidx.media3.common.C.TRACK_TYPE_VIDEO),
    )
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob())
    private var offline = false
    private val reports = mutableListOf<JsonObject>()
    /** What the bridge said after each turn: its view holds core's activation and its start. */
    private val views = mutableListOf<JsonObject>()
    private val link = PhoneLink(
        scope, { !offline }, {}, { emptyMap() },
        clock = SystemClock::elapsedRealtime, dispatcher = StandardTestDispatcher(scheduler),
        nativeTurn = { input, port -> Core.nexusLink(input, port).also { views += it } },
        oneHost = true,
    )
    private val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
    private val side = LinkSide(
        player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
        volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
        choice = { _, run -> run() }, oneHost = true,
    )
    private val songs = List(4) { Song(id = "rule$it", title = "Rule $it") }

    @After
    fun release() {
        scope.cancel()
        exo.release()
    }

    private fun settle() {
        shadowOf(Looper.getMainLooper()).idle()
        scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun open() {
        Core.warm()
        link.open(Core.nexusMachine(link = true, oneHost = true), {}, {}, report = { reports += it })
        link.attach(side)
        settle()
    }

    /** A press of the person's here, then what it does to the player, then the app's turn. */
    private fun press(kind: PlaybackPress.Kind, then: () -> Unit): Long {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        side.localPress(PlaybackPress(kind, PlaybackPress.Origin.APP))
        val at = SystemClock.elapsedRealtime()
        then()
        // (The app's turn comes a moment later: the start is the press's, not the turn's.)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        link.wake()
        settle()
        return at
    }

    /** Core's activation as the bridge last showed it (no line: nothing is reported before
     *  it sounds, and the test's player never sounds). */
    private fun report() = (views.last()["snapshot"] as JsonObject)["host"] as JsonObject
    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
    /** An activation's number (an unsigned 64-bit number: compared as written). */
    private fun JsonObject.act() = (this["act"] as? JsonPrimitive)?.takeIf { it.content != "null" }?.content

    private fun playingThenPaused(): String {
        press(PlaybackPress.Kind.Start) { player.play(songs, 0, "Fixture list") }
        val first = report().act()!!
        press(PlaybackPress.Kind.Transport(androidx.media3.common.Player.COMMAND_PLAY_PAUSE)) { exo.pause() }
        return first
    }

    @Test
    fun aRowTappedInTheQueueIsANewActivationFromItsPress() {
        open()
        val first = playingThenPaused()
        val at = press(PlaybackPress.Kind.QueueEdit(AppActions.JUMP)) { player.jumpTo(player.queue.uids[player.queue.order[2]]) }
        assertNotEquals(first, report().act())
        assertEquals(at, report().long("started_at_ms"))
    }

    @Test
    fun startsInOfflineAreActivationsWithTheirTimesAndOfflineOffChangesNothing() {
        open()
        val first = playingThenPaused()
        offline = true
        link.wantedChanged()
        settle()
        val at = press(PlaybackPress.Kind.Transport(androidx.media3.common.Player.COMMAND_PLAY_PAUSE)) { exo.play() }
        val inOffline = report().act()
        assertNotEquals(first, inOffline)
        assertEquals(at, report().long("started_at_ms"))
        offline = false
        link.wantedChanged()
        settle()
        assertEquals(inOffline, report().act())
        assertEquals(at, report().long("started_at_ms"))
    }

    @Test
    fun aStartBeforeTheNextAccountsReadyIsItsOwnWithItsTime() {
        open()
        // With an activation left by the first account.
        press(PlaybackPress.Kind.Start) { player.play(songs, 0, "Fixture list") }
        val first = report().act()
        link.retireAccount()
        settle()
        // R4: the retired account's music stops on its retirement, and its activation ends.
        assertEquals(false, exo.playWhenReady)
        assertEquals(null, report().act())
        val at = press(PlaybackPress.Kind.Transport(androidx.media3.common.Player.COMMAND_PLAY_PAUSE)) { exo.play() }
        assertNotEquals(first, report().act())
        assertNotNull(report().act())
        assertEquals(at, report().long("started_at_ms"))
    }

    @Test
    fun aStartBeforeTheNextAccountsReadyWithNothingLeftIsStillClaimed() {
        open()
        player.play(songs, 0, "Fixture list", playNow = false)
        settle()
        link.retireAccount()
        settle()
        val at = press(PlaybackPress.Kind.Transport(androidx.media3.common.Player.COMMAND_PLAY_PAUSE)) { exo.play() }
        assertNotNull(report().act())
        assertEquals(at, report().long("started_at_ms"))
    }
}
