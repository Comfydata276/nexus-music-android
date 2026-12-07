package org.medianexus.music.playback

import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The car record's words are its own (closing round of P77, Z1): the same in a minified
 * release build as in a debug build, so none comes from a class's or a constant's name. And
 * nothing the record does can change or hold back what the car is answered (Z3).
 */
class CarRecordWordsTest {
    @get:Rule val folder = TemporaryFolder()

    /** Every kind of folder there is, one of each: a new kind added to [CarNode] fails to
     *  compile in [CarRecordWords.folderWords] (its `when` has no else) until it has words, and
     *  belongs here too. */
    private val everyKind: Map<CarNode, String> = mapOf(
        CarNode.Root to "the top",
        CarNode.Home to "Home",
        CarNode.Playlists to "Playlists",
        CarNode.Library to "Library",
        CarNode.Albums to "Albums",
        CarNode.Artists to "Artists",
        CarNode.Genres to "Genres",
        CarNode.Radio to "Radio",
        CarNode.Liked to "Liked songs",
        CarNode.AlbumLetter("Q") to "albums by letter",
        CarNode.ArtistLetter("Q") to "artists by letter",
        CarNode.Album("al-made-up") to "an album",
        CarNode.Artist("ar-made-up") to "an artist",
        CarNode.Playlist("pl-made-up") to "a playlist",
        CarNode.Genre("Made-up Genre") to "a genre",
        CarNode.Track("s-made-up", ListRef.Liked, 2) to "a song",
        CarNode.Shuffle(ListRef.Liked) to "Shuffle",
        CarNode.PlayAll(ListRef.Liked) to "Play all",
        CarNode.Order(ListRef.Liked) to "the order menu",
        CarNode.OrderChoice(ListRef.Liked, "ticket", 1) to "an order chosen",
        CarNode.AlbumsBy("newest") to "albums in the server's order",
        CarNode.Part(CarNode.Playlist("pl-made-up"), 0, 100) to "part of a playlist",
        CarNode.Downloads to "Downloads",
        CarNode.DownloadedSongs to "downloaded songs",
        CarNode.DownloadedAlbum("al-made-up") to "a downloaded album",
        CarNode.DownloadedList("liked") to "a downloaded list",
        CarNode.Mix("on-repeat") to "a mix",
    )

    @Test
    fun everyKindOfFolderHasItsOwnFixedWords() {
        for ((node, words) in everyKind) assertEquals(node.toString(), words, CarRecordWords.folderWords(node))
        // Never anything of the person's (an id, a title, a genre's or a letter's name).
        for (node in everyKind.keys) {
            val said = CarRecordWords.folderWords(node)
            for (private in listOf("made-up", "Made-up", "Q", "ticket", "on-repeat", "newest")) {
                assertFalse("$node said $said", said.contains(private))
            }
        }
    }

    @Test
    fun aMediaIdIsNamedByItsKindAndNotByAClass() {
        assertEquals("Home", CarRecordWords.folderWords(CarIds.format(CarNode.Home)))
        assertEquals("the top", CarRecordWords.folderWords(CarIds.ROOT))
        assertEquals("unknown", CarRecordWords.folderWords("nothing/we/know"))
        assertEquals("tap to try again", CarRecordWords.folderWords(CarIds.retryFolder(CarIds.format(CarNode.Home), 1)))
    }

    @Test
    fun everyKindOfTroubleHasWordsThatAreNotItsConstantsName() {
        for (kind in CarTrouble.entries) {
            val said = CarRecordWords.troubleWords(kind)
            assertTrue(kind.name, said.isNotBlank())
            assertFalse(kind.name, said.equals(kind.name, ignoreCase = true) || said.contains('_'))
        }
        assertEquals(CarTrouble.entries.size, CarTrouble.entries.map(CarRecordWords::troubleWords).toSet().size)
    }

    @Test
    fun whateverTheRecordThrowsTheCarGetsTheSameAnswer() {
        val answer = Futures.immediateFuture("the folder")
        assertSame(answer, CarRecordWords.recorded(answer) { throw IllegalStateException("the record broke") })
        assertSame(answer, CarRecordWords.recorded(answer) { throw StackOverflowError() })
        // A listener the record adds, throwing as the answer arrives: the answer is still it.
        val later = SettableFuture.create<String>()
        assertSame(later, CarRecordWords.recorded(later) { f ->
            f.addListener({ CarRecordWords.quietly { throw IllegalStateException("late") } }, MoreExecutors.directExecutor())
        })
        later.set("the folder")
        assertEquals("the folder", later.get())
    }

    @Test
    fun aRecordThatCannotQueueOrRunNeverThrowsToItsCaller() {
        val broken = CarLog(File(folder.root, "car-record.json"), wall = { 0L }, since = { 0L }, awake = { 0L },
            run = { throw java.util.concurrent.RejectedExecutionException("no thread") }, every = { _, _ -> null })
        broken.car(true)
        broken.folder("com.android.car.media", "Home", 1, 1, null, car = true)
        assertTrue(broken.section().startsWith("Car: the record could not be read just now."))
        // And a task that throws as it runs ends there.
        val log = CarLog(File(folder.root, "car-record2.json"), wall = { 0L }, since = { 0L }, awake = { 0L }, run = { it.run() }, every = { _, _ -> throw IllegalStateException("no beat") })
        log.car(true)
        log.car(false)
        assertEquals(1, log.book().sessions.size)
    }
}
