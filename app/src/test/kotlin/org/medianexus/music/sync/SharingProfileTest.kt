package org.medianexus.music.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.store.writeAtomically

class SharingProfileTest {
    @get:Rule val folder = TemporaryFolder()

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
}
