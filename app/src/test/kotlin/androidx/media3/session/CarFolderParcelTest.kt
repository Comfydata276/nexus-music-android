package androidx.media3.session

import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.medianexus.music.playback.CarEntry
import org.medianexus.music.playback.CarFolders
import org.medianexus.music.playback.CarIds
import org.medianexus.music.playback.CarMedia
import org.medianexus.music.playback.CarNode
import org.medianexus.music.playback.ListRef
import org.robolectric.RobolectricTestRunner

/**
 * The car's folders as Media3 really hands them to a car (P29, its review's 6): each item made
 * by the app ([CarMedia.item]), turned into the legacy browser item Media3 sends
 * ([LegacyConversions.convertToBrowserItem]), and cut by Media3's own
 * [MediaUtils.truncateListBySize] at 256 KiB. Whatever [CarFolders] says fits must come through
 * whole, with room to spare, for long and non-Latin titles too. (In Media3's package for its
 * package-private classes; Robolectric's Parcel.)
 */
@RunWith(RobolectricTestRunner::class)
class CarFolderParcelTest {
    private val account = "0123456789abcdef0123456789abcdef"
    private val list = ListRef.Playlist("6vILqnDCuIzLymdjmdqSqN")

    private fun song(i: Int, title: String, artist: String) = CarEntry(
        id = CarIds.format(CarNode.Track("7q5f7cymBZW8JLFK23fFJw$i", list, i)),
        title = title,
        subtitle = artist,
        cover = "mf-7q5f7cymBZW8JLFK23fFJw_65a1b2c3",
        playable = true,
        song = Song(id = "7q5f7cymBZW8JLFK23fFJw$i", title = title, artist = artist, album = "An Album Called Something Fairly Long"),
    )

    private val heads = listOf(
        CarEntry(CarIds.format(CarNode.PlayAll(list)), "Play all", subtitle = "223 songs", icon = 1, playable = true),
        CarEntry(CarIds.format(CarNode.Shuffle(list)), "Shuffle", subtitle = "223 songs", icon = 1, playable = true),
    )

    private fun parcelled(entries: List<CarEntry>): Pair<Int, Int> {
        val items = entries.map { LegacyConversions.convertToBrowserItem(CarMedia.item(it, account), null) }
        val kept = MediaUtils.truncateListBySize(items, MediaUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES)
        val parcel = Parcel.obtain()
        try {
            items.forEach { parcel.writeParcelable(it, 0) }
            return kept.size to parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    private val kinds = mapOf(
        "ordinary" to { i: Int -> song(i, "Song number $i", "An Artist of Ordinary Length") },
        "long" to { i: Int -> song(i, "A Very Long Title Indeed, With A Subtitle (Live At A Long-Named Venue) $i", "Juniper Vale feat. Zoë Älvdal & Paper Lanterns") },
        "non-Latin" to { i: Int -> song(i, "夜の散歩と月の港の長い題名 $i", "月光トリオとその仲間たち") },
        // A playlist's tile, with the car's order actions on it (P37 round 2: the first range
        // of 343 playlists, made for tiles without them, arrived cut short at 209 of 262).
        "playlist tiles" to { i: Int ->
            CarEntry(
                id = CarIds.format(CarNode.Playlist("0dC08wyUJWUvx31IOwgU$i")), title = "Grid tile $i of a playlist with a name", subtitle = "3 songs",
                cover = "pl-0dC08wyUJWUvx31IOwgUi1_65a1b2c3", icon = 1, browsable = true, inside = org.medianexus.music.playback.CarStyle.LIST, actions = org.medianexus.music.playback.CarTree.ORDER_ACTIONS,
            )
        },
    )

    @Test
    fun whatTheReckoningSaysFitsComesThroughWholeWithRoomToSpare() {
        for ((kind, make) in kinds) {
            // The owner's 223, under Play all and Shuffle, when the reckoning says it fits.
            val folder = heads + List(223) { make(it) }
            if (CarFolders.fits(folder)) {
                val (kept, bytes) = parcelled(folder)
                assertEquals("$kind: 223 kept whole", folder.size, kept)
                assertTrue("$kind: $bytes bytes", bytes < MediaUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES * 95 / 100)
            }
            // The fullest folder the reckoning allows, of this kind.
            val long = heads + List(1_000) { make(it) }
            val fullest = CarFolders.first(long)
            val (kept, bytes) = parcelled(fullest)
            assertEquals("$kind: the fullest folder (${fullest.size}) kept whole", fullest.size, kept)
            assertTrue("$kind: ${fullest.size} items, $bytes bytes", bytes < MediaUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES)
            println("$kind: the fullest folder holds ${fullest.size} items, $bytes bytes parcelled of ${MediaUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES}")
        }
        // A tile's actions are counted: with them it weighs more, by what Media3 really writes
        // (measured: the same tiles parcelled with and without them).
        val tile = kinds.getValue("playlist tiles")(1)
        assertTrue(CarFolders.bytes(tile) > CarFolders.bytes(tile.copy(actions = emptyList())))
        val tiles = List(100) { kinds.getValue("playlist tiles")(it) }
        val withActions = parcelled(tiles).second
        val without = parcelled(tiles.map { it.copy(actions = emptyList()) }).second
        val reckoned = tiles.sumOf { CarFolders.bytes(it) - CarFolders.bytes(it.copy(actions = emptyList())) }
        println("actions: ${(withActions - without) / 100} bytes a tile parcelled, ${reckoned / 100} reckoned; a tile ${withActions / 100} bytes with them, ${without / 100} without")
        assertTrue("the actions' cost is not under-counted", reckoned >= withActions - without)
        val emptyTiles = List(1_000) { kinds.getValue("playlist tiles")(it) }
        println("tiles per folder: ${CarFolders.first(emptyTiles).size} with the actions, ${CarFolders.first(emptyTiles.map { it.copy(actions = emptyList()) }).size} without")
        // Ordinary songs: the 223 do fit.
        assertTrue(CarFolders.fits(heads + List(223) { kinds.getValue("ordinary")(it) }))
    }
}
