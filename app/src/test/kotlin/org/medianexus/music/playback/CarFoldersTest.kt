package org.medianexus.music.playback

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.library.Library
import org.medianexus.music.net.Song
import org.medianexus.music.net.Subsonic
import org.medianexus.music.store.PageCache

/** No folder the car can open is longer than reaches it whole. */
class CarFoldersTest {
    private fun song(i: Int, title: String = "Song number $i") = CarEntry(
        id = CarIds.format(CarNode.Track("5f3c9a1b2d4e6f708192a3b4c5d6e7f${i % 10}", ListRef.Playlist("0a1b2c3d4e5f60718293a4b5c6d7e8f9"), i)),
        title = title,
        subtitle = "An Artist of Ordinary Length",
        cover = "mf-5f3c9a1b2d4e6f708192a3b4c5d6e7f0_65a1b2c3",
        playable = true,
        song = Song(id = "s$i", title = title, artist = "An Artist of Ordinary Length", album = "An Album of Ordinary Length"),
    )

    // ---- The bound ----------------------------------------------------------------------------

    @Test
    fun theBoundIsWorkedOutFromTheSizeOfAnItemAndLeavesAMargin() {
        // An ordinary song, as the car gets it: this many bytes by the reckoning here. If
        // this number moves, the reckoning has changed and the bound below with it.
        // (With the account's key in the cover's address: 924 before that.)
        assertEquals(959, CarFolders.bytes(song(1)))
        // A folder is at most 235,000 of those bytes, which leaves a tenth of Media3's 256 KiB
        // for whatever the reckoning has missed (on top of its own overcount). No count of
        // items of its own (P29: it was 200, a choice, not Android Auto's).
        assertTrue(CarFolders.BUDGET <= CarFolders.LIMIT * 9 / 10)
        // About 240 ordinary songs fit, by size alone.
        assertTrue(CarFolders.fits(List(235) { song(it) }))
        assertFalse(CarFolders.fits(List(250) { song(it) }))
        // The owner's 223-song playlist, with "Play all" and "Shuffle" over it, is one folder.
        val heads = listOf(
            CarEntry(CarIds.format(CarNode.PlayAll(ListRef.Playlist("0a1b2c3d4e5f60718293a4b5c6d7e8f9"))), "Play all", subtitle = "223 songs", icon = 1, playable = true),
            CarEntry(CarIds.format(CarNode.Shuffle(ListRef.Playlist("0a1b2c3d4e5f60718293a4b5c6d7e8f9"))), "Shuffle", subtitle = "223 songs", icon = 1, playable = true),
        )
        assertTrue(CarFolders.fits(heads + List(223) { song(it) }))
        // Long titles count: a folder of them closes early, by size.
        val long = List(200) { song(it, "A Very Long Title Indeed, ".repeat(12) + it) }
        assertFalse(CarFolders.fits(long))
        assertTrue(CarFolders.first(long).size in 50..199)
        // Text outside ASCII is counted at its longer encoding.
        assertTrue(CarFolders.bytes(song(1, "夜の散歩".repeat(10))) > CarFolders.bytes(song(1, "a".repeat(40))))
    }

    @Test
    fun aListThatFitsIsShownAsItIs() {
        assertNull(CarFolders.ranges(List(200) { song(it) }))
        assertNull(CarFolders.ranges(emptyList()))
        assertNull(CarFolders.ranges(listOf(song(1))))
    }

