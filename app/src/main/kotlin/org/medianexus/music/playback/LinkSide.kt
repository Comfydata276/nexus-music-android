package org.medianexus.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.medianexus.music.net.Song

/** The current Media3 queue, sampled on its application looper. The worker uses the
 * retained queue copy to make the description and resolve tracks off that looper. */
@OptIn(UnstableApi::class)
internal class LinkSide(
    private val player: QueuePlayer,
    private val exo: ExoPlayer,
    private val revision: () -> Long,
    private val ready: () -> Boolean,
    private val canStart: () -> Boolean,
    private val canSetVolume: () -> Boolean,
    private val volume: () -> Double,
    private val setVolume: (Double) -> Boolean,
    private val changed: () -> Unit,
    private val markQueue: (String, () -> Boolean) -> MarkPlan?,
    private val acceptedMark: () -> Unit,
    private val choice: (PlayerCommand, () -> Int) -> Int,
    /** One-host mode: after the word stopped this phone, write "handed on" to disk. */
    private val handOn: (String) -> Unit = {},
    /** The app's one switch (design D2 5.6). */
    private val oneHost: Boolean = org.medianexus.music.BuildConfig.NEXUS_ONE_HOST,
) {
    private val queue get() = player.queue
    private var listKey: Triple<Long, Long, Int>? = null
    private var list = CapturedQueue { emptyList() }
    private var whole = -1L
    private var queueNumber = 0L
    private var gate: Gate? = null
    private var gateNumber = 0L
    private var choosing: Long? = null
    private var heardQueue: Long? = null
    private var heardAt = Long.MIN_VALUE
    private var soundNotBefore = 0L
    private var press: ObservedPress? = null

    // One-host mode (P34 round 2): each start of the player as it happens, credited to the press
    // that made it (R3). Windows takes the press on every step; here the turns can come late (a
    // busy worker, a cold start before the machine's door opens, a failed turn), so the start is
    // attributed when it happens and handed to the next turn.
    /** The latest press here since the player last started or stopped. */
    private var lastPressAt: Long? = null
    /** A start asked for here and being looked up: its ticket and when it was pressed. */
    private var asked: Pair<Long, Long>? = null
    /** That start's press, once its queue is being loaded: the time of the music it loads. */
    private var loadingAt: Long? = null
    private var wasGoing = false
    private var lastWhole = 0L
    /** The queue the player last started with: music loaded paused and then played is new. */
    private var startedWhole = 0L
    private var started: StartSeen? = null

    /** The player started (or started different music), made by the press at [at] (null: no
     *  press of the person's here). */
    data class StartSeen(val at: Long?)

    /** True only inside an already judged command. The ordinary mayPlay path still checks
     * foreground and actual focus. A remote start has no MediaSession controller identity. */
    var applying = false
        private set
    var applyingFromHere = false
        private set
    /** One-host mode: a move or a tapped song core has admitted from the host, being carried
     *  out: its start was allowed by core's fence, not by a press here (review MUST 3). */
    var applyingAdmittedStart = false
        private set

    /** The player's guard against a start while this phone follows another device: a start
     *  passes while not following, for a press here, or for a start core admitted. */
    fun startPasses(following: Boolean): Boolean = !following || applyingFromHere || applyingAdmittedStart

    private fun slot(): Int {
        val uid = (exo.currentMediaItem?.localConfiguration?.tag as? QueuePlayer.SongTag)?.uid
        if (uid == null || queue.currentUid() == uid) return queue.cursor
        return queue.placeOf(uid).takeIf { it >= 0 } ?: queue.cursor
    }

    private fun uidAt(slot: Int) = queue.order.getOrNull(slot)?.let { queue.uids[it] }
    private fun queuedAt(slot: Int) = queue.order.getOrNull(slot)?.let(queue.songs::isQueued) == true

    /** Audio position advancement is emitted by Media3's audio sink. A queued event from a
     * replaced timeline can only name the old entry number, even if the song ID is equal. */
    fun audioAdvanced(event: AnalyticsListener.EventTime) {
        if (event.mediaPeriodId == null || event.realtimeMs < soundNotBefore ||
            event.realtimeMs < heardAt || event.windowIndex !in 0 until event.timeline.windowCount
        ) return
        val item = event.timeline.getWindow(event.windowIndex, Timeline.Window()).mediaItem
        val uid = (item.localConfiguration?.tag as? QueuePlayer.SongTag)?.uid ?: return
        // One-host mode: a start in a song's last moment is first heard as the next song,
        // before the place has moved; Media3 says so once per start (X6 fault 1).
        if (uid != uidAt(slot()) && !(oneHost && uid == queue.following()?.let(::uidAt))) return
        heardQueue = player.whole
        heardAt = event.realtimeMs
        changed()
    }

    fun interrupted() {
        soundNotBefore = android.os.SystemClock.elapsedRealtime()
        heardQueue = null
        changed()
    }

    fun startAsked(ticket: Long, press: PlaybackPress) {
        if (press.origin.local) {
            choosing = ticket
            // Its press times the music it loads, and nothing else (a call ending meanwhile is
            // not this press's start).
            observe(press)?.let {
                asked = ticket to it
                loadingAt = null
            }
        }
    }

    fun localPress(value: PlaybackPress) {
        observe(value)?.let {
            lastPressAt = it
            // A press after a looked-up start was handed over is newer than its press.
            loadingAt = null
        }
    }

    private fun observe(value: PlaybackPress): Long? {
        if (applying || !value.origin.local) return null
        val at = android.os.SystemClock.elapsedRealtime()
        press = ObservedPress(numbers.incrementAndGet(), value, at)
        changed()
        return at
    }

    private fun going() = exo.playWhenReady && !queue.isEmpty

    /** The player changed (Media3's per-change callbacks, which come as each change is made,
     *  on the player's thread): a start as it happens. A command core carried out here is
     *  core's own start, not a press's. */
    fun playerChanged() {
        val now = going()
        val whole = player.whole
        if (oneHost && !applying) {
            if (now && (!wasGoing || whole != lastWhole)) {
                // A looked-up start's queue, now playing, is timed from that start's press.
                started = StartSeen(loadingAt.takeIf { whole != startedWhole } ?: lastPressAt)
                startedWhole = whole
                lastPressAt = null
                loadingAt = null
                changed()
            } else if (!now && wasGoing) {
                // (A looked-up start's press stands through the stop its own load makes.)
                lastPressAt = null
            }
        }
        wasGoing = now
        lastWhole = whole
    }

    /** The newest start since the last time this was asked, or null: asked on each turn that
     *  hands the bridge the player (and kept by the link until a turn has taken it). */
    fun takeStart(): StartSeen? {
        // (`whole` moves when the new queue's items come back, after Media3's callbacks for
        // the load: looked at again here, as the turn sees the player.)
        playerChanged()
        return started.also { started = null }
    }

    /** One-host mode: the account is retired: its music stops here and now, and no press made
     *  under it times anything after (brief P34, R4). */
    fun stopHere() {
        if (exo.playWhenReady) player.pause()
        playerChanged()
        lastPressAt = null
        loadingAt = null
        asked = null
        started = null
    }

    fun startEnded(ticket: Long) {
        // (Called as the asked start's queue is handed to the player, or when it fails.)
        if (asked?.first == ticket) {
            loadingAt = asked?.second
            asked = null
        }
        if (choosing != ticket) return
        choosing = null
        changed()
    }

    data class Gate(
        val serviceRevision: Long,
        val intent: Long,
        val whole: Long,
        val queueRevision: Long,
        val current: Long?,
        val playing: Boolean,
        val sounds: Boolean,
        val shuffle: Boolean,
        val repeat: Int,
        val volume: Double,
        val control: Boolean,
        val volumeAllowed: Boolean,
        val choosing: Long?,
        val press: ObservedPress?,
        /** One-host mode: Android would let a remote Play start the phone now (4.8); null off. */
        val mayStart: Boolean? = null,
    ) {
        /** Evidence of sound, route permission and Media3's asynchronous bookkeeping
         * can change after an accepted start. Only a new player choice advances Ways. */
        fun choice() = ChoiceState(intent, whole, queueRevision, current, playing, shuffle, repeat, volume, press)
    }

    /** `at`: when it was pressed, on the clock that counts through sleep. */
    data class ObservedPress(val number: Long, val value: PlaybackPress, val at: Long = 0)

    data class ChoiceState(
        val intent: Long, val whole: Long, val queueRevision: Long, val current: Long?,
        val playing: Boolean, val shuffle: Boolean, val repeat: Int, val volume: Double,
        val press: ObservedPress?,
    )

    private fun gate(): Gate {
        val pending = choosing?.takeIf(player::stands)
        return Gate(
            revision(), player.intent, player.whole, queue.revision, uidAt(slot()),
            exo.playWhenReady && !queue.isEmpty, exo.isPlaying && heardQueue == player.whole,
            queue.shuffle, queue.repeat, volume(), ready(), canSetVolume(), pending, press,
            if (oneHost) canStart() else null,
        )
    }

    fun capture(): Capture {
        val current = gate()
        if (gate != current) {
            gate = current
            gateNumber = numbers.incrementAndGet()
        }
        if (whole != current.whole) {
            whole = current.whole
            queueNumber = numbers.incrementAndGet()
        }
        val cursor = slot()
        val key = Triple(whole, current.queueRevision, cursor)
        if (key != listKey) {
            listKey = key
            list = CapturedQueue(queue.fromPlaceOn(cursor))
        }
        return Capture(
            gateNumber, queueNumber, current, exo.currentPosition.coerceAtLeast(0) / 1000.0,
            queue.context, list,
        )
    }

    /** One-host mode: the word stopped this phone and the player has stopped. The disk comes
     * after the audio, and nothing waits for it. */
    fun handedOn(owner: String) = handOn(owner)

    /** Reserve the exact queue sampled by the native turn. */
    fun planMark(expected: Long, tag: String, authorized: () -> Boolean): MarkPlan? {
        if (expected != gateNumber || gate() != gate || !ready()) return null
        return markQueue(tag, authorized)
    }

    /** Compare on the player turn immediately before invoking any player operation. */
    fun apply(command: PlayerCommand, expected: Long, songs: Map<String, Song>): Int {
        if (expected != gateNumber || gate() != gate || !ready()) return REFUSED
        applying = true
        applyingFromHere = command.who == "here"
        applyingAdmittedStart = oneHost && command.command["do"]?.jsonPrimitive?.contentOrNull == "adopt"
        return try {
            choice(command) { carryOut(command, songs) }
        } finally {
            // What the command did is core's: a late event about it is not a start here.
            wasGoing = going()
            lastWhole = player.whole
            if (wasGoing) startedWhole = lastWhole
            applyingFromHere = false
            applyingAdmittedStart = false
            applying = false
        }
    }

    private fun carryOut(request: PlayerCommand, songs: Map<String, Song>): Int {
        val command = request.command
        val with = command["with"] as? JsonObject ?: JsonObject(emptyMap())
        val entry = (request.ready as? JsonObject)?.get("entry")?.jsonPrimitive?.int
        val here = slot()
        val current = queue.order.getOrNull(here)?.let(queue.songs::get)
        return when (command.getValue("do").jsonPrimitive.content) {
            "play" -> when {
                current == null -> REFUSED
                exo.playWhenReady && exo.playbackState in setOf(Player.STATE_BUFFERING, Player.STATE_READY) -> ALREADY
                !canStart() -> REFUSED
                else -> {
                    Util.handlePlayButtonAction(player)
                    if (exo.playWhenReady && exo.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) CHANGED else REFUSED
                }
            }
            "pause", "moved" -> {
                val result = if (!exo.playWhenReady) ALREADY else {
                    player.pause()
                    if (!exo.playWhenReady) CHANGED else REFUSED
                }
                if (command.getValue("do").jsonPrimitive.content == "moved" && result != REFUSED) acceptedMark()
                result
            }
            "next" -> if (current == null) REFUSED else transported { player.seekToNext() }
            "previous" -> if (current == null) REFUSED else transported { player.seekToPrevious() }
            "seek" -> if (current == null || current.radioUrl.isNotEmpty()) REFUSED else
                transported { player.seekTo((with.getValue("to").jsonPrimitive.double * 1_000).toLong()) }
            "volume" -> {
                if (!canSetVolume()) return REFUSED
                val target = with.getValue("to").jsonPrimitive.double
                val was = volume()
                if (target == was) return ALREADY
                if (!setVolume(target)) return REFUSED
                if (volume() != was) CHANGED else ALREADY
            }
            "jump" -> {
                val uid = entry?.let { uidAt(here + 1 + it) } ?: return REFUSED
                if (!canStart()) REFUSED else transported { player.jumpTo(uid) }
            }
            "remove" -> {
                val uid = entry?.let { uidAt(here + 1 + it) } ?: return REFUSED
                edited { player.removeEntry(uid) }
            }
            "move" -> {
                val from = entry ?: return REFUSED
                val base = here + 1
                val uid = uidAt(base + from) ?: return REFUSED
                val queued = with.getValue("queued").jsonPrimitive.boolean
                val last = (queue.order.size - base - 1).coerceAtLeast(0)
                val to = with.getValue("to").jsonPrimitive.int.coerceIn(0, last)
                if (to == from && queuedAt(base + from) == queued) return ALREADY
                val after = if (to == 0) null else uidAt(base + if (to <= from) to - 1 else to)
                edited { player.moveEntry(uid, after, queued) }
            }
            "clear" -> {
                val queued = with.getValue("queued").jsonPrimitive.boolean
                val manual = queue.queuedAhead()
                val none = if (queued) manual == 0 else queue.order.size - here - 1 <= manual
                if (none) ALREADY else edited { player.clearAhead(queued) }
            }
            "shuffle" -> {
                val on = with.getValue("on").jsonPrimitive.boolean
                if (queue.shuffle == on) ALREADY else {
                    player.setShuffle(on)
                    CHANGED
                }
            }
            "repeat" -> {
                val mode = with.getValue("mode").jsonPrimitive.int
                if (queue.repeat == mode) ALREADY else {
                    player.setRepeat(mode)
                    CHANGED
                }
            }
            "add" -> {
                val ids = (request.ready as? JsonObject)?.get("songs")?.jsonArray ?: return REFUSED
                val additions = ids.mapNotNull { songs[it.jsonPrimitive.content] }.filter { it.radioUrl.isEmpty() }
                if (additions.size != ids.size || additions.isEmpty()) return REFUSED
                edited { player.enqueue(additions, playNext = with.getValue("next").jsonPrimitive.boolean) }
            }
            "adopt" -> {
                val given = (request.ready as? JsonObject)?.get("queue")?.jsonArray ?: return REFUSED
                adopt(given, with, songs, request.who)
            }
            else -> REFUSED
        }
    }

    private fun adopt(given: JsonArray, args: JsonObject, found: Map<String, Song>, who: String): Int {
        val begin = given[1].jsonPrimitive.int
        val entries = given[0].jsonArray.map { row ->
            val pair = row.jsonArray
            val song = found[pair[0].jsonPrimitive.content]?.takeIf { it.radioUrl.isEmpty() } ?: return REFUSED
            song to pair[1].jsonPrimitive.boolean
        }
        val first = entries.getOrNull(begin)?.first ?: return REFUSED
        val manual = entries.drop(begin + 1).takeWhile { it.second }.map { it.first }
        val plain = entries.take(begin + 1).map { it.first } + entries.drop(begin + 1 + manual.size).map { it.first }
        val seconds = args.getValue("position").jsonPrimitive.double
        val position = if (first.duration > 0 && seconds >= first.duration - 1) 0L else (seconds * 1_000).toLong()
        // One-host mode's paused move (`adopt` with `paused`): load the music and hold it,
        // paused. Holding makes no sound, so Android's start rules do not apply to it.
        val paused = args["paused"]?.jsonPrimitive?.booleanOrNull == true
        if (!paused && !canStart()) return REFUSED
        val next = player.prepare(plain, begin, context = args.getValue("context").jsonPrimitive.content, shuffle = false)
        next.queueUp(manual, playNext = false)
        val origin = if (who == "here") PlaybackPress.Origin.HANDOFF else PlaybackPress.Origin.STEERED
        val press = PlaybackPress(PlaybackPress.Kind.Start, origin)
        val ticket = player.beginStart(press)
        if (!player.playFor(ticket, next, position, playNow = !paused, press = press)) return REFUSED
        if (paused && exo.playWhenReady) player.pause()
        // One-host mode: a move to be played that did not start is not done (review MUST 3).
        if (oneHost && !paused && !exo.playWhenReady) return REFUSED
        return CHANGED
    }

    private inline fun edited(action: () -> Unit): Int {
        val before = queue.revision
        action()
        return if (queue.revision != before) CHANGED else REFUSED
    }

    private inline fun transported(action: () -> Unit): Int {
        val uid = uidAt(slot())
        val at = exo.currentPosition
        action()
        return if (uid != uidAt(slot()) || at != exo.currentPosition) CHANGED else REFUSED
    }

    data class Capture(
        val revision: Long,
        val queueNumber: Long,
        val gate: Gate,
        val position: Double,
        val context: String,
        val list: CapturedQueue,
    ) {
        fun wire(): JsonObject = buildJsonObject {
            val rows = list.wire
            put("queue_number", queueNumber)
            put("revision", revision)
            put("playing", gate.playing)
            put("sounding_queue", if (gate.sounds && gate.playing) JsonPrimitive(queueNumber) else JsonNull)
            put("can_set_volume", gate.volumeAllowed)
            put("accepts_control", gate.control)
            gate.mayStart?.let { put("can_start", it) }
            put("choosing", gate.choosing?.let(::JsonPrimitive) ?: JsonNull)
            put("ahead", rows.ahead)
            put("movable", rows.move)
            put("queued", rows.queued)
            put("full", buildJsonObject {
                put("now", rows.now)
                put("queue", rows.upcoming)
                put("position", position)
                put("context", context)
                put("shuffle", gate.shuffle)
                put("repeat", gate.repeat)
                put("volume", gate.volume)
            })
        }
    }

    class CapturedQueue(songs: () -> List<Song>) {
        data class Wire(val now: JsonElement, val upcoming: JsonArray, val ahead: JsonArray, val move: JsonArray, val queued: Int)

        // Built at most once for this layout, on the link worker.
        val wire by lazy {
            val rows = songs()
            val now = rows.firstOrNull()
            val next = rows.drop(1)
            val move = if (now == null || now.radioUrl.isNotEmpty()) emptyList()
                else rows.filter { it.radioUrl.isEmpty() && it.id.isNotEmpty() }
            Wire(
                now?.let(::entryOf) ?: JsonNull,
                buildJsonArray { next.take(200).forEach { add(entryOf(it)) } },
                buildJsonArray { next.forEach { add(JsonPrimitive(it.id)) } },
                buildJsonArray { move.forEach { add(JsonPrimitive(it.id)) } },
                next.takeWhile { it.queued }.count { it.radioUrl.isEmpty() },
            )
        }
    }

    class MarkPlan(
        val previous: String?,
        val writer: LinkQueueWriter,
        val wrote: (String) -> Boolean,
        val release: () -> Unit,
    )

    @Serializable
    data class PlayerCommand(
        val command: JsonObject,
        val ready: JsonElement,
        val who: String,
        val revision: Long,
        val claim: Boolean,
        val continuing: Boolean = false,
    )

    companion object {
        private val numbers = AtomicLong()
        const val REFUSED = 0
        const val CHANGED = 1
        private const val ALREADY = 2

        private fun entryOf(song: Song) = buildJsonObject {
            put("id", song.id)
            put("title", song.title)
            put("artist", song.artistLabel)
            put("album", song.album)
            put("duration", song.duration.coerceAtLeast(0))
            put("queued", song.queued)
        }
    }
}
