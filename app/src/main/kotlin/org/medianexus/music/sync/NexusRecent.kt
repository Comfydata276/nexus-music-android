package org.medianexus.music.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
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
    private val songs: suspend (List<String>, Boolean) -> Map<String, Song>,
    private val person: String,
    private val checkedAllowed: () -> Boolean,
    private val publish: (List<Played>) -> Unit,
) {
    private val fetching = Mutex()
    private val publishing = Mutex()
    private var checkedScope: AppScope? = null
    private var visibleLife: JournalScope? = null
    private var watermark: JsonPrimitive? = null

    /** An old server projection cannot survive a changed restore or listening life. */
    suspend fun scopeChanged(scope: AppScope?) {
        publishing.withLock {
            if (checkedScope != null && checkedScope != scope) {
                checkedScope = null
                visibleLife = null
                watermark = null
                publish(emptyList())
            }
        }
    }

    suspend fun refreshLocal() {
        val scope = localLife()
        publishing.withLock {
            if (localLife() != scope) return
            if (watermark != null && checkedAllowed()) return
            if (scope != visibleLife) {
                visibleLife = scope
                watermark = null
                publish(emptyList())
            }
            watermark = null
        }
        val rows = scope?.let { recording.recent(it) } ?: return
        val projection = resolve(rows, online = false)
        publishing.withLock {
            if (localLife() == scope && visibleLife == scope && watermark == null) publish(projection)
        }
    }

    private fun localLife() = recording.scope()?.takeIf { it.person == person }

    suspend fun fetch(scope: AppScope): JsonPrimitive? = fetching.withLock {
        record.working {
            val life = scope.journalScope() ?: return@working null
            val still = record.networkGuard(scope)
            val previous = publishing.withLock { watermark.takeIf { checkedScope == scope } }
            val reply = record.request("recent_read", scope, still) { put("cursor", previous ?: JsonNull) } ?: return@working null
            val page = record.answer("recent_read", scope, reply) ?: return@working null
            val revision = page["revision"] as? JsonPrimitive ?: return@working null
            if (revision == previous) return@working revision.takeIf { still() }
            val rows = page["starts"] as? JsonArray ?: return@working null
            val projection = resolve(rows, online = true)
            publishing.withLock publishChecked@{
                if (!still()) return@publishChecked null
                checkedScope = scope
                visibleLife = life
                watermark = revision
                publish(projection)
                revision
            }
        }
    }

    private suspend fun resolve(rows: JsonArray, online: Boolean): List<Played> {
        val starts = rows.mapNotNull { row ->
            val start = row as? JsonObject ?: return@mapNotNull null
            val song = (start["song"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val at = (start["at_ms"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            song to at
        }
        val found = history.state.value.associate { it.song.id to it.song }.toMutableMap()
        found.putAll(songs(starts.map { it.first }.distinct().filterNot(found::containsKey), online))
        return starts.mapNotNull { (song, at) -> found[song]?.let { Played(it, at / 1000) } }
    }

    private fun AppScope.journalScope(): JournalScope? {
        return JournalScope(
            wire["backend"] as? JsonPrimitive ?: return null,
            wire["account"] as? JsonPrimitive ?: return null,
            life as? JsonPrimitive ?: return null,
        )
    }
}