    @Test
    fun aLongListBecomesRangesThatEachFitAndTogetherAreAllOfIt() {
        val all = List(20_000) { song(it, if (it % 7 == 0) "A Much Longer Title Than The Others Have, Part ".repeat(4) + it else "Song number $it") }
        val top = CarFolders.ranges(all)!!
        assertTrue("${top.size} ranges", top.size in 2..CarFolders.MOST_RANGES)
        // Opened, each is either songs that fit, or ranges again; followed to the bottom,
        // every song is there exactly once and in order.
        val seen = mutableListOf<Int>()
        fun open(range: CarFolders.Range, depth: Int) {
            assertTrue("no deeper than a few levels", depth < 4)
            val inner = CarFolders.ranges(all, range.from, range.to)
            if (inner == null) {
                val songs = all.subList(range.from, range.to)
                assertTrue("a folder of ${songs.size} from ${range.from}", CarFolders.fits(songs))
                seen += range.from until range.to
            } else {
                assertTrue(inner.size <= CarFolders.MOST_RANGES)
                assertEquals(range.from, inner.first().from)
                assertEquals(range.to, inner.last().to)
                inner.forEach { open(it, depth + 1) }
            }
        }
        top.forEach { open(it, 0) }
        assertEquals((0 until 20_000).toList(), seen)
        // The same list splits the same way every time: an id that names a range means the
        // same songs when the car comes back to it.
        assertEquals(top, CarFolders.ranges(all))
    }

    @Test
    fun oneItemTooBigForAnyFolderStillGetsOne() {
        // Nothing real is this size; the point is that the split always ends.
        val huge = List(3) { song(it, "x".repeat(120_000)) }
        val ranges = CarFolders.ranges(huge)!!
        assertEquals(listOf(CarFolders.Range(0, 1), CarFolders.Range(1, 2), CarFolders.Range(2, 3)), ranges)
    }

    @Test
    fun rangesAndShuffleSurviveARoundTripThroughTheirIds() {
        val places = listOf(
            CarNode.Shuffle(ListRef.Liked), CarNode.Shuffle(ListRef.Album("al/1")), CarNode.Shuffle(ListRef.Playlist("p~1")),
            CarNode.PlayAll(ListRef.Liked), CarNode.PlayAll(ListRef.Playlist("p~1/2")), CarNode.PlayAll(ListRef.Mix("genre:Drum/Bass")),
            CarNode.AlbumsBy("newest"), CarNode.AlbumsBy("recent"), CarNode.AlbumsBy("frequent"),
            CarNode.Part(CarNode.Playlist("pl/3"), 200, 400), CarNode.Part(CarNode.Liked, 0, 200),
            CarNode.Part(CarNode.AlbumLetter("S"), 150, 300), CarNode.Part(CarNode.Genre("Drum/Bass ~ 100%"), 0, 5),
            CarNode.Part(CarNode.Playlists, 200, 400),
        )
        for (place in places) assertEquals(place, CarIds.parse(CarIds.format(place)))
        for (id in listOf("part/0/200/root", "part/5/5/liked", "part/-1/3/liked", "part/0/200/part/0/100/liked", "part/0/9/track/1/s/liked",
            "albums-by/whatever", "shuffle/nothing", "shuffle", "part/0/200", "play", "play/nothing", "part/0/9/play/liked")) {
            assertNull(id, CarIds.parse(id))
        }
    }

    // ---- The tree, against a stand-in server ----------------------------------------------------

    @get:Rule val folder = TemporaryFolder()
    private lateinit var server: MockWebServer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Held shut to make the full listing of albums slow. */
    private var listingGate: CountDownLatch? = null
    private var albums = 0
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun songsJson(count: Int) = (0 until count).joinToString(",") { """{"id":"s$it","title":"Song $it","album":"Album","artist":"Artist","duration":200}""" }

