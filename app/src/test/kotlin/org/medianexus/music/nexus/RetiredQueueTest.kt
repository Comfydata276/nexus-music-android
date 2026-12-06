package org.medianexus.music.nexus

import android.os.Looper
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.medianexus.music.playback.LinkSide
import org.medianexus.music.playback.Queue
import org.medianexus.music.playback.QueuePlayer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

/**
 * C48, ruling 4 of the P64 round-2 witness: a queue is only ever told under the account it
 * was loaded for. The service parked where an account change parks it, between the retiring
 * account's last publication (its era gone, so nobody's name on the capture) and the clear
 * of its queue, with the next account's session already at the bridge: what the link worker
 * then reads for the new account's line (the turn's capture, and steer mode's fresh read of
 * the last publication) carries nothing of the old account's queue. Both go to the bridge
 * only through [PhoneLink]'s account stamp, read here as the bytes it would hand over.
 */
@RunWith(RobolectricTestRunner::class)
class RetiredQueueTest {
    private val exo = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
    private val scope = CoroutineScope(SupervisorJob())
    private val gannet = Folders.personOf(KeptAccount("", "backend-fixture", "gannet"))
    private val wrenScope = AppScope(buildJsonObject {
        put("generation", 9)
        put("backend", "backend-fixture")
        put("account", "wren")
    })
    private val gannetsSongs = List(3) { Song(id = "gannet-song-$it", title = "Gannet Tide $it", albumId = "al-gannet") }

    @After
    fun release() {
        exo.release()
        scope.cancel()
    }

    /** The bytes the link worker would hand the bridge for this capture (null: none). */
    private fun PhoneLink.told(capture: LinkSide.Capture): String? =
        ReflectionHelpers.callInstanceMethod<JsonObject?>(
            this, "forAccount",
            ReflectionHelpers.ClassParameter.from(LinkSide.Capture::class.java, capture),
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 0L),
        )?.toString()

    private fun assertNothingOfGannets(what: String, bytes: String?) {
        if (bytes == null) return
        for (part in listOf("gannet-song", "Gannet Tide", "al-gannet", "Gannet's mix")) {
            assertFalse("$what told $part: $bytes", bytes.contains(part))
        }
    }

    @Test
    fun theRetiringAccountsQueueIsNeverToldOnTheNextAccountsLine() {
        for (oneHost in listOf(false, true)) {
            var owner: String? = gannet
            val player = QueuePlayer(exo, Queue(), { MediaMetadata.EMPTY }, changed = {}, mayPlay = { true })
            val side = LinkSide(
                player, exo, revision = { 0 }, ready = { owner != null }, canStart = { true }, canSetVolume = { false },
                volume = { 1.0 }, setVolume = { false }, changed = {}, markQueue = { _, _ -> null }, acceptedMark = {},
                choice = { _, run -> run() }, oneHost = oneHost, person = { owner },
            )
            val link = PhoneLink(
                scope, { true }, {}, { emptyMap() }, dispatcher = StandardTestDispatcher(),
                nativeTurn = { _, _ -> JsonObject(emptyMap()) }, oneHost = oneHost,
            )
            player.play(gannetsSongs, 1, "Gannet's mix", source = "album:al-gannet", playNow = false)
            shadowOf(Looper.getMainLooper()).idle()
            side.publishSteered()
            // Wren's account session reaches the bridge while the service is taking the change.
            ReflectionHelpers.setField(link, "refusalScope", wrenScope)
            assertEquals(null, link.told(side.capture()))
            // The retirement: the era let go of, and published, before the queue is cleared.
            owner = null
            side.publishSteered()
            // Parked here: Wren's Ready and Full reach the link worker.
            assertNothingOfGannets("$oneHost: the turn's capture", link.told(side.capture()))
            if (!oneHost) assertNothingOfGannets("$oneHost: the fresh steer read", side.latestSteered()?.let { link.told(it) })
            // The queue cleared: Wren's line has a blank player, stamped as Wren's.
            player.clear()
            shadowOf(Looper.getMainLooper()).idle()
            val blank = link.told(side.capture())
            assertNothingOfGannets("$oneHost: the cleared player", blank)
            assertEquals("$oneHost: $blank", "9", blank?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) as JsonObject }?.get("account")?.let { (it as JsonPrimitive).content })
            side.release()
        }
    }
}
