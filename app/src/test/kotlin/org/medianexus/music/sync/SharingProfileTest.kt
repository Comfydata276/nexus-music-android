package org.medianexus.music.sync

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.AppSession
import org.medianexus.music.nexus.SharingSession
import org.medianexus.music.store.Added
import org.medianexus.music.store.writeAtomically

class SharingProfileTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun onlyTheVerifiedCapableSessionForThisPersonCanExchangeInALiveBuild() {
        val owner = buildJsonObject { put("backend", "fixture"); put("account", "ada") }
        val capable = SharingSession(AppSession(AppScope(owner), offline = false, verified = true), true, owner)
        val person = capable.person
        assertTrue(legacySharingAllowed(person, capable, needsLive = true))
        assertFalse(legacySharingAllowed(person, null, needsLive = true))
        assertFalse(legacySharingAllowed(person, capable.copy(capable = false), needsLive = true))
        assertFalse(legacySharingAllowed(person, capable.copy(app = capable.app.copy(verified = false)), needsLive = true))
        assertFalse(legacySharingAllowed(person, capable.copy(app = capable.app.copy(offline = true)), needsLive = true))
        assertFalse(legacySharingAllowed("other", capable, needsLive = true))
    }

    @Test
    fun theDurableSeedFencesBothLegacyWorkersAcrossRestart() = runBlocking {
        val path = folder.root.resolve("record.json")
        val profile = SharingProfile(path)
        assertTrue(profile.admitLegacy())

        val draining = CompletableDeferred<Unit>()
        val drained = CompletableDeferred<Unit>()
        val transition = async {
            profile.cutOver(
                drain = { draining.complete(Unit); drained.await() },
                seed = { writeAtomically(path, "{}".toByteArray(), durable = true); true },
            )
        }
        draining.await()
        assertFalse(profile.admitLegacy())
        assertFalse(path.exists())
        assertFalse(profile.cutOver)
        drained.complete(Unit)
        assertTrue(transition.await())
        assertTrue(profile.cutOver)
        assertFalse(SharingProfile(path).admitLegacy())
    }

    @Test
    fun aRefusedSeedKeepsReleasedAdmissionAndItsReasonAcrossRestart() = runBlocking {
        val path = folder.root.resolve("record.json")
        val profile = SharingProfile(path)
        val words = "One choice on this phone is too large for the shared record."
        assertFalse(profile.cutOver(drain = {}, seed = {
            profile.rememberRefusal(words)
            false
        }))
        assertTrue(profile.admitLegacy())
        assertFalse(path.exists())

        val restarted = SharingProfile(path)
        assertTrue(restarted.admitLegacy())
        assertEquals(words, restarted.seedRefusal.value)
        assertFalse(restarted.cutOver)
    }
    @Test
    fun enablingSharingOrReturningOnlineStartsAgainWithTheSameSession() {
        val owner = buildJsonObject { put("backend", "fixture"); put("account", "ada") }
        val session = SharingSession(AppSession(AppScope(owner), offline = false, verified = true), true, owner)
        val attempts = SharingAttempts()

        assertFalse(attempts.changed(session, enabled = false, offs = 4, offline = false))
        assertTrue(attempts.changed(session, enabled = true, offs = 4, offline = false))
        assertFalse(attempts.changed(session, enabled = true, offs = 4, offline = false))
        assertFalse(attempts.changed(session, enabled = true, offs = 4, offline = true))
        assertTrue(attempts.changed(session, enabled = true, offs = 4, offline = false))
    }

    @Test
    fun abandonedDrainDropsItsDateIntentsAndKeepsTheLocalNotes() = runBlocking {
        val profile = SharingProfile(folder.root.resolve("record.json"))
        val file = folder.root.resolve("playlist-added.json")
        val added = Added(file, null, Dispatchers.IO, sharing = { profile.capturesDates })
        var reopened = false
        assertFalse(profile.cutOver(
            drain = {
                added.create("list", listOf("song"), 1_800_000_000)
                assertEquals(1, added.pendingDates().size)
            },
            before = added::discardSharingDates,
            abandoned = {
                added.discardSharingDates()
                reopened = profile.mayScheduleLegacy
            },
            seed = { false },
        ))
        val restarted = Added(file, null, Dispatchers.IO)
        assertTrue(reopened)
        assertTrue(restarted.pendingDates().isEmpty())
        assertEquals(listOf(1_800_000_000L), restarted.seedNotes()?.get("list")?.get("song")?.times)
    }

    @Test
    fun anUnreadableCheckpointBlocksSharingAndFencesTheReleasedRoute() = runBlocking {
        val path = folder.root.resolve("record.json")
        val bytes = "{broken"
        path.writeText(bytes)
        val profile = SharingProfile(path)
        profile.open()
        assertTrue(runCatching { profile.record.keptOwner { true } }.exceptionOrNull() is IOException)
        assertTrue(profile.blocked.value)
        assertFalse(profile.admitLegacy())
        assertEquals(bytes, path.readText())
    }

}
