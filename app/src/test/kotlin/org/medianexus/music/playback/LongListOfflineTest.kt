package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.medianexus.music.net.Song

/** A long list played offline (P29): only what is on the phone plays, each song at its place
 *  in the whole list, from Play all, Shuffle or a song chosen deep in it. */
class LongListOfflineTest {
    private fun songs(count: Int) = List(count) { Song(id = "s$it", title = "Song $it", artist = "Artist", album = "Album", duration = 200) }

    @Test
    fun playAllOfTwoThousandPlaysWhatIsDownloadedInOrderFromTheFirstThatPlays() {
        val all = songs(2_000)
        // Every third song downloaded, and not the first.
        val here: (Song) -> Boolean = { it.id.removePrefix("s").toInt() % 3 == 1 }
        val cut = playableFrom(all, 0, chosen = false, here)!!
        assertEquals(667, cut.songs.size)
        assertEquals(0, cut.start)
        assertEquals("s1", cut.songs[0].id)
        // Each at its place in the whole list.
        assertEquals((1 until 2_000 step 3).toList(), cut.origins)
    }

    @Test
    fun aSongChosenPastTwoHundredPlaysFromItAndOneNotOnThePhoneStartsNothing() {
        for (count in listOf(223, 500, 2_000)) {
            val all = songs(count)
            val here: (Song) -> Boolean = { it.id.removePrefix("s").toInt() % 2 == 0 }
            val at = count - 1 - (count - 1) % 2
            val from = playableFrom(all, at, chosen = true, here)!!
            assertEquals("$count", all[at].id, from.songs[from.start].id)
            assertEquals((count + 1) / 2, from.songs.size)
            assertNull(playableFrom(all, at - 1, chosen = true, here))
        }
    }

    @Test
    fun nothingOnThePhonePlaysNothing() {
        assertNull(playableFrom(songs(500), 0, chosen = false) { false })
    }
}
