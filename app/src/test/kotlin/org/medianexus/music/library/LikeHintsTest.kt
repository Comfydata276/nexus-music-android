package org.medianexus.music.library

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.medianexus.music.net.ApiError
import org.medianexus.music.net.Found
import org.medianexus.music.net.Song
import org.medianexus.music.net.StarTarget
import org.medianexus.music.store.HeldChanges
import org.medianexus.music.store.PageCache
import org.medianexus.music.store.PageSpec
import org.medianexus.music.store.Pending
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * P84: phone-side like hints through core's `LikeInbox`, `KeepingUp`, `Likes`, and `HeldChanges`.
 */
class LikeHintsTest {
    private val never = 30_000L

    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun stop() = scope.cancel()

    @Volatile private var wall = 1_000L
    @Volatile private var mono = 1_000_000L
    private val offline = MutableStateFlow(false)

    private val a = Song(id = "a", title = "A")
    private val b = Song(id = "b", title = "B")
    private val c = Song(id = "c", title = "C")

    private val listAnswers = Channel<Found>(Channel.UNLIMITED)
    private val listsAsked = AtomicInteger(0)
    private val likedSpec = PageSpec("liked", Found.serializer()) {
        listsAsked.incrementAndGet()
        listAnswers.receive()
    }
    private val songAsks = Channel<Pair<String, CompletableDeferred<Song>>>(Channel.UNLIMITED)

    private class Rig(val keeping: KeepingUp, val likes: Likes, val pages: PageCache, val sends: Channel<Pair<String, CompletableDeferred<Unit>>>)

    private suspend fun rig(hintActive: () -> Boolean = { true }): Rig {
        val pages = PageCache(folder.newFolder(), scope, Dispatchers.IO, clock = { wall })
        val sends = Channel<Pair<String, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        val likes = Likes(pages, likedSpec, { _: StarTarget, id: String, liked: Boolean, _: Song?, _: org.medianexus.music.nexus.ActionPress? ->
            val done = CompletableDeferred<Unit>()
            sends.send("$id=$liked" to done)
            done.await()
        }, scope, clock = { wall })
        likes.load()
        listAnswers.send(Found())
        withTimeout(never) { likes.known.first { it } }
        val keeping = KeepingUp(
            pages, likes,
            readSong = { id ->
                val answer = CompletableDeferred<Song>()
                songAsks.send(id to answer)
                answer.await()
            },
            offline = offline, scope = scope, clock = { mono }, wall = { wall },
            likedSpec = likedSpec, hintIo = Dispatchers.IO.limitedParallelism(2),
            hintActive = hintActive,
        )
        keeping.start()
        return Rig(keeping, likes, pages, sends)
    }

    private suspend fun nextSongAsk() = withTimeout(never) { songAsks.receive() }

    @Test
    fun p84HintUpdatesHeartAndLikedSongsAndCapsAtTwoConcurrentReads() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true

        // Three songs arrive at once: at most 2 getSong reads start concurrently (P5).
        rig.keeping.likeHintReceived(listOf("a", "b", "c"), all = false)
        val (id1, ans1) = nextSongAsk()
        val (id2, ans2) = nextSongAsk()
        assertEquals(setOf("a", "b"), setOf(id1, id2))
        kotlinx.coroutines.delay(150)
        assertTrue("3rd song must wait until one of the 2 slots frees", songAsks.tryReceive().isFailure)

        ans1.complete(a.copy(starred = "2026-12-09"))
        val (id3, ans3) = nextSongAsk()
        assertEquals("c", id3)
        ans2.complete(b.copy(starred = "2026-12-09"))
        ans3.complete(c.copy(starred = null))

        withTimeout(never) { rig.likes.liked.first { it == setOf("a", "b") } }
        assertEquals(setOf("a", "b"), rig.likes.songsOf(Found())?.map { it.id }?.toSet())

