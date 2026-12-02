package org.medianexus.music.ui.downloads

import org.junit.Assert.assertEquals
import org.junit.Test
import org.medianexus.music.net.Song

class DownloadedRowKeysTest {
    @Test
    fun songIdsCannotCollideWithPageItemsOrWithAnOccurrence() {
        val tracks = listOf("hero", "a", "a", "a#2").map { Song(id = it) }
        val keys = downloadedRowKeys(tracks)
        val pageItems = listOf("hero", "actions", "end")
        assertEquals(keys.size + pageItems.size, (keys.toList() + pageItems).toSet().size)
        val moved = downloadedRowKeys(listOf(tracks[3]) + tracks.take(3))
        assertEquals(keys[3], moved[0])
        assertEquals(keys.take(3), moved.drop(1))
    }
}
