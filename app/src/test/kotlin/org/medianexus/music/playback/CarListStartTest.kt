package org.medianexus.music.playback

import android.app.Notification
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService.LibraryParams
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.ServerWatch
import org.medianexus.music.core.Note
import org.medianexus.music.downloads.Asked
import org.medianexus.music.downloads.Downloaded
import org.medianexus.music.downloads.DownloadedList
import org.medianexus.music.downloads.Downloads
import org.medianexus.music.downloads.InFlight
import org.medianexus.music.fastTestClocks
import org.medianexus.music.graph
import org.medianexus.music.library.ListView
import org.medianexus.music.net.Found
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.store.ListPrefs
import org.medianexus.music.store.PageSpec
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Starting a list from the car (P29, its review's 2 to 4), on the real playback service: what
 * "Shuffle" and "Play all" save for the list, and when; and a list's own Play.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class, shadows = [LegacyMediaCallerShadow::class])
class CarListStartTest {
    @get:org.junit.Rule val databasesClosed = org.medianexus.music.DatabasesClosed()
    @get:org.junit.Rule val name = org.junit.rules.TestName()

    private val app = RuntimeEnvironment.getApplication()
    private lateinit var service: PlaybackService
    private lateinit var inside: PlaybackService.Inside
    private val server = StandInServer()
    private val browsers = mutableListOf<MediaBrowser>()

    private fun songs(prefix: String) = (0 until 4).joinToString(",") { """{"id":"$prefix$it","title":"Song $prefix$it","duration":180}""" }

    @Before
    fun start() {
        kotlinx.coroutines.runBlocking { app.graph.session.restored() }
        server.holdStreams = true
        server.answersById["getPlaylist p1"] = """"playlist":{"id":"p1","name":"First","songCount":4,"entry":[${songs("a")}]}"""
        server.answersById["getPlaylist p2"] = """"playlist":{"id":"p2","name":"Second","songCount":4,"entry":[${songs("b")}]}"""
        server.start()
        // (P73: these begin with the first ask after the sign-in given up at four seconds, the
        // server out of reach: that ping is never answered. R16: in the test of a slow first
        // connection, it is answered at six.)
        if (name.methodName in FIRST_ASK_GIVEN_UP) server.secondPingUnanswered = true
        if (name.methodName in FIRST_ASK_ANSWERED_LATE) server.secondPingAfterMillis = 6_000
        // (R16(b): the same first ask slow, but answered inside its four seconds.)
        if (name.methodName in FIRST_ASK_IN_TIME) server.secondPingAfterMillis = 2_000
        if (fastTestClocks && name.methodName in POLLING) app.graph.watch.pollTimerForTests = timer
        server.signIn(app)
        // A car: another app, trusted by Android as Android Auto is (it may read notifications).
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.example.car"
            applicationInfo = ApplicationInfo().apply { packageName = "com.example.car"; uid = 10123 }
        })
        shadowOf(app.packageManager).setPackagesForUid(10123, "com.example.car")
        android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "com.example.car/.Listener")
        service = Robolectric.buildService(PlaybackService::class.java).create().get()
        service.foreground = object : PlaybackService.Foreground {
            var inIt = false
            override fun isIn() = inIt
            override fun enter(notification: Notification) { inIt = true }
            override fun leave() { inIt = false }
        }
        inside = service.inside()
        service.addSession(inside.session)
        settle()
    }

    @After
    fun stop() {
        app.graph.watch.pollTimerForTests = null
        polls.cancel()
        browsers.forEach(MediaBrowser::release)
        settle()
        service.onDestroy()
        app.graph.settings.update { it.copy(offline = false, lists = emptyMap()) }
        android.provider.Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "")
        settle()
        server.stop()
        // Report even a second loop that scheduled its wait after the last assertion.
        assertFalse("two watch loops scheduled a poll at once", synchronized(waits) { duplicatePoll })
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + 30_000_000_000L
        while (!done()) {
            settle()
            check(System.nanoTime() < limit) { "$what: not within thirty seconds" }
            Thread.sleep(5)
        }
    }

    /**
     * Online, as the app knows it. The first ask after the sign-in is given four seconds; on a
     * busy machine it can be given up, and the app then takes the server to be out of reach and
     * asks again only while something wants to know (a screen in front, something playing,
     * something waiting): nothing does here, so this asks as a screen coming to the front would
     * ([ServerWatch.nudge]: only while out of reach, never beside an ask already out).
     */
    private fun online(what: String = "online", and: () -> Boolean = { true }) = until(what) {
        app.graph.watch.nudge()
        app.graph.watch.state.value.let { it.sure && !it.offline } && and()
    }

    /** The car chooses an id, as Android Auto does (the platform session's playFromMediaId). */
    private fun car(id: String) {
        val implementation = ReflectionHelpers.getField<Any>(inside.session, "impl")
        val stub = ReflectionHelpers.getField<Any>(implementation, "sessionLegacyStub")
        ReflectionHelpers.callInstanceMethod<Any?>(stub, "onPlayFromMediaId", ClassParameter.from(String::class.java, id), ClassParameter.from(Bundle::class.java, Bundle.EMPTY))
        settle()
    }

    private fun saved(source: String) = app.graph.settings.value.lists[source]

    private fun queued(source: String) = until("$source never queued") { inside.player.queue.source == source && inside.exo.playWhenReady }

    private fun <T> answer(future: ListenableFuture<T>): T {
        until("browser reply") { future.isDone }
        return future.get()
    }

    private fun browser(changes: MutableCollection<String> = mutableSetOf()): MediaBrowser =
        answer(MediaBrowser.Builder(app, inside.session.token).setListener(object : MediaBrowser.Listener {
            override fun onChildrenChanged(browser: MediaBrowser, parentId: String, itemCount: Int, params: LibraryParams?) {
                changes += parentId
            }
        }).buildAsync()).also(browsers::add)

    private fun children(browser: MediaBrowser, id: String): List<MediaItem> =
        checkNotNull(answer(browser.getChildren(id, 0, 250, null)).value) { id }

    /** Home's Liked songs row, or a failure that names which read found none and what Home held. */
    private fun likedRow(browser: MediaBrowser, read: String): MediaItem {
        val home = children(browser, "home")
        return home.firstOrNull { it.mediaId == "liked" } ?: error("$read: Home has no Liked songs row; it held ${home.map { it.mediaId }}")
    }

    private fun sortFirst(sort: Int) {
        app.graph.settings.update { it.copy(lists = it.lists + ("playlist:p1" to ListPrefs(sort = sort, sortChosen = true))) }
        settle()
    }

    @Test
    fun aReconnectedBrowserCannotApplyAnUnusedChoiceFromItsPreviousConnection() {
        car("play/playlist/p1")
        queued("playlist:p1")
        sortFirst(ListView.TITLE)
        val menu = "order/playlist/p1"
        val first = browser()
        assertEquals(menu, children(first, "playlist/p1").first().mediaId)
        val artist = children(first, menu).single { it.mediaMetadata.title == "Artist" }.mediaId
        first.release()
        browsers.remove(first)
        settle()
        val reconnected = browser()
        val restored = children(reconnected, artist)
        assertEquals(ListView.TITLE, saved("playlist:p1")?.sort)
        assertEquals("Order: by title", restored.first().mediaMetadata.title)
    }

    @Test
    fun anOpenOrderMenuHearsPhoneChangesAfterAnotherBrowserFillsTheRecentFolders() {
        car("play/playlist/p1")
        queued("playlist:p1")
        sortFirst(ListView.TITLE)
        val menu = "order/playlist/p1"
        val changes = mutableSetOf<String>()
        val first = browser(changes)
        answer(first.subscribe(menu, null))
        assertEquals("Current", children(first, menu).single { it.mediaMetadata.title == "Title" }.mediaMetadata.subtitle)
        val other = browser()
        for (n in 1..32) answer(other.getChildren("order/playlist/unknown-$n", 0, 250, null))
        changes.clear()
        sortFirst(ListView.ARTIST)
        until("the open Order menu was not notified") { menu in changes }
        assertEquals("Current", children(first, menu).single { it.mediaMetadata.title == "Artist" }.mediaMetadata.subtitle)
    }

    @Test
    fun removingAPlayableLikeOfflineRefreshesHomeLikedSongsAndItsOpenRange() {
        val account = checkNotNull(app.graph.accounts.state.value)
        val downloads = checkNotNull(account.downloads)
        val songs = listOf(Song(id = "like1", title = "One"), Song(id = "like2", title = "Two"))
        for (song in songs) {
            val file = File(account.catalogue.dir, "${song.id}.flac").apply { writeBytes(byteArrayOf(1)) }
            account.catalogue.add(Downloaded(song, file.name, file.length(), at = 1, suffix = "flac"))
        }
        // The server likes both, as a real one would. The sign-in's own ask for Liked songs is
        // made at an unknown moment (Likes.load, on the account's scope); made after the page
        // below is put, the server's answer rightly replaces it. So it is made here, after the
        // put, every time: what the server says stands, and it says what the page says.
        server.answers["getStarred2"] = songs.joinToString(",", "\"starred2\":{\"song\":[", "]}") { """{"id":"${it.id}","title":"${it.title}"}""" }
        kotlinx.coroutines.runBlocking { account.pages.put(account.library.liked(), Found(songs = songs)) }
        kotlinx.coroutines.runBlocking { account.likes.refresh() }
        app.graph.settings.update { it.copy(offline = true) }
        until("downloads and offline mode") { app.graph.watch.offline && downloads.shown.value.downloaded.size == 2 }
        val changes = mutableSetOf<String>()
        val browser = browser(changes)
        val range = CarIds.format(CarNode.Part(CarNode.Liked, 0, 2))
        val folders = setOf("home", "liked", range)
        for (id in folders) {
            answer(browser.subscribe(id, null))
            children(browser, id)
        }
        assertEquals("2 songs", likedRow(browser, "before the removal").mediaMetadata.subtitle)
        changes.clear()
        downloads.remove(listOf("like1"))
        until("Home was not notified") { "home" in changes }
        assertEquals("1 song", likedRow(browser, "after the removal").mediaMetadata.subtitle)
        assertEquals(folders, changes.intersect(folders))
        assertEquals(listOf("like2"), children(browser, "liked").mapNotNull { (CarIds.parse(it.mediaId) as? CarNode.Track)?.songId })
    }

    @Test
    fun aHomeBuiltOnlineIsAnnouncedChangedWhenOfflineIsSeenAndThenCountsOnlyWhatPlays() {
        val account = checkNotNull(app.graph.accounts.state.value)
        val downloads = checkNotNull(account.downloads)
        val songs = listOf(Song(id = "like1", title = "One"), Song(id = "like2", title = "Two"), Song(id = "like3", title = "Three"))
        server.answers["getStarred2"] = songs.joinToString(",", "\"starred2\":{\"song\":[", "]}") { """{"id":"${it.id}","title":"${it.title}"}""" }
        // Two of the three on the phone.
        for (song in songs.take(2)) {
            val file = File(account.catalogue.dir, "${song.id}.flac").apply { writeBytes(byteArrayOf(1)) }
            account.catalogue.add(Downloaded(song, file.name, file.length(), at = 1, suffix = "flac"))
        }
        // (A refresh may join the sign-in's own ask, already under way with the empty list it
        // was asked with: asked again until the page is the server's three.)
        until("the server's Liked songs") {
            kotlinx.coroutines.runBlocking { account.likes.refresh(); account.pages.kept(account.library.liked())?.songs?.size == 3 }
        }
        online("online, and the downloads") { downloads.state.value.downloaded.size == 2 }
        // Once both entries are live, advance the paused looper through the display window.
        // Sleeping in until() cannot deliver a delayed update to shown.
        shadowOf(Looper.getMainLooper()).idleFor(Downloads.SHOWN_EVERY_MILLIS, TimeUnit.MILLISECONDS)
        assertEquals(2, downloads.shown.value.downloaded.size)
        val changes = mutableSetOf<String>()
        val browser = browser(changes)
        answer(browser.subscribe("home", null))
        // Built on the online branch: the server's whole list.
        assertEquals("3 songs", likedRow(browser, "online").mediaMetadata.subtitle)
        changes.clear()
        app.graph.settings.update { it.copy(offline = true) }
        // The car is told to look again, with nothing done in it; Home then counts what plays.
        until("Home was not announced changed when offline was seen") { "home" in changes }
        assertEquals("2 songs", likedRow(browser, "offline").mediaMetadata.subtitle)
    }

    @Test
    fun aFreshLikedPageNotifiesTheOpenShortFolderAfterOtherReads() {
        val account = checkNotNull(app.graph.accounts.state.value)
        val first = """{"id":"like1","title":"One","duration":180}"""
        val second = """{"id":"like2","title":"Two","duration":180}"""
        server.answers["getStarred2"] = """"starred2":{"song":[$first,$second]}"""
        // A request already in flight from startup may be for the empty fixture. Install
        // the starting page first, then use a real server refresh for the change.
        kotlinx.coroutines.runBlocking {
            account.pages.put(account.library.liked(), Found(songs = listOf(
                Song(id = "like1", title = "One", duration = 180),
                Song(id = "like2", title = "Two", duration = 180),
            )))
        }
        online()
        val changes = mutableSetOf<String>()
        val car = browser(changes)
        answer(car.subscribe("home", null))
        answer(car.subscribe("liked", null))
        fun tracks() = children(car, "liked").mapNotNull { (CarIds.parse(it.mediaId) as? CarNode.Track)?.songId }.toSet()
        fun count() = children(car, "home").single { it.mediaId == "liked" }.mediaMetadata.subtitle
        assertEquals(setOf("like1", "like2"), tracks())
        assertEquals("2 songs", count())
        val other = browser()
        for (n in 1..32) answer(other.getChildren("order/playlist/unknown-$n", 0, 250, null))
        assertEquals("2 songs", count())
        changes.clear()

        server.answers["getStarred2"] = """"starred2":{"song":[$second]}"""
        kotlinx.coroutines.runBlocking { account.library.fresh(account.library.liked()) }
        until("Home was not notified about the fresh Liked page") { "home" in changes }
        assertEquals("1 song", count())
        assertTrue("Liked songs was not notified: $changes", "liked" in changes)
        assertEquals(setOf("like2"), tracks())
    }

    @Test
    fun openingARekeptPlaylistChecksAfterTheNewWishEvenWithAnOlderRequestInFlight() {
        val account = checkNotNull(app.graph.accounts.state.value)
        val downloads = checkNotNull(account.downloads)
        val spec = account.library.playlist("p1")
        val a = Song(id = "a0", title = "First")
        val b = Song(id = "a1", title = "Kept")
        val cached = Playlist(id = "p1", name = "Cached", songs = listOf(b), songCount = 1)
        val list = DownloadedList(spec.key, cached.name, songs = listOf(a.id, b.id))
        fun <T> Deferred<T>.reply(): T {
            until("download operation") { isCompleted }
            return runBlocking { await() }
        }
        online()
        account.scope.async(Dispatchers.Main.immediate) { downloads.download(emptyList()) }.reply()
        for (song in listOf(a, b)) {
            val file = File(account.catalogue.dir, "${song.id}.flac").apply { writeBytes(byteArrayOf(1)) }
            account.catalogue.add(Downloaded(song, file.name, file.length(), at = 1, suffix = "flac"))
        }
        assertEquals(Asked.AlreadyDownloaded, account.scope.async(Dispatchers.Main.immediate) { downloads.download(listOf(a, b), list) }.reply())
        runBlocking { account.pages.put(spec, cached); evictKeptPages(account.pages) }

        val oldReply = CountDownLatch(1)
        val asked = server.asked.count { it == "getPlaylist p1" }
        server.answersById["getPlaylist p1"] =
            """"playlist":{"id":"p1","name":"Refreshed","songCount":2,"entry":[{"id":"a1","title":"Kept"},{"id":"a2","title":"Added"}]}"""
        server.holdOnce["getPlaylist p1"] = oldReply
        // An earlier cache read, with the actual HTTP reply held. Bypass the playlist
        // editor's per-list turn so the test controls the cache's own request sharing.
        val older = PageSpec(spec.key, spec.serializer) { account.api.playlistCounted("p1") }
        val old = account.scope.async { account.library.fresh(older) }
        var held = false
        try {
            until("earlier playlist request") { server.asked.count { it == "getPlaylist p1" } > asked }
            InFlight.enter(account.catalogue.dir)
            held = true
            val removal = account.scope.async(Dispatchers.Main.immediate) { downloads.removeAll() }
            until("Remove all waiting for the unrelated writer") { downloads.state.value.removing }
            val rekept = list.copy(songs = listOf(b.id))
            assertEquals(Asked.AlreadyDownloaded, account.scope.async(Dispatchers.Main.immediate) { downloads.download(cached.songs, rekept) }.reply())
            val car = browser()
            assertEquals(listOf(b.id), tracks(children(car, "playlist/p1")))

            until("the car must ask afresh before the earlier request is answered") {
                server.asked.count { it == "getPlaylist p1" } == asked + 2
            }
            assertFalse("the earlier read was still held", old.isCompleted)
            oldReply.countDown()
            old.reply()
            InFlight.leave(account.catalogue.dir)
            held = false
            assertEquals(true, removal.reply())
            until("the same car open must follow the post-wish page without a second refresh") {
                account.catalogue.state.value.collections.singleOrNull { it.key == spec.key }?.songs == listOf(b.id, "a2")
            }
            assertEquals(asked + 2, server.asked.count { it == "getPlaylist p1" })
            assertEquals(setOf(b.id, "a2"), tracks(children(car, "playlist/p1")).toSet())
        } finally {
            oldReply.countDown()
            if (held) InFlight.leave(account.catalogue.dir)
        }
    }

    @Test
    fun aDateChangeNotifiesTheOpenLibraryPlaylistShowingDownloadedFallback() {
        val account = checkNotNull(app.graph.accounts.state.value)
        val downloads = checkNotNull(account.downloads)
        val spec = account.library.playlist("p1")
        val id = "playlist/p1"
        val a = Song(id = "local-a", title = "First")
        val b = Song(id = "local-b", title = "Second")
        app.graph.settings.update { it.copy(offline = true, lists = it.lists - spec.key) }
        val ready = account.scope.async(Dispatchers.Main.immediate) { downloads.download(emptyList()) }
        until("downloads ready and offline") { ready.isCompleted && app.graph.watch.offline }
        runBlocking { ready.await() }
        for (song in listOf(a, b)) {
            val file = File(account.catalogue.dir, "${song.id}.flac").apply { writeBytes(byteArrayOf(1)) }
            account.catalogue.add(Downloaded(song, file.name, file.length(), at = 1, suffix = "flac"))
        }
        val obsolete = Playlist(id = "p1", name = "Cached", songs = listOf(Song(id = "obsolete")), songCount = 1)
        // Keep the old Library page and wait for it to be observed before installing the
        // newer downloaded wish and remote date notes.
        val before = account.added.version.value
        runBlocking { account.pages.put(spec, obsolete) }
        until("the cached page's dates were observed") { account.added.version.value > before }
        val list = DownloadedList(spec.key, "Kept", songs = listOf(a.id, b.id))
        assertTrue(account.catalogue.keep(list))

        fun remoteDates(aTime: Long, bTime: Long, changedAt: Long) {
            assertTrue(runBlocking(Dispatchers.IO) {
                account.added.take(mapOf("p1" to mapOf(a.id to Note(listOf(aTime), changedAt), b.id to Note(listOf(bTime), changedAt))))
            })
        }
        remoteDates(aTime = 200, bTime = 100, changedAt = 300)
        until("the car can see both downloads") {
            val state = downloads.state.value
            state.downloaded.keys.containsAll(list.songs) && list in state.collections
        }
        // Drain the download notice before subscribing, so the next notice must be for dates.
        shadowOf(Looper.getMainLooper()).idleFor(Downloads.SHOWN_EVERY_MILLIS, TimeUnit.MILLISECONDS)
        settle()

        val changes = mutableListOf<String>()
        val car = browser(changes)
        answer(car.subscribe(id, null))
        until("initial subscription notification") { id in changes }
        assertEquals(listOf(a.id, b.id), tracks(children(car, id)))
        changes.clear()

        remoteDates(aTime = 100, bTime = 200, changedAt = 400)
        until("the open Library playlist did not hear the order change") { id in changes }
        assertEquals(listOf(b.id, a.id), tracks(children(car, id)))
        settle()
        assertEquals(listOf(id), changes.filter { it == id })
        assertEquals(obsolete, runBlocking { account.pages.kept(spec) })
        assertEquals(list, account.catalogue.collection(spec.key))
    }

    @Test
    fun oneChangedPlaylistPageNotifiesItsCarSubscriptionOnce() {
        val account = checkNotNull(app.graph.accounts.state.value)
        val spec = account.library.playlist("p1")
        val id = "playlist/p1"
        online()
        runBlocking { account.library.fresh(spec) }
        val changes = mutableListOf<String>()
        val car = browser(changes)
        answer(car.subscribe(id, null))
        until("initial subscription notification") { id in changes }
        assertEquals(4, tracks(children(car, id)).size)
        changes.clear()
        runBlocking { evictKeptPages(account.pages) }
        server.answersById["getPlaylist p1"] =
            """"playlist":{"id":"p1","name":"First","songCount":1,"entry":[{"id":"a1","title":"Kept"}]}"""
        val changed = CountDownLatch(1)
        account.pages.beforeWrite = { if (it == spec.key) changed.countDown() }
        try {
            assertEquals(4, tracks(children(car, id)).size)
            until("the changed playlist landed and notified the car") { changed.count == 0L && id in changes }
            // Drain both the publication from memory and the quick reply after its disk write.
            repeat(40) { Thread.sleep(5); settle() }
            assertEquals(listOf(id), changes.filter { it == id })
            assertEquals(listOf("a1"), tracks(children(car, id)))
        } finally {
            account.pages.beforeWrite = {}
        }
    }

    private fun tracks(items: List<MediaItem>): List<String> =
        items.mapNotNull { (CarIds.parse(it.mediaId) as? CarNode.Track)?.songId }

    private suspend fun evictKeptPages(cache: org.medianexus.music.store.PageCache) {
        val spec = PageSpec("fixture:eviction", ListSerializer(String.serializer())) { emptyList() }
        cache.put(spec, List(13_000) { "row" })
    }

    @Test
    fun eachRowSavesItsValueForTheListAndItsOtherDevices() {
        car("shuffle/playlist/p1")
        queued("playlist:p1")
        assertEquals(true, inside.player.queue.shuffle)
        until("Shuffle never saved") { saved("playlist:p1")?.shuffle == true }
        // With its time: how the other devices take it as the newer choice (sync/Chosen.kt).
        assertNotNull(saved("playlist:p1")!!.at)
        car("play/playlist/p1")
        until("Play all never played in order") { inside.player.queue.source == "playlist:p1" && !inside.player.queue.shuffle && inside.exo.playWhenReady }
        until("Play all never saved") { saved("playlist:p1")?.shuffle == false }
        assertNotNull(saved("playlist:p1")!!.at)
    }

    @Test
    fun anOfflinePlayAllThatCannotPlaySavesNothing() {
        car("shuffle/playlist/p1")
        queued("playlist:p1")
        until("Shuffle never saved") { saved("playlist:p1")?.shuffle == true }
        // Offline, nothing of the list on the phone: it cannot play, and the list is still
        // set to play shuffled, here and everywhere.
        app.graph.settings.update { it.copy(offline = true) }
        settle()
        car("play/playlist/p1")
        Thread.sleep(500)
        settle()
        assertEquals(true, saved("playlist:p1")?.shuffle)
    }

    @Test
    fun aStartOvertakenBeforeItPlaysSavesNothing() {
        // Shuffle on the first list is chosen, but its list is slow to come; Play all on the
        // second is chosen meanwhile and plays. The first never plays: it saves nothing.
        val gate = CountDownLatch(1)
        server.holdOnce["getPlaylist p1"] = gate
        car("shuffle/playlist/p1")
        car("play/playlist/p2")
        queued("playlist:p2")
        gate.countDown()
        Thread.sleep(500)
        settle()
        assertEquals("playlist:p2", inside.player.queue.source)
        assertNull(saved("playlist:p1"))
        // (A list never shuffled, played in order: nothing to change for it.)
        org.junit.Assert.assertNotEquals(true, saved("playlist:p2")?.shuffle)
    }

    @Test
    fun aListsOwnPlayPlaysItAsItIsSetAndSavesNothingFromACarOrAnyOtherController() {
        // Set to play shuffled (Shuffle chosen once).
        car("shuffle/playlist/p1")
        queued("playlist:p1")
        until("Shuffle never saved") { saved("playlist:p1")?.shuffle == true }
        val at = saved("playlist:p1")!!.at
        // The car sends the playlist's own id: all of it, shuffled as it is set, nothing saved.
        car("playlist/p2")
        queued("playlist:p2")
        assertEquals(false, inside.player.queue.shuffle)
        assertNull(saved("playlist:p2"))
        car("playlist/p1")
        queued("playlist:p1")
        assertEquals(true, inside.player.queue.shuffle)
        assertEquals(4, inside.player.queue.order.size)
        assertEquals(at, saved("playlist:p1")!!.at)
        // The same from a Media3 controller of the app's own (not a car).
        val connecting = MediaController.Builder(app, inside.session.token).buildAsync()
        until("controller") { connecting.isDone }
        val controller = connecting.get()
        try {
            controller.setMediaItem(MediaItem.Builder().setMediaId("playlist/p2").build())
            controller.prepare()
            controller.play()
            settle()
            queued("playlist:p2")
            assertEquals(4, inside.player.queue.order.size)
            assertNull(saved("playlist:p2"))
        } finally {
            controller.release()
        }
    }

    // ---- P73: the first ask given up, and only a car asking ----------------------------------

    private fun pings() = server.asked.count { it == "ping" }

    private fun givenUp() = until("the first ask given up") { app.graph.watch.state.value.let { it.sure && it.unreachable && !it.manual } }

    private class Wait(val at: Long, val millis: Long, val resume: CompletableDeferred<Unit>)
    private val polls = Job()
    private val waits = ArrayBlockingQueue<Wait>(1)
    private var duplicatePoll = false
    private val timer = object : ServerWatch.PollTimer {
        @Volatile override var now = 0L
        override suspend fun waitFor(millis: Long) {
            val resume = CompletableDeferred<Unit>(polls)
            val turn = Wait(now + millis, millis, resume)
            // A throw in the app scope would leave JUnit unaware. Keep the first wait,
            // record a duplicate for the test thread and park both until resumed or stopped.
            synchronized(waits) {
                if (!waits.offer(turn)) duplicatePoll = true
            }
            try {
                resume.await()
            } finally {
                waits.remove(turn)
            }
        }
    }

    private fun waiting(): Wait {
        until("the watch did not schedule its next turn") { waits.isNotEmpty() }
        return waits.element().also { assertEquals("initial polling interval", 15_000L, it.millis) }
    }

    /** Each 17 s window spans one 15 s turn. Carry the remainder to the next window.
     *  The next wait acknowledges the decision, even when it was to send nothing. An
     *  ask launched on that turn must also finish before we count at the server. */
    private fun advancePolls(millis: Long) {
        val watch = app.graph.watch
        waiting()
        // The first ask (or the browser's immediate nudge) must not mask a periodic ask.
        until("the preceding ping did not finish") { watch.lastAskForTests()?.isCompleted == true }
        val previous = watch.lastAskForTests()
        val atTurn = pings()
        val end = timer.now + millis
        val turn = waits.remove()
        assertTrue("the poll must fall within this window", turn.at in (timer.now + 1)..end)
        timer.now = turn.at
        assertTrue("the poll must still be pending", turn.resume.complete(Unit))
        assertTrue("the next poll must fall outside this window", end < waiting().at)
        until("the periodic ping did not finish") { watch.lastAskForTests()?.isCompleted == true }
        timer.now = end
        val asked = previous !== watch.lastAskForTests()
        assertEquals("the watch started a fresh ask exactly when wanted", app.graph.browsing.now(), asked)
        if (asked) {
            assertTrue("the periodic ping itself reached the server", pings() > atTurn)
        }
    }

    /** Pings asked of the server over `millis` (the watch's own turn is fifteen seconds). */
    private fun pingsOver(millis: Long): Int {
        val before = pings()
        if (fastTestClocks) {
            advancePolls(millis)
            return pings() - before
        }
        val end = System.nanoTime() + millis * 1_000_000
        while (System.nanoTime() < end) {
            settle()
            Thread.sleep(20)
        }
        return pings() - before
    }

    /**
     * The phone in a pocket, its screen off, the app started by the car, nothing playing, and
     * the first ask after the sign-in given up (a slow first connection on mobile data): the
     * car browsing is something that wants to know the server. It is asked again, and the
     * car's Home, built meanwhile from what is on the phone, is told it changed and becomes the
     * server's lists (the online branch always has Liked songs; with nothing downloaded the
     * offline one has none). No screen, no playback, nothing held: only the car.
     */
    @Test
    fun theFirstAskGivenUpWithOnlyTheCarBrowsingIsAskedAgainAndTheCarGetsTheServersLists() {
        givenUp()
        // The next ask waits until let go below, so what the car sees meanwhile can be read.
        val held = java.util.concurrent.CountDownLatch(1)
        server.holdOnce["ping"] = held
        val changes = mutableSetOf<String>()
        val car = browser(changes)
        answer(car.subscribe("home", null))
        val meanwhile = children(car, "home").map { it.mediaId }
        assertFalse("Home built while out of reach is the phone's: $meanwhile", "liked" in meanwhile)
        assertTrue("still out of reach meanwhile", app.graph.watch.state.value.offline)
        changes.clear()
        held.countDown()
        until("the server asked again with only the car browsing (no screen, nothing playing)") {
            app.graph.watch.state.value.let { it.sure && !it.offline }
        }
        until("the car was not told Home changed when the server was reachable") { "home" in changes }
        assertNotNull("Home is the server's lists now", likedRow(browser = car, read = "after the server answered"))
    }

    /** A car that has gone is no reason to ask: the server still out of reach, the car's
     *  browser connected asks on the watch's turn; released, nothing more is asked. */
    @Test
    fun aCarThatHasGoneStopsTheAsking() {
        givenUp()
        server.refuses["ping"] = "Not now"
        val car = browser()
        answer(car.subscribe("home", null))
        children(car, "home")
        assertTrue("the browser is registered", app.graph.browsing.now())
        assertTrue("while the car browses, the watch's turn asks", pingsOver(17_000) >= 1)
        car.release()
        browsers.remove(car)
        settle()
        assertEquals("the car gone: nothing asked over a turn of the watch", 0, pingsOver(17_000))
    }

    /** Battery: out of reach, with no car, no screen in front, nothing playing and nothing held
     *  or waiting, the server is not asked at all. */
    @Test
    fun nothingIsAskedWhenNothingWantsToKnow() {
        givenUp()
        server.refuses["ping"] = "Not now"
        assertEquals("nothing asked over a turn of the watch", 0, pingsOver(17_000))
    }

    /** A row of Home only the server has: an album in its recently played and added lists,
     *  which nothing on the phone holds (no page of them is kept before the car asks, and
     *  offline Home shows only albums that play). */
    private val serverOnly = "Only On The Server"

    private fun serverOnlyAlbum() {
        server.answers["getAlbumList2"] = """"albumList2":{"album":[{"id":"al-s","name":"$serverOnly","artist":"Somebody","artistId":"ar-s","songCount":3}]}"""
    }

    private fun titles(browser: MediaBrowser) = children(browser, "home").map { it.mediaMetadata.title.toString() }

    /**
     * The app started by the car, whose first request comes while the first ask after the
     * sign-in is out; Home is the server's lists once the server is heard from, with no screen,
     * no playback, nothing held, and the car is told. Both ways the first ask can end:
     * given up and answered late, or answered in time. `what`: for the messages.
     * Returns ms to the server heard from (from the car's first request), and whether the app
     * took the server to be out of reach meanwhile.
     */
    private fun carAsksWhileTheFirstAskIsOut(what: String): Pair<Long, Boolean> {
        serverOnlyAlbum()
        until("the first ask after the sign-in is out") { pings() == 2 && !app.graph.watch.state.value.sure }
        val asked = System.nanoTime()
        val changes = mutableSetOf<String>()
        val car = browser(changes)
        answer(car.subscribe("home", null))
        changes.clear()
        val meanwhile = titles(car)
        val shownAfter = (System.nanoTime() - asked) / 1_000_000
        // (With nothing of it kept on the phone, Home waits for the first ask's verdict, a few
        // seconds at most, as `CarTree.first` has it: the ask's four seconds, never longer.)
        assertTrue("$what: the car is answered within the first ask's own seconds: $shownAfter ms",
            shownAfter < ServerWatch.STALE_ASK_MILLIS + 2_000)
        val firstHomeWasTheServers = serverOnly in meanwhile
        var wentOutOfReach = false
        val limit = System.nanoTime() + 45_000_000_000L
        while (!app.graph.watch.state.value.let { it.sure && !it.offline }) {
            if (app.graph.watch.state.value.unreachable) wentOutOfReach = true
            settle()
            check(System.nanoTime() < limit) { "$what: the server never heard from with only the car browsing (45 s); ${pings()} pings" }
            Thread.sleep(5)
        }
        val heardAfter = (System.nanoTime() - asked) / 1_000_000
        if (!firstHomeWasTheServers) until("$what: the car was not told Home changed once the server was heard from") { "home" in changes }
        val after = titles(car)
        assertTrue("$what: Home is the server's lists (its own row \"$serverOnly\"): $after", serverOnly in after)
        println("P74 R16 $what: the car's first request to the server heard from: $heardAfter ms; first Home in $shownAfter ms " +
            "(${if (firstHomeWasTheServers) "the server's" else "the phone's: $meanwhile"}); out of reach meanwhile: $wentOutOfReach; ${pings()} pings")
        return heardAfter to wentOutOfReach
    }

    /**
     * P74 4a and R16(c). The first ask out when the car's first request comes, given up at four
     * seconds (out of reach), and answered at six (a slow first connection). The car is shown
     * what the phone has of Home meanwhile, and the server's lists **when that late answer
     * comes**: the watch asks again at once. It used to throw the late answer away and be heard
     * from only at its own turn, fifteen seconds after giving up (about 18.4 s from the car's
     * first request).
     */
    @Test
    fun theCarsFirstRequestWhileTheFirstAskIsOutAndGivenUpGetsTheServersListsWhenItsLateAnswerComes() {
        val (heardAfter, wentOutOfReach) = carAsksWhileTheFirstAskIsOut("given up, answered late")
        assertTrue("the first ask was given up meanwhile (out of reach)", wentOutOfReach)
        assertTrue("heard from when the late answer came (at ${server.secondPingAfterMillis} ms), not at the watch's turn: $heardAfter ms",
            heardAfter < server.secondPingAfterMillis + 2_500)
        assertTrue("asked again once the late answer came: ${pings()} pings", pings() >= 3)
    }

    /**
     * R16(b), the ordinary state the test above steps around: the first ask out when the car's
     * first request comes, and **answered in time** (two seconds, under the four it is given).
     * The car's lists come from the server with no wait for a turn of the watch: heard from
     * when that answer comes, never out of reach, nothing asked again.
     */
    @Test
    fun theCarsFirstRequestWhileTheFirstAskIsOutAndAnsweredInTimeGetsTheServersListsWithNoWait() {
        val (heardAfter, wentOutOfReach) = carAsksWhileTheFirstAskIsOut("answered in time")
        assertFalse("never out of reach", wentOutOfReach)
        assertTrue("heard from when the first ask's answer came (${server.secondPingAfterMillis} ms), inside its own seconds: $heardAfter ms",
            heardAfter < ServerWatch.STALE_ASK_MILLIS)
        assertEquals("the first ask's own answer, nothing asked again", 2, pings())
    }

    private companion object {
        val FIRST_ASK_ANSWERED_LATE = setOf("theCarsFirstRequestWhileTheFirstAskIsOutAndGivenUpGetsTheServersListsWhenItsLateAnswerComes")
        val POLLING = setOf(
            "aCarThatHasGoneStopsTheAsking",
            "nothingIsAskedWhenNothingWantsToKnow",
        )
        val FIRST_ASK_GIVEN_UP = POLLING + "theFirstAskGivenUpWithOnlyTheCarBrowsingIsAskedAgainAndTheCarGetsTheServersLists"
        val FIRST_ASK_IN_TIME = setOf("theCarsFirstRequestWhileTheFirstAskIsOutAndAnsweredInTimeGetsTheServersListsWithNoWait")
    }
}
