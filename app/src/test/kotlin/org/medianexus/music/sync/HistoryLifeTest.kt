package org.medianexus.music.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.net.Song
import org.medianexus.music.store.PlayLog
import org.medianexus.music.store.RecentlyPlayed

class HistoryLifeTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun aNewLifeErasesBothLocalStoresAndCannotReadmitTheOfflineLife() = runBlocking {
        val file = folder.root.resolve("history.json")
        val logFile = folder.root.resolve("plays.log")
        val stamp = folder.root.resolve("history.life")
        val history = RecentlyPlayed(file, this, Dispatchers.IO)
        val log = PlayLog(logFile)
        history.open()
        log.open()
        history.played(Song(id = "old", title = "Old song"))
        log.add("old", 100)
        val life = HistoryLife(stamp) { history.erase() && log.erase() }

        assertTrue(life.accept(0uL))
        assertEquals(listOf("old"), history.state.value.map { it.song.id })
        assertTrue(life.accept(1uL))
        assertTrue(history.state.value.isEmpty())
        assertEquals(0, log.state.value.size)
        assertFalse(file.exists())
        assertFalse(logFile.exists())
        assertFalse(HistoryLife(stamp) { error("An older life cannot erase the new one") }.accept(0uL))
        assertTrue(HistoryLife(stamp) { error("An unchanged life need not erase anything") }.accept(1uL))
        log.close().join()
    }

    @Test
    fun anEmptyProfileAdoptsTheFirstKnownLifeWithoutErasingNewPlays() = runBlocking {
        val stamp = folder.root.resolve("history.life")
        val life = HistoryLife(stamp, initiallyEmpty = true) { error("No earlier history") }
        assertTrue(life.accept(5uL))
        assertEquals("5", stamp.readText())
    }

    @Test
    fun failedErasureCannotAdmitTheFallbackAndIsRetried() = runBlocking {
        val stamp = folder.root.resolve("history.life")
        var erased = false
        val life = HistoryLife(stamp) { erased }
        assertFalse(life.accept(1uL))
        assertFalse(stamp.exists())
        erased = true
        assertTrue(life.accept(1uL))
        assertEquals("1", stamp.readText())
    }
}
