package org.medianexus.music.sync

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.medianexus.music.BuildConfig
import org.medianexus.music.net.Song
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.NexusRecording
import org.medianexus.music.store.Played
import org.medianexus.music.store.RecentlyPlayed

/** The server's whole current-life projection or, until one is checked, the local journal. */
internal class NexusRecent(
    private val record: NexusRecord,
    private val recording: NexusRecording,
    private val history: RecentlyPlayed,
    private val knownSongs: (List<String>) -> Map<String, Song>,
    private val lookUp: suspend (String) -> Song?,
    private val person: String,
    private val checkedAllowed: () -> Boolean,
    private val publish: (List<Played>) -> Unit,
) {
    private val fetching = Mutex()
    private val publishing = Mutex()
    private var checkedScope: AppScope? = null
    private var visibleLife: JournalScope? = null
    private var watermark: JsonPrimitive? = null
    private var resolved = false
    private var checkedRows = emptyList<Played>()

    /** An old server projection cannot survive a changed restore or listening life. */
    suspend fun scopeChanged(scope: AppScope?) {
        publishing.withLock {
            // A temporarily unavailable feature session is not a new listening life.
            if (scope != null && (checkedScope?.let { it != scope } == true ||
                    visibleLife?.let { it != scope.journalScope() } == true)) {
                checkedScope = null
                visibleLife = null
                watermark = null
                checkedRows = emptyList()
                publish(emptyList())
            }
        }
    }

    suspend fun refreshLocal() {
        val scope = localLife() ?: return
        // Keep the last checked page if reads fail. The local journal can be empty
        // once its starts have been sent, even while the server still holds them.
        if (publishing.withLock { watermark != null && checkedAllowed() }) return
        val rows = recording.recent(scope) ?: return
        val starts = starts(rows)
        val local = project(starts, found(starts)).ifEmpty { history.state.value }
        publishing.withLock {
            if (localLife() != scope || watermark != null && checkedAllowed()) return
            visibleLife = scope
            val newestChecked = checkedRows.firstOrNull()?.at
            // While disconnected, add new local starts without dropping the last
            // checked rows. Only a checked replacement or a new life retires those.
            publish(local.filter { newestChecked == null || it.at > newestChecked } + checkedRows)
        }
    }

    suspend fun cleared(scope: AppScope) {
        publishing.withLock {
            checkedScope = null
            visibleLife = scope.journalScope()
            watermark = null
            resolved = false
            checkedRows = emptyList()
            publish(emptyList())
        }
    }

    private fun localLife() = recording.scope()?.takeIf { it.person == person }

    suspend fun fetch(scope: AppScope): JsonPrimitive? = fetching.withLock {
        record.working {
            val life = scope.journalScope() ?: return@working null
            val still = record.networkGuard(scope)
            val previous = publishing.withLock { watermark.takeIf { checkedScope == scope && resolved } }
            val reply = record.request("recent_read", scope, still) { put("cursor", previous ?: JsonNull) } ?: return@working null
            val answerAt = SystemClock.elapsedRealtime()
            val page = record.answer("recent_read", scope, reply) ?: return@working null
            val revision = page["revision"] as? JsonPrimitive ?: return@working null
            if (revision == previous) return@working revision.takeIf { still() }
            val starts = starts(page["starts"] as? JsonArray ?: return@working null)
            val found = found(starts)
            val missing = starts.map { it.first }.distinct().filterNot(found::containsKey)
            suspend fun show(final: Boolean): Boolean = publishing.withLock {
                if (!still()) return@withLock false
                checkedScope = scope
                visibleLife = life
                watermark = revision
                resolved = final
                val rows = project(starts, found)
                checkedRows = rows
                publish(rows)
                if (BuildConfig.DEBUG) {
                    Log.i("NexusRecent", "rows=${rows.size} total=${starts.size} complete=$final answer_to_rows_ms=${SystemClock.elapsedRealtime() - answerAt}")
                }
                true
            }
            if (!show(final = missing.isEmpty())) return@working null
            if (missing.isEmpty()) return@working revision
            for (batch in missing.chunked(4)) {
                if (!still()) return@working null
                val loaded = coroutineScope { batch.map { id -> async { lookUp(id) } }.awaitAll() }
                for (song in loaded.filterNotNull()) found[song.id] = song
            }
            if (show(final = true)) revision else null
        }
    }

    private fun starts(rows: JsonArray): List<Pair<String, Long>> = rows.mapNotNull { row ->
        val start = row as? JsonObject ?: return@mapNotNull null
        val song = (start["song"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val at = (start["at_ms"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
        song to at
    }

    private fun found(starts: List<Pair<String, Long>>): MutableMap<String, Song> {
        val found = history.state.value.associate { it.song.id to it.song }.toMutableMap()
        found.putAll(knownSongs(starts.map { it.first }.distinct().filterNot(found::containsKey)))
        return found
    }

    private fun project(starts: List<Pair<String, Long>>, found: Map<String, Song>): List<Played> =
        starts.mapNotNull { (song, at) -> found[song]?.let { Played(it, at / 1000) } }

    private fun AppScope.journalScope(): JournalScope? {
        return JournalScope(
            wire["backend"] as? JsonPrimitive ?: return null,
            wire["account"] as? JsonPrimitive ?: return null,
            life as? JsonPrimitive ?: return null,
        )
    }
}
