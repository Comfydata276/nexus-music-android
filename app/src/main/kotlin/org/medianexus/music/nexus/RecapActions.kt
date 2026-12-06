package org.medianexus.music.nexus

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The moment the person pressed, for the yearly recap: the event id, the account and history
 * life, the time and the local time, all taken on the press. It is taken only while that account
 * records in the recap form (Part 1's switch, read in memory), so nothing is pressed before
 * acceptance, and an action keeps the account and life of its press whatever changes before it
 * takes effect. Kept with a like that is held for sending, so its replay is the same press.
 */
@Serializable
data class ActionPress(
    val id: String,
    val scope: JsonObject,
    val at: Long,
    val local: JsonObject = JsonObject(emptyMap()),
) {
    internal fun journalScope(): JournalScope? = JournalScope.read(scope)

    internal fun wire() = buildJsonObject {
        put("id", id)
        put("at", at)
        put("local", local)
    }
}

/** What took effect. The rows are made by the shared core from these facts (see the bridge's
 *  `recap_action`); the phone only says what happened. */
sealed interface RecapAction {
    fun wire(): JsonObject

    /** `target` is the music server's own parameter for it (`id`, `albumId`, ...). */
    data class Like(val target: String, val targetId: String, val liked: Boolean) : RecapAction {
        override fun wire() = buildJsonObject {
            put("like", buildJsonObject { put("target", target); put("target_id", targetId); put("liked", liked) })
        }
    }

    data class Playlist(val change: Change, val playlistId: String, val name: String?, val previous: String? = null) : RecapAction {
        enum class Change(val wire: String) { CREATED("created"), RENAMED("renamed"), DELETED("deleted") }

        override fun wire() = buildJsonObject {
            put("playlist", buildJsonObject {
                put("change", change.wire)
                put("playlist_id", playlistId)
                name?.let { put("name", it) }
                previous?.let { put("previous", it) }
            })
        }
    }

    /** Songs added or removed, in order and with any repeats. */
    data class PlaylistSongs(val added: Boolean, val playlistId: String, val name: String?, val songs: List<String>) : RecapAction {
        override fun wire() = buildJsonObject {
            put("playlist_songs", buildJsonObject {
                put("change", if (added) "added" else "removed")
                put("playlist_id", playlistId)
                name?.let { put("name", it) }
                put("songs", JsonArray(songs.map(::JsonPrimitive)))
            })
        }
    }

    data class Download(val added: Boolean, val songId: String) : RecapAction {
        override fun wire() = buildJsonObject {
            put("download", buildJsonObject { put("added", added); put("song_id", songId) })
        }
    }

    data class OfflineSwitched(val on: Boolean) : RecapAction {
        override fun wire() = buildJsonObject { put("offline_switched", buildJsonObject { put("on", on) }) }
    }
}

/**
 * One account's way of recording what its person did. [press] is taken on the press itself and
 * touches neither disk nor network; [record] is called once the action has taken effect (the
 * server said yes, or it is durably held for sending) and hands it to the journal's writer.
 * Nothing that failed, or whose outcome is unknown, is recorded. `claim`: the same press can be
 * offered again by a replay (a held like), and is written at most once.
 */
interface ActionRecorder {
    fun press(): ActionPress?
    fun record(press: ActionPress?, actions: List<RecapAction>, claim: Boolean = false)

    companion object {
        val NONE = object : ActionRecorder {
            override fun press(): ActionPress? = null
            override fun record(press: ActionPress?, actions: List<RecapAction>, claim: Boolean) {}
        }
    }
}
