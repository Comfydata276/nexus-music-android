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
    private val historyLife: HistoryLife,
    private val currentScope: () -> AppScope?,
    private val checkedAllowed: () -> Boolean,
    private val publish: (List<Played>) -> Unit,
) {
    private val fetching = Mutex()
    private val publishing = Mutex()
    private var checkedScope: AppScope? = null
    private var visibleLife: JournalScope? = null
    private var fallbackAllowed = false
    private var watermark: JsonPrimitive? = null
    private var resolved = false
    private var checkedRows = emptyList<Played>()

    /** An old server projection cannot survive a changed restore or listening life. */
    suspend fun scopeChanged(scope: AppScope, confirmed: Boolean = false): Boolean = publishing.withLock {
        val life = scope.journalScope()?.takeIf { it.person == person } ?: return@withLock false
        val number = life.life.content.toULongOrNull() ?: return@withLock false
        if (!confirmed && currentScope() != scope || visibleLife?.life?.content?.toULongOrNull()?.let { it > number } == true) {
            return@withLock false
        }
        if (visibleLife != life || checkedScope?.let { it != scope } == true) {
            checkedScope = null
            watermark = null
            resolved = false
            checkedRows = emptyList()
            publish(emptyList())
        }
        if (visibleLife != life) fallbackAllowed = false
        visibleLife = life
        if (!fallbackAllowed) fallbackAllowed = historyLife.accept(number)
        confirmed || currentScope() == scope
    }

    suspend fun refreshLocal() {
        val scope = currentScope() ?: return
        if (!scopeChanged(scope)) return
        val life = scope.journalScope() ?: return
        // Keep the checked page if the journal is empty because its starts have been sent.
        if (publishing.withLock { watermark != null && checkedAllowed() }) return
        val rows = recording.recent(life)
        val starts = starts(rows ?: JsonArray(emptyList()))
        val journal = project(starts, found(starts))
        publishing.withLock {
            if (currentScope() != scope || visibleLife != life || watermark != null && checkedAllowed()) return
            val local = journal.ifEmpty { if (fallbackAllowed) history.state.value else emptyList() }
            val newestChecked = checkedRows.firstOrNull()?.at
            publish(local.filter { newestChecked == null || it.at > newestChecked } + checkedRows)
        }
    }

    suspend fun fetch(scope: AppScope): JsonPrimitive? = fetching.withLock {
        record.working {
            if (!scopeChanged(scope)) return@working null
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
                if (!still() || visibleLife != life) return@withLock false
                checkedScope = scope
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
