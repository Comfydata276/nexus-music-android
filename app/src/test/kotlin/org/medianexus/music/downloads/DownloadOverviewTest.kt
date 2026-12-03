package org.medianexus.music.downloads

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test
import org.medianexus.music.net.Song
import org.medianexus.music.ui.downloads.DownloadsView

class DownloadOverviewTest {
    @Test
    fun indexedGroupsMatchTheExistingProjectionThroughSongAndWishChanges() {
        val index = DownloadOverviewIndex()
        val random = Random(51)
        val normalWishes = listOf(
            DownloadedList("playlist:p2", "Evening", songs = listOf("s1", "s3", "s1")),
            DownloadedList("playlist:p1", "Evening", songs = listOf("s5", "s2", "s1")),
            DownloadedList("liked", "Liked", songs = listOf("s5", "s0", "s2")),
            DownloadedList("album:a1", "Album kept whole", songs = listOf("s7", "s3", "s7", "s1")),
        )
        var before = Catalogue.Snapshot()
        var songs = SongMap<Downloaded>()
        var wishes = normalWishes
        repeat(500) { step ->
            val id = "s${random.nextInt(12)}"
            val old = before
            val oldExpected = view(old.copy(overview = null))
            if (step % 19 == 0) wishes = normalWishes.shuffled(random).take(random.nextInt(normalWishes.size + 1))
            songs = if (random.nextInt(3) == 0) songs.remove(id) else {
                val song = Song(
                    id = id,
                    title = "Song $id",
                    albumId = "a${random.nextInt(3)}",
                    album = "Same name",
                    track = random.nextInt(5),
                    discNumber = random.nextInt(3),
                    coverArt = if (random.nextBoolean()) "cover-$id" else "",
                )
                songs.remove(id).put(id, Downloaded(song, "$id.mp3", random.nextLong(20), random.nextLong(4), "mp3"))
            }
            val groups = index.update(before, songs, wishes, listOf(id))
            before = Catalogue.Snapshot(songs, wishes, overview = groups)
            assertEquals("projection at $step", view(before.copy(overview = null)), view(before))
            assertEquals("previous snapshot at $step", oldExpected, view(old))
        }
    }

    private fun view(snapshot: Catalogue.Snapshot): DownloadsView = DownloadsView.of(
        DownloadsState(downloaded = snapshot.songs, collections = snapshot.collections, overview = snapshot.overview),
        "Favourites",
    )
}
