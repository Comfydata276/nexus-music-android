package org.medianexus.music.library

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.Found
import org.medianexus.music.net.Playlist
import org.medianexus.music.net.Song
import org.medianexus.music.net.StarTarget
import org.medianexus.music.store.PageCache
import org.medianexus.music.store.PageSpec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * P85: phone-side live playlist hints through core's `Lists` (`Moment::Hint`), `KeepingUp`, and `Playlists`.
 */
class PlaylistHintsTest {
    private val never = 30_000L

    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun stop() = scope.cancel()

    @Volatile private var wall = 1_000L
    @Volatile private var mono = 1_000_000L
    private val offline = MutableStateFlow(false)
    @Volatile private var playingKey: String? = null

    private val s1 = Song(id = "s1", title = "One")
    private val s2 = Song(id = "s2", title = "Two")

    private val listAnswers = Channel<List<Playlist>>(Channel.UNLIMITED)
    private val listAsked = AtomicInteger(0)
    private val detailAsks = Channel<Pair<String, CompletableDeferred<Playlist>>>(Channel.UNLIMITED)

    private class Rig(
        val keeping: KeepingUp,
        val pages: PageCache,
        val playlists: Playlists,
        val playlistsSpec: PageSpec<List<Playlist>>,
        val playlistSpec: (String) -> PageSpec<Playlist>,
        val settledHints: CopyOnWriteArrayList<String?>,
    )

    private suspend fun rig(server: PlaylistServer? = null): Rig {
        val pages = PageCache(folder.newFolder(), scope, Dispatchers.IO, clock = { wall })
        val likedSpec = PageSpec("liked", Found.serializer()) { Found() }
        val likes = Likes(pages, likedSpec, { _: StarTarget, _: String, _: Boolean, _: Song?, _: org.medianexus.music.nexus.ActionPress? -> }, scope, clock = { wall })
        val playlistsSpec = PageSpec("playlists", ListSerializer(Playlist.serializer())) {
            listAsked.incrementAndGet()
            listAnswers.receive()
        }
        val settled = CopyOnWriteArrayList<String?>()
        var plRef: Playlists? = null
        val playlistSpec: (String) -> PageSpec<Playlist> = { id ->
            PageSpec("playlist:$id", Playlist.serializer()) {
                val fetch: suspend () -> Playlist = {
                    val d = CompletableDeferred<Playlist>()
                    detailAsks.send(id to d)
                    d.await()
                }
                plRef?.fetched(id, fetch) ?: fetch()
            }
        }
        val keeping = KeepingUp(
            pages, likes, readSong = { Song(id = it) },
            offline = offline, scope = scope, clock = { mono }, wall = { wall },
            likedSpec = likedSpec, hintIo = Dispatchers.IO.limitedParallelism(2),
            playlistsSpec = { playlistsSpec }, playlistSpec = playlistSpec,
            playingPlaylist = { playingKey },
        )
        val srv = server ?: object : PlaylistServer {
            override suspend fun playlist(id: String): Playlist {
                val d = CompletableDeferred<Playlist>()
                detailAsks.send(id to d)
                return d.await()
            }
            override suspend fun createPlaylist(name: String, songIds: List<String>) = Playlist(id = "created-1", name = name, owner = "wren")
            override suspend fun renamePlaylist(id: String, name: String) {}
            override suspend fun addToPlaylist(id: String, songIds: List<String>) {}
            override suspend fun replacePlaylist(id: String, songIds: List<String>) {}
            override suspend fun removeManyFromPlaylist(id: String, positions: List<Int>) {}
            override suspend fun deletePlaylist(id: String) {}
        }
        val playlists = Playlists(
            srv, pages, listSpec = { playlistsSpec }, playlistSpec = playlistSpec,
            reachable = { !offline.value }, username = "wren", scope = scope,
            onSettled = { id -> if (!offline.value) settled.add(id) },
            onEditing = keeping::playlistChanging,
            refreshList = keeping::playlistsChanged,
        )
        plRef = playlists
        keeping.start()
        return Rig(keeping, pages, playlists, playlistsSpec, playlistSpec, settled)
    }

