package org.medianexus.music.playback

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.downloads.Catalogue
import org.medianexus.music.library.Arrange
import org.medianexus.music.library.Availability
import org.medianexus.music.library.Library
import org.medianexus.music.library.ListOrder
import org.medianexus.music.library.ListView
import org.medianexus.music.net.Album
import org.medianexus.music.net.OfflineSwitch
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.net.Subsonic
import org.medianexus.music.store.KeptIndex
import org.medianexus.music.store.ListPrefs
import org.medianexus.music.store.PageCache

/**
 * The car shows, and plays, a list in the order chosen for it on the phone (P37: the owner's
 * playlist was in the server's order in the car, and in "date added, newest first" on the
 * phone). One place decides it, [ListOrder], which the phone's own page of the list uses:
 * these tests go through the car's tree with the app's own ordering, as the service gives it.
 */
class CarOrderTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var library: Library
    private lateinit var tree: CarTree
    /** The lists' own choices, as Settings keeps them (`settings.lists`). */
    private val prefs = HashMap<String, ListPrefs>()

    /** When a song was added, as the account's dates have it: here, its `created` day. */
    private fun dates(songs: List<Song>) = LongArray(songs.size) { Arrange.dayStart(Arrange.parseTime(songs[it].created)) }

    private fun song(i: Int) = Song(
        id = "s$i",
        // Titles, artists, albums and lengths that each sort differently from the list's own
        // order (which is the order they were put in the playlist).
        title = "Title ${(i * 7919) % 1000}",
        artist = "Artist ${(i * 104729) % 37}",
        album = "Album ${(i * 1299709) % 53}",
        track = i % 12 + 1,
        duration = 60 + (i * 31) % 300,
        created = "2024-${"%02d".format(i % 12 + 1)}-${"%02d".format(i % 28 + 1)}T10:00:00Z",
    )

    private fun playlist(id: String, size: Int) = Playlist(id = id, name = "List $id", songs = List(size) { song(it) }, songCount = size)

    @Before
    fun start() {
        val api = Subsonic("http://127.0.0.1:9", "ada", "sesame", OkHttpClient(), OfflineSwitch(true))
        library = Library(api, PageCache(folder.newFolder("pages"), scope, Dispatchers.IO))
        val catalogue = Catalogue(folder.newFolder("downloads"))
        val kept = KeptIndex(File(folder.root, "kept.json"), scope, Dispatchers.IO)
        val availability = Availability(catalogue, kept, quality = StreamQuality(kotlinx.coroutines.flow.MutableStateFlow(org.medianexus.music.store.Settings())), keeping = { true })
        runBlocking {
            for (size in listOf(9, 223, 2_000)) library.pages.put(library.playlist("p$size"), playlist("p$size", size))
            library.pages.put(library.album("al-1"), Album(id = "al-1", name = "An Album", songs = List(5) { song(it) }))
        }
        // As the service makes it (PlaybackService.Era): the phone's order for each list. The
        // server is not known to be there yet: what is kept is shown at once, never waited on.
        tree = CarTree(
            library,
            offline = CarOffline(now = { false }, availability = availability, downloads = { org.medianexus.music.downloads.DownloadsState() }, unsure = { true }, settle = { }),
            order = { key, songs -> ListOrder.chosen(key, prefs[key], songs, ::dates) },
        )
    }

    @After
    fun stop() = scope.cancel()

    private fun shown(node: CarNode) = runBlocking { tree.children(node) }!!.filter { it.playable && it.song != null && CarIds.parse(it.id) is CarNode.Track }

    /** The ids a list's page on the phone shows, in order: the arrangement it draws. */
    private fun onThePhone(key: String, songs: List<Song>): List<String> {
        val view = ListView.opening(key, prefs[key])
        val order = ListOrder.places(songs, view, ::dates) ?: IntArray(songs.size) { it }
        return order.map { songs[it].id }
    }

    @Test
    fun everyOrderThePhoneOffersIsTheOrderInTheCar() {
        val list = playlist("p9", 9).songs
        val key = "playlist:p9"
        for (sort in 0 until ListView.SORTS) for (descending in listOf(false, true)) {
            if (sort == ListView.OWN && descending) continue
            prefs[key] = ListPrefs(sort = sort, descending = descending, sortChosen = true)
            val car = shown(CarNode.Playlist("p9")).map { it.song!!.id }
            assertEquals("order $sort, descending $descending", onThePhone(key, list), car)
        }
        // Not only the same as itself: by title is by title, the list's own is the list's own.
        prefs[key] = ListPrefs(sort = ListView.TITLE, sortChosen = true)
        assertEquals(list.sortedBy { it.title.lowercase() }.map { it.id }, shown(CarNode.Playlist("p9")).map { it.song!!.id })
        prefs[key] = ListPrefs(sort = ListView.OWN, sortChosen = true)
        assertEquals(list.map { it.id }, shown(CarNode.Playlist("p9")).map { it.song!!.id })
        // Each row still names its place in the list itself, whatever row it is shown in.
        prefs[key] = ListPrefs(sort = ListView.DURATION, descending = true, sortChosen = true)
        for (entry in shown(CarNode.Playlist("p9"))) {
            val track = CarIds.parse(entry.id) as CarNode.Track
            assertEquals(list[track.index].id, track.songId)
        }
    }

    @Test
    fun aPlaylistNobodySortedIsInTheOrderItOpensInOnThePhoneNewestFirst() {
        // The owner's case: never sorted, the phone shows the songs added most recently first;
        // the car showed the playlist's saved order.
        val list = playlist("p9", 9).songs
        prefs.remove("playlist:p9")
        val car = shown(CarNode.Playlist("p9")).map { it.song!!.id }
        assertEquals(onThePhone("playlist:p9", list), car)
        assertEquals(list.sortedByDescending { Arrange.dayStart(Arrange.parseTime(it.created)) }.map { it.id }.first(), car.first())
        assertTrue("not the server's order", car != list.map { it.id })
    }

    @Test
    fun anAlbumIsAsItComesAsOnThePhone() {
        prefs["album:al-1"] = ListPrefs(sort = ListView.TITLE, sortChosen = true)
        assertEquals((0 until 5).map { "s$it" }, shown(CarNode.Album("al-1")).map { it.song!!.id })
    }

    @Test
    fun theOwners223SongsAreOneFolderInOrderAndATappedSongPlaysTheListFromItInThatOrder() = runBlocking {
        val list = playlist("p223", 223).songs
        val key = "playlist:p223"
        prefs[key] = ListPrefs(sort = ListView.ARTIST, sortChosen = true)
        val rows = shown(CarNode.Playlist("p223"))
        assertEquals(223, rows.size)
        val phone = onThePhone(key, list)
        assertEquals(phone, rows.map { it.song!!.id })
        // A song in the middle, tapped: the whole list, in that order, from it.
        val tapped = CarIds.parse(rows[111].id) as CarNode.Track
        val playing = tree.play(tapped)!!
        assertEquals(phone, playing.songs.map { it.id })
        assertEquals(111, playing.start)
        assertEquals(tapped.songId, playing.songs[playing.start].id)
        // Each song knows its place in the list (what marks its row playing on the phone),
        // and the list as it comes goes with it (what the queue follows).
        assertEquals(playing.songs.map { s -> list.indexOfFirst { it.id == s.id } }, playing.places)
        assertEquals(list.map { it.id }, playing.sourceIds)
        // "Play all": that order from its first row. "Shuffle": the same songs, shuffled.
        val all = tree.inOrder(ListRef.Playlist("p223"))!!
        assertEquals(phone, all.songs.map { it.id })
        assertEquals(0, all.start)
        val shuffled = tree.shuffled(ListRef.Playlist("p223"))!!
        assertEquals(phone.toSet(), shuffled.songs.map { it.id }.toSet())
        assertEquals(true, shuffled.shuffle)
        // The list's own Play (a car or an assistant sending the folder): the same order.
        assertEquals(phone, tree.whole(ListRef.Playlist("p223"))!!.songs.map { it.id })
    }

    @Test
    fun twoThousandSongsAreRangesOfThatOrder() = runBlocking {
        val list = playlist("p2000", 2_000).songs
        val key = "playlist:p2000"
        prefs[key] = ListPrefs(sort = ListView.TITLE, descending = true, sortChosen = true)
        val phone = onThePhone(key, list)
        val top = tree.children(CarNode.Playlist("p2000"))!!
        val ranges = top.filter { CarIds.parse(it.id) is CarNode.Part }
        assertTrue("shown as ranges: ${top.size}", ranges.size > 1)
        // Each range is named by its rows, and its first and last song as shown; together
        // they are the whole list, in the order the phone shows.
        val seen = ArrayList<String>()
        for (range in ranges) {
            val part = CarIds.parse(range.id) as CarNode.Part
            val songs = tree.children(part)!!.filter { CarIds.parse(it.id) is CarNode.Track }.map { it.song!! }
            assertEquals("${part.from + 1}–${part.to}", range.title)
            assertEquals(phone.subList(part.from, part.to), songs.map { it.id })
            assertTrue(range.subtitle, range.subtitle.startsWith(songs.first().title.take(20)))
            seen += songs.map { it.id }
        }
        assertEquals(phone, seen)
        // A song tapped deep in a range plays the whole list from it, in the order shown.
        val part = CarIds.parse(ranges[3].id) as CarNode.Part
        val tapped = CarIds.parse(tree.children(part)!!.first { CarIds.parse(it.id) is CarNode.Track }.id) as CarNode.Track
        val playing = tree.play(tapped)!!
        assertEquals(phone, playing.songs.map { it.id })
        assertEquals(part.from, playing.start)
    }

    @Test
    fun anOrderChangedWhileTheListIsOpenTellsTheFolderAndItsRanges() = runBlocking {
        val key = "playlist:p2000"
        prefs[key] = ListPrefs(sort = ListView.TITLE, sortChosen = true)
        val open = CarIds.format(CarNode.Playlist("p2000"))
        val ranges = tree.children(CarNode.Playlist("p2000"))!!.map { it.id }.filter { CarIds.parse(it) is CarNode.Part }
        val other = CarIds.format(CarNode.Playlist("p223"))
        // Changed on the phone (or arriving from another device): the open folder and every
        // range handed out for it are to be read again; another list's folder is not.
        val told = tree.reordered(listOf(open, other, ranges[2]), key)
        assertTrue(open in told)
        assertTrue(ranges.all { it in told })
        assertTrue(other !in told)
        // Read again, it is in the new order.
        prefs[key] = ListPrefs(sort = ListView.DURATION, sortChosen = true)
        val first = CarIds.parse(tree.children(CarNode.Playlist("p2000"))!!.first { CarIds.parse(it.id) is CarNode.Part }.id) as CarNode.Part
        assertEquals(onThePhone(key, playlist("p2000", 2_000).songs).subList(first.from, first.to), tree.children(first)!!.filter { CarIds.parse(it.id) is CarNode.Track }.map { it.song!!.id })
        // Liked songs and a downloaded playlist go by their own lists' choices; an album by none.
        assertEquals("liked", tree.orderKey(ListRef.Liked))
        assertEquals(key, tree.orderKey(ListRef.DownloadedList(key)))
        assertNull(tree.orderKey(ListRef.Album("al-1")))
        assertNotNull(tree.orderedBy(CarNode.Part(CarNode.Playlist("p2000"), 0, 10)))
    }
}
