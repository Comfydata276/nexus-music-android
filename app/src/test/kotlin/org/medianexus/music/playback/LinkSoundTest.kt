package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** C48 (P64 Part A): what Media3 says is reported to core's sound tracker, in order, and the
 *  tracker decides. These read the real tracker through the native library. */
class LinkSoundTest {
    private var now = 0L
    private var entry: Long? = 11L
    private var intent = true
    private var sounding = false
    private var positionMs = 0L
    private var serverWait = false

    // (The output as LinkOutput reports it: at the position while sounding or parked, else
    // silent. LinkOutputTest drives the sink's own clock.)
    private val sound = LinkSound({
        val output = if (sounding || !intent) LinkOutput.Output.At(positionMs) else LinkOutput.Output.Silent
        LinkSound.Read(now, entry, null, intent, positionMs, output, decoderFinished = false, serverWait = serverWait)
    })

    private fun at(ms: Long): String? { now = ms; return sound.sample()?.status }

    @Test
    fun aPlayAcceptedWhileMedia3PreparesStaysStartingForAsLongAsItTakes() {
        // A stream held five seconds: Starting the whole time, never stalled.
        for (ms in 0L..5_000L step 250) assertEquals("ms $ms", "starting", at(ms))
        sounding = true
        positionMs = 40
        assertEquals("playing", at(5_250))
    }

    @Test
    fun waitingForTheServerBeforeAnySoundIsStartingAndAfterSoundIsStalled() {
        serverWait = true
        assertEquals("starting", at(0))
        assertEquals("starting", at(20_000))
        serverWait = false
        sounding = true
        positionMs = 300
        assertEquals("playing", at(20_250))
        sounding = false
        serverWait = true
        assertEquals("stalled", at(20_500))
    }

    @Test
    fun aCallHoldingTheSoundIsPausedAndTheResumeStartsAgain() {
        sounding = true
        positionMs = 10_000
        assertEquals("playing", at(0))
        // The call: Media3 keeps Play but suppresses it; the phone's own controls show Play.
        intent = false
        sounding = false
        sound.intentChanged()
        assertEquals("paused", at(250))
        assertEquals("paused", at(60_000))
        // The call ends: Starting until the position moves past where it was parked.
        intent = true
        sound.intentChanged()
        assertEquals("starting", at(60_250))
        sounding = true
        assertEquals("starting", at(60_500))
        positionMs = 10_200
        assertEquals("playing", at(60_750))
    }

    @Test
    fun aSeekIsNotNewSoundUntilThePositionMoves() {
        sounding = true
        positionMs = 12_000
        assertEquals("playing", at(0))
        sound.seeked(11L, 12_000)
        assertEquals("buffering", at(250))
        positionMs = 3_000
        assertEquals("playing", at(500))
    }

    @Test
    fun aReopenedStreamThenAGiveUpLatchesStalledUntilAPress() {
        sounding = true
        positionMs = 4_000
        assertEquals("playing", at(0))
        sounding = false
        sound.idle(11L)
        sound.preparing(11L)
        assertEquals("buffering", at(10))
        sound.failed()
        intent = false
        assertEquals("stalled", at(20))
        assertEquals("stalled", at(9_000))
        // A Play pressed (Media3 asks again): the latch goes with it.
        intent = true
        sound.intentChanged()
        assertEquals("starting", at(9_010))
    }

    @Test
    fun theGiveUpLatchesStalledWhicheverOrderThePlayerStopsAndSaysSo() {
        sounding = true
        positionMs = 4_000
        assertEquals("playing", at(0))
        // The service pauses the player and then says it gave up (Media3 tells the pause first).
        sounding = false
        intent = false
        sound.intentChanged()
        sound.failed()
        assertEquals("stalled", at(20))
        // A person's Pause then clears it.
        intent = true
        sound.intentChanged()
        intent = false
        sound.intentChanged()
        assertEquals("paused", at(40))
    }

    // ---- P64 audit, MUST 3: a person's press reaches the tracker where it is taken -------------

    @Test
    fun aPersonsPauseOnAFailedEntryTheServiceStoppedIsPausedThoughItsIntentDoesNotChange() {
        sounding = true
        positionMs = 4_000
        assertEquals("playing", at(0))
        // The ten-minute give-up: the service pauses the player, then says it gave up.
        sounding = false
        intent = false
        sound.intentChanged()
        sound.failed()
        assertEquals("stalled", at(20))
        // A person's Pause, the player already paused: no change of intent, and still a press.
        sound.pressed(false)
        assertEquals("paused", at(40))
    }

    @Test
    fun aPlayThatRetriesTheFailedEntryClearsTheFailureAndIsStartingUntilItSounds() {
        sounding = true
        positionMs = 4_000
        assertEquals("playing", at(0))
        // A terminal error: Media3 idle at the entry, still meaning to play.
        sounding = false
        sound.idle(11L)
        sound.failed()
        assertEquals("stalled", at(20))
        // Play: Media3 prepares the same entry again and plays it. Its intent never changed.
        sound.preparing(11L)
        sound.pressed(true)
        assertEquals("starting", at(40))
        assertEquals("starting", at(5_000))
        sounding = true
        positionMs = 4_200
        assertEquals("playing", at(5_250))
    }

    // ---- P64 audit, MUST 6: only the current entry's wait is a server wait ------------------

    @Test
    fun anotherEntrysRenewalWaitDoesNotStallTheEntryPlayingFromThePhone() {
        // A failed on the music login and is held for the renewal; B, downloaded, plays.
        val heldA = Recovery.Retry(generation = 3, uid = 10L)
        entry = 11L
        serverWait = Recovery.waitsForServer(null, heldA, 3, entry, failed = false)
        sounding = true
        positionMs = 1_000
        assertEquals("playing", at(0))
        // B's first brief non-advance: Buffering, as for any brief wait, not Stalled.
        sounding = false
        assertEquals("buffering", at(300))
        // A's own wait, with A at the cursor in the same turn, is one.
        assertEquals(true, Recovery.waitsForServer(null, heldA, 3, 10L, failed = false))
        assertEquals(false, Recovery.waitsForServer(null, heldA, 4, 10L, failed = false))
        assertEquals(true, Recovery.waitsForServer(Recovery.Retry(3, 11L), heldA, 3, 11L, failed = false))
    }

    @Test
    fun anotherEntryIsANewStartAndNoEntryHasNoSample() {
        sounding = true
        positionMs = 5_000
        assertEquals("playing", at(0))
        entry = 12L
        sounding = false
        positionMs = 0
        assertEquals("starting", at(250))
        entry = null
        assertNull(at(500))
    }

    @Test
    fun theSampleCrossesAsTheBridgeReadsIt() {
        sounding = true
        positionMs = 1_500
        val sample = sound.apply { at(0) }.latest!!
        assertEquals(11L, sample.entry)
        assertEquals("""{"status":"playing","position_ms":1500}""", sample.wire().toString())
    }
}
