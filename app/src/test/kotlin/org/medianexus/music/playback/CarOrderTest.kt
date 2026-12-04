package org.medianexus.music.playback

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.medianexus.music.Reach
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
import org.medianexus.music.net.Artist
import org.medianexus.music.net.Found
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

    /** The account's own dates for a list (`ListOrder.dates`, what `AccountGraph.addedDates`
     *  is), with no playlist notes noted: a playlist's songs by the day they joined the
     *  library, Liked songs by when each was liked. */
    private fun datesFor(key: String, songs: List<Song>) = ListOrder.dates(key, songs) { _, list -> LongArray(list.size) }

    /** What is downloaded, as the car's tree is given it. */
    private var downloads = org.medianexus.music.downloads.DownloadsState()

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
            offline = CarOffline(reach = { Reach(sure = false) }, availability = availability, downloads = { downloads }, settle = { }),
            order = { key, songs -> ListOrder.chosen(key, prefs[key], songs) { datesFor(key, it) } },
            orderStamp = { key -> ListView.opening(key, prefs[key]) },
            view = { key -> ListView.opening(key, prefs[key]) },
        )
    }

    @After
    fun stop() = scope.cancel()

    private fun shown(node: CarNode) = runBlocking { tree.children(node) }!!.filter { it.playable && it.song != null && CarIds.parse(it.id) is CarNode.Track }

    /** The ids a list's page on the phone shows, in order: the arrangement it draws. */
    private fun onThePhone(key: String, songs: List<Song>): List<String> {
        // (The page's own path: the order it opens in, with an empty find box, arranged as
        // SongListPage.rememberShown arranges it.)
        val view = ListView.opening(key, prefs[key])
        return ListOrder.shown(songs, view, { datesFor(key, it) }).order.map { songs[it].id }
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
    fun anOrdinaryOrderFolderShowsThePhoneChoicesAndMarksTheCurrentOrder() = runBlocking {
        val folder = CarNode.Playlist("p9")
        prefs["playlist:p9"] = ListPrefs(sort = ListView.TITLE, descending = true, sortChosen = true)
        val row = tree.children(folder)!!.first()
        assertEquals("Order: by title, Z to A", row.title)
        assertTrue(row.browsable && !row.playable && row.actions.isEmpty())
        val choices = tree.children(checkNotNull(CarIds.parse(row.id)))!!
        assertEquals(listOf("Custom order", "Title", "Artist", "Album", "Duration", "Date added"), choices.map { it.title })
        assertEquals(listOf("Title"), choices.filter { it.subtitle == "Current" }.map { it.title })
        assertTrue(choices.all { it.browsable && !it.playable && it.actions.isEmpty() })
    }

    @Test
    fun theOrderRowIsOutsideTheSongCountAndEveryWayOfPlayingThePlaylist() = runBlocking {
        library.pages.put(library.playlists(), listOf(playlist("p9", 9)))
        val list = ListRef.Playlist("p9")
        val children = tree.children(CarNode.Playlist("p9"))!!
        val row = children.first()
        assertTrue(row.title.startsWith("Order: "))
        assertEquals(9, children.count { it.song != null })
        assertTrue(children.single { CarIds.parse(it.id) is CarNode.PlayAll }.subtitle.startsWith("9 songs"))
        val rows = children.mapNotNull { CarIds.parse(it.id) as? CarNode.Track }
        val ids = rows.map { it.songId }
        assertEquals(ids, tree.inOrder(list)!!.songs.map { it.id })
        assertEquals(ids, tree.shuffled(list)!!.songs.map { it.id })
        val playing = tree.play(rows[3])!!
        assertEquals(ids, playing.songs.map { it.id })
        assertEquals(3, playing.start)
        val voice = VoiceRequest(query = "List p9", focus = VoiceRequest.Focus.PLAYLIST, playlist = "List p9")
        assertEquals(ids, tree.forVoice(voice)!!.songs.map { it.id })
    }

    @Test
    fun aSpokenAlbumIsNotFetchedIfReachGoesOfflineDuringSearch() = runBlocking {
        val state = java.util.concurrent.atomic.AtomicReference(Reach())
        val asked = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val endpoint = request.url.encodedPath.substringAfterLast('/').removeSuffix(".view")
            asked += endpoint
            val content = when (endpoint) {
                "getPlaylists" -> """"playlists":{}"""
                "getAlbum" -> """"album":{"id":"new","name":"New Album","song":[{"id":"remote","title":"Remote Track"}]}"""
                "getArtist" -> {
                    state.set(Reach(unreachable = true))
                    """"artist":{"id":"ar-new","name":"New Artist","album":[{"id":"new","name":"New Album"}]}"""
                }
                else -> error("Unexpected request: $endpoint")
            }
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200)
                .message("OK").body("""{"subsonic-response":{"status":"ok",$content}}""".toResponseBody()).build()
        }.build()
        val api = Subsonic("http://127.0.0.1:9", "ada", "sesame", client)
        val voiceLibrary = Library(api, PageCache(folder.newFolder("voice"), scope, Dispatchers.IO),
            search = { query, _ ->
                if (query == "New Artist") Found(artists = listOf(Artist(id = "ar-new", name = "New Artist")))
                else {
                    state.set(Reach(unreachable = true))
                    Found(albums = listOf(Album(id = "new", name = "New Album")))
                }
            })
        val availability = Availability(Catalogue(folder.newFolder("voice-downloads")),
            KeptIndex(File(folder.root, "voice-kept.json"), scope, Dispatchers.IO),
            quality = StreamQuality(kotlinx.coroutines.flow.MutableStateFlow(org.medianexus.music.store.Settings())), keeping = { true })
        val car = CarTree(voiceLibrary, offline = CarOffline(reach = state::get, availability = availability, downloads = { downloads }))
        val result = car.forVoice(VoiceRequest("New Album", VoiceRequest.Focus.ALBUM, album = "New Album"))
        assertTrue("the server received $asked", "getAlbum" !in asked)
        assertTrue(result?.songs.isNullOrEmpty())

        asked.clear()
        state.set(Reach())
        val artist = car.forVoice(VoiceRequest("New Artist", VoiceRequest.Focus.ARTIST, artist = "New Artist"))
        assertTrue("the server received $asked", "getArtist" in asked && "getAlbum" !in asked)
        assertTrue(artist?.songs.isNullOrEmpty())
    }

    @Test
    fun anOpenOrderMenuIsRefreshedWithItsPlaylistAndRanges() = runBlocking {
        val folder = CarNode.Playlist("p2000")
        val menu = "order/playlist/p2000"
        val range = tree.children(folder)!!.first { CarIds.parse(it.id) is CarNode.Part }.id
        prefs["playlist:p2000"] = ListPrefs(sort = ListView.DURATION, sortChosen = true)
        val asked = listOf(menu, "playlist/p2000", range, "order/playlist/p9")
        val told = tree.reordered(asked, "playlist:p2000")
        assertTrue(told.containsAll(asked.take(3)))
        assertTrue(asked.last() !in told)
        assertEquals("Order: shortest first", tree.children(folder)!!.first().title)
        val choices = tree.children(checkNotNull(CarIds.parse(menu)))!!
        assertEquals(listOf("Duration"), choices.filter { it.subtitle == "Current" }.map { it.title })
    }

    @Test
    fun aChoiceUsesThePhoneSortOnceAndAnOvertakenMenuCannotChangeIt() = runBlocking {
        val key = "playlist:p9"
        val menu = CarNode.Order(ListRef.Playlist("p9"))
        var elapsed = 0L
        val menus = CarOrderMenus { elapsed }
        val other = CarOrderMenus { elapsed }
        fun live() = ListView.opening(key, prefs[key])
        suspend fun choice(sort: Int): CarNode.OrderChoice =
            tree.children(menu, orderMenu = { list, view -> menus.offer(list, view)?.let { view to it } })!!
                .map { CarIds.parse(it.id) as CarNode.OrderChoice }.single { it.sort == sort }
        val title = choice(ListView.TITLE)
        assertEquals(title, choice(ListView.TITLE))
        other.offer(menu.list, live())
        assertNull(other.take(title, live()))
        assertEquals(ListView(ListView.TITLE), menus.take(title, live()))
        assertNull(menus.take(title, live()))

        prefs[key] = ListPrefs(sort = ListView.TITLE, sortChosen = true)
        val reverse = choice(ListView.TITLE)
        assertEquals(ListView(ListView.TITLE, descending = true), menus.take(reverse, live()))

        val beforePhoneSort = choice(ListView.ARTIST)
        prefs[key] = ListPrefs(sort = ListView.ALBUM, sortChosen = true)
        assertEquals(listOf(menu.list), menus.changed(live()) { it == menu.list })
        prefs[key] = ListPrefs(sort = ListView.TITLE, sortChosen = true)
        assertNull(menus.take(beforePhoneSort, live()))
        val beforeExpiry = choice(ListView.ARTIST)
        elapsed = 10 * 60_000L - 1
        assertEquals(beforeExpiry, choice(ListView.ARTIST))
        elapsed++
        assertNull(menus.take(beforeExpiry, live()))
        assertEquals(ListView(ListView.ARTIST), menus.take(choice(ListView.ARTIST), live()))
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

    // ---- Round 2 (review of P37) ---------------------------------------------------------------

    @Test
    fun aPlaylistAskedForByVoicePlaysInTheOrderChosenForIt() = runBlocking {
        // MUST 1: "play List p223" played the server's order, by the most hands-free way in.
        library.pages.put(library.playlists(), listOf(Playlist(id = "p223", name = "List p223", songCount = 223)))
        val key = "playlist:p223"
        val list = playlist("p223", 223).songs
        for (choice in listOf(null, ListPrefs(sort = ListView.TITLE, sortChosen = true), ListPrefs(sort = ListView.DURATION, descending = true, sortChosen = true))) {
            if (choice == null) prefs.remove(key) else prefs[key] = choice
            val played = tree.forVoice(VoiceRequest(query = "List p223", focus = VoiceRequest.Focus.PLAYLIST, playlist = "List p223"))!!
            assertEquals("$choice", onThePhone(key, list), played.songs.map { it.id })
            assertEquals(0, played.start)
            assertEquals(key, played.source)
            assertEquals(played.songs.map { s -> list.indexOfFirst { it.id == s.id } }, played.places)
        }
    }

    /** Songs that tie: equal titles, artists, albums and lengths, added the same day, or with
     *  no date at all. */
    private val ties = listOf(
        Song(id = "t1", title = "Same", artist = "B", album = "X", duration = 100, created = "2024-05-01T10:00:00Z", starred = "2024-06-01T10:00:00Z"),
        Song(id = "t2", title = "same", artist = "a", album = "x", duration = 100, created = "2024-05-01T23:00:00Z", starred = "2024-06-01T10:00:00Z"),
        Song(id = "t3", title = "Other", artist = "B", album = "Y", duration = 90, created = "", starred = ""),
        Song(id = "t4", title = "Same", artist = "A", album = "X", duration = 100, created = "2024-04-01T10:00:00Z", starred = "2024-07-01T10:00:00Z"),
        Song(id = "t5", title = "Ünder", artist = "C", album = "Z", duration = 90, created = "", starred = ""),
        Song(id = "t6", title = "Other", artist = "b", album = "y", duration = 300, created = "2024-05-01T08:00:00Z", starred = "2024-06-01T10:00:00Z"),
    )

    @Test
    fun tiesInEveryOrderAndEachDirectionAreTheSameOnThePhonesPageAndInTheCar() = runBlocking {
        library.pages.put(library.playlist("ties"), Playlist(id = "ties", name = "Ties", songs = ties, songCount = ties.size))
        library.pages.put(library.liked(), org.medianexus.music.net.Found(songs = ties))
        for ((key, node) in listOf("playlist:ties" to CarNode.Playlist("ties"), "liked" to CarNode.Liked)) {
            for (sort in 0 until ListView.SORTS) for (descending in listOf(false, true)) {
                if (sort == ListView.OWN && descending) continue
                prefs[key] = ListPrefs(sort = sort, descending = descending, sortChosen = true)
                assertEquals("$key order $sort descending $descending", onThePhone(key, ties), shown(node).map { it.song!!.id })
            }
            // Never chosen: newest first, by the playlist's days or the likes' dates; a song with
            // no date at all last, the ties in the list's own order, turned round whole.
            prefs.remove(key)
            assertEquals(onThePhone(key, ties), shown(node).map { it.song!!.id })
        }
        // Pinned, not only the same as the page: by title, A to Z, whatever the case, the ties
        // in the list's own order; "Ü" after the Latin letters, as the phone has always put it.
        prefs["playlist:ties"] = ListPrefs(sort = ListView.TITLE, sortChosen = true)
        assertEquals(listOf("t3", "t6", "t1", "t2", "t4", "t5"), shown(CarNode.Playlist("ties")).map { it.song!!.id })
        prefs.remove("liked")
        // By the liked date, newest first (t4 liked last), no date (t3, t5) last.
        assertEquals(listOf("t4", "t6", "t2", "t1", "t5", "t3"), shown(CarNode.Liked).map { it.song!!.id })
    }

    @Test
    fun aDownloadedPlaylistIsInTheSameOrderInTheCarAndOnThePhonesDownloadedPage() {
        // MUST 2: the phone's page of a downloaded list (DownloadedListPage) showed the
        // download's own order, the car the chosen one. Both now: the chosen one.
        val list = playlist("p9", 9).songs
        downloads = org.medianexus.music.downloads.DownloadsState(
            downloaded = list.associate { it.id to org.medianexus.music.downloads.Downloaded(it, "${it.id}.flac", 4, at = 1, suffix = "flac") },
            collections = listOf(org.medianexus.music.downloads.DownloadedList("playlist:p9", "List p9", songs = list.map { it.id })),
        )
        val key = "playlist:p9"
        for (choice in listOf(null, ListPrefs(sort = ListView.ALBUM, sortChosen = true), ListPrefs(sort = ListView.OWN, sortChosen = true))) {
            if (choice == null) prefs.remove(key) else prefs[key] = choice
            // The phone's downloaded page: ListOrder.places with the list's own choice, as the page has it.
            val page = ListOrder.places(list, ListView.following(key, prefs[key], ""), { datesFor(key, it) })?.map { list[it].id } ?: list.map { it.id }
            assertEquals("$choice", page, shown(CarNode.DownloadedList(key)).map { it.song!!.id })
        }
    }

    @Test
    fun theTilesCarryTheOrderActionsAndEachChoosesAnOrderForItsList() = runBlocking {
        library.pages.put(library.playlists(), listOf(Playlist(id = "p9", name = "List p9", songCount = 9)))
        val tile = tree.children(CarNode.Playlists)!!.first { CarIds.parse(it.id) == CarNode.Playlist("p9") }
        assertEquals(CarTree.ORDER_ACTIONS, tile.actions)
        assertEquals("playlist:p9" to ListView(ListView.ADDED, true), tree.orderFor(tile.id, CarTree.ORDER_NEWEST))
        assertEquals("playlist:p9" to ListView(ListView.OWN), tree.orderFor(tile.id, CarTree.ORDER_OWN))
        assertEquals("playlist:p9" to ListView(ListView.TITLE, false), tree.orderFor(tile.id, CarTree.ORDER_TITLE))
        assertEquals("liked" to ListView(ListView.TITLE, false), tree.orderFor(CarIds.format(CarNode.Liked), CarTree.ORDER_TITLE))
        assertEquals("playlist:p9", tree.orderFor(CarIds.format(CarNode.DownloadedList("playlist:p9")), CarTree.ORDER_OWN)?.first)
        assertNull(tree.orderFor(CarIds.format(CarNode.Album("al-1")), CarTree.ORDER_TITLE))
        assertNull(tree.orderFor(tile.id, "org.medianexus.music.LIKE"))
        // Refused: an id that parses but is none of the account's playlists (review of P37
        // round 2, LATER 4), here or downloaded.
        assertNull(tree.orderFor(CarIds.format(CarNode.Playlist("not-one-of-theirs")), CarTree.ORDER_TITLE))
        assertNull(tree.orderFor(CarIds.format(CarNode.DownloadedList("playlist:not-one-of-theirs")), CarTree.ORDER_TITLE))
        // No song row, no album, carries them.
        assertTrue(tree.children(CarNode.Playlist("p9"))!!.all { it.actions.isEmpty() })
    }

    @Test
    fun playAllSaysTheOrderTheListIsIn() = runBlocking {
        val key = "playlist:p9"
        suspend fun playAll() = tree.children(CarNode.Playlist("p9"))!!.single { CarIds.parse(it.id) is CarNode.PlayAll }
        prefs.remove(key)
        assertEquals("9 songs, newest first", playAll().subtitle)
        prefs[key] = ListPrefs(sort = ListView.TITLE, descending = true, sortChosen = true)
        assertEquals("9 songs, by title, Z to A", playAll().subtitle)
        prefs[key] = ListPrefs(sort = ListView.OWN, sortChosen = true)
        assertEquals("9 songs, Custom order", playAll().subtitle)
        // "Shuffle", and an album's "Play all", as they were.
        assertEquals("9 songs", tree.children(CarNode.Playlist("p9"))!!.single { CarIds.parse(it.id) is CarNode.Shuffle }.subtitle)
        assertEquals("5 songs", tree.children(CarNode.Album("al-1"))!!.first().subtitle)
    }

    @Test
    fun aDateChangeReadsAgainOnlyAListWhoseOrderMoved() = runBlocking {
        val key = "playlist:p9"
        prefs.remove(key)
        shown(CarNode.Playlist("p9"))
        // Nothing moved: not read again.
        assertEquals(false, tree.orderMoved(ListRef.Playlist("p9")))
        // A list never shown in the car: nothing to read again.
        assertEquals(false, tree.orderMoved(ListRef.Playlist("p223")))
        // Its order moved (here, chosen otherwise, as new dates would move it): read again, once.
        prefs[key] = ListPrefs(sort = ListView.ADDED, descending = false, sortChosen = true)
        assertEquals(true, tree.orderMoved(ListRef.Playlist("p9")))
        assertEquals(false, tree.orderMoved(ListRef.Playlist("p9")))
    }
}