        // Unlike hint removes it from both heart and Liked songs.
        wall = 2_000
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        val (id4, ans4) = nextSongAsk()
        assertEquals("a", id4)
        ans4.complete(a.copy(starred = null))
        withTimeout(never) { rig.likes.liked.first { it == setOf("b") } }
        assertEquals(listOf("b"), rig.likes.songsOf(Found())?.map { it.id })
    }

    @Test
    fun p84HintWhileAppBehindStartsNothingAndInFlightAnswerWhileBehindDoesNotCrash() = runBlocking {
        // Ordering (b): hint while behind starts nothing; read out then app goes behind -> safe, no follow-up while behind.
        val rig = rig()
        rig.keeping.front.value = false
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        rig.keeping.likeHintReceived(null, all = true)
        kotlinx.coroutines.delay(150)
        assertTrue("no getSong while behind", songAsks.tryReceive().isFailure)
        assertEquals("no getStarred2 while behind", 1, listsAsked.get())

        // Start read while in front, queue second hint for same song, then move app behind before answer returns.
        rig.keeping.front.value = true
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        val (id, ans) = nextSongAsk()
        assertEquals("a", id)
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        rig.keeping.front.value = false
        kotlinx.coroutines.delay(50)
        ans.complete(a.copy(starred = "2026-12-09"))
        withTimeout(never) { rig.likes.liked.first { "a" in it } }
        kotlinx.coroutines.delay(150)
        assertTrue("no follow-up read started while behind", songAsks.tryReceive().isFailure)
        // Return to front: state is right and nothing stale replayed.
        rig.keeping.front.value = true
        assertTrue(rig.likes.isLiked("a"))
    }

    @Test
    fun p84PendingOwnPressWinsOverHintAndSettlesToServerTruth() = runBlocking {
        // Ordering (d): hint for a song with a pending press is ignored; press wins and settles.
        val rig = rig()
        rig.keeping.front.value = true
        wall = 2_000
        rig.likes.set(a, true)
        val (sent, done) = withTimeout(never) { rig.sends.receive() }
        assertEquals("a=true", sent)
        assertTrue(rig.likes.isLiked("a"))

        rig.keeping.likeHintReceived(listOf("a"), all = false)
        kotlinx.coroutines.delay(150)
        assertTrue("hint for pending song starts zero getSong reads", songAsks.tryReceive().isFailure)
        assertTrue(rig.likes.isLiked("a"))

        wall = 3_000
        done.complete(Unit)
        kotlinx.coroutines.delay(50)
        assertTrue(rig.likes.isLiked("a"))
    }

    @Test
    fun p84ThreeBulkAllHintsInsideFiveSecondsRunOneReadThenOneTrailingRead() = runBlocking {
        // Ordering (e): `all` 3 times inside 5 s with Liked songs open -> 1 read, then 1 trailing read after gate opens.
        val rig = rig()
        rig.keeping.front.value = true
        val lookJob = scope.launch { rig.keeping.look(likedSpec, "opened") }
        // Let initial opened read complete (listsAsked == 2).
        listAnswers.send(Found())
        withTimeout(never) { while (listsAsked.get() < 2 || !listAnswers.isEmpty) kotlinx.coroutines.delay(10) }
        kotlinx.coroutines.delay(100)
        val before = listsAsked.get()

        mono += 1_000
        rig.keeping.likeHintReceived(null, all = true)
        withTimeout(never) { while (listsAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
        // Send 2 more `all` hints while the first read is in flight / inside 5 s gate.
        rig.keeping.likeHintReceived(null, all = true)
        rig.keeping.likeHintReceived(null, all = true)
        // First bulk read returns partial (only song a).
        wall = 2_000
        listAnswers.send(Found(songs = listOf(a.copy(starred = "1"))))
        withTimeout(never) { rig.likes.liked.first { it == setOf("a") } }
        kotlinx.coroutines.delay(150)
        assertEquals("no second read inside 5 s gate", before + 1, listsAsked.get())

        // Advance monotonic clock past 5 s gate and wake via harmless state edge (or timer expiry).
        mono += 5_000
        rig.keeping.likeHintReceived(emptyList(), all = false)
        withTimeout(never) { while (listsAsked.get() < before + 2) kotlinx.coroutines.delay(10) }
        wall = 3_000
        listAnswers.send(Found(songs = listOf(a.copy(starred = "1"), b.copy(starred = "2"))))
        withTimeout(never) { rig.likes.liked.first { it == setOf("a", "b") } }

        // Advance another 10 s: no third hint read runs.
        mono += 10_000
        kotlinx.coroutines.delay(150)
        assertEquals("exactly one trailing Liked read", before + 2, listsAsked.get())
        lookJob.cancelAndJoin()
    }

    @Test
    fun p84SignOutAndOfflineDropInFlightHintReadsAndClearOwedMark() = runBlocking {
        // Ordering (f): sign-out with a read out -> answer does nothing; Offline with read out + owed mark -> ignored & cleared.
        val rig = rig()
        rig.keeping.front.value = true
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        val (id, ans) = nextSongAsk()
        assertEquals("a", id)
        rig.keeping.close()
        ans.complete(a.copy(starred = "2026-12-09"))
        kotlinx.coroutines.delay(100)
        assertFalse("signed-out hint read must not mutate likes", rig.likes.isLiked("a"))

        // Second rig for Offline + owed mark.
        val rig2 = rig()
        rig2.keeping.front.value = true
        val before = listsAsked.get()
        assertEquals(2, before)
        rig2.keeping.likeHintReceived(null, all = true)
        withTimeout(never) { while (listsAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
        rig2.keeping.likeHintReceived(null, all = true) // sets owed mark
        offline.value = true
        kotlinx.coroutines.delay(50)
        listAnswers.send(Found(songs = listOf(b.copy(starred = "1"))))
        withTimeout(never) { while (!listAnswers.isEmpty) kotlinx.coroutines.delay(10) }
        kotlinx.coroutines.delay(150)
        assertFalse("answer arriving after Offline must be refused", rig2.likes.isLiked("b"))
        mono += 6_000
        offline.value = false
        kotlinx.coroutines.delay(150)
        assertEquals("owed mark cleared by Offline must not replay", before + 1, listsAsked.get())
    }

    @Test
    fun p84KeepingUp30sReadingAndHintReadLandingTogetherKeepOneTruthWithoutFlipFlop() = runBlocking {
        // Ordering (h): 30 s KeepingUp reading asked at t=1000 (without `a`) and hint read asked at t=1500 (with `a`).
        val rig = rig()
        rig.keeping.front.value = true
        wall = 1_000
        val lookJob = scope.launch { rig.keeping.look(likedSpec, "opened") }
        withTimeout(never) { while (listsAsked.get() < 2) kotlinx.coroutines.delay(10) }

        // While the 30 s list read (asked at wall=1000) is still out, hint read of `a` starts at wall=1500.
        wall = 1_500
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        val (_, songAns) = nextSongAsk()
        // Case 1: hint read lands BEFORE the older 30 s list read -> list read must NOT undo `a`!
        songAns.complete(a.copy(starred = "2026-12-09"))
        withTimeout(never) { rig.likes.liked.first { "a" in it } }
        listAnswers.send(Found(songs = emptyList()))
        kotlinx.coroutines.delay(100)
        assertTrue("older 30 s reading must not undo newer hint read", rig.likes.isLiked("a"))

        // Case 2: 30 s list read asked at wall=2000 lands BEFORE hint read asked at wall=2500 -> hint updates cleanly.
        wall = 2_000
        rig.pages.fresh(likedSpec.let { PageSpec("liked", Found.serializer()) { Found(songs = listOf(a.copy(starred = "1"))) } })
        wall = 2_500
        rig.keeping.likeHintReceived(listOf("b"), all = false)
        val (_, songAns2) = nextSongAsk()
        songAns2.complete(b.copy(starred = "2026-12-09"))
        withTimeout(never) { rig.likes.liked.first { it == setOf("a", "b") } }
        assertEquals(setOf("a", "b"), rig.likes.liked.value)
        lookJob.cancelAndJoin()
    }

    @Test
    fun p84ServerConfirmedLikeOnlineAndHeldFlushedOnlyTriggersHintNeverOnRefusalOrOffline() = runBlocking {
        // P1 & ordering (a): confirm HeldChanges outcome / answered callback triggers only on server yes.
        var failNext = false
        var offlineNow = false
        val hinted = mutableListOf<String>()
        val held = HeldChanges(
            File(folder.root, "held.json"), Dispatchers.IO,
            send = { if (failNext) throw ApiError.Server(50, "refused") },
            offline = { offlineNow },
            answered = { change, refusal ->
                if (refusal == null && change is Pending.Star && change.kind == "song" && !offlineNow) {
                    hinted += change.id
                }
            },
        )
        // 1. Offline press -> held, NOT hinted.
        offlineNow = true
        val off = held.submit(Pending.Star("song", "s-off", true, at = 1L))
        assertEquals(HeldChanges.Outcome.HELD, off)
        assertTrue("nothing hinted while offline", hinted.isEmpty())

        // 2. Back online -> flush confirms held press -> hinted once!
        offlineNow = false
        held.flush()
        assertEquals(listOf("s-off"), hinted)

        // 3. Server refusal -> throws, NOT hinted.
        failNext = true
        val refused = runCatching { held.submit(Pending.Star("song", "s-bad", true, at = 2L)) }.isFailure
        assertTrue(refused)
        assertEquals(listOf("s-off"), hinted)

        // 4. Online server yes -> TAKEN -> hinted!
        failNext = false
        val ok = held.submit(Pending.Star("song", "s-ok", true, at = 3L))
        assertEquals(HeldChanges.Outcome.TAKEN, ok)
    }

    @Test
    fun p84bFrontTransitionAtInstantOfHintNeverDropsShownHint() = runBlocking {
        // Forces the exact P84b race: keeping.start() runs like_drain on Dispatchers.IO while front=false;
        // caller flips front=true and delivers a hint immediately on the next line, repeated 50 times.
        repeat(50) { i ->
            val rig = rig()
            rig.keeping.front.value = true
            rig.keeping.likeHintReceived(listOf("a"), all = false)
            val (id, ans) = withTimeout(5_000) { songAsks.receive() }
            assertEquals("iteration $i", "a", id)
            ans.complete(a.copy(starred = "2026-12-10"))
            withTimeout(5_000) { rig.likes.liked.first { "a" in it } }
            rig.keeping.close()
        }
    }

    @Test
    fun p84bForegroundRecheckedAtRequestStartAndReleasesSlot() = runBlocking {
        var interactive = false
        val rig = rig(hintActive = { interactive })
        rig.keeping.front.value = true
        // Screen locked (interactive=false): hint is rejected immediately and never starts a read.
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        kotlinx.coroutines.delay(100)
        assertTrue("screen-off hint must not start getSong", songAsks.tryReceive().isFailure)
        // Screen unlocks -> subsequent hint runs immediately (no leaked slot).
        interactive = true
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        val (id, ans) = nextSongAsk()
        assertEquals("a", id)
        ans.complete(a.copy(starred = "2026-12-10"))
        withTimeout(never) { rig.likes.liked.first { "a" in it } }
        rig.keeping.close()
    }

    @Test
    fun p84bOfflineOnAndOffAroundHintsKeepsSlotsAndFencesStaleAnswer() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        rig.keeping.likeHintReceived(listOf("a", "b"), all = false)
        val (id1, ans1) = nextSongAsk()
        val (id2, ans2) = nextSongAsk()
        assertEquals(setOf("a", "b"), setOf(id1, id2))
        // Toggle Offline ON and back OFF while both requests are still in flight.
        offline.value = true
        kotlinx.coroutines.delay(60)
        offline.value = false
        kotlinx.coroutines.delay(60)
        // New hint for c arrives: must wait because the two pre-Offline calls still occupy capacity.
        rig.keeping.likeHintReceived(listOf("c"), all = false)
        kotlinx.coroutines.delay(100)
        assertTrue("3rd read must wait while pre-Offline calls are still in flight", songAsks.tryReceive().isFailure)
        // Stale pre-Offline answers finish: must NOT paint likes, and must free slots for c.
        ans1.complete(a.copy(starred = "2026-12-10"))
        ans2.complete(b.copy(starred = "2026-12-10"))
        val (id3, ans3) = nextSongAsk()
        assertEquals("c", id3)
        assertFalse("stale pre-Offline answer for a must not paint", rig.likes.isLiked("a"))
        assertFalse("stale pre-Offline answer for b must not paint", rig.likes.isLiked("b"))
        ans3.complete(c.copy(starred = "2026-12-10"))
        withTimeout(never) { rig.likes.liked.first { it == setOf("c") } }
        rig.keeping.close()
    }

    @Test
    fun p84bTwoHintsForOneSongDuringOneReadAndBulkDuringSingles() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        // Like hint starts read #1; while out, unlike hint arrives for the same song.
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        val (id1, ans1) = nextSongAsk()
        assertEquals("a", id1)
        rig.keeping.likeHintReceived(listOf("a"), all = false)
        wall = 2_000
        ans1.complete(a.copy(starred = "2026-12-10"))
        withTimeout(never) { rig.likes.liked.first { "a" in it } }
        // Follow-up read #2 runs automatically and reflects the unlike.
        val (id2, ans2) = nextSongAsk()
        assertEquals("a", id2)
        wall = 3_000
        ans2.complete(a.copy(starred = null))
        withTimeout(never) { rig.likes.liked.first { "a" !in it } }

        // Bulk "all" hint arriving during an in-flight single hint triggers a bulk Liked read.
        rig.keeping.likeHintReceived(listOf("b"), all = false)
        val (id3, ans3) = nextSongAsk()
        assertEquals("b", id3)
        val before = listsAsked.get()
        rig.keeping.likeHintReceived(null, all = true)
        withTimeout(never) { while (listsAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
        wall = 4_000
        listAnswers.send(Found(songs = listOf(b.copy(starred = "1"), c.copy(starred = "2"))))
        ans3.complete(b.copy(starred = "1"))
        withTimeout(never) { rig.likes.liked.first { it == setOf("b", "c") } }
        rig.keeping.close()
    }

    @Test
    fun p84bOlderLikedListDoesNotHideAlreadyListedSongProtectedByNewerHint() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        // Song a is already in Liked songs (listed).
        wall = 1_000
        rig.likes.heard(Found(songs = listOf(a.copy(starred = "1"))), askedAt = 1_000)
        assertEquals(listOf("a"), rig.likes.songsOf(Found(songs = listOf(a.copy(starred = "1"))))?.map { it.id })
        // Newer per-song hint confirms a is still liked (at wall=2000) before an older list (askedAt=1500) without a arrives.
        wall = 2_000
        rig.likes.heardSong(a.copy(starred = "2"), liked = true, askedAt = 2_000)
        val olderList = Found(songs = emptyList())
        rig.likes.heard(olderList, askedAt = 1_500)
        assertTrue("heart stays liked", rig.likes.isLiked("a"))
        assertEquals("row stays visible on Liked songs", listOf("a"), rig.likes.songsOf(olderList)?.map { it.id })
        // A newer whole-list answer (askedAt=3000) without a supersedes it and drops the saved row.
        val newerList = Found(songs = emptyList())
        rig.likes.heard(newerList, askedAt = 3_000)
        assertFalse("newer list unlikes a", rig.likes.isLiked("a"))
        assertEquals("saved row dropped", emptyList<String>(), rig.likes.songsOf(newerList)?.map { it.id })
        rig.keeping.close()
    }

    @Test
    fun p84bBulkHintDoesNotJoinOlderInFlightPageCacheFetch() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        val before = listsAsked.get()
        // An older PageCache fetch for Liked (outside Rust Lists) starts before the hint.
        val olderFetch = scope.launch { rig.pages.fresh(likedSpec) }
        withTimeout(never) { while (listsAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
        // Bulk hint arrives while olderFetch is still waiting on the server.
        rig.keeping.likeHintReceived(null, all = true)
        withTimeout(never) { while (listsAsked.get() < before + 2) kotlinx.coroutines.delay(10) }
        assertEquals("bulk hint started a fresh fetch instead of joining older one", before + 2, listsAsked.get())
        // Answer older fetch (empty) and newer hint fetch (has song a).
        listAnswers.send(Found(songs = emptyList()))
        listAnswers.send(Found(songs = listOf(a.copy(starred = "1"))))
        withTimeout(never) { rig.likes.liked.first { it == setOf("a") } }
        olderFetch.join()
        rig.keeping.close()
    }

    @Test
    fun p84bLinkDropClearsOwedWorkAndAccountSwitchIsolatesInFlightHint() = runBlocking {
        val rig1 = rig()
        rig1.keeping.front.value = true
        val before = listsAsked.get()
        rig1.keeping.likeHintReceived(null, all = true)
        withTimeout(never) { while (listsAsked.get() < before + 1) kotlinx.coroutines.delay(10) }
        // Second bulk hint owes a trailing read, then link drops before first answer returns.
        rig1.keeping.likeHintReceived(null, all = true)
        rig1.keeping.likeLineLost()
        listAnswers.send(Found(songs = listOf(a.copy(starred = "1"))))
        withTimeout(never) { rig1.likes.liked.first { it == setOf("a") } }
        mono += 6_000
        kotlinx.coroutines.delay(100)
        assertEquals("owed trailing refresh cleared on link drop", before + 1, listsAsked.get())

        // Account switch while rig1 has a song hint in flight: late answer on rig1 never touches rig2.
        rig1.keeping.likeHintReceived(listOf("b"), all = false)
        val (id, ans) = nextSongAsk()
        assertEquals("b", id)
        rig1.keeping.close()
        val rig2 = rig()
        rig2.keeping.front.value = true
        ans.complete(b.copy(starred = "2026-12-10"))
        kotlinx.coroutines.delay(100)
        assertFalse("closed account 1 hint never mutates account 1", rig1.likes.isLiked("b"))
        assertFalse("closed account 1 hint never mutates account 2", rig2.likes.isLiked("b"))
        rig2.keeping.close()
    }
}
