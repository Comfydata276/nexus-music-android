package org.medianexus.music.sync

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.medianexus.music.core.Play
import org.medianexus.music.core.PlayFrom
import org.medianexus.music.store.SettingsStore

/**
 * The phone's own side of an exchange, held to the shared core's contract for a caller (the
 * numbered steps at the top of the Windows repository's `core/src/step.rs`), step by step:
 * what is on the disk before which call, what is checked before sending, what is applied
 * after. The phone here is its real stores and the real library; the server is a pretend
 * one that counts every question and every write, and can be made to wait.
 *
 * What the core itself decides (how two records combine, what a change does to the pins) is
 * tested where it is written. These are the things only the phone can get wrong.
 */
class InStepContractTest {
    /** No test here may wait for ever: one that did would hold the machine's one turn at
     *  building, for everyone, until someone noticed. */
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    @get:Rule val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun stop() = scope.cancel()

    private fun phone(name: String = "phone", account: String = "acct") = PretendPhone(File(folder.root, name), account, scope)

    /** A PC's record, as the Windows app itself writes it (its own order of fields). */
    private val windows = """{"nexus_music_sync":1,"pins":["p1","p2"],"pins_at":1700000000,"theme":"Ember","theme_at":1700000100,"lists":{"playlist:p1":{"shuffle":true,"sort":3,"descending":true,"sort_chosen":true,"at":1700000200}},"added":{"p1":{"s1":{"times":[1700000300],"at":1700000300}}},"history":[["s2",1700000500],["s1",1700000400]],"plays":[["s2",1700000500],["s1",1700000400]],"play_sources":[["s1",1700000400,"playlist:p1"]]}"""

    private fun record(server: PretendServer, id: String = "a") = SharedText.read(server.comment(id)!!)!!

    // ---- the case that matters most ----------------------------------------------------------