    @Before
    fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.url
                val what = url.pathSegments.last()
                fun ok(fields: String) = MockResponse.Builder().setHeader("Content-Type", "application/json")
                    .body("""{"subsonic-response":{"status":"ok","version":"1.16.1",$fields}}""").build()
                return when (what) {
                    "getPlaylist" -> {
                        // Two lists with a song whose title is longer than a whole folder may be.
                        val huge = """{"id":"huge","title":"${"An endless title ".repeat(9_000)}","album":"Album","artist":"Artist","duration":200}"""
                        when (url.queryParameter("id")) {
                            "onebig" -> return ok(""""playlist":{"id":"onebig","name":"One song","songCount":1,"entry":[$huge]}""")
                            "big" -> return ok(""""playlist":{"id":"big","name":"Three songs","songCount":3,"entry":[${songsJson(1)},$huge,{"id":"last","title":"Last","duration":200}]}""")
                        }
                        val count = url.queryParameter("id")!!.removePrefix("pl").toInt()
                        ok(""""playlist":{"id":"pl$count","name":"List of $count","songCount":$count,"entry":[${songsJson(count)}]}""")
                    }
                    "getAlbum" -> ok(""""album":{"id":"al1","name":"Short","song":[${songsJson(9)}]}""")
                    "getAlbumList2" -> {
                        val type = url.queryParameter("type")!!
                        val offset = url.queryParameter("offset")!!.toInt()
                        val size = url.queryParameter("size")!!.toInt()
                        asked += "$type@$offset"
                        if (type == "alphabeticalByName") listingGate?.await(20, TimeUnit.SECONDS)
                        val total = if (type == "alphabeticalByName") albums else 12
                        val page = (offset until minOf(offset + size, total)).joinToString(",") {
                            // Half of them under S, the rest spread about.
                            val name = if (it % 2 == 0) "Sable %05d".format(it) else "${'A' + it % 20} album %05d".format(it)
                            """{"id":"al$it","name":"$name","artist":"Artist","songCount":10}"""
                        }
                        ok(""""albumList2":{"album":[$page]}""")
                    }
                    else -> ok(""""x":{}""")
                }
            }
        }
        server.start()
    }

    @After
    fun stop() {
        listingGate?.countDown()
        scope.cancel()
        server.close()
    }

    private fun tree(): CarTree {
        val api = Subsonic(server.url("/").toString(), "ada", "sesame", OkHttpClient())
        return CarTree(Library(api, PageCache(folder.newFolder(), scope, Dispatchers.IO)))
    }

    @Test
    fun aLongPlaylistIsPlayAllShuffleThenNumberedRangesAndEverySongIsReachable() = runBlocking {
        val tree = tree()
        val list = ListRef.Playlist("pl3000")
        val top = tree.children(CarNode.Playlist("pl3000"))!!
        assertEquals("Order: Custom order", top.first().title)
        assertEquals(CarNode.PlayAll(list), CarIds.parse(top[1].id))
        assertEquals("Play all", top[1].title)
        // (And the order it is in, since P37 round 2: here none was chosen for it.)
        assertEquals("3000 songs, Custom order", top[1].subtitle)
        assertEquals(CarNode.Shuffle(list), CarIds.parse(top[2].id))
        assertEquals("Shuffle", top[2].title)
        assertTrue(top[1].playable && top[2].playable)
        val ranges = top.drop(3)
        assertTrue(ranges.first().title.startsWith("1–"))
        assertTrue(ranges.first().subtitle.startsWith("Song 0 – Song "))
        assertTrue(ranges.all { it.browsable && !it.playable && CarIds.parse(it.id) is CarNode.Part })
        assertTrue(CarFolders.fits(top))
        // Every song is in exactly one range, with its place in the whole list.
        val seen = mutableListOf<Int>()
        for (range in ranges) {
            val inside = tree.children(CarIds.parse(range.id)!!)!!
            assertTrue(CarFolders.fits(inside))
            for (entry in inside) {
                val track = CarIds.parse(entry.id) as CarNode.Track
                assertEquals(list, track.list)
                seen += track.index
            }
        }
        assertEquals((0 until 3000).toList(), seen)
        // A song chosen deep in the list plays the whole list from there.
        val chosen = tree.play(CarNode.Track("s2345", list, 2345))!!
        assertEquals(3000, chosen.songs.size)
        assertEquals(2345, chosen.start)
        assertEquals("playlist:pl3000", chosen.source)
        // Shuffle plays all of it, shuffled, starting anywhere; Play all, all of it in order.
        val shuffled = tree.shuffled(list)!!
        assertEquals(3000, shuffled.songs.size)
        assertEquals(true, shuffled.shuffle)
        assertTrue(shuffled.anyStart)
        assertEquals("playlist:pl3000", shuffled.source)
        val all = tree.inOrder(list)!!
        assertEquals(3000, all.songs.size)
        assertEquals(0, all.start)
        assertEquals(false, all.shuffle)
        assertTrue(all.shuffleChosen)
        assertEquals("playlist:pl3000", all.source)
    }

    @Test
    fun theOwners223SongPlaylistIsOneFolderAndPlaysWhole() = runBlocking {
        val tree = tree()
        val list = ListRef.Playlist("pl223")
        val top = tree.children(CarNode.Playlist("pl223"))!!
        assertEquals(226, top.size)
        assertEquals(listOf("Order: Custom order", "Play all", "Shuffle"), top.take(3).map { it.title })
        assertEquals((0 until 223).toList(), top.drop(3).map { (CarIds.parse(it.id) as CarNode.Track).index })
        assertTrue(CarFolders.fits(top))
        assertEquals(223, tree.inOrder(list)!!.songs.size)
        assertEquals(223, tree.shuffled(list)!!.songs.size)
        // The last song, tapped: the whole list, from it.
        val last = tree.play(CarNode.Track("s222", list, 222))!!
        assertEquals(223, last.songs.size)
        assertEquals(222, last.start)
        // The folder's own Play, if a car sends one, is Play all.
        assertEquals(list, CarTree.folderList(CarNode.Playlist("pl223")))
        assertEquals(ListRef.Liked, CarTree.folderList(CarNode.Liked))
        assertEquals(ListRef.Album("al1"), CarTree.folderList(CarNode.Album("al1")))
        assertEquals(ListRef.Mix("on-repeat"), CarTree.folderList(CarNode.Mix("on-repeat")))
        assertNull(CarTree.folderList(CarNode.Playlists))
        assertNull(CarTree.folderList(CarNode.Artist("ar1")))
    }

    @Test
    fun fiveHundredAndTwoThousandSongPlaylistsPlayWholeFromEveryRange() = runBlocking {
        val tree = tree()
        for (count in listOf(500, 2_000)) {
            val list = ListRef.Playlist("pl$count")
            val top = tree.children(CarNode.Playlist("pl$count"))!!
            assertEquals(listOf("Order: Custom order", "Play all", "Shuffle"), top.take(3).map { it.title })
            val ranges = top.drop(3)
            assertTrue("$count: ${ranges.size} ranges", ranges.size >= 2 && ranges.all { CarIds.parse(it.id) is CarNode.Part })
            assertTrue(CarFolders.fits(top))
            assertEquals(count, tree.inOrder(list)!!.songs.size)
            assertEquals(count, tree.shuffled(list)!!.songs.size)
            // A song in the last range plays the whole list from it, not only its range.
            val lastRange = tree.children(CarIds.parse(ranges.last().id)!!)!!
            val track = CarIds.parse(lastRange.last().id) as CarNode.Track
            assertEquals(count - 1, track.index)
            val played = tree.play(track)!!
            assertEquals(count, played.songs.size)
            assertEquals(count - 1, played.start)
        }
    }

    @Test
    fun aShortAlbumHasBothPlayButtonsAndAnEmptyPlaylistHasOnlyItsOrder() = runBlocking {
        val tree = tree()
        val album = tree.children(CarNode.Album("al1"))!!
        assertEquals(11, album.size)
        assertEquals(CarNode.PlayAll(ListRef.Album("al1")), CarIds.parse(album[0].id))
        assertEquals(CarNode.Shuffle(ListRef.Album("al1")), CarIds.parse(album[1].id))
        assertTrue(album.drop(2).all { CarIds.parse(it.id) is CarNode.Track })
        // Nothing to play: no entry that would play nothing.
        val empty = tree.children(CarNode.Playlist("pl0"))!!.single()
        assertEquals(CarNode.Order(ListRef.Playlist("pl0")), CarIds.parse(empty.id))
        assertFalse(empty.playable)
        assertNull(tree.shuffled(ListRef.Playlist("pl0")))
        assertNull(tree.inOrder(ListRef.Playlist("pl0")))
    }

    @Test
    fun albumsShowsSomethingAtOnceAndTheWholeLibraryWhenItIsKept() = runBlocking {
        albums = 1300
        listingGate = CountDownLatch(1)
        val tree = tree()
        val changed = CompletableDeferred<Unit>()
        // The full listing is three requests here and many on a real library, and the server
        // is not answering it: Albums opens all the same, with the folders that cost one
        // request each. (It used to fetch every page before showing anything.)
        val first = withTimeout(3_000) { tree.children(CarNode.Albums) { changed.complete(Unit) } }!!
        assertEquals(listOf("Recently added", "Recently played", "Most played"), first.map { it.title })
        assertEquals(listOf(CarNode.AlbumsBy("newest"), CarNode.AlbumsBy("recent"), CarNode.AlbumsBy("frequent")), first.map { CarIds.parse(it.id) })
        // Each of those is one request.
        val recent = withTimeout(3_000) { tree.children(CarNode.AlbumsBy("newest")) }!!
        assertEquals(12, recent.size)
        assertEquals(1, asked.count { it.startsWith("newest@") })
        // The listing arrives in the background; the car is told, and now has A to Z as well.
        listingGate!!.countDown()
        withTimeout(10_000) { changed.await() }
        val second = withTimeout(3_000) { tree.children(CarNode.Albums) }!!
        assertEquals(listOf("Recently added", "Recently played", "Most played"), second.take(3).map { it.title })
        val letters = second.drop(3)
        assertTrue(letters.size in 2..27)
        assertTrue(letters.all { it.group == "A to Z" && CarIds.parse(it.id) is CarNode.AlbumLetter })
        assertTrue(CarFolders.fits(second))
        // S holds 650 albums: too many for one folder, so it is split further, and every
        // album under S is in exactly one part.
        val s = tree.children(CarNode.AlbumLetter("S"))!!
        assertTrue(s.all { CarIds.parse(it.id) is CarNode.Part })
        assertTrue(s.first().title.startsWith("1–"))
        val under = s.flatMap { tree.children(CarIds.parse(it.id)!!)!! }
        assertEquals(650, under.size)
        assertEquals(650, under.map { it.id }.toSet().size)
        assertTrue(under.all { it.title.startsWith("Sable") })
        // Opening Albums again within ten minutes doesn't fetch the listing again.
        val before = asked.count { it.startsWith("alphabeticalByName") }
        tree.children(CarNode.Albums)
        tree.children(CarNode.AlbumLetter("S"))
        assertEquals(before, asked.count { it.startsWith("alphabeticalByName") })
        assertNotNull(letters.firstOrNull { it.title == "S" })
    }

    @Test
    fun whatHeadsAFolderCountsTowardsWhatFits() = runBlocking {
        val tree = tree()
        // The longest list shown whole, and the shortest shown in ranges: "Play all" and
        // "Shuffle" are weighed with the songs, so the folder always fits.
        var whole = 0
        for (count in 230..400) {
            val top = tree.children(CarNode.Playlist("pl$count"))!!
            assertTrue("$count", CarFolders.fits(top))
            assertEquals(listOf("Order: Custom order", "Play all", "Shuffle"), top.take(3).map { it.title })
            if (top.drop(3).all { CarIds.parse(it.id) is CarNode.Track }) {
                assertEquals(count + 3, top.size)
                whole = count
            } else {
                // The first that does not fit: in ranges, every song still there once.
                val songs = top.drop(3).flatMap { range -> tree.children(CarIds.parse(range.id)!!)!!.also { assertTrue(CarFolders.fits(it)) } }
                assertEquals((0 until count).toList(), songs.map { (CarIds.parse(it.id) as CarNode.Track).index })
                // The songs alone would have fitted with one fewer head.
                assertEquals(count - 1, whole)
                return@runBlocking
            }
        }
        throw AssertionError("no list from 230 to 400 songs was split")
    }

    @Test
    fun aFolderOfRangesIsWeighedTooAndGatheredUntilItFits() {
        // A range's entry is small in practice, but it is made of two titles from the list,
        // and nothing used to check that a hundred of them, with "Shuffle", fit.
        val ranges = List(100) { CarFolders.Range(it * 200, it * 200 + 200) }
        val head = listOf(song(-1, "Shuffle"))
        fun entry(range: CarFolders.Range) = CarEntry("part/${range.from}/${range.to}/playlist/p", "${range.from + 1}–${range.to}", subtitle = "x".repeat(5_000), browsable = true)
        assertFalse(CarFolders.fits(head + ranges.map(::entry)))
        val gathered = CarFolders.gathered(ranges, head, ::entry)
        assertTrue(CarFolders.fits(head + gathered.map(::entry)))
        // The same songs, in the same order, in fewer and wider ranges.
        assertEquals(0, gathered.first().from)
        assertEquals(20_000, gathered.last().to)
        assertTrue(gathered.zipWithNext().all { (a, b) -> a.to == b.from })
        // Ranges that fit as they are are left as they are.
        fun small(range: CarFolders.Range) = CarEntry("part/${range.from}/${range.to}/playlist/p", "${range.from + 1}–${range.to}", browsable = true)
        assertEquals(ranges, CarFolders.gathered(ranges, head, ::small))
    }

    @Test
    fun whenAListChangesEveryFolderOfItTheCarHoldsIsStale() = runBlocking {
        val tree = tree()
        val list = CarNode.Playlist("pl3000")
        val top = tree.children(list)!!
        val second = top[4].id
        assertTrue(CarIds.parse(second) is CarNode.Part)
        // What the car has asked for lately: the list, two of its ranges, and other things.
        val asked = listOf("home", CarIds.format(list), top[3].id, second, CarIds.format(CarNode.Album("al1")), CarIds.format(CarNode.Playlist("pl200")), "playlists")
        // The list changes (a song was added at its top: every range now means other songs).
        // The list and every range it was shown as are to be told, those the car has not
        // opened too (it holds them all the same, in the list's own folder); nothing else
        // is. It used to be only the folder that happened to be asked for at that moment.
        assertEquals((listOf(CarIds.format(list)) + top.drop(3).map { it.id }).toSet(), tree.stale(asked, "playlist:pl3000").toSet())
        assertEquals(listOf(CarIds.format(CarNode.Album("al1"))), tree.stale(asked, "album:al1"))
        assertEquals(listOf("playlists"), tree.stale(asked, "playlists"))
        assertEquals(listOf("playlist/another"), tree.stale(asked, "playlist:another"))
    }

    // ---- An entry bigger than a folder ---------------------------------------------------------

    /** Every folder under `node`, opened in turn: none may fail to open, be too big, hold an
     *  id that isn't a place in the tree, or lead back to a folder already on the way to it. */
    private suspend fun walk(tree: CarTree, node: CarNode, above: List<String> = emptyList()): List<CarEntry> {
        val id = CarIds.format(node)
        assertFalse("$id leads back to itself: $above", id in above)
        assertTrue("deeper than any list goes", above.size < 6)
        val inside = tree.children(node) ?: throw AssertionError("$id could not be opened")
        assertTrue("$id does not fit a folder", CarFolders.fits(inside))
        val songs = mutableListOf<CarEntry>()
        for (entry in inside) {
            val place = CarIds.parse(entry.id) ?: throw AssertionError("${entry.id}, in $id, is not a place in the tree")
            if (entry.browsable && place !is CarNode.OrderChoice) songs += walk(tree, place, above + id) else if (place is CarNode.Track) songs += entry
        }
        return songs
    }

    @Test
    fun aSongTooBigForAnyFolderIsShownAloneWithItsTextShortened() = runBlocking {
        val tree = tree()
        // A list of one song whose title alone is past what a folder may hold. It used to
        // end in an exception (the list was "halved" into the song and an empty range).
        val one = walk(tree, CarNode.Playlist("onebig"))
        assertEquals(listOf("huge"), one.map { (CarIds.parse(it.id) as CarNode.Track).songId })
        assertTrue(one.single().title.startsWith("An endless title An endless title"))
        assertTrue(one.single().title.endsWith("…"))
        assertTrue(one.single().playable)
        // Among others: it is a range of its own, which used to open onto itself and an id
        // that names no range. Every song is still there once, in order, and plays its list
        // from its place.
        val three = walk(tree, CarNode.Playlist("big"))
        assertEquals(listOf("s0" to 0, "huge" to 1, "last" to 2), three.map { (CarIds.parse(it.id) as CarNode.Track).let { t -> t.songId to t.index } })
        assertEquals(1, tree.play(CarNode.Track("huge", ListRef.Playlist("big"), 1))!!.start)
    }

    @Test
    fun shorteningKeepsWhatAnEntryIsAndCutsOnlyItsWords() {
        val huge = song(3, "A title. ".repeat(40_000)).copy(subtitle = "An artist. ".repeat(20_000), group = "A heading ".repeat(30_000))
        assertFalse(CarFolders.fits(listOf(huge)))
        val cut = CarFolders.shortened(huge, CarFolders.BUDGET)
        assertTrue(CarFolders.bytes(cut) <= CarFolders.BUDGET)
        assertEquals(huge.id, cut.id)
        assertEquals(huge.cover, cut.cover)
        assertTrue(cut.playable)
        assertTrue(cut.title.startsWith("A title. A title.") && cut.title.endsWith("…"))
        // To whatever room there is, however little: beside something that heads the folder.
        val small = CarFolders.shortened(huge, 2_000)
        assertTrue("${CarFolders.bytes(small)} bytes", CarFolders.bytes(small) <= 2_000)
        assertTrue(small.title.isNotEmpty())
        // What fits is left alone.
        assertEquals(song(1), CarFolders.shortened(song(1), CarFolders.BUDGET))
    }

    @Test
    fun whenALongListChangesEveryRangeOfItEverHandedOutIsToldNotOnlyTheLastFewAskedFor() = runBlocking {
        val tree = tree()
        val list = CarNode.Playlist("pl15000")
        val top = tree.children(list)!!
        val ranges = top.drop(3).map { it.id }
        // More ranges than the 32 folders the service remembers.
        assertTrue("${ranges.size} ranges", ranges.size > 32)
        // The car opens the list and then each range in turn, and may keep any of them.
        val askedFor = mutableListOf(CarIds.format(list))
        for (range in ranges) {
            tree.children(CarIds.parse(range)!!)
            askedFor += range
        }
        // The service remembers the last 32 folders asked for, and the list's reload notices
        // went to those of them that were this list's: the first fourteen ranges, and the
        // list itself, were never told, and went on showing the songs that used to be at
        // those places.
        val remembered = askedFor.takeLast(32)
        val told = tree.stale(remembered, "playlist:pl15000")
        assertEquals((ranges + CarIds.format(list)).toSet(), told.toSet())
        // Another list's change is not theirs.
        assertEquals(listOf("playlist/pl3000"), tree.stale(remembered.filter { it.startsWith("album") }, "playlist:pl3000"))
    }
}
