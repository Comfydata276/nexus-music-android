package org.medianexus.music.playback

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * What this phone's audio is doing, for the devices linked to it (C48, the applied player
 * contract's "Android integration"): core's shared sound tracker, told what Media3 says on
 * the player's application looper. Nothing here decides the status: the tracker in core does
 * (`native/src/link_sound.rs`). This only reports, in order, the presses, seeks, reloads and
 * failures since the last reading, then one reading of the player.
 *
 * Every entry Media3 loads has its own token; another occurrence of the same song is another
 * entry, and the same entry opened again after a failure gets a new token too.
 */
internal class LinkSound(
    private val read: () -> Read,
    private val call: (JsonObject) -> JsonObject = org.medianexus.music.core.Core::linkSound,
) {
    /**
     * One reading of the player, as Media3 says it.
     * - `entry`: the queue entry the player is at (null: none); `next`: the one armed after it.
     * - `intent`: the player means to sound now (Play, and no call or other app holding the
     *   sound: the phone's own controls show Pause).
     * - `sounding`: audio from `entry` is coming out (Media3 playing, and its audio sink has
     *   advanced since it last stopped).
     * - `positionMs`: the entry's playback position.
     * - `serverWait`: the player is held waiting for the music server.
     */
    data class Read(
        val now: Long,
        val entry: Long?,
        val next: Long?,
        val intent: Boolean,
        val sounding: Boolean,
        val positionMs: Long,
        val serverWait: Boolean,
    )

    /** The tracker's word for the entry it was read for (`entry`). */
    data class Sample(val entry: Long, val status: String, val positionMs: Long?) {
        fun wire(): JsonObject = buildJsonObject {
            put("status", status)
            positionMs?.let { put("position_ms", it) }
        }
    }

    private var tracker = 0L
    private val events = ArrayList<kotlinx.serialization.json.JsonElement>()
    private val tokens = LinkedHashMap<Long, Long>()
    private var intent: Boolean? = null
    private var reloadable: Long? = null
    /** The player has just given up: its own stop that follows is no Pause pressed (the
     *  contract keeps a failure Stalled until a person's Play or Pause). */
    private var failing = false

    /** The latest reading's sample: what a capture hands the link. */
    @Volatile var latest: Sample? = null
        private set

    private fun token(entry: Long): Long = tokens.getOrPut(entry) { numbers.incrementAndGet() }

    private fun seconds(ms: Long) = ms.coerceAtLeast(0) / 1000.0

    /** Media3 changed what the player means to do (`onPlayWhenReadyChanged`, a suppression
     *  begun or ended): a Play or a Pause, told with where the entry stood. */
    fun intentChanged() {
        val now = read()
        noteIntent(now)
    }

    private fun noteIntent(now: Read) {
        if (intent == now.intent) return
        val first = intent == null
        intent = now.intent
        // (The first reading is no press: the tracker starts from what it sees. Nor is the
        // player stopping itself after it gave up.)
        val stopsAfterFailure = failing && !now.intent
        failing = false
        if (first || stopsAfterFailure) return
        events += buildJsonObject {
            put("press", buildJsonObject {
                put("playing", now.intent)
                if (now.entry != null) put("parked", seconds(now.positionMs)) else put("parked", JsonNull)
            })
        }
    }

    /** A seek within the entry playing (`DISCONTINUITY_REASON_SEEK` with the entry kept). */
    fun seeked(entry: Long?, beforeMs: Long) {
        if (entry == null) return
        events += buildJsonObject { put("seek", buildJsonObject { put("before", seconds(beforeMs)) }) }
    }

    /** Media3 is preparing again (from idle): for the same entry, its stream opens anew. */
    fun preparing(entry: Long?) {
        if (entry == null || entry != reloadable) return
        val fresh = numbers.incrementAndGet()
        tokens[entry] = fresh
        events += buildJsonObject { put("reload", buildJsonObject { put("token", fresh) }) }
    }

    /** Media3 stopped (went idle) at this entry: a prepare that follows reopens it. */
    fun idle(entry: Long?) {
        reloadable = entry
    }

    /** The player gave up on the entry (passed over with nowhere to go, gave up waiting for
     *  the server, or Android would not let it start). */
    fun failed() {
        // What Media3 meant before it gave up is told first; the stop it makes after is not a press.
        noteIntent(read())
        events += JsonPrimitive("failed")
        failing = true
    }

    /** Reads the player and asks the tracker: on the application looper. */
    fun sample(): Sample? {
        val now = read()
        noteIntent(now)
        val entry = now.entry
        val current = entry?.let(::token) ?: 0L
        val next = now.next?.takeIf { it != entry }?.let(::token) ?: 0L
        // Only the entry playing and the one after it keep their tokens.
        tokens.keys.retainAll(setOfNotNull(entry, now.next))
        val answer = try {
            call(buildJsonObject {
                put("tracker", tracker)
                put("events", JsonArray(events.toList()))
                put("read", buildJsonObject {
                    put("now_ms", now.now)
                    put("has_entry", entry != null)
                    put("playing", now.intent)
                    put("current", current)
                    put("next", next)
                    put("decoder_finished", false)
                    put("readable", true)
                    if (now.sounding && entry != null) put("sounding", buildJsonObject {
                        put("token", current)
                        put("seconds", seconds(now.positionMs))
                    }) else if (!now.intent && entry != null) put("sounding", buildJsonObject {
                        // Paused: where it is parked (the tracker keeps it for a resume).
                        put("token", current)
                        put("seconds", seconds(now.positionMs))
                    })
                    put("server_wait", now.serverWait)
                })
            })
        } catch (_: RuntimeException) {
            return null.also { latest = null }
        } catch (_: LinkageError) {
            return null.also { latest = null }
        }
        events.clear()
        tracker = (answer["tracker"] as? JsonPrimitive)?.longOrNull ?: 0L
        val sample = answer["sample"] as? JsonObject
        val status = (sample?.get("status") as? JsonPrimitive)?.contentOrNull
        return (if (entry != null && status != null) {
            Sample(entry, status, (sample["position_ms"] as? JsonPrimitive)?.longOrNull)
        } else null).also { latest = it }
    }

    /** The player is gone: its tracker is let go. */
    fun close() {
        if (tracker == 0L) return
        runCatching { call(buildJsonObject { put("tracker", tracker); put("close", true) }) }
        tracker = 0L
    }

    companion object {
        private val numbers = java.util.concurrent.atomic.AtomicLong()

        /** Statuses that change without the player doing anything: read again soon. */
        fun moving(status: String?) = status == "starting" || status == "buffering" || status == "playing"
    }
}
