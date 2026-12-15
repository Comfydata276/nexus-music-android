package org.medianexus.music.ui.search

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.library.CopyStamp
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.FeaturePost
import org.medianexus.music.nexus.FeatureResult
import org.medianexus.music.store.SongTable

internal fun lyricCopy(songs: List<Song>) = LibrarySnapshot(
    SongTable.Builder().apply { songs.forEach { add(it) } }.build(),
    emptyList(), emptyList(), CopyStamp(songs.size.toLong(), "", 1), complete = true,
)

internal val lyricScope = AppScope(buildJsonObject {
    put("backend", "0123456789abcdef0123456789abcdef")
    put("account", 1)
    put("restore", 19)
    put("life", 3)
})

@OptIn(ExperimentalCoroutinesApi::class)
class LyricSearchTest {
    private val songs = (1..85).map { Song(id = "s$it", title = "Lantern $it") }
    private val copy = lyricCopy(songs)
    private val words = "Saffron bells"
    private val reply = FeatureResult.Checked(200,
        """{"hits":[{"id":"gone"},{"id":"s5"},{"id":"s8","line":"Saffron bells drift west"},{"id":"s1"},{"id":"s7"}]}""")

    private fun search(
        current: () -> Boolean = { true },
        clock: () -> Long = { 0L },
        post: suspend (FeaturePost) -> FeatureResult,
    ) = LyricSearch(copy, lyricScope, current, clock) { request, allowed ->
        check(allowed())
        post(request)
    }

    @Test fun onePrivatePostAfterQuietUsesTheOriginalWordsAndTheCurrentRestore() = runTest {
        val calls = mutableListOf<FeaturePost>()
        val source = search { calls += it; reply }
        val pending = async { source.lookup(words) }
        advanceTimeBy(249)
        assertTrue(calls.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, calls.size)
        assertEquals("/nexus/api/lyrics-search", calls.single().path)
        val body = Json.parseToJsonElement(calls.single().body).jsonObject
        assertEquals(words, body.getValue("words").jsonPrimitive.content)
        assertEquals("19", body.getValue("head").jsonObject.getValue("restore").jsonPrimitive.content)
        val hits = checkNotNull(pending.await())
        val rows = hits.rows(songs.take(6))
        assertEquals(listOf("s1", "s2", "s3", "s4", "s5", "s8"), rows.all.map { it.id })
        assertEquals(listOf("s1", "s2", "s3", "s4", "s5", "s6", "s8", "s7"), rows.songs.map { it.id })
        assertTrue(rows.lines.containsKey("s1"))
        assertNull(rows.lines["s1"])
        assertEquals("Saffron bells drift west", rows.lines["s8"])
        assertFalse(rows.lines.containsKey("gone"))
        assertEquals(listOf("s5", "s8", "s1", "s7"), hits.rows(emptyList()).all.map { it.id })
        assertEquals(1, calls.size)
    }

    @Test fun verifiesTheBoundsBeforeAskingAndKeepsSixtyPlusTwenty() = runTest {
        var count = 0
        val source = search {
            count++
            FeatureResult.Checked(200, songs.drop(60).take(20).joinToString(",", """{"hits":[""", "]}") { """{"id":"${it.id}"}""" })
        }
        for (text in listOf("", "saffron", "a b", words.repeat(20))) assertNull(source.lookup(text))
        assertEquals(0, count)
        val rows = checkNotNull(source.lookup("光の鐘")).rows(songs)
        assertEquals(songs.take(80).map { it.id }, rows.songs.map { it.id })
        assertEquals(6, rows.all.size)
        assertEquals(1, count)
    }

    @Test fun aSubmissionReplacedBeforeDispatchDoesNotSendEvenBeforeThePageRecomposes() = runTest {
        var generation = 1
        var asked = 0
        val source = search { asked++; reply }
        val pending = async { source.lookup(words, stillWanted = { generation == 1 }) }
        advanceTimeBy(249)
        generation++
        advanceTimeBy(1)
        assertNull(pending.await())
        assertEquals(0, asked)
        assertTrue(source.lookup(words, stillWanted = { generation == 2 }) != null)
        assertEquals(1, asked)
    }

    @Test fun deadlineCancelsOneCallWithoutRetryAndFrozenTimeCounts() = runTest {
        var cancelled = 0
        val request = async {
            search {
                try { awaitCancellation() } finally { cancelled++ }
            }.lookup(words)
        }
        advanceTimeBy(250 + 799)
        assertFalse(request.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, cancelled)
        assertNull(request.await())
        var now = 0L
        assertNull(search(clock = { now }) { now += 801; reply }.lookup(words))
    }

    @Test fun staleScopeCancellationBadAnswersAndFailureContributeNothing() = runTest {
        var live = true
        var calls = 0
        val source = search(current = { live }) { calls++; live = false; reply }
        assertNull(source.lookup(words))
        assertNull(source.lookup(words))
        assertEquals(1, calls)
        for (bad in listOf(FeatureResult.NoRoom, FeatureResult.NotAvailable, FeatureResult.Invalid,
            FeatureResult.Checked(503, "{}"), FeatureResult.Checked(200, """{"hits":[{"id":"!"}]}"""))) {
            assertNull(search { bad }.lookup(words))
        }
        val started = CompletableDeferred<Unit>()
        var stopped = false
        val task = async { search {
            started.complete(Unit)
            try { awaitCancellation() } finally { stopped = true }
        }.lookup(words) }
        advanceTimeBy(251)
        assertTrue(started.isCompleted)
        task.cancelAndJoin()
        assertTrue(stopped)
    }
}
