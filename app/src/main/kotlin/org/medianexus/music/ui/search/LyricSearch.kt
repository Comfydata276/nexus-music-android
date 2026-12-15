package org.medianexus.music.ui.search

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.medianexus.music.core.Core
import org.medianexus.music.library.LibrarySnapshot
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.FeaturePost
import org.medianexus.music.nexus.FeatureResult

/** A single online session and a complete immutable library. Nothing here is saved. */
internal class LyricSearch(
    val snapshot: LibrarySnapshot,
    private val scope: AppScope,
    val current: () -> Boolean,
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val post: suspend (FeaturePost, () -> Boolean) -> FeatureResult,
) {
    /** Runs off the main thread. Time in the freezer counts against the deadline too. */
    suspend fun lookup(
        words: String,
        quietMs: Long = SearchModel.WAIT_MILLIS,
        stillWanted: () -> Boolean = { true },
    ): LyricHits? {
        delay(quietMs)
        if (!current() || !snapshot.complete || !stillWanted()) return null
        val start = clock()
        val request = Core.nexusLyrics(buildJsonObject {
            put("kind", "request")
            put("scope", scope.wire)
            put("words", words)
        })
        val ask = FeaturePost.read(request) ?: return null
        val deadline = start + request.getValue("within_ms").jsonPrimitive.long
        return withTimeoutOrNull(deadline - clock()) {
            val job = currentCoroutineContext().job
            // Nexus checks this again just before writing the headers. The model may
            // already have new words before Compose has cancelled the old effect.
            val allowed = { job.isActive && clock() < deadline && current() && stillWanted() }
            if (!allowed()) return@withTimeoutOrNull null
            val answer = post(ask, allowed) as? FeatureResult.Checked ?: return@withTimeoutOrNull null
            if (answer.status != 200 || !allowed()) return@withTimeoutOrNull null
            // The client has already checked the bounded answer. Only copy the songs it
            // names, in one pass over the ID column. Never ask Navidrome for a missing ID.
            val wanted = Json.parseToJsonElement(answer.body).jsonObject.getValue("hits").jsonArray
                .mapTo(HashSet()) { it.jsonObject.getValue("id").jsonPrimitive.content }
            val table = snapshot.songs
            val found = mutableMapOf<String, Song>()
            for (i in 0 until table.size) {
                if (wanted.isEmpty()) break
                if (i % 512 == 0) ensureActive()
                val id = table.id(i)
                if (wanted.remove(id)) found[id] = table.song(i)
            }
            if (found.isEmpty() || !allowed()) null else LyricHits(answer.body, found) { clock() < deadline }
        }
    }
}

/** A like can change title order without a new lookup. Reproject the answer for those IDs. */
internal class LyricHits(
    private val answer: String,
    private val found: Map<String, Song>,
    val inTime: () -> Boolean,
) {
    fun rows(ordinary: List<Song>): LyricRows {
        val merged = Core.nexusLyrics(buildJsonObject {
            put("kind", "merge")
            put("ordinary", JsonArray(ordinary.map { JsonPrimitive(it.id) }))
            put("available", JsonArray(found.keys.map(::JsonPrimitive)))
            put("answer", answer)
        })
        val byId = found + ordinary.associateBy { it.id }
        fun songs(name: String) = merged.getValue(name).jsonArray.map { byId.getValue(it.jsonPrimitive.content) }
        val lines = merged.getValue("lines").jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull }
        return LyricRows(songs("all"), songs("songs"), lines)
    }
}

/** A present ID with no line still gets the mark. */
internal class LyricRows(val all: List<Song>, val songs: List<Song>, val lines: Map<String, String?>) {
    fun apply(view: SearchView, chip: SearchKind): SearchView = when (chip) {
        SearchKind.ALL -> view.copy(songs = all, moreSongs = songs.size > all.size)
        SearchKind.SONGS -> view.copy(songs = songs)
        else -> view
    }
}
