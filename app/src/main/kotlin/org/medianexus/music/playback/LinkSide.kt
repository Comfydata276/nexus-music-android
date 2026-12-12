package org.medianexus.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
    private val measuredVolume: () -> Double? = { null },
    private val stepVolume: (Int) -> Int = { REFUSED },
    /** One-host mode: after the word stopped this phone, write "handed on" to disk. */
    private val handOn: (String) -> Unit = {},
    /** A command steered here from another device is about to act (the line keeps answering). */
    private val answerSteered: (JsonObject, () -> Int) -> Int = { _, apply -> apply() },
    private val peerPaused: (JsonObject) -> Unit = {},
    /** SPIKE b2s: a paused `adopt` from elsewhere was carried out (the player decides what follows). */
    private val darkPausedAdopt: () -> Unit = {},
    private val beforePeerAdopt: () -> Unit = {}, // SPIKE b2s
    /** C48: the player is held waiting for the music server (a try put off, a renewal). */
    private val serverWait: () -> Boolean = { false },
    /** C48: the platform music stream's mute flag; null where there is none to read. */
    private val muted: () -> Boolean? = { null },
    /** C48: what the audio sink says of its output (written by the sink on Media3's thread). */
    sinkClock: SinkClock = SinkClock(),
    /** Whose queue the player holds (the signed-in Nexus person, as the service knows it). */
    private val person: () -> String? = { null },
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
    private var pressGateNumber = 0L
    private var choosing: Long? = null
    private var heardQueue: Long? = null
    private val steer = SteeredPlayback()
    private var audioStart = 0L
    @Volatile private var steered: Capture? = null
    private var heardAt = Long.MIN_VALUE
    private var soundNotBefore = 0L
    private var press: ObservedPress? = null

    /** C48: what the audio is doing, by core's sound tracker (see [LinkSound]). Read on the
     *  player's looper: at each capture, on the player's callbacks, and every
     *  [SOUND_EVERY_MS] while the player means to play or its status can move by itself. */
    private val looper = android.os.Handler(android.os.Looper.myLooper() ?: android.os.Looper.getMainLooper())
    private val output = LinkOutput(sinkClock, trace = if (org.medianexus.music.BuildConfig.DEBUG) { line ->
        android.util.Log.i("NexusLinkTrace", "$line media3Ms=${exo.currentPosition} media3Entry=${exo.currentMediaItemIndex}")
    } else null)
    val sound = LinkSound(::soundRead, afterTurn = { looper.post(it) })
    private var soundShown: String? = null
    private val soundTick = Runnable { soundTurn() }

    // One-host mode (P34 round 3): what happens here, reported to the bridge as it happened,
    // with times; which press a start belongs to is the bridge's rule, not decided here.
    // (Recorded with the switch off too, bounded, and never sent then.)
    private val events = ArrayDeque<JsonObject>()
    private var wasGoing = false
    private var lastWhole = 0L
    /** The queue the player last started with: music loaded paused and then played is new. */
    private var startedWhole = 0L
    /** The tickets opened (`asked`) and not yet ended: whether their request has been answered
     *  and only waits for its queue to be handed to the player (round 4: each is ended once,
     *  `loaded` or `dropped`, never both; the port's contract, C1 and C2). */
    private val open = LinkedHashMap<Long, OpenTicket>()

    private fun report(event: JsonObject) {
        check(event)
        events.addLast(event)
        while (events.size > EVENTS_KEPT) events.removeFirst()
    }

    // The port's contract (`native/src/link_contract.rs`), checked on every report in debug
    // builds and tests: in a test a break fails at once; on a device the next turn fails with
    // the clause named. (Release builds leave it to the bridge, which counts.)
    private var contract: JsonElement = JsonNull
    private val broken = AtomicReference<String?>(null)

    init {
        // A new reporter (round 5, LATER 3b): this service's first word to the bridge. The
        // tickets a service before it left open died with it; the bridge ends them, unread.
        report(buildJsonObject { put("attached", buildJsonObject {}) })
    }

    private fun check(event: JsonObject) {
        if (!org.medianexus.music.BuildConfig.DEBUG) return
        val out = try {
            org.medianexus.music.core.Core.nexusPortContract(buildJsonObject {
                put("state", contract)
                put("event", event)
                put("now_ms", android.os.SystemClock.elapsedRealtime())
                put("one_host", oneHost)
            })
        } catch (_: LinkageError) {
            return
        }
        contract = out["state"] ?: JsonNull
        val clause = (out["broken"] as? JsonPrimitive)?.contentOrNull ?: return
        android.util.Log.e("NexusHost", "port contract broken: $clause ($event)")
        if (android.os.Build.FINGERPRINT == "robolectric") throw AssertionError("port contract broken: $clause ($event)")
        broken.compareAndSet(null, clause)
    }

    /** The first clause of the port's contract a report broke since this was last asked. */
    fun takeBroken(): String? = broken.getAndSet(null)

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
        // C48: the entry whose audio the sink now plays, whatever the cursor says.
        output.advancing(uid)
        // One-host mode: a start in a song's last moment is first heard as the next song,
        // before the place has moved; Media3 says so once per start (X6 fault 1).
        if (uid != uidAt(slot()) && !(oneHost && uid == queue.following()?.let(::uidAt))) return
        heardQueue = player.whole
        heardAt = event.realtimeMs
        soundTurn(notify = false)
        if (oneHost) changed() else {
            if (exo.isPlaying) audioStart++
            publishSteered()
        }
    }

    fun interrupted() {
        soundNotBefore = android.os.SystemClock.elapsedRealtime()
        heardQueue = null
        soundTurn(notify = false)
        if (oneHost) changed() else publishSteered()
    }

    private fun soundRead(): LinkSound.Read {
        val current = exo.currentMediaItem?.let { (it.localConfiguration?.tag as? QueuePlayer.SongTag)?.uid }
            ?: uidAt(slot()).takeIf { !queue.isEmpty }
        val nextIndex = exo.nextMediaItemIndex
        val next = if (nextIndex == androidx.media3.common.C.INDEX_UNSET || nextIndex >= exo.mediaItemCount) null
            else (exo.getMediaItemAt(nextIndex).localConfiguration?.tag as? QueuePlayer.SongTag)?.uid
        val entry = current.takeIf { !queue.isEmpty }
        // What the phone's own controls show: Play, and nothing (a call) holding the sound.
        val intent = exo.playWhenReady && !queue.isEmpty &&
            exo.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        val seen = output.read(entry, next, intent)
        return LinkSound.Read(
            now = android.os.SystemClock.elapsedRealtime(),
            entry = entry,
            next = next,
            intent = intent,
            positionMs = exo.currentPosition,
            output = seen.output,
            decoderFinished = seen.decoderFinished,
            serverWait = serverWait(),
        )
    }

    /** C48: reads the sound now; a new status is news for the link (`notify`). Keeps reading
     *  every [SOUND_EVERY_MS] while it can move without a player callback. */
    fun soundTurn(notify: Boolean = true) {
        looper.removeCallbacks(soundTick)
        val sample = sound.sample()
        if (sample?.status != soundShown) {
            soundShown = sample?.status
            if (notify) { if (oneHost) changed() else publishSteered() }
        }
        if (going() || LinkSound.moving(sample?.status)) looper.postDelayed(soundTick, SOUND_EVERY_MS)
    }

    /** A person's Play or Pause, taken by the player (see [LinkSound.pressed]), told before
     *  the player acts on it; read once the player has (after this looper turn). */
    fun soundPressed(playing: Boolean) {
        sound.pressed(playing)
        looper.post(soundTick)
    }

    /** Media3's intent changed (Play, Pause, a call taking or giving back the sound). */
    fun soundIntent() {
        sound.intentChanged()
        soundTurn()
    }

    /** A seek (`DISCONTINUITY_REASON_SEEK`, or its adjustment), told in Media3's callback,
     *  where its cursor already has the place sought: the output is not the seek's until it
     *  has been flushed or is there (any entry). The tracker is told of one within the same
     *  entry. */
    fun soundSeeked(entry: Long?, newEntry: Long?, beforeMs: Long, adjusted: Boolean = false) {
        if (!adjusted) output.seeked(exo.currentPosition, beforeMs)
        if (entry == null || entry != newEntry) return
        sound.seeked(entry, beforeMs)
        soundTurn()
    }

    /** Media3's state: idle, then prepared again at the same entry, is its stream reopened. */
    fun soundState(state: Int) {
        val entry = exo.currentMediaItem?.let { (it.localConfiguration?.tag as? QueuePlayer.SongTag)?.uid }
        if (state == Player.STATE_IDLE) sound.idle(entry) else sound.preparing(entry).also { sound.idle(null) }
        soundTurn()
    }

    /** The player gave up on its entry. */
    fun soundFailed() {
        sound.failed()
        soundTurn()
    }

    /** The service is going: the tracker is let go. */
    fun release() {
        looper.removeCallbacks(soundTick)
        sound.close()
    }

    /** Publish before doing other work in a player callback. Only the application looper
     * touches the player or queue; the worker reads this immutable capture without a hop. */
    fun publishSteered() {
        if (oneHost) return
        val before = steered
        val next = capture()
        if (before?.gate != next.gate || before?.steer?.state != next.steer?.state ||
            before?.steer?.audioStart != next.steer?.audioStart || before?.sound?.status != next.sound?.status ||
            before?.muted != next.muted
        ) changed()
    }

    /** The last callback's capture, with the sound as last read (at most [SOUND_EVERY_MS]
     *  old while it can move; the clock a peer runs from its position is no older). */
    fun latestSteered(): Capture? = steered?.let { it.copy(sound = sound.latest?.takeIf { heard -> heard.entry == it.gate.current }) }

    /** A start asked for here that is looked up before it plays: its ticket, and the time of
     *  the tap that asked for it (`at`: an in-app PLAY carries its tap, made before its
     *  lookup). */
    /** A start asked for here and looked up first (the car's request, a voice request, a
     *  controller's items): `choosing` for today's linking, as always, and a ticket opened at the
     *  press. */
    fun startAsked(ticket: Long, press: PlaybackPress) {
        if (press.origin.local) {
            choosing = ticket
            observe(press)?.let { now -> opened(ticket, now, play = false) }
        }
    }

    /** One-host mode: the in-app PLAY's ticket, opened at its tap (a menu's Play: before its
     *  lookup). Only a report: it sets no `choosing`, so other devices are answered as before
     *  this slice ("Busy" is the car's alone), and nothing at all with the switch off. */
    fun playAsked(ticket: Long, tappedAt: Long?) {
        if (!oneHost || applying) return
        opened(ticket, tappedAt ?: android.os.SystemClock.elapsedRealtime(), play = true)
    }

    /** One-host mode: Play with nothing loaded (playback resumption), its place taken as it
     *  arrives: a ticket, so its music is timed from that press however long the saved queue
     *  takes, and a Next or seek meanwhile does not move it. */
    fun resumeAsked(ticket: Long) {
        if (!oneHost || applying) return
        opened(ticket, android.os.SystemClock.elapsedRealtime(), play = false)
    }

    private fun opened(ticket: Long, at: Long, play: Boolean) {
        sweep()
        if (ticket in open) return
        open[ticket] = OpenTicket()
        report(buildJsonObject { put("asked", buildJsonObject { put("ticket", ticket); put("at_ms", at); put("play", play) }) })
    }

    /** Tickets whose place no longer stands (a newer choice, a pause, a stop) came to nothing;
     *  so did a request answered whose queue the player was not given within half a minute
     *  (Media3 hands it over at once, or not at all: C1, every ticket ends). */
    private fun sweep() {
        val now = android.os.SystemClock.elapsedRealtime()
        open.filter { (ticket, it) -> !player.stands(ticket) || it.answeredAt.let { at -> at != null && now - at > ANSWERED_MOST_MS } }
            .keys.forEach(::dropped)
    }

    private fun dropped(ticket: Long) {
        if (open.remove(ticket) == null) return
        report(buildJsonObject { put("dropped", buildJsonObject { put("ticket", ticket) }) })
    }

    /** "Continue here" is carried out: the person's start, told as a press now (its tap took
     *  its place; the music is that choice's, not nobody's: C4). Only a report: the press
     *  today's linking reads is left as it is. */
    fun continuedHere() {
        if (applying) return
        report(buildJsonObject { put("press", buildJsonObject { put("at_ms", android.os.SystemClock.elapsedRealtime()) }) })
    }

    fun localPress(value: PlaybackPress) {
        observe(value)?.let { at -> report(buildJsonObject { put("press", buildJsonObject { put("at_ms", at) }) }) }
    }

    private fun observe(value: PlaybackPress): Long? {
        if (applying || !value.origin.local) return null
        val at = android.os.SystemClock.elapsedRealtime()
        press = ObservedPress(numbers.incrementAndGet(), value, at)
        if (oneHost) changed() else publishSteered()
        return at
    }

    private fun going() = exo.playWhenReady && !queue.isEmpty

    /** The player changed (Media3's per-change callbacks, which come as each change is made,
     *  on the player's thread): a start or stop as it happens, and whether core's command
     *  made it. */
    fun playerChanged() {
        val now = going()
        val whole = player.whole
        if (now && (!wasGoing || whole != lastWhole)) {
            report(went(true, whole != startedWhole, applying))
            startedWhole = whole
        } else if (!now && wasGoing) {
            report(went(false, false, applying))
        }
        wasGoing = now
        lastWhole = whole
    }

    private fun went(going: Boolean, newQueue: Boolean, byCore: Boolean) = buildJsonObject {
        put("went", buildJsonObject {
            put("going", going); put("new_queue", newQueue); put("by_core", byCore)
            put("at_ms", android.os.SystemClock.elapsedRealtime())
        })
    }

    /** What happened since the last time this was asked, in order: asked on each turn that
     *  hands the bridge the player (and kept by the link until a turn the bridge ran). */
    fun takeEvents(): List<JsonObject> {
        sweep()
        // (`whole` moves when the new queue's items come back, after Media3's callbacks for
        // the load: looked at again here, as the turn sees the player.)
        playerChanged()
        return events.toList().also { events.clear() }
    }

    /** One-host mode: the account is retired: its music stops here and now, and nothing it
     *  did is told after (brief P34, R4). */
    fun stopHere() {
        // Its tickets end and its stop is told; the bridge forgets the account with them, and
        // credits none of what it did (round 4: nothing is lost from the port's stream).
        // A start still being looked up is overtaken: it will not play under the next account.
        Choices.take()
        open.keys.toList().forEach(::dropped)
        if (exo.playWhenReady) player.pause()
        playerChanged()
    }

    /** The queue of a start asked for here was handed to the player (`playFor`, or Media3's
     *  `handleSetMediaItems` for the car, or resumption handing back the saved queue). A
     *  ticket not opened here (a move, a queue taken up from another device) is not reported:
     *  nothing of the person's was asked for (C1). */
    fun startLoaded(ticket: Long) {
        if (open.remove(ticket) != null) report(buildJsonObject { put("loaded", buildJsonObject { put("ticket", ticket) }) })
        startEnded(ticket)
    }

    /** A request for a start has ended (`requestEnded`): `failed`, or overtaken, it came to
     *  nothing; carried out, its queue is yet to be handed to the player (Media3 does that
     *  after the request's own end), and it stays open until then. */
    fun startEnded(ticket: Long, failed: Boolean = false) {
        if (ticket in open) {
            if (failed || !player.stands(ticket)) dropped(ticket) else open[ticket]?.answeredAt = android.os.SystemClock.elapsedRealtime()
        }
        if (choosing != ticket) return
        choosing = null
        if (oneHost) changed() else publishSteered()
    }

    /** The in-app PLAY, or a resumption, came to nothing (or is over either way): a ticket
     *  still open is dropped. */
    fun ticketEnded(ticket: Long) = dropped(ticket)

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
        val appliedVolume: Double? = null,
    ) {
        /** Evidence of sound, route permission and Media3's asynchronous bookkeeping
         * can change after an accepted start. Only a new player choice advances Ways. */
        fun choice() = ChoiceState(intent, whole, queueRevision, current, playing, shuffle, repeat, volume, press)

        fun sameForPress(now: Gate) = copy(sounds = now.sounds) == now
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
        val measured = if (oneHost) null else measuredVolume()
        return Gate(
            revision(), player.intent, player.whole, queue.revision, uidAt(slot()),
            exo.playWhenReady && !queue.isEmpty, exo.isPlaying && heardQueue == player.whole,
            queue.shuffle, queue.repeat, measured ?: volume(), ready(), canSetVolume(), pending, press,
            if (oneHost) canStart() else null,
            measured,
        )
    }

    fun capture(): Capture {
        val current = gate()
        if (gate != current) {
            gateNumber = numbers.incrementAndGet()
            if (gate?.sameForPress(current) != true) pressGateNumber = gateNumber
            gate = current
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
        val sample = if (oneHost) null else {
            val now = android.os.SystemClock.elapsedRealtime()
            SteeredSample(
                steer.observe(
                    exo.playbackState, exo.playWhenReady, exo.playbackSuppressionReason,
                    current.current != null && exo.playerError == null, current.sounds, now,
                ),
                now, exo.playbackParameters.speed, exo.duration.takeIf { it >= 0 }?.div(1000.0), audioStart,
            )
        }
        val playing = queue.order.getOrNull(cursor)?.let(queue.songs::getOrNull)
        val heard = sound.sample().also { soundShown = it?.status }
        return Capture(
            gateNumber, queueNumber, current, exo.currentPosition.coerceAtLeast(0) / 1000.0,
            queue.context, list, sample, pressGateNumber,
            song = playing?.takeIf { it.radioUrl.isEmpty() && it.id.isNotEmpty() }?.id,
            source = queue.playingSource,
            sound = heard?.takeIf { it.entry == current.current },
            // (Told, never compared before a command: a mute is no reason to refuse one.)
            muted = muted(),
            person = person(),
            holds = !queue.isEmpty || queue.context.isNotEmpty() || queue.playingSource.isNotEmpty(),
        ).holdExpiredPosition(steered).also { if (!oneHost) steered = it }
    }

    /** One-host mode: the word stopped this phone and the player has stopped. The disk comes
     * after the audio, and nothing waits for it. */
    fun handedOn(owner: String) = handOn(owner)

    /** Reserve the exact queue sampled by the native turn. */
    fun planMark(expected: Long, tag: String, authorized: () -> Boolean): MarkPlan? {
        if (expected != gateNumber || gate() != gate || !ready()) return null
        return markQueue(tag, authorized)
    }

    /** Only an incoming Play on this line can use the paused-service start gate. */
    var steeredStartLine: JsonObject? = null
        private set

    private fun canApply(who: String, what: String?, expected: Long, captured: Capture?): Boolean {
        if (!ready()) return false
        // Incoming adoptions carry the giver's choice but still require a handover reading.
        val peerPress = who == "elsewhere" && what != "adopt"
        // A volume step is relative to the live level, without a captured player.
        if (peerPress && what == "volume_step") return !oneHost && choosing?.let(player::stands) != true
        val now = gate()
        // Steering keeps its report as before. Check permission before continuing play,
        // including when Android has entered call mode ahead of Media3's focus callback.
        if (peerPress && !oneHost && now.playing && what in CONTINUING_TRANSPORT && !canStart()) return false
        if (!peerPress || captured?.revision != expected) {
            return expected == gateNumber && now == gate
        }
        // First sound changes reports. The press still belongs to the same loaded entry.
        return captured.pressGateRevision == pressGateNumber && gate?.sameForPress(now) == true
    }

    /** Compare on the player turn immediately before invoking any player operation. */
    fun apply(command: PlayerCommand, expected: Long, songs: Map<String, Song>, captured: Capture? = null): Int {
        val what = command.command["do"]?.jsonPrimitive?.contentOrNull
        if (!canApply(command.who, what, expected, captured)) return REFUSED
        applying = true
        applyingFromHere = command.who == "here"
        applyingAdmittedStart = oneHost && command.command["do"]?.jsonPrimitive?.contentOrNull == "adopt"
        val peerLine = command.replyLine?.takeIf { command.who == "elsewhere" }
        steeredStartLine = peerLine?.takeIf { !oneHost && what == "play" }
        org.medianexus.music.nexus.LinkTrace.stamp("act $what by ${command.who}")
        return try {
            val perform = {
                // SPIKE b2s: the follower's remote card goes before the player's own session turns active.
                if (org.medianexus.music.BuildConfig.B2S_DARK_START && what == "adopt" && command.who == "elsewhere") beforePeerAdopt()
                choice(command) { carryOut(command, songs) }.also {
                    if (what == "pause" && peerLine != null && it == CHANGED) peerPaused(peerLine)
                    // SPIKE b2s
                    if (org.medianexus.music.BuildConfig.B2S_DARK_START && what == "adopt" && it == CHANGED &&
                        (command.command["with"] as? JsonObject)?.get("paused")?.jsonPrimitive?.booleanOrNull == true) {
                        android.util.Log.i("B2S", "MARK link: paused adopt carried out who=${command.who} line=${peerLine != null}")
                        darkPausedAdopt() // (one-host: an adopt carries no reply line)
                    }
                }
            }
            val apply = {
                if (what == "pause" && peerLine != null && org.medianexus.music.BuildConfig.NEXUS_UPDATER) {
                    org.medianexus.music.update.InstallGate.app.duringPeerPause(perform)
                } else perform()
            }
            val result = command.replyLine?.let { answerSteered(it, apply) } ?: apply()
            org.medianexus.music.nexus.LinkTrace.stamp("acted $what -> $result")
            result
        } finally {
            // What the command did is core's, a late event about it included.
            playerChanged()
            applyingFromHere = false
            applyingAdmittedStart = false
            steeredStartLine = null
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
                exo.playWhenReady && exo.playbackState in setOf(Player.STATE_BUFFERING, Player.STATE_READY) -> {
                    // A Play already so is still a person's press, as a Pause already so is.
                    soundPressed(true)
                    ALREADY
                }
                !canStart() -> REFUSED
                else -> {
                    Util.handlePlayButtonAction(player)
                    if (exo.playWhenReady && exo.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) CHANGED else REFUSED
                }
            }
            "pause", "moved" -> {
                // A Pause already so is still a person's press (a failed entry the player
                // stopped itself becomes Paused); the player's own press hook takes the others.
                if (!exo.playWhenReady && command.getValue("do").jsonPrimitive.content == "pause") soundPressed(false)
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
            "volume_step" -> if (canSetVolume()) {
                with["count"]?.jsonPrimitive?.intOrNull?.let(stepVolume) ?: REFUSED
            } else REFUSED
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
                adopt(given, with, songs, request.who, request.list)
            }
            else -> REFUSED
        }
    }

    private fun adopt(given: JsonArray, args: JsonObject, found: Map<String, Song>, who: String, list: String? = null): Int {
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
        // C48: the list the start named, installed with the queue it installs.
        next.linkSource = list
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

    data class SteeredSample(
        val state: SteeredPlayback.State,
        val at: Long,
        val speed: Float,
        val duration: Double?,
        val audioStart: Long,
    )

    data class Capture(
        val revision: Long,
        val queueNumber: Long,
        val gate: Gate,
        val position: Double,
        val context: String,
        val list: CapturedQueue,
        val steer: SteeredSample? = null,
        val pressGateRevision: Long = revision,
        /** C48: the playing entry's library ID, the list the queue came from, the sound. */
        val song: String? = null,
        val source: String = "",
        val sound: LinkSound.Sample? = null,
        /** C48: the platform music stream's mute flag (outside [Gate]: never compared). */
        val muted: Boolean? = null,
        /** Whose queue this is (the Nexus person the service played it for; null: nobody's). */
        val person: String? = null,
        /** Ruling 4 (round 2): the player holds a queue (an entry, rows, a list or its name).
         *  One held with nobody's name on it (the account retired, its queue not yet cleared)
         *  is never told under any account. */
        val holds: Boolean = true,
    ) {
        fun holdExpiredPosition(previous: Capture?): Capture {
            val sample = steer ?: return this
            val deadline = sample.state.deadline ?: return this
            val before = previous ?: return this
            if (sample.at < deadline || before.steer?.state?.deadline != deadline ||
                before.queueNumber != queueNumber || before.gate.current != gate.current
            ) return this
            // A new callback may still read a moving Media3 clock after the PC shows Pause.
            return copy(position = before.positionAt(deadline))
        }

        private fun positionAt(now: Long): Double {
            val sample = steer ?: return position
            val until = sample.state.deadline?.let { minOf(now, it) } ?: now
            val elapsed = if (sample.state.advancing) (until - sample.at).coerceAtLeast(0) else 0
            val at = position + elapsed / 1000.0 * sample.speed
            return sample.duration?.let(at::coerceAtMost) ?: at
        }

        fun wire(now: Long = android.os.SystemClock.elapsedRealtime()): JsonObject = buildJsonObject {
            val rows = list.wire
            put("queue_number", queueNumber)
            put("revision", revision)
            put("playing", gate.playing)
            put("sounding_queue", if (gate.sounds && gate.playing) JsonPrimitive(queueNumber) else JsonNull)
            // Private JNI fields. The bridge projects these into the existing peer state,
            // while giving core actual sound evidence when it decides a handoff.
            steer?.let {
                put("steer_playing", it.state.playing(now))
                put("audio_start", it.audioStart)
            }
            put("can_set_volume", gate.volumeAllowed)
            gate.appliedVolume?.let { put("applied_volume", it) }
            put("accepts_control", gate.control)
            gate.mayStart?.let { put("can_start", it) }
            // C48 (`link_phone.rs`, PlayerState): the facts a peer that asked is told.
            song?.let { put("song", it) }
            sound?.let { put("sound", it.wire()) }
            put("list", source)
            muted?.let { put("muted", it) }
            put("choosing", gate.choosing?.let(::JsonPrimitive) ?: JsonNull)
            put("ahead", rows.ahead)
            put("movable", rows.move)
            put("queued", rows.queued)
            put("full", buildJsonObject {
                put("now", rows.now)
                put("queue", rows.upcoming)
                put("position", positionAt(now))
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
        @kotlinx.serialization.SerialName("reply_line") val replyLine: JsonObject? = null,
        @kotlinx.serialization.SerialName("reply_peer") val replyPeer: JsonObject? = null,
        /** C48: the list a peer's start named, checked against this account's library by the
         *  lookup (`PhoneLink`); null when it named none, or one this account does not have. */
        val list: String? = null,
    )

    /** A ticket open here: `answeredAt`, when its request was answered (its queue is to be
     *  handed to the player then). */
    private class OpenTicket(var answeredAt: Long? = null)

    companion object {
        /** The most events kept for the bridge (a turn takes them within a moment). */
        const val EVENTS_KEPT = 64
        /** A request answered, its queue not given to the player within this, came to nothing. */
        const val ANSWERED_MOST_MS = 30_000L

        private val numbers = AtomicLong()
        private val CONTINUING_TRANSPORT = setOf("play", "next", "previous", "seek")
        const val REFUSED = 0
        const val CHANGED = 1
        const val ALREADY = 2
        /** C48: how often the sound is read while it can change by itself. */
        const val SOUND_EVERY_MS = 250L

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
