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
import org.medianexus.music.core.Core
import org.medianexus.music.net.Found
import org.medianexus.music.net.Song
import org.medianexus.music.net.StarTarget
import org.medianexus.music.store.PageCache
import org.medianexus.music.store.PageSpec

/**
 * P76: the heart shown and the open own lists keep up by themselves at core's pace, and every
 * hostile ordering the lead named comes out as a person would want. Each test decides when the
 * server answers (every read waits on something the test opens), so none depends on timing.
 */
class KeepingUpTest {
    private val never = 120_000L

    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun stop() = scope.cancel()

    @Volatile private var wall = 1_000L
    @Volatile private var mono = 1_000_000L
    private val offline = MutableStateFlow(false)

    private val a = Song(id = "a", title = "A")
    private val b = Song(id = "b", title = "B")

    /** Each reading of Liked songs waits for the test to hand its answer. */
    private val listAnswers = Channel<Found>(Channel.UNLIMITED)
    private val likedSpec = PageSpec("liked", Found.serializer()) { listAnswers.receive() }

    /** Each reading of one song: which song was asked, and the answer the test gives it. */
    private val songAsks = Channel<Pair<String, CompletableDeferred<Song>>>(Channel.UNLIMITED)

    private class Rig(val keeping: KeepingUp, val likes: Likes, val pages: PageCache, val sends: Channel<Pair<String, CompletableDeferred<Unit>>>)

    private suspend fun rig(): Rig {
        val pages = PageCache(folder.root, scope, Dispatchers.IO, clock = { wall })
        val sends = Channel<Pair<String, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        val likes = Likes(pages, likedSpec, { _: StarTarget, id: String, liked: Boolean, _: Song?, _: org.medianexus.music.nexus.ActionPress? ->
            val done = CompletableDeferred<Unit>()
            sends.send("$id=$liked" to done)
            done.await()
        }, scope, clock = { wall })
        likes.load()
        listAnswers.send(Found())
        withTimeout(never) { likes.known.first { it } }
        val keeping = KeepingUp(pages, likes, readSong = { id ->
            val answer = CompletableDeferred<Song>()
            songAsks.send(id to answer)
            answer.await()
        }, offline = offline, scope = scope, clock = { mono }, wall = { wall })
        keeping.start()
        return Rig(keeping, likes, pages, sends)
    }

    private suspend fun nextSongAsk(): Pair<String, CompletableDeferred<Song>> = withTimeout(never) { songAsks.receive() }

    private suspend fun Likes.waitFor(set: Set<String>) = withTimeout(never) { liked.first { it == set } }

