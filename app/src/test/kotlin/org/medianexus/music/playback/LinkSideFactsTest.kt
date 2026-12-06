package org.medianexus.music.playback

import android.os.Looper
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** C48 (P64 Part A): what the phone's player tells the bridge for the facts a peer may be
 *  told: the playing entry's library ID, the list it came from, the sound and the mute. */
@RunWith(RobolectricTestRunner::class)
class LinkSideFactsTest {
    private val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
    private val songs = List(3) { Song(id = "give$it", title = "Give $it", albumId = "al-north") }
    private var muted: Boolean? = true

    @After
    fun release() = exo.release()

    private fun side(oneHost: Boolean): Pair<LinkSide, QueuePlayer> {
        val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
        val side = LinkSide(
            player, exo, revision = { 0 }, ready = { true }, canStart = { true }, canSetVolume = { false },
            volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
            choice = { _, run -> run() }, muted = { muted }, oneHost = oneHost,
        )
        return side to player
    }

    private fun give(list: String?) = LinkSide.PlayerCommand(
        command = Json.parseToJsonElement(
            """{"do":"adopt","with":{"songs":["give0","give1","give2"],"index":1,"queued":0,"position":0.0,"context":"Fixture list","paused":true}}""",
        ).jsonObject,
        ready = Json.parseToJsonElement("""{"queue":[[["give0",false],["give1",false],["give2",false]],1]}"""),
        who = "elsewhere", revision = 0, claim = false, list = list,
    )

    private fun LinkSide.wire() = capture().wire()

    @Test
    fun aQueueStartedFromAnAlbumPageTellsItsSongItsListItsSoundAndTheMute() {
        for (oneHost in listOf(true, false)) {
            val (side, player) = side(oneHost)
            player.play(songs, 1, "North", source = "album:al-north", playNow = false)
            shadowOf(Looper.getMainLooper()).idle()
            val wire = side.wire()
            assertEquals("give1", wire["song"]?.jsonPrimitive?.content)
            assertEquals("album:al-north", wire["list"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive(true), wire["muted"])
            assertEquals("paused", wire["sound"]?.jsonObject?.get("status")?.jsonPrimitive?.content)
            side.release()
        }
    }

    @Test
    fun withoutAStreamToReadTheMuteIsNotTold() {
        muted = null
        val (side, player) = side(oneHost = true)
        player.play(songs, 0, "North", source = "album:al-north", playNow = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(side.wire()["muted"])
    }

    @Test
    fun aStartFromAPeerInstallsItsCheckedListWithItsQueueAndALocalStartReplacesIt() {
        val (side, player) = side(oneHost = true)
        assertEquals(LinkSide.CHANGED, side.apply(give("album:al-north"), side.capture().revision, songs.associateBy { it.id }))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("album:al-north", side.wire()["list"]?.jsonPrimitive?.content)
        assertEquals("give1", side.wire()["song"]?.jsonPrimitive?.content)
        // The queue chosen here next is the page's, not the list the peer named.
        player.play(songs, 0, "Everything", source = "", playNow = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("", side.wire()["list"]?.jsonPrimitive?.content)
    }

    private val pause = LinkSide.PlayerCommand(
        command = Json.parseToJsonElement("""{"do":"pause"}""").jsonObject,
        ready = kotlinx.serialization.json.JsonNull, who = "elsewhere", revision = 0, claim = false,
    )

    /** P64 audit, Should 7: the mute is told, never compared before a command. */
    @Test
    fun theStreamMutedAloneIsNoReasonToRefuseAPeersCommand() {
        for (oneHost in listOf(true, false)) {
            muted = false
            val (side, player) = side(oneHost)
            player.play(songs, 0, "North", source = "album:al-north", playNow = false)
            shadowOf(Looper.getMainLooper()).idle()
            val seen = side.capture().revision
            muted = true
            assertEquals(LinkSide.ALREADY, side.apply(pause, seen, emptyMap()))
            side.release()
        }
    }

    /** P64 audit, MUST 3: a peer's Pause on an entry the player gave up on and stopped itself
     *  is a person's press: Paused, though the player was paused already. */
    @Test
    fun aPeersPauseOnAFailedEntryAlreadyStoppedReadsPaused() {
        val (side, player) = side(oneHost = false)
        player.play(songs, 0, "North", source = "album:al-north", playNow = false)
        shadowOf(Looper.getMainLooper()).idle()
        // (The tracker has read the entry before it fails, as it has in the app.)
        side.soundTurn()
        side.soundFailed()
        assertEquals("stalled", side.sound.latest?.status)
        assertEquals(LinkSide.ALREADY, side.apply(pause, side.capture().revision, emptyMap()))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("paused", side.wire()["sound"]?.jsonObject?.get("status")?.jsonPrimitive?.content)
        side.release()
    }

    /** Ruling 3 of the round-2 witness: a peer's Play answered AlreadySo goes through the same
     *  press hook as its Pause: on an entry the player gave up on while still meaning to play,
     *  the failure is cleared and the entry is Starting. */
    @Test
    fun aPeersPlayOnAFailedEntryStillMeantToPlayIsAPressAndReadsStarting() {
        for (oneHost in listOf(false, true)) {
            val (side, player) = side(oneHost)
            player.play(songs, 0, "North", source = "album:al-north", playNow = false)
            shadowOf(Looper.getMainLooper()).idle()
            exo.playWhenReady = true
            exo.prepare()
            assertEquals(androidx.media3.common.Player.STATE_BUFFERING, exo.playbackState)
            side.soundTurn()
            side.soundFailed()
            assertEquals("stalled", side.sound.latest?.status)
            val play = pause.copy(command = Json.parseToJsonElement("""{"do":"play"}""").jsonObject)
            assertEquals(LinkSide.ALREADY, side.apply(play, side.capture().revision, emptyMap()))
            assertEquals("$oneHost", "starting", side.wire()["sound"]?.jsonObject?.get("status")?.jsonPrimitive?.content)
            side.release()
            exo.stop()
            exo.clearMediaItems()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun aStartFromAPeerWithoutAListLeavesTheMovedQueueWithoutOne() {
        val (side, player) = side(oneHost = true)
        player.play(songs, 0, "North", source = "album:al-north", playNow = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(LinkSide.CHANGED, side.apply(give(null), side.capture().revision, songs.associateBy { it.id }))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("", side.wire()["list"]?.jsonPrimitive?.content)
    }
}
