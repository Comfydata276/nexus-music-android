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
        nativeTurn = { input, port ->
            check(!failNext.also { failNext = false }) { "a failed turn" }
            Core.nexusLink(input, port).also { views += it }
        },
        oneHost = true,
    )
    private val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
    private val side = LinkSide(
        player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
        volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
        choice = { _, run -> run() }, oneHost = true,
        // (The service names whose queue it holds: a queue is always loaded under an account.)
        person = { "fixture-person" },
    )
    private val songs = List(4) { Song(id = "rule$it", title = "Rule $it") }
    private val others = List(3) { Song(id = "other$it", title = "Other $it") }
    /** A turn that fails (its bridge call throws), once. */
    private var failNext = false

    init {
        // (The service's watcher, which hands Media3's events to the link side.)
        exo.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = side.playerChanged()
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) = side.playerChanged()
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) = side.playerChanged()
        })
    }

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

    /** The fixture's starts, by number: each its own place in the order of choices, as the
     *  service's tickets are (round 4: a ticket whose place no longer stands is dropped). */
    private val places = mutableMapOf<Long, Long>()

    /** A start asked for here and looked up: its press now, its music when [load] runs. */
    private fun asked(ticket: Long): Long {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        val place = Choices.take().also { places[ticket] = it }
        side.startAsked(place, PlaybackPress(PlaybackPress.Kind.Start, PlaybackPress.Origin.CAR))
        val at = SystemClock.elapsedRealtime()
        link.wake()
        settle()
        return at
    }

    private fun load(ticket: Long, list: List<Song>) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
        side.startLoaded(places.getValue(ticket))
        player.play(list, 0, "Fixture list")
        ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        link.wake()
        settle()
    }

    @Test
    fun mustOneALookupOvertakenByALaterOneIsTimedFromTheLaterPress() {
        // Review of P34, MUST 1: list A chosen in the car at T1 on a slow line; song B at
        // T1 + 8 s overtakes it and plays: B's start is B's press, not A's.
        open()
        asked(1)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(8))
        val b = asked(2)
        load(2, others)
        assertNotNull(report().act())
        assertEquals(b, report().long("started_at_ms"))
    }

    @Test
    fun mustOnePlayOnTheOldQueueWhileALookupIsOutAndThenTheLookup() {
        open()
        val first = playingThenPaused()
        val a = asked(3)
        // Play/Pause on the old queue while A is looked up: that start is the Play's.
        val play = press(PlaybackPress.Kind.Transport(androidx.media3.common.Player.COMMAND_PLAY_PAUSE)) { exo.play() }
        assertNotEquals(first, report().act())
        assertEquals(play, report().long("started_at_ms"))
        // Then A loads: different music, timed from A's own press.
        val resumed = report().act()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        load(3, others)
        assertNotEquals(resumed, report().act())
        assertEquals(a, report().long("started_at_ms"))
    }

    @Test
    fun mustOneALookupLongerThanTenSecondsKeepsItsPress() {
        open()
        val a = asked(4)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(14))
        link.wake()
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
        load(4, others)
        assertEquals(a, report().long("started_at_ms"))
    }

    @Test
    fun aFailedTurnKeepsTheStartAndItsPress() {
        // Review of P34, 6: the turn after the press fails; the next one still times the start
        // from the press.
        open()
        failNext = true
        val at = press(PlaybackPress.Kind.Start) { player.play(songs, 0, "Fixture list") }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        link.wake()
        settle()
        assertNotNull(report().act())
        assertEquals(at, report().long("started_at_ms"))
    }

    @Test
    fun playPausePlayBeforeTheDoorOpensIsTimedFromTheLastPlay() {
        // Review of P34, 6: a media key's Play, Pause, Play while the app cold-starts, before the
        // machine's door opens: the music is timed from the last Play.
        val key = PlaybackPress(PlaybackPress.Kind.Transport(androidx.media3.common.Player.COMMAND_PLAY_PAUSE), PlaybackPress.Origin.MEDIA_KEY)
        link.attach(side)
        player.play(songs, 0, "Fixture list", playNow = false)
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1)); side.localPress(key); exo.play(); settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1)); side.localPress(key); exo.pause(); settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2)); side.localPress(key)
        val last = SystemClock.elapsedRealtime()
        exo.play(); settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        open()
        assertNotNull(report().act())
        assertEquals(last, report().long("started_at_ms"))
    }

    @Test
    fun aChangeOfTheAccountsLifeKeepsItsMusicAndActivation() {
        // Review of P34, 5: a history deletion anywhere moves the account's life; the same account
        // plays on.
        open()
        val at = press(PlaybackPress.Kind.Start) { player.play(songs, 0, "Fixture list") }
        val act = report().act()
        link.retireAccount(sameAccount = true)
        settle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        link.wake()
        settle()
        assertEquals(true, exo.playWhenReady)
        assertEquals(act, report().act())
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