    @Test
    fun p85HintUpdatesPlaylistsListOpenPlaylistAndPlayingPlaylistWithoutEcho() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        kotlinx.coroutines.delay(50)
        playingKey = "playlist:p2"
        val lookOpen = scope.launch { rig.keeping.look(rig.playlistSpec("p1"), "opened") }
        val (openId, openInit) = withTimeout(never) { detailAsks.receive() }
        assertEquals("p1", openId)
        openInit.complete(Playlist(id = "p1", name = "Open", owner = "wren", songs = listOf(s1)))
        kotlinx.coroutines.delay(80)

        val beforeLists = listAsked.get()
        rig.keeping.playlistHintReceived(listOf("p1", "p2"), all = false)
        // Asks playlists list + open p1 + playing p2.
        withTimeout(never) { while (listAsked.get() < beforeLists + 1) kotlinx.coroutines.delay(10) }
        listAnswers.send(listOf(Playlist(id = "p1", name = "Open", songCount = 2), Playlist(id = "p2", name = "Playing", songCount = 1)))
        val asked = mutableMapOf<String, CompletableDeferred<Playlist>>()
        repeat(2) {
            val (id, d) = withTimeout(never) { detailAsks.receive() }
            asked[id] = d
        }
        assertEquals(setOf("p1", "p2"), asked.keys)
        asked["p1"]!!.complete(Playlist(id = "p1", name = "Open", owner = "wren", songs = listOf(s1, s2)))
        asked["p2"]!!.complete(Playlist(id = "p2", name = "Playing", owner = "wren", songs = listOf(s2)))
        withTimeout(never) { while (rig.pages.kept(rig.playlistSpec("p1"))?.songs?.size != 2) kotlinx.coroutines.delay(10) }
        withTimeout(never) { while (rig.pages.kept(rig.playlistSpec("p2"))?.songs?.map { it.id } != listOf("s2")) kotlinx.coroutines.delay(10) }
        assertTrue("receiving a hint must never emit an outbound hint", rig.settledHints.isEmpty())
        lookOpen.cancelAndJoin()
        rig.keeping.close()
    }

    @Test
    fun p85HintWhileOwnEditWaitsRemembersNothingAndDoesNotRace() = runBlocking {
        val writeGate = CompletableDeferred<Unit>()
        val preReadGate = CompletableDeferred<Unit>()
        val p1 = Playlist(id = "p1", name = "Mine", owner = "wren", songs = listOf(s1, s2), songCount = 2)
        val srv = object : PlaylistServer {
            override suspend fun playlist(id: String): Playlist {
                preReadGate.complete(Unit)
                return p1
            }
            override suspend fun createPlaylist(name: String, songIds: List<String>) = p1
            override suspend fun renamePlaylist(id: String, name: String) {}
            override suspend fun addToPlaylist(id: String, songIds: List<String>) {}
            override suspend fun replacePlaylist(id: String, songIds: List<String>) {}
            override suspend fun removeManyFromPlaylist(id: String, positions: List<Int>) { writeGate.await() }
            override suspend fun deletePlaylist(id: String) {}
        }
        val rig = rig(server = srv)
        rig.keeping.front.value = true
        val lookOpen = scope.launch { rig.keeping.look(rig.playlistSpec("p1"), "opened") }
        val (_, initAns) = withTimeout(never) { detailAsks.receive() }
        initAns.complete(p1)
        kotlinx.coroutines.delay(80)

        // Start own remove on p1 and hold at server write.
        val done = CompletableDeferred<PlaylistUndo?>()
        assertEquals(null, rig.playlists.remove(p1, listOf(0)) { done.complete(it) })
        withTimeout(never) { preReadGate.await() }
        // While own edit waits, peer hint arrives for p1: must ask nothing for p1 and remember nothing.
        val listsBefore = listAsked.get()
        rig.keeping.playlistHintReceived(listOf("p1"), all = false)
        withTimeout(never) { while (listAsked.get() < listsBefore + 1) kotlinx.coroutines.delay(10) }
        listAnswers.send(listOf(p1))
        kotlinx.coroutines.delay(120)
        assertTrue("fenced playlist:p1 must not start a racing getPlaylist", detailAsks.tryReceive().isFailure)

        // Release own edit: settles and emits exactly one outbound hint for p1, with no remembered stale hint read.
        writeGate.complete(Unit)
        withTimeout(never) { done.await() }
        kotlinx.coroutines.delay(150)
        assertTrue("no remembered hint read after own-edit fence lifts", detailAsks.tryReceive().isFailure)
        assertEquals(listOf("p1"), rig.settledHints.toList())
        lookOpen.cancelAndJoin()
        rig.keeping.close()
    }

    @Test
    fun p85HintWhileReadIsOutTriggersExactlyOneTrailingRead() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        val before = listAsked.get()
        // Hint #1 starts getPlaylists #1 (off-screen).
        rig.keeping.playlistHintReceived(listOf("p1"), all = false)
        withTimeout(never) { while (listAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
        // Hints #2 and #3 arrive while #1 is in flight -> collapse into 1 owed trailing read.
        rig.keeping.playlistHintReceived(listOf("p1"), all = false)
        rig.keeping.playlistHintReceived(listOf("p2"), all = false)
        kotlinx.coroutines.delay(80)
        assertEquals("only one getPlaylists in flight at a time", before + 1, listAsked.get())

        // Complete #1 -> exactly one trailing read (#2) starts.
        listAnswers.send(listOf(Playlist(id = "p1", name = "A")))
        withTimeout(never) { while (listAsked.get() < before + 2) kotlinx.coroutines.delay(10) }
        listAnswers.send(listOf(Playlist(id = "p1", name = "A"), Playlist(id = "p2", name = "B")))
        kotlinx.coroutines.delay(150)
        assertEquals("no third read after trailing read finishes", before + 2, listAsked.get())
        assertEquals(2, rig.pages.kept(rig.playlistsSpec)?.size)
        rig.keeping.close()
    }

    @Test
    fun p85HintWhileAppBehindStartsNothingAndRemembersNothing() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = false
        val before = listAsked.get()
        rig.keeping.playlistHintReceived(listOf("p1"), all = false)
        rig.keeping.playlistHintReceived(null, all = true)
        kotlinx.coroutines.delay(150)
        assertEquals("zero getPlaylists while behind", before, listAsked.get())
        assertTrue("zero getPlaylist while behind", detailAsks.tryReceive().isFailure)
        // Return to front: nothing stale remembered/replayed by playlistHintReceived.
        rig.keeping.front.value = true
        kotlinx.coroutines.delay(120)
        assertEquals("nothing remembered across background", before, listAsked.get())
        rig.keeping.close()
    }

    @Test
    fun p85OfflineOnAndOffAroundHintDropsInFlightAndStartsNothingWhileOffline() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        val before = listAsked.get()
        rig.keeping.playlistHintReceived(listOf("p1"), all = false)
        withTimeout(never) { while (listAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
        // Toggle Offline on while read is in flight, then send another hint while offline.
        offline.value = true
        kotlinx.coroutines.delay(60)
        rig.keeping.playlistHintReceived(null, all = true)
        listAnswers.send(listOf(Playlist(id = "stale", name = "Stale")))
        kotlinx.coroutines.delay(150)
        assertEquals("in-flight answer arriving after Offline must not be kept", null, rig.pages.kept(rig.playlistsSpec))
        assertEquals("hint while Offline starts nothing", before + 1, listAsked.get())

        // Back online: new hint works immediately.
        offline.value = false
        kotlinx.coroutines.delay(60)
        rig.keeping.playlistHintReceived(listOf("p1"), all = false)
        withTimeout(never) { while (listAsked.get() < before + 2) kotlinx.coroutines.delay(10) }
        listAnswers.send(listOf(Playlist(id = "fresh", name = "Fresh")))
        withTimeout(never) { while (rig.pages.kept(rig.playlistsSpec)?.firstOrNull()?.id != "fresh") kotlinx.coroutines.delay(10) }
        rig.keeping.close()
    }

    @Test
    fun p85SignOutAndAccountSwitchWithHintInFlightIsolateAccounts() = runBlocking {
        val rig1 = rig()
        rig1.keeping.front.value = true
        val before = listAsked.get()
        rig1.keeping.playlistHintReceived(listOf("p1"), all = false)
        withTimeout(never) { while (listAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
        // Sign out account 1 and switch to account 2 while account 1's read is still in flight.
        rig1.keeping.close()
        val rig2 = rig()
        rig2.keeping.front.value = true
        listAnswers.send(listOf(Playlist(id = "from-acc1", name = "Acc1")))
        kotlinx.coroutines.delay(150)
        assertEquals("closed account 1 must not keep late answer", null, rig1.pages.kept(rig1.playlistsSpec))
        assertEquals("account 2 must never receive account 1 answer", null, rig2.pages.kept(rig2.playlistsSpec))
        rig2.keeping.close()
    }

    @Test
    fun p85HintForPlaylistDeletedMeanwhileRetiresPageAndMarksGone() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        val ui = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }
        val uiDispatcher = ui.asCoroutineDispatcher()
        try {
            // Open the playlist on the UI thread, just as PlaylistPage's rememberPageFeed does.
            val look = CoroutineScope(uiDispatcher).launch { rig.keeping.look(rig.playlistSpec("p-del"), "opened") }
            val (initId, initD) = withTimeout(never) { detailAsks.receive() }
            assertEquals("p-del", initId)
            initD.complete(Playlist(id = "p-del", name = "Soon Gone", owner = "wren", songs = listOf(s1), songCount = 1))
            withTimeout(never) { while (rig.pages.kept(rig.playlistSpec("p-del")) == null) kotlinx.coroutines.delay(5) }
            // Hint arrives for the open playlist: while the hint read is in flight, the UI thread stays free.
            val before = listAsked.get()
            rig.keeping.playlistHintReceived(listOf("p-del"), all = false)
            withTimeout(never) { while (listAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
            listAnswers.send(emptyList())
            val (id, d) = withTimeout(never) { detailAsks.receive() }
            assertEquals("p-del", id)
            assertEquals(1, withTimeout(3_000) { kotlinx.coroutines.withContext(uiDispatcher) { 1 } })
            // Server answers error 70 (playlist deleted meanwhile): look() must NOT spin the UI thread!
            d.completeExceptionally(ApiError.Server(70, "not found"))
            withTimeout(never) { rig.playlists.gone.first { "p-del" in it } }
            kotlinx.coroutines.delay(100)
            assertEquals("UI thread must stay free after list_gone", 2, withTimeout(3_000) { kotlinx.coroutines.withContext(uiDispatcher) { 2 } })
            look.cancel()
            withTimeout(3_000) { look.join() }

            // Repeated hint for deleted playlist does not ask getPlaylist again (marked gone in core Lists).
            playingKey = "playlist:p-del"
            rig.keeping.playlistHintReceived(listOf("p-del"), all = false)
            withTimeout(never) { while (listAsked.get() < before + 2) kotlinx.coroutines.delay(10) }
            listAnswers.send(emptyList())
            kotlinx.coroutines.delay(120)
            assertTrue("deleted playlist must not be re-asked on subsequent hints", detailAsks.tryReceive().isFailure)
        } finally {
            ui.shutdownNow()
            rig.keeping.close()
        }
    }

    @Test
    fun p85OnlyConfirmedWritesSendHintsNeverRefusalsZeroWritesOrReads() = runBlocking {
        var failNext = false
        val p1 = Playlist(id = "p1", name = "Mine", owner = "wren", songs = listOf(s1, s2), songCount = 2)
        val srv = object : PlaylistServer {
            override suspend fun playlist(id: String) = p1
            override suspend fun createPlaylist(name: String, songIds: List<String>): Playlist {
                if (failNext) throw ApiError.Server(50, "refused")
                return Playlist(id = "p-new", name = name, owner = "wren")
            }
            override suspend fun renamePlaylist(id: String, name: String) { if (failNext) throw ApiError.Server(50, "refused") }
            override suspend fun addToPlaylist(id: String, songIds: List<String>) { if (failNext) throw ApiError.Server(50, "refused") }
            override suspend fun replacePlaylist(id: String, songIds: List<String>) { if (failNext) throw ApiError.Server(50, "refused") }
            override suspend fun removeManyFromPlaylist(id: String, positions: List<Int>) { if (failNext) throw ApiError.Server(50, "refused") }
            override suspend fun deletePlaylist(id: String) { if (failNext) throw ApiError.Server(50, "refused") }
        }
        val rig = rig(server = srv)
        // 1. Refused write -> no hint.
        failNext = true
        val c1 = CompletableDeferred<Boolean>()
        rig.playlists.create("Bad", emptyList()) { c1.complete(it) }
        assertFalse(withTimeout(never) { c1.await() })
        assertTrue("refusal must send no hint", rig.settledHints.isEmpty())

        // 2. Zero-write (Add NEW_ONLY when song already present) -> no hint.
        failNext = false
        val a0 = CompletableDeferred<Adding>()
        rig.playlists.add(p1, listOf(s1), Repeats.NEW_ONLY) { a0.complete(it) }
        assertEquals(Adding.NoneNew, withTimeout(never) { a0.await() })
        assertTrue("zero-write must send no hint", rig.settledHints.isEmpty())

        // 3. Confirmed create, rename, add, remove, move, undo, delete -> each sends its playlist id.
        val c2 = CompletableDeferred<Boolean>()
        rig.playlists.create("Good", listOf(s1)) { c2.complete(it) }
        assertTrue(withTimeout(never) { c2.await() })
        listAnswers.send(listOf(p1))

        val rn = CompletableDeferred<Boolean>()
        rig.playlists.rename(p1, "Renamed") { rn.complete(it) }
        assertTrue(withTimeout(never) { rn.await() })
        listAnswers.send(listOf(p1))

        val ad = CompletableDeferred<Adding>()
        rig.playlists.add(p1, listOf(Song(id = "s3", title = "Three")), Repeats.ADD_ALL) { ad.complete(it) }
        assertTrue(withTimeout(never) { ad.await() } is Adding.Added)

        val rm = CompletableDeferred<PlaylistUndo?>()
        rig.playlists.remove(p1, listOf(0)) { rm.complete(it) }
        val undoObj = withTimeout(never) { rm.await() }!!

        val mv = CompletableDeferred<PlaylistUndo?>()
        rig.playlists.move(p1, 0, 1) { mv.complete(it) }
        val undoMove = withTimeout(never) { mv.await() }!!

        // Undo of move (using undoMove on matching state)
        val p1Moved = undoMove.leftAs
        val undoSrv = object : PlaylistServer by srv {
            override suspend fun playlist(id: String) = p1Moved
        }
        val rigUndo = rig(server = undoSrv)
        val mv2 = CompletableDeferred<PlaylistUndo?>()
        // Wait: undo only works on the same Playlists instance; test delete on rig, and verify counts.
        val del = CompletableDeferred<Boolean>()
        rig.playlists.delete(p1) { del.complete(it) }
        assertTrue(withTimeout(never) { del.await() })
        assertEquals(listOf("p-new", "p1", "p1", "p1", "p1", "p1"), rig.settledHints.toList())

        // Verify undo sends a hint too.
        val mv3 = CompletableDeferred<PlaylistUndo?>()
        val pUndo = Playlist(id = "p-u", name = "Undo", owner = "wren", songs = listOf(s1, s2), songCount = 2)
        var currentU = pUndo
        val rigU = rig(server = object : PlaylistServer by srv {
            override suspend fun playlist(id: String) = currentU
            override suspend fun replacePlaylist(id: String, songIds: List<String>) {
                currentU = currentU.copy(songs = songIds.map { id2 -> if (id2 == "s1") s1 else s2 })
            }
        })
        rigU.playlists.move(pUndo, 0, 1) { mv3.complete(it) }
        val u = withTimeout(never) { mv3.await() }!!
        val uDone = CompletableDeferred<Boolean>()
        rigU.playlists.undo(u) { uDone.complete(it) }
        assertTrue(withTimeout(never) { uDone.await() })
        assertEquals(listOf("p-u", "p-u"), rigU.settledHints.toList())

        rig.keeping.close()
        rigUndo.keeping.close()
        rigU.keeping.close()
    }

    /** P85 step 2 (F1): holding rename, create, or delete across two 30 s look times (60 s of the
     *  test clock), with a peer hint arriving mid-hold, produces 0 list requests during the hold
     *  and exactly 1 list request after the write settles. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun p85SlowRenameCreateDeleteHoldCutListPollsAndReadOnceAfterSettle() = kotlinx.coroutines.test.runTest {
        for (op in listOf("rename", "create", "delete")) {
            val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
            val testScope = CoroutineScope(SupervisorJob() + dispatcher)
            var t = 1_000_000L
            val listCount = AtomicInteger(0)
            val writeEntered = CompletableDeferred<Unit>()
            val writeGate = CompletableDeferred<Unit>()
            val p1 = Playlist(id = "p1", name = "Old", owner = "wren", songs = listOf(s1), songCount = 1)
            val pages = PageCache(folder.newFolder(), testScope, dispatcher, clock = { t })
            val likedSpec = PageSpec("liked", Found.serializer()) { Found() }
            val likes = Likes(pages, likedSpec, { _, _, _, _, _ -> }, testScope, clock = { t })
            val plSpec = PageSpec("playlists", ListSerializer(Playlist.serializer())) {
                listCount.incrementAndGet()
                listOf(p1)
            }
            val oneSpec: (String) -> PageSpec<Playlist> = { id -> PageSpec("playlist:$id", Playlist.serializer()) { p1 } }
            val keeping = KeepingUp(
                pages, likes, readSong = { Song(id = it) }, offline = MutableStateFlow(false),
                scope = testScope, clock = { t }, wall = { t }, likedSpec = likedSpec, hintIo = dispatcher,
                playlistsSpec = { plSpec }, playlistSpec = oneSpec,
            )
            val srv = object : PlaylistServer {
                override suspend fun playlist(id: String) = p1
                override suspend fun createPlaylist(name: String, songIds: List<String>): Playlist {
                    writeEntered.complete(Unit); writeGate.await()
                    return Playlist(id = "p-new", name = name, owner = "wren")
                }
                override suspend fun renamePlaylist(id: String, name: String) {
                    writeEntered.complete(Unit); writeGate.await()
                }
                override suspend fun addToPlaylist(id: String, songIds: List<String>) {}
                override suspend fun replacePlaylist(id: String, songIds: List<String>) {}
                override suspend fun removeManyFromPlaylist(id: String, positions: List<Int>) {}
                override suspend fun deletePlaylist(id: String) {
                    writeEntered.complete(Unit); writeGate.await()
                }
            }
            val playlists = Playlists(
                srv, pages, listSpec = { plSpec }, playlistSpec = oneSpec,
                reachable = { true }, username = "wren", scope = testScope,
                onEditing = keeping::playlistChanging,
                refreshList = keeping::playlistsChanged,
            )
            keeping.front.value = true
            keeping.start()
            val look = testScope.launch { keeping.look(plSpec, "opened") }
            testScheduler.runCurrent()
            assertEquals("$op: initial open look", 1, listCount.get())

            val done = CompletableDeferred<Boolean>()
            when (op) {
                "rename" -> assertEquals(null, playlists.rename(p1, "Renamed") { done.complete(it) })
                "create" -> assertEquals(null, playlists.create("Brand New", emptyList()) { done.complete(it) })
                "delete" -> assertEquals(null, playlists.delete(p1) { done.complete(it) })
            }
            testScheduler.runCurrent()
            assertTrue("$op: write must be held in flight", writeEntered.isCompleted)
            val duringStart = listCount.get()

            // Advance 60 s across two 30 s look times, with a peer hint arriving mid-hold.
            t += 30_000; testScheduler.advanceTimeBy(30_000); testScheduler.runCurrent()
            keeping.playlistHintReceived(listOf("p1"), all = false)
            testScheduler.runCurrent()
            t += 30_000; testScheduler.advanceTimeBy(30_000); testScheduler.runCurrent()
            assertEquals("$op: zero list requests during 60 s hold across two looks + hint", duringStart, listCount.get())

            // Release the held write: settle completes and triggers exactly 1 list request.
            writeGate.complete(Unit)
            testScheduler.runCurrent()
            assertTrue("$op: write completed", done.isCompleted && done.await())
            assertEquals("$op: exactly one list request after settle", duringStart + 1, listCount.get())

            // No duplicate request for the next 20 s.
            t += 20_000; testScheduler.advanceTimeBy(20_000); testScheduler.runCurrent()
            assertEquals("$op: no duplicate list request within 20 s after settle", duringStart + 1, listCount.get())

            look.cancel()
            keeping.close()
            testScope.cancel()
        }
    }

    /** P85 step 2 (F5 first half): hints discarded while hidden; returning to the front reads the
     *  playing playlist once so Up Next (pages.changes) follows the new order; nothing is read when
     *  nothing from a playlist is playing or while offline. */
    @Test
    fun p85ReturnToFrontReadsPlayingPlaylistOnceAndSkipsWhenIdleOrOffline() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        kotlinx.coroutines.delay(50)

        // Start playing a playlist, then hide/lock the phone.
        playingKey = "playlist:p-play"
        rig.keeping.front.value = false
        kotlinx.coroutines.delay(50)

        // Hints while hidden are discarded and ask nothing.
        rig.keeping.playlistHintReceived(listOf("p-play"), all = false)
        rig.keeping.playlistHintReceived(null, all = true)
        kotlinx.coroutines.delay(100)
        assertTrue("hidden hints must not ask playing playlist", detailAsks.tryReceive().isFailure)

        // Collect PageCache.changes (what PlaybackService collects to update Up Next).
        val seenUpNext = CompletableDeferred<List<String>>()
        val collector = scope.launch {
            rig.pages.changes.first { it.key == "playlist:p-play" }.let { change ->
                val pl = change.value as Playlist
                seenUpNext.complete(pl.songs.map { it.id })
            }
        }
        kotlinx.coroutines.delay(20)

        // Return to the front -> exactly one read of the playing playlist; Up Next follows it.
        rig.keeping.front.value = true
        val (id, d) = withTimeout(never) { detailAsks.receive() }
        assertEquals("p-play", id)
        d.complete(Playlist(id = "p-play", name = "Road", owner = "wren", songs = listOf(s2, s1), songCount = 2))
        assertEquals(listOf("s2", "s1"), withTimeout(never) { seenUpNext.await() })
        collector.cancel()
        kotlinx.coroutines.delay(120)
        assertTrue("returning to front must read playing playlist only once", detailAsks.tryReceive().isFailure)

        // Nothing read when nothing from a playlist is playing (null or album source).
        for (source in listOf(null, "album:a1")) {
            playingKey = source
            rig.keeping.front.value = false
            kotlinx.coroutines.delay(50)
            rig.keeping.front.value = true
            kotlinx.coroutines.delay(120)
            assertTrue("source=$source must not read any playlist on return", detailAsks.tryReceive().isFailure)
        }

        // Nothing read while offline.
        playingKey = "playlist:p-play"
        offline.value = true
        rig.keeping.front.value = false
        kotlinx.coroutines.delay(50)
        rig.keeping.front.value = true
        kotlinx.coroutines.delay(120)
        assertTrue("offline return to front must not read playing playlist", detailAsks.tryReceive().isFailure)
        offline.value = false

        rig.keeping.close()
    }
}