    @Test
    fun aFreshPhoneLeavesThePCsRecordExactlyAsItIs() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertTrue("nothing was written", server.writes.isEmpty() && server.made.isEmpty())
        assertEquals(windows, server.comment("a"))
        // The phone has taken in what the PC had: the pins, the theme, the list's choices,
        // the date, Recently played and the plays.
        assertEquals(listOf("p1", "p2"), phone.pins)
        assertEquals("Ember", phone.settings.value.theme)
        assertEquals(3, phone.settings.value.lists.getValue("playlist:p1").sort)
        assertEquals(1_700_000_300L, phone.added.dates("p1", listOf(org.medianexus.music.net.Song(id = "s1")))[0])
        assertEquals(listOf("s2", "s1"), phone.history.state.value.map { it.song.id })
        assertEquals(2, phone.log.state.value.size)
        // Nothing was written, so no copy of the record was kept either.
        assertFalse(phone.keptFirst.exists())
        // Again, now that it holds it: still nothing to write.
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(windows, server.comment("a"))
        assertTrue(server.writes.isEmpty())
    }

    // ---- steps 1 to 3: nothing taken from the phone before the answers are in hand ------------

    @Test
    fun aChangeMadeWhileTheServerIsBeingAskedIsInWhatIsDecided() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        // The person pins a playlist while the record is on its way from the server.
        server.gate = { what -> if (what == "read") phone.pin("mine") }
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        // It went out with this very exchange, on top of the PC's pins.
        assertEquals(listOf("p1", "p2", "mine"), record(server).pins)
        assertEquals(1, server.writes.size)
        assertEquals(listOf("p1", "p2", "mine"), phone.pins)
    }

    @Test
    fun aChangeTakenBackWhileTheServerIsBeingAskedIsNeverSent() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        // Unpinned again while the record is on its way: a plan made from the phone as it
        // was when the exchange began would send the pin, with nothing left to undo it.
        server.gate = { what -> if (what == "read") phone.unpin("mine") }
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertTrue(server.writes.isEmpty())
        assertEquals(windows, server.comment("a"))
        assertEquals(listOf("p1", "p2"), phone.pins)
    }

    @Test
    fun theAccountOrTheSettingGoingWhileTheServerIsBeingAskedDropsWhatComesBack() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        var may = true
        server.gate = { what -> if (what == "read") may = false }
        assertEquals(InStep.Outcome.NOT_NOW, phone.step(server, may = { may }).exchange())
        // Nothing of it was applied, and nothing sent.
        assertEquals(listOf("mine"), phone.pins)
        assertTrue(server.writes.isEmpty())
        assertEquals(0, phone.log.state.value.size)
    }

    @Test
    fun anExchangeBeforeThePhoneHasReadItsOwnSendsNothingAndTakesNothing() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = PretendPhone(File(folder.root, "unread"), "acct", scope, read = false)
        assertEquals(InStep.Outcome.NOT_READ_YET, phone.step(server).exchange())
        assertTrue(server.writes.isEmpty())
        assertEquals(windows, server.comment("a"))
        assertTrue(phone.pins.isEmpty())
    }

    // ---- step 5: what other devices played is kept before anything else ------------------------

    @Test
    fun nothingIsTakenInOrWrittenUntilThePlaysThatCameAreOnTheDisk() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        // A new log's first write (the whole file) is made in the background; until it is made,
        // plays noted meanwhile go into that whole file and nothing is appended. Wait for it, so
        // that the plays the exchange brings are appended (on a busy machine it can come late).
        phone.log.flushed()
        // The phone's log can't be written (the disk is full).
        val real = phone.log.appendBytes
        phone.log.appendBytes = { _, _ -> throw IOException("No space left on device") }
        assertEquals(InStep.Outcome.FAILED, phone.step(server).exchange())
        assertTrue("nothing was written on the strength of plays that weren't kept", server.writes.isEmpty())
        assertEquals(windows, server.comment("a"))
        // And nothing was taken in: the PC's pins are not shown as if the exchange had been made.
        assertEquals(listOf("mine"), phone.pins)
        assertTrue(phone.notes.any { "couldn't be kept" in it })
        // The disk has room again: the same plays are offered again, kept, and then the rest follows.
        phone.log.appendBytes = real
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(2, phone.log.state.value.size)
        assertEquals(listOf("p1", "p2", "mine"), record(server).pins)
    }

    // ---- step 6: what is taken in is on the disk before the exchange is done -------------------

    @Test
    fun whatIsTakenInIsOnTheDiskWhenTheExchangeIsDone() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        // Read back from the files themselves, as a phone started again would read them:
        // nothing here was flushed or waited for after the exchange said it was done. (The
        // first phone only lets its log's file go.)
        phone.log.close().join()
        val again = PretendPhone(File(folder.root, "phone"), "acct", scope)
        assertEquals(listOf("p1", "p2"), again.pins)
        assertEquals("Ember", again.settings.value.theme)
        assertEquals(1_700_000_300L, again.added.dates("p1", listOf(org.medianexus.music.net.Song(id = "s1")))[0])
        assertEquals(listOf("s2", "s1"), again.history.state.value.map { it.song.id })
        assertEquals(2, again.log.state.value.size)
    }

    @Test
    fun ifWhatCameCannotBeKeptTheExchangeHasFailedAndNothingIsWritten() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        // The settings can't be written from here on (a folder stands where the file is).
        phone.settingsFile.delete()
        File(phone.settingsFile, "in the way").mkdirs()
        assertEquals(InStep.Outcome.FAILED, phone.step(server).exchange())
        assertTrue(server.writes.isEmpty())
        assertEquals(windows, server.comment("a"))
        // What couldn't be kept isn't shown as taken in.
        assertEquals(listOf("mine"), phone.pins)
        assertTrue(phone.notes.any { "couldn't be kept" in it })
    }

    @Test
    fun anExchangeWhoseWriteWasTakenAndCouldNotBeNotedHereHasNotFinished() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        val kept = phone.settingsFile.readText()
        // The server takes the write; and from that moment the settings can't be written (a
        // folder stands where the file is), so that the write was taken can't be noted.
        server.gate = { what ->
            if (what == "write") {
                phone.settingsFile.delete()
                File(phone.settingsFile, "in the way").mkdirs()
            }
        }
        assertEquals("not done: what it relied on is not on the disk", InStep.Outcome.FAILED, phone.step(server).exchange())
        assertEquals(1, server.writes.size)
        assertTrue(phone.notes.any { "couldn't be noted" in it })
        // The disk takes writes again (as it was when the write went: the pin tried). The
        // next exchange makes the pin again over its own result, which alters nothing and
        // writes nothing, and this time it is noted: done.
        server.gate = {}
        File(phone.settingsFile, "in the way").delete()
        phone.settingsFile.delete()
        phone.settingsFile.writeText(kept)
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(1, server.writes.size)
        assertEquals(listOf("p1", "p2", "mine"), record(server).pins)
    }

    // ---- step 7.1: the record as first found is kept before anything is sent -------------------

    @Test
    fun theRecordAsFoundIsKeptBeforeTheFirstWriteAndNeverWrittenAgain() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        var keptWhenSent: String? = null
        server.gate = { what -> if (what == "write") keptWhenSent = phone.keptFirst.takeIf { it.isFile }?.readText() }
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        // It was there, exactly as found, before the write was made.
        assertEquals(windows, keptWhenSent)
        // A later write (the record is by now this phone's own text) leaves the copy as it is.
        server.gate = {}
        phone.pin("another")
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(2, server.writes.size)
        assertEquals(windows, phone.keptFirst.readText())
    }

    /** The app killed: nothing after this moment is run. */
    private class Killed : RuntimeException("killed")

    @Test
    fun aCopyCutShortByAKillIsNeverTakenForTheCopy() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        val part = File(phone.keptFirst.path + ".part")
        // The app is killed while it is keeping the copy: first with the file opened and
        // nothing in it yet, then with all of it written and not yet given its name.
        for (moment in listOf("opened", "written")) {
            phone.keeping = { if (it == moment) throw Killed() }
            assertTrue(runCatching { phone.step(server).exchange() }.exceptionOrNull() is Killed)
            // What it had written so far is under the other name. At the copy's own name
            // there is nothing: and so nothing was sent.
            assertTrue(moment, part.isFile)
            assertFalse(moment, phone.keptFirst.exists())
            assertTrue(moment, server.writes.isEmpty())
            assertFalse("nothing was marked as tried", phone.onDisk().contains("\"tried\": true"))
        }
        // Started again: what the kill left counts for nothing and is gone; the whole
        // record is kept before the write is made.
        phone.keeping = {}
        var keptWhenSent: String? = null
        server.gate = { what -> if (what == "write") keptWhenSent = phone.keptFirst.takeIf { it.isFile }?.readText() }
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(windows, keptWhenSent)
        assertEquals(windows, phone.keptFirst.readText())
        assertFalse(part.exists())
        // With the copy there, a file of that other name left by a later kill is cleared
        // too, and the copy is as it was.
        part.writeText("half")
        phone.pin("another")
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertFalse(part.exists())
        assertEquals(windows, phone.keptFirst.readText())
    }

    @Test
    fun theKeptCopyCountsAsKeptOnlyOnceItsFolderHasBeenSynced() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        // The copy is written and given its name; and then the folder can't be synced: a
        // power cut could still undo the naming. Nothing is sent.
        var synced = 0
        var failing = true
        phone.syncFolder = { synced++; if (failing) throw java.io.IOException("The folder couldn't be synced") }
        assertEquals(InStep.Outcome.FAILED, phone.step(server).exchange())
        assertTrue(server.writes.isEmpty())
        assertEquals(windows, phone.keptFirst.readText())
        assertEquals(1, synced)
        // Again, and still it can't: finding the file there is not enough. Nothing is sent.
        assertEquals(InStep.Outcome.FAILED, phone.step(server).exchange())
        assertTrue("a copy whose folder was never synced is not yet kept", server.writes.isEmpty())
        assertEquals(2, synced)
        // Once the folder syncs, the write is made.
        failing = false
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(3, synced)
        assertEquals(1, server.writes.size)
        assertEquals(windows, phone.keptFirst.readText())
    }

    @Test
    fun anEmptyRecordIsKeptAsAnEmptyFile() = runBlocking {
        // The playlist is there and empty (Navidrome leaves an empty comment out of its answers).
        val server = PretendServer().apply { put("a", null) }
        val phone = phone()
        phone.pin("mine")
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(listOf("mine"), record(server).pins)
        assertTrue(phone.keptFirst.isFile)
        assertEquals("", phone.keptFirst.readText())
        // And the next write does not keep this phone's own text as "the original".
        phone.pin("another")
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals("", phone.keptFirst.readText())
    }

    @Test
    fun ifTheCopyCannotBeKeptNothingIsSent() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        // A folder stands where the copy would go.
        File(phone.keptFirst, "in the way").mkdirs()
        assertEquals(InStep.Outcome.FAILED, phone.step(server).exchange())
        assertTrue(server.writes.isEmpty())
        assertEquals(windows, server.comment("a"))
        assertTrue(phone.notes.any { "copy of the shared record couldn't be kept" in it })
        // The change still waits, and still shows.
        assertEquals(listOf("p1", "p2", "mine"), phone.pins)
        // The folder gone, the copy is kept and the change sent.
        phone.keptFirst.deleteRecursively()
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(windows, phone.keptFirst.readText())
        assertEquals(listOf("p1", "p2", "mine"), record(server).pins)
    }

    // ---- steps 7.2 and 7.4: tried before it is sent, agreed only once the server answers -------

    @Test
    fun aWriteIsNotedAsTriedOnTheDiskBeforeItIsSentAndAsAgreedOnlyOnceTheServerAnswers() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        assertFalse(phone.onDisk().contains("\"tried\": true"))
        var triedWhenSent = false
        server.gate = { what -> if (what == "write") triedWhenSent = phone.onDisk().contains("\"tried\": true") }
        // The write reaches the server, and its answer never arrives.
        server.loseAnswers = 1
        assertEquals(InStep.Outcome.FAILED, phone.step(server).exchange())
        assertTrue("on the disk, as tried, before the request was made", triedWhenSent)
        assertEquals(listOf("p1", "p2", "mine"), record(server).pins)
        // Not agreed, and not forgotten: it still waits as tried, and still shows; after a
        // restart too.
        assertTrue(phone.onDisk().contains("\"tried\": true"))
        phone.log.close().join()
        val again = PretendPhone(File(folder.root, "phone"), "acct", scope)
        assertEquals(listOf("p1", "p2", "mine"), again.pins)
        // At the next exchange it is made again over its own result, which alters nothing:
        // no second write, and it is done with.
        server.gate = {}
        assertEquals(InStep.Outcome.DONE, again.step(server).exchange())
        assertEquals(1, server.writes.size)
        assertFalse(again.onDisk().contains("\"tried\": true"))
        assertEquals(listOf("p1", "p2", "mine"), again.pins)
    }

    // ---- step 7.3: each request that changes the server is asked about first --------------------

    @Test
    fun eachRequestThatChangesTheServerIsAskedAboutFirst() = runBlocking {
        // No playlist yet: the phone has something to say, so one is made and then filled.
        val server = PretendServer()
        val phone = phone()
        phone.pin("mine")
        var may = true
        // Sharing is switched off (or the account goes) while the playlist is being made.
        server.gate = { what -> if (what == "make") may = false }
        assertEquals(InStep.Outcome.NOT_NOW, phone.step(server, may = { may }).exchange())
        assertEquals(1, server.made.size)
        assertTrue("the record is not then written into it", server.writes.isEmpty())
        // Switched on again: the playlist is found, empty, and filled. None is made beside it.
        may = true
        server.gate = {}
        assertEquals(InStep.Outcome.DONE, phone.step(server, may = { may }).exchange())
        assertEquals(1, server.made.size)
        assertEquals(1, server.writes.size)
        assertEquals(listOf("mine"), record(server, server.made[0]).pins)
    }

    @Test
    fun aPinTakenBackWhileThePlaylistIsBeingMadeIsNotWrittenIntoIt() = runBlocking {
        // No playlist yet. The phone has a pin to say, so one is made; and while the server
        // is making it, the person takes the pin back.
        val server = PretendServer()
        val phone = phone()
        phone.pin("mine")
        server.gate = { what -> if (what == "make") phone.unpin("mine") }
        phone.step(server).exchange()
        // What goes into the new playlist is decided again, from what the phone holds once
        // it is there: the pin that was taken back is nowhere in it.
        assertEquals(1, server.made.size)
        assertFalse(server.comment(server.made[0]).orEmpty().contains("mine"))
        server.gate = {}
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertFalse(server.comment(server.made[0]).orEmpty().contains("mine"))
        assertEquals(1, server.made.size)
        assertTrue(phone.pins.isEmpty())
    }

    @Test
    fun makingThePlaylistSendsNothingOfThePersonsSoNothingIsMarkedOrKeptForIt() = runBlocking {
        // No sync playlist yet, and a pin waiting on the phone: one is made. While the server
        // is making it the person takes the pin back; and a PC, which had found none either,
        // makes one of its own (the one every device will use: the lower id) with that very
        // playlist pinned.
        val server = PretendServer()
        val phone = phone()
        phone.pin("mine")
        val pcs = """{"nexus_music_sync":1,"pins":["mine"],"pins_at":1794000000}"""
        server.gate = { what ->
            if (what == "make") {
                phone.unpin("mine")
                server.put("a", pcs)
            }
        }
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        // The phone never sent its pin, so there is nothing of its own to take back: the
        // PC's pin is the PC's, and stands, with the PC's time.
        assertTrue("nothing was written", server.writes.isEmpty())
        assertEquals("the PC's record, byte for byte", pcs, server.comment("a"))
        assertEquals(listOf("mine"), phone.pins)
        assertFalse("nothing of the phone's is marked as tried", phone.onDisk().contains("\"tried\": true"))
        // And nothing was kept as "the record as found": nothing has been written over.
        assertFalse(phone.keptFirst.exists())
        // The first write this version makes: the copy kept then is the text that write's
        // own decision read, the PC's, and not the nothing there was before any playlist.
        server.gate = {}
        phone.pin("another")
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(pcs, phone.keptFirst.readText())
        assertEquals(listOf("mine", "another"), record(server).pins)
    }

    @Test
    fun whatAnExchangeAppliesIsCheckedWhereItIsCommitted() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        // Taking in what the PCs shared waits its turn at the settings' file; and while it
        // waits, sharing is switched off. (Asked a moment before, the exchange had its
        // leave: only the commit itself can know.)
        var then: (() -> Unit)? = null
        phone.settings.waitingToCommit = { then?.also { then = null }?.invoke() }
        server.gate = { what -> if (what == "read") then = { phone.settings.update { it.copy(sync = false) } } }
        assertEquals(InStep.Outcome.NOT_NOW, phone.step(server).exchange())
        assertEquals("nothing of the PCs' was taken in while sharing was off", listOf("mine"), phone.pins)
        assertTrue(server.writes.isEmpty())
        // Switched on again. This time it is the note that the server took the write that
        // waits its turn, and sharing goes off and straight on again while it waits: the
        // exchange that was on its way has lost its leave, and notes nothing.
        phone.settings.update { it.copy(sync = true) }
        server.gate = { what ->
            if (what == "write") then = {
                phone.settings.update { it.copy(sync = false) }
                phone.settings.update { it.copy(sync = true) }
            }
        }
        assertEquals(InStep.Outcome.NOT_NOW, phone.step(server).exchange())
        assertEquals(1, server.writes.size)
        assertTrue("the pin stays as tried", phone.onDisk().contains("\"tried\": true"))
        // The next exchange makes it again over its own result, and that is noted.
        server.gate = {}
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(1, server.writes.size)
        assertFalse(phone.onDisk().contains("\"tried\": true"))
    }

    @Test
    fun sharingSwitchedOffAndOnAgainDoesNotGiveAnExchangeBegunBeforeItsLeaveBack() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        // While the server is being asked, sharing is switched off, and on again (in the
        // settings themselves, which count each switching off). The exchange that was on
        // its way was let go by the first, and stays let go.
        server.gate = { what ->
            if (what == "read") {
                phone.settings.update { it.copy(sync = false) }
                phone.settings.update { it.copy(sync = true) }
            }
        }
        assertEquals(InStep.Outcome.NOT_NOW, phone.step(server).exchange())
        assertTrue(server.writes.isEmpty())
        assertEquals("nothing of it was taken in", listOf("mine"), phone.pins)
        // One begun since has its own.
        server.gate = {}
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(listOf("p1", "p2", "mine"), phone.pins)
    }

    @Test
    fun anExchangeNoLongerAllowedTakesNothingInAndNotesNothing() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        // Sharing goes off (or the account) once the answers are in hand and it has been
        // asked about once more, as the contract has it: while the phone is keeping the
        // plays that came, say.
        var left = -1
        server.gate = { what -> if (what == "read") left = 1 }
        assertEquals(InStep.Outcome.NOT_NOW, phone.step(server, may = { left < 0 || left-- > 0 }).exchange())
        assertEquals("nothing of it was taken in", listOf("mine"), phone.pins)
        assertTrue(phone.history.state.value.isEmpty())
        assertTrue(server.writes.isEmpty())
        // And off while the write is with the server: the server has it, and the phone
        // notes nothing from an exchange it has let go. The pin stays as tried.
        var on = true
        server.gate = { what -> if (what == "write") on = false }
        assertEquals(InStep.Outcome.NOT_NOW, phone.step(server, may = { on }).exchange())
        assertEquals(1, server.writes.size)
        assertTrue(phone.onDisk().contains("\"tried\": true"))
        // On again: made again over its own result, which alters nothing and writes nothing.
        on = true
        server.gate = {}
        assertEquals(InStep.Outcome.DONE, phone.step(server, may = { on }).exchange())
        assertEquals(1, server.writes.size)
        assertFalse(phone.onDisk().contains("\"tried\": true"))
    }

    // ---- one at a time, and still on its way until it has answered ------------------------------

    @Test
    fun anExchangeLetGoIsStillOnItsWayUntilItsWriteHasAnswered() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        server.gate = { what ->
            if (what == "write") {
                reached.complete(Unit)
                release.await()
            }
        }
        // The exchange runs for an account that is then signed out: whatever asked for it
        // is cancelled while its write is on its way.
        val leaving = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val first = InStep(server, phone.shared, username = "tester", account = "one-account", may = { true }, scope = leaving, clock = { PRETEND_NOW }, pause = {})
        val running = leaving.async { first.exchange() }
        reached.await()
        leaving.cancel()
        // Signed straight back in: a second exchange for the same account does not run
        // across the first's write. (It would read the record from before that write.)
        val second = InStep(server, phone.shared, username = "tester", account = "one-account", may = { true }, scope = scope, clock = { PRETEND_NOW }, pause = {})
        server.gate = { what -> if (what == "write") release.await() }
        assertEquals(InStep.Outcome.BUSY, second.exchange())
        assertEquals(1, server.listed)
        // The first write is answered: it was not abandoned half-way, and the server has
        // it. But the exchange had been let go, and nothing of it is noted on the phone:
        // the pin stays as tried.
        release.complete(Unit)
        running.join()
        assertEquals(listOf("p1", "p2", "mine"), record(server).pins)
        assertTrue(phone.onDisk().contains("\"tried\": true"))
        // Now the next may run. It makes the pin again over its own result, which alters
        // nothing and writes nothing, and that is noted.
        assertEquals(InStep.Outcome.DONE, second.exchange())
        assertEquals(1, server.writes.size)
        assertFalse(phone.onDisk().contains("\"tried\": true"))
    }

    @Test
    fun aSecondExchangeWaitsForNothingAndAnotherFollowsTheFirst() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        val step = phone.step(server)
        var second: InStep.Outcome? = null
        var asked = false
        server.gate = { what ->
            if (what == "read" && !asked) {
                asked = true
                second = step.exchange()
            }
        }
        assertEquals(InStep.Outcome.DONE, step.exchange())
        assertEquals(InStep.Outcome.BUSY, second)
        // The one that was asked for meanwhile has followed (its wait is nothing here).
        assertEquals(2, server.listed)
    }

    // ---- the clock -------------------------------------------------------------------------------

    @Test
    fun aClockNobodyHasMeasuredYetIsNotAClockThatIsRight() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        // Before any answer has come from the server in this run, nothing is known of it.
        val step = phone.step(server)
        assertEquals(InStep.ClockIs.UNMEASURED, step.clockIs.value)
        assertEquals(InStep.Outcome.DONE, step.exchange())
        assertEquals(InStep.ClockIs.RIGHT, step.clockIs.value)
        // An hour out, by the server's own answers.
        val wrong = phone.step(server, clock = { PRETEND_NOW + 3_600 })
        assertEquals(InStep.ClockIs.UNMEASURED, wrong.clockIs.value)
        assertEquals(InStep.Outcome.CLOCK_WRONG, wrong.exchange())
        assertEquals(InStep.ClockIs.WRONG, wrong.clockIs.value)
        // A server that gives no date: there is nothing to compare with, and the phone's is
        // taken to be right, as the core has it. That is known, not assumed.
        server.time = null
        val undated = phone.step(server, clock = { PRETEND_NOW + 3_600 })
        assertEquals(InStep.Outcome.DONE, undated.exchange())
        assertEquals(InStep.ClockIs.RIGHT, undated.clockIs.value)
    }

    @Test
    fun aPhoneWhoseClockDisagreesWithTheServersTakesInAndSharesNothing() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        phone.pin("mine")
        val fast = phone.step(server, clock = { PRETEND_NOW + 3_600 })
        assertEquals(InStep.Outcome.CLOCK_WRONG, fast.exchange())
        assertTrue(fast.clockWrong.value)
        assertTrue(server.writes.isEmpty())
        assertEquals(windows, server.comment("a"))
        // What the PC has was taken in; what was changed here still waits, and shows.
        assertEquals(listOf("p1", "p2", "mine"), phone.pins)
        assertTrue(phone.notes.any { "clock" in it })
        // The clocks agree again: it goes.
        val right = phone.step(server)
        assertEquals(InStep.Outcome.DONE, right.exchange())
        assertFalse(right.clockWrong.value)
        assertEquals(listOf("p1", "p2", "mine"), record(server).pins)
    }

    // ---- what the server said, and did not say ---------------------------------------------------

    @Test
    fun aPcWritingBetweenThePhonesTwoReadsCostsOneMoreAskingAndNoLine() = runBlocking {
        val phone = phone()
        val before = """{"nexus_music_sync":1,"pins":["p1"],"pins_at":1794000000}"""
        val after = """{"nexus_music_sync":1,"pins":["p1","p2"],"pins_at":1794000050}"""
        val server = PretendServer().apply { put("a", before) }
        // A PC writes after the list of playlists has been read, and before the playlist
        // itself is: the two answers disagree about what is in it. That is no fault.
        var writes = 1
        server.gate = { what -> if (what == "read" && writes-- > 0) server.put("a", after) }
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        // Asked once more straight away, and what the PC wrote is here: not a period later.
        assertEquals(2 to 2, server.listed to server.reads)
        assertEquals(listOf("p1", "p2"), phone.pins)
        assertTrue(phone.notes.toString(), phone.notes.none { "disagree" in it })

        // Answers that disagree a second time running stop the exchange, and are said: once.
        // Nothing was read from them and nothing written, and there is no third asking.
        val other = phone("other")
        val stuck = PretendServer().apply { put("a", before) }
        var count = 0
        stuck.gate = { what -> if (what == "read") stuck.put("a", """{"nexus_music_sync":1,"pins":["q${count++}"],"pins_at":1794000050}""") }
        assertEquals(InStep.Outcome.NOT_STATED, other.step(stuck).exchange())
        assertEquals(2 to 2, stuck.listed to stuck.reads)
        assertEquals(1, other.notes.count { "disagree" in it })
        assertTrue(stuck.writes.isEmpty() && other.pins.isEmpty())
    }

    @Test
    fun whatTheCoreStopsAtIsLeftExactlyAsItIsAndSaidInDiagnostics() = runBlocking {
        val phone = phone()
        phone.pin("mine")
        // Somebody's note in the comment: not a record.
        val server = PretendServer().apply { put("a", "do not delete: my notes") }
        assertEquals(InStep.Outcome.UNREADABLE, phone.step(server).exchange())
        assertEquals("do not delete: my notes", server.comment("a"))
        // The server left out whose the playlist is: it may be anybody's.
        val quiet = PretendServer().apply { put("a", null, by = null) }
        assertEquals(InStep.Outcome.NOT_STATED, phone.step(quiet).exchange())
        assertTrue(quiet.writes.isEmpty() && quiet.made.isEmpty())
        // A record from a later layout: read, and not written.
        val later = PretendServer().apply { put("a", """{"nexus_music_sync":2,"pins":["p1"],"pins_at":1700000000}""") }
        assertEquals(InStep.Outcome.NEWER_LAYOUT, phone.step(later).exchange())
        assertTrue(later.writes.isEmpty())
        assertEquals(listOf("p1", "mine"), phone.pins)
        assertTrue(phone.notes.any { "isn't the shared record" in it } && phone.notes.any { "didn't say whose" in it } && phone.notes.any { "newer version" in it })
        // Nothing of any of them names an account, an address or what is in the record.
        assertTrue(phone.notes.none { "tester" in it || "p1" in it })
    }

    @Test
    fun aPhoneWithNothingToSayMakesNoRecordAndFillsNoEmptyOne() = runBlocking {
        val none = PretendServer()
        val phone = phone()
        assertEquals(InStep.Outcome.DONE, phone.step(none).exchange())
        assertTrue(none.made.isEmpty() && none.writes.isEmpty())
        val empty = PretendServer().apply { put("a", null) }
        assertEquals(InStep.Outcome.DONE, phone.step(empty).exchange())
        assertTrue(empty.writes.isEmpty())
    }

    // ---- what the phone may say, and what it shows -------------------------------------------------

    @Test
    fun whatOnlyThePhoneHasIsNotShared() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        // A list the Windows app doesn't have, an order it has no number for.
        phone.does(Chosen.Did.Shuffle("download:album:x", true))
        phone.does(Chosen.Did.Sort("playlist:p9", 7, false))
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertTrue(server.writes.isEmpty())
        assertEquals(windows, server.comment("a"))
        // They are still the phone's own.
        assertTrue(phone.settings.value.lists.getValue("download:album:x").shuffle)
        assertEquals(7, phone.settings.value.lists.getValue("playlist:p9").sort)
    }

    @Test
    fun anOrderOnlyThePhoneOffersTakesBackTheSharedSortStillWaitingForThatList() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        // Offline, the person picks a sort the PCs have too for the playlist, and then one
        // only the phone offers. The first is no longer what the phone shows, or wants.
        phone.does(Chosen.Did.Sort("playlist:p1", 2, false))
        phone.does(Chosen.Did.Sort("playlist:p1", 7, true))
        assertEquals(7, phone.settings.value.lists.getValue("playlist:p1").sort)
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertTrue("the sort that was taken back is not sent to the PCs", server.writes.isEmpty())
        assertEquals(windows, server.comment("a"))
        assertEquals(7, phone.settings.value.lists.getValue("playlist:p1").sort)
    }

    @Test
    fun anOrderOnlyThePhoneOffersGivesWayToTheFirstSortThatArrivesForAListNobodyHadChosen() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        // Liked songs: no device has chosen anything for it. The phone's own order.
        phone.does(Chosen.Did.Sort("liked", 8, false))
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(8, phone.settings.value.lists.getValue("liked").sort)
        // A PC shuffles it: the phone's order stays.
        val pc = record(server)
        server.put("a", SharedText.write(pc.copy(lists = pc.lists + ("liked" to SharedPrefs(shuffle = true, at = 1_794_000_000)))))
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(8 to true, phone.settings.value.lists.getValue("liked").let { it.sort to it.shuffle })
        // Another list nobody had chosen for, where the first thing to arrive is a sort
        // chosen on a PC: that takes the place of the phone's own.
        phone.does(Chosen.Did.Sort("songs", 9, true))
        server.put("a", SharedText.write(record(server).let { it.copy(lists = it.lists + ("songs" to SharedPrefs(sort = 1, sortChosen = true, at = 1_794_000_200))) }))
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(1 to false, phone.settings.value.lists.getValue("songs").let { it.sort to it.descending })
    }

    @Test
    fun anOrderOnlyThePhoneOffersIsNotDisplacedByAShuffleAloneButIsByALaterSort() = runBlocking {
        val server = PretendServer().apply { put("a", windows) }
        val phone = phone()
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        // The list has the PC's choices (sort 3, shuffled). The person picks an order only
        // the phone offers for it.
        phone.does(Chosen.Did.Sort("playlist:p1", 7, false))
        assertEquals(7, phone.settings.value.lists.getValue("playlist:p1").sort)
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertTrue("an order the Windows app has no number for is never written", server.writes.isEmpty())
        // On a PC, later, the list's shuffle is switched off: its choices change, its order
        // does not.
        val pc = record(server)
        server.put("a", SharedText.write(pc.copy(lists = mapOf("playlist:p1" to pc.lists.getValue("playlist:p1").copy(shuffle = false, at = 1_794_000_000)))))
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        val shown = phone.settings.value.lists.getValue("playlist:p1")
        assertFalse(shown.shuffle)
        assertEquals("the phone's own order stays", 7, shown.sort)
        // Then a sort is chosen on the PC: that one takes its place.
        server.put("a", SharedText.write(pc.copy(lists = mapOf("playlist:p1" to SharedPrefs(shuffle = false, sort = 2, descending = false, sortChosen = true, at = 1_794_000_100)))))
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        assertEquals(2, phone.settings.value.lists.getValue("playlist:p1").sort)
        // After a restart too.
        phone.log.close().join()
        assertEquals(2, PretendPhone(File(folder.root, "phone"), "acct", scope).settings.value.lists.getValue("playlist:p1").sort)
    }

    @Test
    fun nothingChosenUnderOneAccountIsSharedIntoAnothersRecord() = runBlocking {
        val root = File(folder.root, "two")
        val one = PretendPhone(root, "one", scope)
        one.pin("ones-own")
        one.stop()
        // Another account is signed in on the same phone.
        val other = PretendPhone(root, "other", scope)
        assertTrue(other.pins.isEmpty())
        val theirs = PretendServer().apply { put("b", null) }
        assertEquals(InStep.Outcome.DONE, other.step(theirs).exchange())
        assertTrue(theirs.writes.isEmpty())
        other.pin("the-others")
        assertEquals(InStep.Outcome.DONE, other.step(theirs).exchange())
        assertEquals(listOf("the-others"), record(theirs, "b").pins)
        other.stop()
        // Back as the first: its pin is as it was, still waiting, and goes into its own record.
        val back = PretendPhone(root, "one", scope)
        assertEquals(listOf("ones-own"), back.pins)
        val mine = PretendServer().apply { put("a", windows) }
        assertEquals(InStep.Outcome.DONE, back.step(mine).exchange())
        assertEquals(listOf("p1", "p2", "ones-own"), record(mine).pins)
    }

    @Test
    fun aChoiceBelongsToTheSignInItWasMadeUnder() = runBlocking {
        // A pin tapped under one account, with the phone busy; before it is carried out,
        // another account has been taken on. It is not made under that other account: not
        // shown among its pins, and never sent into its record.
        val root = File(folder.root, "two").apply { mkdirs() }
        val first = PretendPhone(root, "a", scope)
        first.pin("as-own")
        first.stop()
        val second = PretendPhone(root, "b", scope)
        assertEquals("b", second.settings.value.sharedFor)
        assertTrue(second.does(Chosen.Did.Pin("tapped-under-a", true), under = "a"))
        assertTrue(second.does(Chosen.Did.Theme("Rose"), under = "a"))
        assertFalse("tapped-under-a" in second.pins)
        assertFalse(second.onDisk().contains("tapped-under-a"))
        assertTrue(second.settings.value.theme != "Rose")
        assertTrue(second.notes.any { "another account" in it })
        val server = PretendServer()
        assertEquals(InStep.Outcome.DONE, second.step(server).exchange())
        assertTrue("b had nothing to say", server.made.isEmpty() && server.writes.isEmpty())
        // What b itself does is b's.
        second.pin("bs-own")
        assertEquals(InStep.Outcome.DONE, second.step(server).exchange())
        assertEquals(listOf("bs-own"), SharedText.read(server.comment(server.made.single())!!)!!.pins)
    }

    @Test
    fun ifOneAccountsChoicesCannotBePutAwayTheNextIsNotTakenOnAndNothingIsLost() = runBlocking {
        val root = File(folder.root, "stuck").apply { mkdirs() }
        val first = PretendPhone(root, "a", scope)
        first.pin("as-own")
        first.stop()
        val store = SettingsStore.open(File(root, "settings.json"), scope, Dispatchers.Unconfined)
        // Where a's choices would be put away, the disk won't take them.
        val away = File(root, "accounts/a/in-step.json")
        away.mkdirs()
        val notes = ArrayList<String>()
        assertFalse(Belongs.takeOn(store, "b", { File(root, "accounts/$it") }) { notes += it })
        // The settings are a's still, with what a had waiting.
        assertEquals("a", store.value.sharedFor)
        assertEquals(listOf("as-own"), store.value.pinnedPlaylists)
        assertTrue(store.value.choices.toString().contains("as-own"))
        assertTrue(notes.any { "couldn't be put away" in it })
        // Once it can be: b is taken on, with nothing of a's; and a, signing in again,
        // finds its pin still waiting to be shared.
        away.delete()
        assertTrue(Belongs.takeOn(store, "b", { File(root, "accounts/$it") }))
        assertEquals("b" to emptyList<String>(), store.value.let { it.sharedFor to it.pinnedPlaylists })
        assertTrue(Belongs.takeOn(store, "a", { File(root, "accounts/$it") }))
        assertEquals(listOf("as-own"), store.value.pinnedPlaylists)
        assertTrue(store.value.choices.toString().contains("as-own"))
        // And an account whose own put-away choices can't be read is not taken on either:
        // they are not taken for none, to be written over at the next change of account.
        File(root, "accounts/b/in-step.json").let { it.delete(); it.mkdirs() }
        assertFalse(Belongs.takeOn(store, "b", { File(root, "accounts/$it") }) { notes += it })
        assertEquals("a", store.value.sharedFor)
    }

    // ---- the upgrade from the build before the shared core ----------------------------------------

    @Test
    fun aPhoneFromTheBuildBeforeTheSharedCoreKeepsWhatItHadAgreedAndThePinsThatWereWaiting() = runBlocking {
        // Settings as the build before the shared core wrote them, from a phone on which
        // that build had exchanged (none released did: 0.4.0 had it switched off, and its
        // own files are UpgradeTest's): what it showed, the pins it had agreed with the
        // server, with the record's time, and the changes still waiting.
        val root = File(folder.root, "upgraded").apply { mkdirs() }
        File(root, "settings.json").writeText(
            """{"server":"https://music.example.org","username":"tester","pinned_playlists":["p9","mine"],"theme":"Ocean",
               "lists":{"liked":{"shuffle":true,"sort":0,"descending":false,"sort_chosen":false,"at":1790000000}},
               "agreed":{"pins":["p9"],"pins_at":1690000000,"theme":"","theme_at":0,"lists":{}},
               "waiting":[{"what":"pin","key":"mine"},{"what":"shuffle","key":"liked","on":true},{"what":"theme","key":"Ocean"}],
               "step_mark":1,"shared_for":"acct"}""",
        )
        val phone = PretendPhone(root, "acct", scope)
        // Shown as it was, and now kept as the core keeps it.
        assertEquals(listOf("p9", "mine"), phone.pins)
        assertEquals("Ocean", phone.settings.value.theme)
        assertNotNull(phone.settings.value.choices)
        assertEquals(Belongs.MARK, phone.settings.value.stepMark)
        assertTrue(phone.settings.value.waiting.isEmpty())
        // Its first exchange, with a PC's record: the PC's pins are the newer and stand, and
        // the pin that was waiting is made on top of them. The theme and the shuffle that
        // were waiting had never been agreed with anyone: they are offered as chosen long
        // ago, so the PC's theme stands, and the shuffle of a list the PC has said nothing
        // about goes in with that time.
        val server = PretendServer().apply { put("a", windows) }
        assertEquals(InStep.Outcome.DONE, phone.step(server).exchange())
        val now = record(server)
        assertEquals(listOf("p1", "p2", "mine"), now.pins)
        assertEquals("Ember" to 1_700_000_100L, now.theme to now.themeAt)
        assertEquals(SharedPrefs(shuffle = true, at = 1), now.lists.getValue("liked"))
        assertEquals("Ember", phone.settings.value.theme)
        // Nothing else of the PC's was touched.
        assertEquals(SharedText.read(windows)!!.added, now.added)
        assertEquals(SharedText.read(windows)!!.lists.getValue("playlist:p1"), now.lists.getValue("playlist:p1"))
        assertEquals(windows, phone.keptFirst.readText())
    }

    // ---- what goes to the core of the phone's log ----------------------------------------------------

    @Test
    fun everyPlayThatCouldBeAmongTheNewestIsOfferedHoweverTheLogIsOrdered() = runBlocking {
        val phone = phone()
        // 600 plays a second apart, the newer half of them first in the log (plays taken in
        // from other devices go on the end, whenever they were made), and two more at the
        // very second of the 500th newest.
        fun play(n: Int) = Play("s$n", 1_000_000L + n)
        val tied = listOf(Play("t1", play(100).at), Play("t2", play(100).at))
        phone.log.absorb((300 until 600).map { play(it).song to play(it).at }, listOf(Triple("s303", play(303).at, "playlist:p")))
        phone.log.absorb(((0 until 300).map(::play) + tied).map { it.song to it.at }, listOf(Triple("s3", play(3).at, "playlist:q")))
        assertEquals(602, phone.log.state.value.size)
        val (offered, sources) = PhoneShared.newest(phone.log.state.value)
        // Every play at least as new as the 500th newest: the 499 after it, and all three
        // of that second (which 500 of them are shared is the core's to say).
        assertEquals(((100 until 600).map(::play) + tied).toSet(), offered.toSet())
        assertEquals("each once", 502, offered.size)
        assertEquals("only the sources of plays that are offered", listOf(PlayFrom("s303", play(303).at, "playlist:p")), sources)
        // A short log is offered whole.
        val short = phone("short")
        short.log.absorb(listOf("a" to 5L, "b" to 3L), emptyList())
        assertEquals(setOf(Play("a", 5), Play("b", 3)), PhoneShared.newest(short.log.state.value).first.toSet())
    }

    @Test
    fun aCheckedWriteOfTheSettingsIsOnTheDiskBeforeItShowsOrIsNotMade() = runBlocking {
        val file = File(folder.root, "checked/settings.json").apply { parentFile.mkdirs() }
        val store = SettingsStore.open(file, scope, Dispatchers.Unconfined)
        assertTrue(store.commit { it.copy(deviceId = "feedf00d") })
        assertTrue(file.readText().contains("feedf00d"))
        assertEquals("feedf00d", store.value.deviceId)
        // The file can't be written: nothing changes, here or on the disk, and it says so.
        file.delete()
        file.mkdirs()
        assertFalse(store.commit { it.copy(deviceId = "0badc0de") })
        assertEquals("feedf00d", store.value.deviceId)
        assertTrue(store.saveFailed.value)
    }
}