    @Test
    fun aLikeMadeElsewhereReachesTheShownHeartByItself() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        rig.keeping.song.value = "a"
        val (id, answer) = nextSongAsk()
        assertEquals("a", id)
        answer.complete(a.copy(starred = "2026-12-09"))
        rig.likes.waitFor(setOf("a"))
        // Liked songs as drawn has it too (R4).
        assertEquals(listOf("a"), rig.likes.songsOf(Found())?.map { it.id })
    }

    @Test
    fun aReadingAskedBeforeAPressHereAndAnsweredAfterItLeavesThePress() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        rig.keeping.song.value = "a"
        val (_, answer) = nextSongAsk()
        wall = 2_000
        rig.likes.set(a, true)
        val (sent, done) = withTimeout(never) { rig.sends.receive() }
        assertEquals("a=true", sent)
        // The server's word, asked before the press: not liked. The press wins.
        answer.complete(a.copy(starred = null))
        wall = 3_000
        done.complete(Unit)
        rig.likes.waitFor(setOf("a"))
        // And answered after the press reached the server: the same.
        assertTrue(rig.likes.isLiked("a"))
    }

    @Test
    fun nextBetweenAPressAndItsAnswerLikesTheSongPressedAndDrawsTheNewSongsOwnHeart() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        rig.keeping.song.value = "a"
        nextSongAsk().second.complete(a.copy(starred = null))
        wall = 2_000
        rig.likes.set(a, true)
        val (sent, done) = withTimeout(never) { rig.sends.receive() }
        assertEquals("a=true", sent)
        // Next: B is drawn, and read at once.
        rig.keeping.song.value = "b"
        val (id, answer) = nextSongAsk()
        assertEquals("b", id)
        answer.complete(b.copy(starred = null))
        done.complete(Unit)
        rig.likes.waitFor(setOf("a"))
        assertFalse(rig.likes.isLiked("b"))
    }

    @Test
    fun aLikeLearnedBetweenALikedSongsAskAndItsAnswerIsNotUndoneByIt() = runBlocking {
        val rig = rig()
        // Liked songs asked at 2 000 (the server then had nothing) ...
        val look = scope.launch { rig.keeping.look(likedSpec, "opened") }
        wall = 3_000
        // ... the song shown read at 3 000: liked elsewhere meanwhile ...
        rig.keeping.front.value = true
        rig.keeping.song.value = "a"
        nextSongAsk().second.complete(a.copy(starred = "x"))
        rig.likes.waitFor(setOf("a"))
        // ... and the list's answer, asked before, comes after: the like stays.
        rig.likes.heard(Found(), askedAt = 2_000)
        assertTrue(rig.likes.isLiked("a"))
        // A reading of Liked songs asked after it is the newer word.
        rig.likes.heard(Found(), askedAt = 4_000)
        assertFalse(rig.likes.isLiked("a"))
        look.cancelAndJoin()
    }

    @Test
    fun signedOutBetweenAskAndAnswerNothingIsTakenOrDrawn() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        rig.keeping.song.value = "a"
        val (_, answer) = nextSongAsk()
        val look = scope.launch { rig.keeping.look(likedSpec, "opened") }
        withTimeout(never) { while (rig.pages.inFlightFor("liked") == 0) kotlinx.coroutines.delay(5) }
        rig.keeping.close()
        answer.complete(a.copy(starred = "x"))
        listAnswers.send(Found(songs = listOf(b)))
        look.cancelAndJoin()
        withTimeout(never) { while (rig.pages.inFlightFor("liked") > 0) kotlinx.coroutines.delay(5) }
        assertFalse(rig.likes.isLiked("a"))
        assertEquals(emptyList<Song>(), rig.pages.kept(likedSpec)?.songs.orEmpty())
    }

    @Test
    fun offlineSwitchedOnWithReadingsOutTakesNeitherAnswer() = runBlocking {
        val rig = rig()
        rig.keeping.front.value = true
        rig.keeping.song.value = "a"
        val (_, answer) = nextSongAsk()
        val look = scope.launch { rig.keeping.look(likedSpec, "opened") }
        withTimeout(never) { while (rig.pages.inFlightFor("liked") == 0) kotlinx.coroutines.delay(5) }
        offline.value = true
        answer.complete(a.copy(starred = "x"))
        listAnswers.send(Found(songs = listOf(b)))
        withTimeout(never) { while (rig.pages.inFlightFor("liked") > 0) kotlinx.coroutines.delay(5) }
        look.cancelAndJoin()
        assertFalse(rig.likes.isLiked("a"))
        assertEquals(emptyList<Song>(), rig.pages.kept(likedSpec)?.songs.orEmpty())
    }

    @Test
    fun sentToTheBackgroundWithALookOutItsAnswerIsNotDrawnOverANewerChange() = runBlocking {
        val rig = rig()
        val look = scope.launch { rig.keeping.look(likedSpec, "opened") }
        withTimeout(never) { while (rig.pages.inFlightFor("liked") == 0) kotlinx.coroutines.delay(5) }
        // The app goes to the background: the page stops looking; a like here changes the list.
        look.cancelAndJoin()
        rig.pages.put(likedSpec, Found(songs = listOf(a)))
        listAnswers.send(Found())
        withTimeout(never) { while (rig.pages.inFlightFor("liked") > 0) kotlinx.coroutines.delay(5) }
        assertEquals(listOf("a"), rig.pages.kept(likedSpec)?.songs?.map { it.id })
    }

    @Test
    fun nothingIsReadInTheBackground() = runBlocking {
        val rig = rig()
        rig.keeping.song.value = "a"
        rig.keeping.front.value = false
        kotlinx.coroutines.delay(200)
        assertTrue(songAsks.isEmpty)
        rig.keeping.front.value = true
        assertEquals("a", nextSongAsk().first)
    }

    @Test
    fun anUpdateThatComesByItselfKeepsTheScrollPlaceAndTheSelection() {
        val old = listOf("s1", "s2", "s3", "s4", "s5")
        // A like made elsewhere comes in at the top; s2 is unliked.
        val new = listOf("s0", "s1", "s3", "s4", "s5")
        // The row at the top of the view was s3 (place 2): it is at place 2 still...
        assertEquals(2L, Core.own(Core.OwnIn(call = "kept_place", old = old, new = new, first = 2)).at)
        // ... s1 at the top (place 0) is at place 1 now: the view moves with it, and the row that
        // came in above stays out of view.
        assertEquals(1L, Core.own(Core.OwnIn(call = "kept_place", old = old, new = new, first = 0)).at)
        // s1, s3 and s2 chosen: s1 and s3 stay chosen at their new places; s2 is gone.
        assertEquals(listOf(1, 2), Core.own(Core.OwnIn(call = "carry", old = old, new = new, places = listOf(0, 1, 2))).places)
    }
}
