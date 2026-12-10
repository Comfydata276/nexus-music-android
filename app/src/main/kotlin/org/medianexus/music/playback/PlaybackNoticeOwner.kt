package org.medianexus.music.playback

/**
 * B1r step 1 (spec `nexus-b1r-spec.md` §2–3): the one owner of the playback notice while the phone
 * follows a PC. Faces: 1001 local, 1003 the PC paused (token-free), and for each playing PC token a
 * fresh id (1002 first, then the reserved range). Pure: no Android class, no clock but what an event
 * carries, no coroutine. The main-looper dispatcher feeds every [Event] to [reduce], runs the
 * [Decision]'s commands in order and feeds back an [Event.Receipt] for each command with `n > 0`;
 * only it reads [view]. Nothing calls this class yet. "Q<n>" marks a reading the spec leaves open.
 */
internal class PlaybackNoticeOwner {
    enum class Mode { DETACHED, LINE, PLAYING, PAUSED, TAKEOVER, WRITING, ENDING }
    enum class Shown { PLAYING, PAUSED, STARTING }
    /** UNKNOWN: eligibility not read yet. CAR: set at car admission. ABORT: the owner's own, for a timed-out entry or a lost grant. */
    enum class Block { UNKNOWN, SIGNED_OUT, OFFLINE, DRIVER, SERVER, LINK_OFF, RECENTS, DISMISSED, CAR, ABORT }
    enum class Ctl { PLAY, PAUSE, NEXT, PREVIOUS }
    enum class Why { BLOCKED, BACKGROUND, LOCAL_BUSY, INHIBITED, NO_ID, NOT_NOW }
    enum class TurnKind { UPDATE, HERE, AWAY, END }
    enum class LocalKind { ASK, ADOPT, LOOKUP, SUPERSEDE, CANCEL, FAIL, DEADLINE }
    enum class PlayerKind { IDLE, BUFFERING, READY, PLAYING, ADVANCED, PAUSED, END, ERROR }
    enum class ManagerKind { PROMOTE, POST, DETACH, REMOVE, COVER, SHUTDOWN, STOP_SELF, FAULT }
    enum class CardKind { PRESS, MEDIA_KEY, DELETE, ARTWORK, REFUSAL }
    enum class CarEdge { CONNECT, DISCONNECT, QUERY, REPLY }
    enum class Result { OK, FAILED, SUPERSEDED, LOST }

    /** Stamped by [Event.BeginTurn] before any turn input is read; a turn is admitted only with a matching, newer one. */
    data class Fence(val instance: Long, val door: Long, val epoch: Long, val allowed: Boolean, val car: Long, val seq: Long)
    /** One host's facts. [key] is the song id, or title and artist for an id-less song. */
    data class Host(val playing: Boolean, val pc: String, val key: String, val occurrence: Long, val words: String, val controls: Set<Ctl>)
    data class Envelope(val fence: Fence, val now: Long, val deadline: Long, val entry: Long, val host: Host)
    /** What a notice shows; [gen] goes on its action and delete intents. */
    data class Face(val shown: Shown, val gen: Int, val host: Host?, val refusal: Ctl? = null)

    sealed interface Event {
        data class Attach(val instance: Long) : Event
        data object Destroy : Event
        data class Started(val startId: Int, val marked: Boolean) : Event
        data class Bound(val bound: Boolean) : Event
        data class Visible(val visible: Boolean) : Event
        data class Door(val door: Long) : Event
        data class Blocked(val block: Block, val on: Boolean) : Event
        /** A provider read is stamped with [gen] at launch (QUERY); [connected] null = unreadable. */
        data class Car(val edge: CarEdge, val gen: Long = 0, val connected: Boolean? = null) : Event
        data object BeginTurn : Event
        data class Turn(val kind: TurnKind, val env: Envelope) : Event
        data class Local(val kind: LocalKind, val gen: Long) : Event
        /** [qualifies]: nonempty, READY, playing, audio progress matching and the manager's view agreeing. */
        data class Player(val kind: PlayerKind, val gen: Long, val qualifies: Boolean = false) : Event
        /** [era] is the owner's era when the manager's work began (carried through its futures). */
        data class Manager(val kind: ManagerKind, val era: Long) : Event
        data class Card(val kind: CardKind, val instance: Long, val gen: Int, val entry: Long, val ctl: Ctl? = null, val key: String? = null) : Event
        data class Timer(val ticket: Int) : Event
        /** For command [n]; [fg] is the actual foreground after the call. n = 0 with LOST: the grant went by itself. */
        data class Receipt(val n: Int, val result: Result, val fg: Boolean) : Event
        data class Ids(val from: Int, val until: Int) : Event
    }

    sealed interface Command {
        val n: Int get() = 0
        data class SelfStart(override val n: Int) : Command
        data class MakeToken(override val n: Int, val token: Int, val host: Host) : Command
        data class Promote(override val n: Int, val id: Int, val face: Face, val token: Int?) : Command
        data class Render(val id: Int, val face: Face, val token: Int?) : Command
        data class Release(override val n: Int, val token: Int) : Command
        data class Cancel(val id: Int) : Command
        data class StopForeground(override val n: Int) : Command
        data class StopSelf(val startId: Int) : Command
        data class Local(val allow: Boolean, val gen: Long) : Command
        data object StopLocal : Command
        data object AskLocalPromotion : Command
        data object RefreshLine : Command
        data class Control(val ctl: Ctl, val entry: Long) : Command
        data class StartTimer(val ticket: Int, val ms: Long) : Command
        data object ReserveIds : Command
        data class AdmitCar(val gen: Long) : Command
        data class ReadCar(val gen: Long) : Command
        data object WakeTurn : Command
        data object Refused : Command
    }

    sealed interface Reply {
        data object RunOriginal : Reply
        /** Takeover's qualifying promotion: run it, then send receipt [n]. */
        data class RunOriginalThen(val n: Int) : Reply
        data object Consume : Reply
        data object Accepted : Reply
        data class Refused(val why: Why) : Reply
        data object Ignored : Reply
        data object Noted : Reply
        data class Stamp(val fence: Fence) : Reply
        data class CarTicket(val gen: Long, val admitted: Boolean) : Reply
    }

    data class Decision(val commands: List<Command>, val reply: Reply)
    data class View(
        val mode: Mode, val target: Mode, val instance: Long, val face: Face?, val faceId: Int, val live: Set<Int>, val debt: Set<Int>,
        val rows: Set<Int>, val gen: Int, val era: Long, val entry: Long, val localGen: Long, val inflight: Int, val blocks: Set<Block>,
        val epoch: Long, val car: Long, val inhibited: Boolean, val visible: Boolean, val localActive: Boolean, val lineFg: Boolean,
        val lookup: Boolean, val askedPromotion: Boolean, val candidate: Boolean, val carIn: Boolean, val canPlay: Boolean, val refusal: Ctl?,
    )

    private class Candidate(val host: Host, val entry: Long, val epoch: Long, val car: Long)
    /** The handback: Media3's own promotion of 1001, awaited like a command but never sent. */
    private data class Handback(override val n: Int) : Command

    // Every field is written only by reduce and read only through view(); one line per concern.
    // Lifetime and the verified face (a write replaces it only on its receipt). era is odd while protected.
    private var mode = Mode.DETACHED; private var target = Mode.LINE; private var instance = -1L; private var era = 0L
    private var face: Face? = null; private var faceId = 0; private var faceToken: Int? = null; private var gen = 0
    // Grants and rows: live tokens, tokens whose release failed, ids posted and not cancelled, marked starts still due.
    private val live = mutableSetOf<Int>(); private val debt = mutableSetOf<Int>(); private val rows = mutableSetOf<Int>()
    private val starts = mutableSetOf<Int>(); private var tokens = 0
    // The host's facts, the refusal shown on them, and the recovery candidate held through a takeover.
    private var host: Host? = null; private var entry = 0L; private var refusal: Ctl? = null; private var candidate: Candidate? = null
    // The write: commands still to issue, the one awaiting its receipt, and a cut held for that receipt (why null: the host ended).
    private val queue = ArrayDeque<Command>(); private var inflight: Command? = null; private var nextN = 1
    private var cutOwed = false; private var cutWhy: Block? = null; private var retryHeld = false
    // The local choice through a takeover, and the line's own local play and foreground.
    private var localGen = NONE; private var lookup = false; private var askedPromotion = false; private var choiceEnded = false
    private var pendingHere = false; private var localActive = false; private var lineFg = false
    // Eligibility and the fence (§3).
    private var visible = false; private var inhibited = false; private var door = 0L; private var epoch = 0L
    private val blocks = mutableSetOf<Block>(); private var turnSeq = 0L; private var admitted = 0L
    private var carGen = 0L; private var carIn = false; private var carWaiting = false
    // Playing ids (the reservation is fed by Ids events) and timer tickets.
    private var firstUsed = false; private var nextId = 0; private var idEnd = 0
    private var tickets = 0; private var entryTicket = 0; private var hereTicket = 0; private var refusalTicket = 0
    private val out = mutableListOf<Command>()

    fun view() = View(
        mode, target, instance, face, faceId, live.toSet(), debt.toSet(), rows.toSet(), gen, era, entry, localGen,
        inflight?.n ?: 0, blocks.toSet(), epoch, carGen, inhibited, visible, localActive, lineFg, lookup, askedPromotion, candidate != null,
        carIn, !firstUsed || nextId in RANGE_START until idEnd, refusal,
    )

    fun reduce(e: Event): Decision {
        out.clear()
        val reply = when {
            e is Event.Attach -> attach(e.instance)
            e === Event.Destroy -> destroy()
            mode == Mode.DETACHED -> if (e is Event.Manager) Reply.RunOriginal else Reply.Ignored // Detached has no writer
            else -> on(e)
        }
        return Decision(out.toList(), reply)
    }

    private fun n() = nextN++
    private fun onFace() = mode == Mode.PLAYING || mode == Mode.PAUSED
    private fun inTakeover() = mode == Mode.TAKEOVER || (mode == Mode.WRITING && target == Mode.TAKEOVER)

    private fun on(e: Event): Reply = when (e) {
        is Event.Started -> when {
            !e.marked -> Reply.RunOriginal // a null or replayed start makes no grant
            mode != Mode.LINE -> { starts += e.startId; Reply.Consume }
            else -> { if (!localActive && !lineFg) out += Command.StopSelf(e.startId); Reply.Consume } // Q6
        }
        is Event.Bound -> Reply.Noted // home, screen-off and unbind keep the started standing
        is Event.Visible -> { if (e.visible && !visible) inhibited = false; visible = e.visible; Reply.Noted }
        is Event.Door -> { if (e.door != door) { door = e.door; epoch++ }; Reply.Noted }
        is Event.Blocked -> { epoch++; if (e.on) { blocks += e.block; cut(e.block) } else { blocks -= e.block; Reply.Noted } }
        is Event.Car -> car(e)
        is Event.BeginTurn -> Reply.Stamp(Fence(instance, door, epoch, blocks.isEmpty(), carGen, ++turnSeq))
        is Event.Turn -> turn(e.kind, e.env)
        is Event.Local -> local(e)
        is Event.Player -> player(e)
        is Event.Manager -> manager(e)
        is Event.Card -> card(e)
        is Event.Timer -> timer(e.ticket)
        is Event.Receipt -> receipt(e)
        is Event.Ids -> { if (e.from >= maxOf(nextId, RANGE_START) && e.until > e.from) { nextId = e.from; idEnd = e.until }; Reply.Noted }
        is Event.Attach, Event.Destroy -> Reply.Ignored
    }

    private fun attach(i: Long): Reply {
        destroy()
        mode = Mode.LINE; instance = i; blocks += Block.UNKNOWN; epoch++
        firstUsed = false; nextId = 0; idEnd = 0 // Q1: 1002 once per service instance; a restart skips the unused range
        out += Command.ReserveIds
        return Reply.Noted
    }

    /** Detached first, then release-only cleanup; every later receipt, timer and card is stale. Q11: an uncancelled old row stays. */
    private fun destroy(): Reply {
        (live + debt).forEach { out += Command.Release(0, it) }
        mode = Mode.DETACHED; instance = -1; if (era % 2 == 1L) era++
        face = null; faceId = 0; faceToken = null; host = null; candidate = null; inflight = null; cutOwed = false; refusal = null
        listOf(live, debt, rows, starts).forEach { it.clear() }; blocks.clear(); queue.clear()
        localGen = NONE; askedPromotion = false; choiceEnded = false; pendingHere = false; localActive = false; lineFg = false
        carIn = false; carWaiting = false; entryTicket = 0; hereTicket = 0; refusalTicket = 0
        return Reply.Noted
    }

    private fun car(e: Event.Car): Reply {
        when (e.edge) {
            CarEdge.QUERY -> return Reply.CarTicket(carGen, carIn && !carWaiting)
            CarEdge.DISCONNECT -> { carGen++; out += Command.ReadCar(carGen); return Reply.Noted } // an edge alone is not trusted
            CarEdge.REPLY -> when {
                e.gen != carGen -> return Reply.Ignored // a reply from before the last edge
                e.connected == null -> { out += Command.ReadCar(carGen); return Reply.Noted }
                !e.connected -> {
                    carGen++; epoch++; carIn = false; carWaiting = false; blocks -= Block.CAR
                    out += Command.WakeTurn // even false -> false
                    return Reply.Noted
                }
                carIn -> return Reply.Noted
            }
            CarEdge.CONNECT -> {}
        }
        carGen++; epoch++; carIn = true; blocks += Block.CAR
        cut(Block.CAR)
        if ((mode == Mode.LINE || mode == Mode.TAKEOVER) && debt.isNotEmpty()) cleanUp(mode) // Q4: retry a failed release now
        carWaiting = !admissible()
        if (!carWaiting) out += Command.AdmitCar(carGen)
        return Reply.CarTicket(carGen, !carWaiting)
    }

    private fun admissible() = (mode == Mode.LINE || mode == Mode.TAKEOVER) && live.isEmpty() && debt.isEmpty() && inflight == null

    private fun turn(asked: TurnKind, env: Envelope): Reply {
        val f = env.fence
        if (f.instance != instance || f.door != door || f.epoch != epoch || f.car != carGen || f.seq <= admitted) return Reply.Ignored
        admitted = f.seq
        val kind = if (env.now > env.deadline) TurnKind.END else asked // a deadline elapsed in the dark is the host's end
        if (kind == TurnKind.END) { candidate = null; return if (mode == Mode.LINE || inTakeover()) Reply.Noted else cut(null) }
        if (!f.allowed || blocks.isNotEmpty()) return Reply.Refused(Why.BLOCKED)
        if (inTakeover()) { candidate = Candidate(env.host, env.entry, epoch, carGen); return Reply.Noted } // recovery candidate only
        return when (mode) {
            Mode.LINE -> when {
                kind == TurnKind.HERE -> Reply.Noted
                inhibited -> Reply.Refused(Why.INHIBITED)
                kind == TurnKind.AWAY -> if (localActive && lineFg) enter(env, transfer = true) else Reply.Refused(Why.NOT_NOW)
                localActive -> Reply.Refused(Why.LOCAL_BUSY) // Q2: local play in the line is not displaced by a host turn
                !visible && !lineFg -> Reply.Refused(Why.BACKGROUND)
                else -> enter(env, transfer = false)
            }
            Mode.PLAYING, Mode.PAUSED -> if (kind == TurnKind.HERE) takeover(NONE) else update(env)
            Mode.WRITING -> if (target == Mode.LINE) Reply.Refused(Why.NOT_NOW) else {
                take(env); if (kind == TurnKind.HERE) pendingHere = true; Reply.Accepted
            }
            else -> Reply.Refused(Why.NOT_NOW)
        }
    }

    /** Adopt a turn's facts; a changed host, occurrence or id-less title/artist retires the refusal and its timer. */
    private fun take(env: Envelope) {
        val old = host
        if (old == null || old.pc != env.host.pc || old.key != env.host.key || old.occurrence != env.host.occurrence) { refusal = null; refusalTicket = 0 }
        host = env.host; entry = env.entry; retryHeld = false
    }

    private fun playingId(): Int? {
        val id = when {
            !firstUsed -> FIRST_PLAYING.also { firstUsed = true }
            nextId in RANGE_START until idEnd -> nextId++
            else -> null // allocation failure is a refused entry
        }
        if (idEnd - nextId <= LOW_IDS) out += Command.ReserveIds
        return id
    }

    private fun enter(env: Envelope, transfer: Boolean): Reply {
        val id = if (env.host.playing) playingId() ?: return Reply.Refused(Why.NO_ID) else PAUSED_ID
        take(env); gen++
        entryTicket = ++tickets; out += Command.StartTimer(entryTicket, TURN_MS)
        // A committed transfer away keeps the line's foreground until the PC face holds it, then stops local and cancels 1001.
        moveTo(
            if (env.host.playing) Mode.PLAYING else Mode.PAUSED, id,
            pre = if (transfer) emptyList() else listOf(Command.SelfStart(n())),
            post = if (transfer) listOf(Command.StopLocal, Command.Cancel(LOCAL_ID)) else emptyList(),
        )
        return Reply.Accepted
    }

    /** One face change: a fresh token if playing, promote, release the old tokens, then cancel every other owned row. */
    private fun moveTo(to: Mode, id: Int, pre: List<Command> = emptyList(), post: List<Command> = emptyList()) {
        val h = if (to == Mode.TAKEOVER) null else host
        val token = if (to == Mode.PLAYING) ++tokens else null
        val shown = when (to) { Mode.PLAYING -> Shown.PLAYING; Mode.PAUSED -> Shown.PAUSED; else -> Shown.STARTING }
        plan(to, buildList {
            addAll(pre)
            if (token != null) add(Command.MakeToken(n(), token, h!!))
            add(Command.Promote(n(), id, Face(shown, gen, h, refusal.takeIf { h != null }), token))
            (live + debt).forEach { add(Command.Release(n(), it)) }
            (rows - id).forEach { add(Command.Cancel(it)) }
            addAll(post)
        })
    }

    private fun update(env: Envelope): Reply {
        take(env)
        if (env.host.playing != (mode == Mode.PLAYING)) swap() else render()
        return Reply.Accepted
    }

    /** Pause: revoke presses, promote 1003, release the token, cancel the old id. Resume: fresh token and id, then cancel 1003. */
    private fun swap() {
        gen++
        if (host?.playing != true) return moveTo(Mode.PAUSED, PAUSED_ID)
        val id = playingId() ?: run { out += Command.Refused; retryHeld = true; return render() }
        moveTo(Mode.PLAYING, id)
    }

    private fun render() {
        val f = face ?: return
        face = if (f.shown == Shown.STARTING) f.copy(gen = gen) else f.copy(gen = gen, host = host, refusal = refusal)
        out += Command.Render(faceId, face!!, faceToken)
    }

    /** Local ask, adopt or "here" in a PC face: 1001 first, release the follower, cancel the PC row, then allow local play. */
    private fun takeover(g: Long): Reply {
        gen++; localGen = g; lookup = true; choiceEnded = false
        candidate = host?.let { Candidate(it, entry, epoch, carGen) }
        if (g == NONE) { hereTicket = ++tickets; out += Command.StartTimer(hereTicket, TURN_MS) } // Q5: provisional "here" deadline
        moveTo(Mode.TAKEOVER, LOCAL_ID, post = listOf(Command.Local(true, g)))
        return Reply.Accepted
    }

    private fun local(e: Event.Local): Reply {
        val start = e.kind == LocalKind.ASK || e.kind == LocalKind.ADOPT
        return when {
            mode == Mode.LINE -> { if (start) localActive = true else if (e.kind in CHOICE_ENDS) localActive = false; Reply.RunOriginal }
            start && localGen != NONE && e.gen <= localGen -> Reply.Ignored // an older ask
            onFace() && start -> takeover(e.gen)
            mode == Mode.WRITING && target != Mode.LINE && !inTakeover() && start -> { pendingHere = true; localGen = e.gen; Reply.Accepted }
            !inTakeover() -> if (start) Reply.Refused(Why.NOT_NOW) else Reply.Ignored // Q7: no local start while the follow ends
            (start || e.kind == LocalKind.SUPERSEDE) && (localGen == NONE || e.gen > localGen) -> {
                localGen = e.gen; lookup = true; hereTicket = 0
                if (mode == Mode.TAKEOVER) out += Command.Local(true, e.gen)
                Reply.Accepted
            }
            e.gen != localGen -> Reply.Ignored // an earlier ticket settles only itself
            e.kind in CHOICE_ENDS -> ended()
            else -> Reply.Noted
        }
    }

    private fun player(e: Event.Player): Reply {
        if (mode == Mode.LINE) { localActive = e.kind !in PLAYER_ENDS && e.kind != PlayerKind.IDLE; return Reply.RunOriginal }
        if (!inTakeover() || localGen == NONE || e.gen != localGen) return Reply.Ignored
        return when (e.kind) {
            PlayerKind.PLAYING, PlayerKind.ADVANCED -> {
                lookup = false
                if (mode == Mode.TAKEOVER && e.qualifies && !askedPromotion) { askedPromotion = true; out += Command.AskLocalPromotion }
                Reply.Noted
            }
            PlayerKind.BUFFERING, PlayerKind.READY -> { lookup = false; Reply.Noted }
            PlayerKind.IDLE, PlayerKind.PAUSED -> Reply.Noted // Q3: a local pause before the handback waits for the deadline
            PlayerKind.END, PlayerKind.ERROR -> ended()
        }
    }

    /** The last local choice failed or ended: restore a still-permitted host (promote, then cancel 1001), or end. */
    private fun ended(): Reply {
        if (mode != Mode.TAKEOVER) { choiceEnded = true; return Reply.Noted }
        if (localGen != NONE) out += Command.Local(false, localGen)
        localGen = NONE; hereTicket = 0
        val c = candidate; candidate = null
        if (c == null || blocks.isNotEmpty() || c.epoch != epoch || c.car != carGen) return end()
        val id = if (c.host.playing) playingId() ?: return end() else PAUSED_ID
        host = c.host; entry = c.entry; gen++
        moveTo(if (c.host.playing) Mode.PLAYING else Mode.PAUSED, id)
        return Reply.Noted
    }

    private fun manager(e: Event.Manager): Reply {
        if (mode == Mode.LINE) {
            if (e.era % 2 != 0L) return Reply.Consume // Q12: begun while protected (a late cover too): retired after handback
            lineFg = when (e.kind) { ManagerKind.PROMOTE -> true; ManagerKind.POST, ManagerKind.COVER -> lineFg; else -> false }
            return Reply.RunOriginal
        }
        if (mode == Mode.TAKEOVER && e.kind == ManagerKind.PROMOTE && askedPromotion && e.era == era) {
            val h = Handback(n()); mode = Mode.WRITING; target = Mode.LINE; inflight = h; askedPromotion = false
            return Reply.RunOriginalThen(h.n)
        }
        return Reply.Consume
    }

    private fun card(e: Event.Card): Reply {
        if (e.kind == CardKind.MEDIA_KEY) return Reply.RunOriginal // media keys route to local
        val h = host
        if (e.instance != instance || h == null || e.entry != entry) return Reply.Ignored
        val current = onFace() && e.gen == gen
        return when (e.kind) {
            CardKind.PRESS -> if (current && e.ctl != null && e.ctl in h.controls) { out += Command.Control(e.ctl, entry); Reply.Accepted } else Reply.Ignored
            CardKind.DELETE -> if (current) { epoch++; blocks += Block.DISMISSED; cut(Block.DISMISSED) } else Reply.Ignored
            CardKind.ARTWORK -> if (e.key == h.key && onFace()) { render(); Reply.Noted } else Reply.Ignored
            // Q9: a refusal is bound to its entry and song, not the face generation, so it survives a swap.
            else -> if (e.key == h.key && e.ctl != null && !inTakeover() && (onFace() || mode == Mode.WRITING && target != Mode.LINE)) {
                refusal = e.ctl; refusalTicket = ++tickets; out += Command.StartTimer(refusalTicket, REFUSAL_MS)
                if (onFace()) render()
                Reply.Noted
            } else Reply.Ignored
        }
    }

    private fun timer(t: Int): Reply = when {
        t == 0 -> Reply.Ignored
        t == entryTicket -> { entryTicket = 0; if (mode == Mode.WRITING) cut(Block.ABORT) else Reply.Noted }
        t == hereTicket -> { hereTicket = 0; if (inTakeover() && localGen == NONE) ended() else Reply.Noted }
        t == refusalTicket -> { refusalTicket = 0; refusal = null; if (onFace()) render(); Reply.Noted }
        else -> Reply.Ignored
    }

    /** A cut or the host's end (null). During a write it waits for the in-flight receipt, then acts on the verified face. */
    private fun cut(why: Block?): Reply {
        if (mode == Mode.LINE || mode == Mode.ENDING) return Reply.Noted
        gen++; refusal = null // revoke at once
        if (mode == Mode.WRITING) { if (!cutOwed || why != null) cutWhy = why; cutOwed = true; queue.clear(); return Reply.Noted }
        if (mode == Mode.TAKEOVER) {
            candidate = null
            // Q8: only sign-out, a timed-out or lost grant, and Offline over an online lookup end the local choice.
            if (why == null || (why != Block.SIGNED_OUT && why != Block.ABORT && !(why == Block.OFFLINE && lookup))) {
                cleanUp(Mode.TAKEOVER); return Reply.Noted
            }
        }
        return end()
    }

    /** Release every token but the face's and cancel every owned row but the face's, staying in [to]. */
    private fun cleanUp(to: Mode) = plan(to, buildList {
        (live + debt - setOfNotNull(faceToken)).forEach { add(Command.Release(n(), it)) }
        (rows - faceId).forEach { add(Command.Cancel(it)) }
        if (to == Mode.TAKEOVER) add(Command.Local(true, localGen))
    })

    /** Final exit: stopForeground(REMOVE), release, cancel owned rows, stop owned starts still due, refresh the line. */
    private fun end(): Reply {
        if (localGen != NONE) out += Command.Local(false, localGen)
        localGen = NONE; localActive = false
        plan(Mode.LINE, buildList {
            if (face != null) add(Command.StopForeground(n()))
            (live + debt).forEach { add(Command.Release(n(), it)) }
            rows.forEach { add(Command.Cancel(it)) }
            starts.forEach { add(Command.StopSelf(it)) }
            add(Command.RefreshLine)
        }, ending = true)
        return Reply.Noted
    }

    private fun plan(to: Mode, steps: List<Command>, ending: Boolean = false) {
        era += if (era % 2 == 0L) 1 else 2
        askedPromotion = false; cutOwed = false
        target = to; queue.clear(); queue += steps
        mode = if (ending) Mode.ENDING else Mode.WRITING
        pump()
    }

    /** Issue commands up to and including the first that needs a receipt. */
    private fun pump() {
        while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            if (c is Command.Cancel && c.id == faceId) continue // ownership rechecked: never cancel the verified face
            out += if (c is Command.Local && c.allow) Command.Local(true, localGen) else c
            when (c) {
                is Command.Cancel -> rows -= c.id
                is Command.StopSelf -> starts -= c.startId
                is Command.StopLocal -> localActive = false
                else -> if (c.n > 0) { inflight = c; return }
            }
        }
        inflight = null
        commit()
    }

    private fun commit() {
        mode = target; entryTicket = 0
        if (mode == Mode.LINE) {
            era++; face = null; faceId = 0; faceToken = null; host = null; candidate = null; refusal = null
            localGen = NONE; pendingHere = false; choiceEnded = false; hereTicket = 0
        }
        if (carWaiting && admissible()) { carWaiting = false; out += Command.AdmitCar(carGen) }
        val f = face
        when {
            onFace() && pendingHere -> { pendingHere = false; takeover(localGen) }
            mode == Mode.TAKEOVER && choiceEnded -> { choiceEnded = false; ended() }
            onFace() && !retryHeld && host?.playing != (mode == Mode.PLAYING) -> swap()
            f != null && f.shown != Shown.STARTING && f.refusal != refusal -> render()
        }
    }

    private fun receipt(e: Event.Receipt): Reply {
        if (e.n == 0) return if (e.result == Result.LOST) lost() else Reply.Ignored
        val c = inflight?.takeIf { it.n == e.n } ?: return Reply.Ignored // stale, superseded or from a voided plan
        inflight = null
        val ok = e.result == Result.OK
        if (ok) reconcile(c) else if (c is Command.Release) { live -= c.token; debt += c.token } // Q4: debt; the car waits
        if (!e.fg && (face != null || c is Handback)) return lost() // the actual grant is rechecked on every receipt
        val plain = c !is Command.Release && c !is Command.StopForeground
        if (!ok && plain && e.result != Result.SUPERSEDED) out += Command.Refused // once; Q13: superseded is not
        if (cutOwed) {
            val was = target; cutOwed = false; queue.clear(); mode = verified()
            // A verified 1001 under a face target is a restore whose local choice already ended: nothing lawful is left.
            return if (mode == Mode.LINE || (mode == Mode.TAKEOVER && was != Mode.TAKEOVER)) end() else cut(cutWhy)
        }
        if (!ok && plain) return failed(c)
        if (!ok && c is Command.StopForeground && e.fg) queue.addFirst(Command.StopForeground(n())) // Q10: retried at once
        pump()
        return Reply.Noted
    }

    private fun reconcile(c: Command) {
        when (c) {
            is Handback -> { rows -= LOCAL_ID; face = null; faceId = 0; localGen = NONE; lineFg = true; localActive = true }
            is Command.MakeToken -> live += c.token
            is Command.Promote -> { face = c.face; faceId = c.id; faceToken = c.token; rows += c.id; lineFg = false }
            is Command.Release -> { live -= c.token; debt -= c.token }
            is Command.StopForeground -> { face = null; faceId = 0; faceToken = null }
            else -> {}
        }
    }

    private fun verified() = when (face?.shown) {
        Shown.PLAYING -> Mode.PLAYING; Shown.PAUSED -> Mode.PAUSED; Shown.STARTING -> Mode.TAKEOVER; null -> Mode.LINE
    }

    /** A refused call with the grant still held: dispose the provisional token, then restore a lawful face or end. */
    private fun failed(c: Command): Reply {
        queue.clear()
        if (c is Handback) { mode = Mode.TAKEOVER; return Reply.Noted } // 1001 still holds; the next qualifying fact asks again
        val tried = (c as? Command.Promote)?.face?.shown ?: if (c is Command.MakeToken) Shown.PLAYING else null
        if (tried == Shown.STARTING && localGen != NONE) { out += Command.Local(false, localGen); localGen = NONE }
        mode = verified()
        return when {
            mode == Mode.LINE -> { inhibited = true; end() } // until the next visible edge
            mode == Mode.PLAYING && tried == Shown.PAUSED -> end() // a failed pause ends the stale Playing
            mode == Mode.TAKEOVER -> end() // the restore failed: 1001 has no lawful use left
            else -> { retryHeld = true; gen++; render(); cleanUp(mode); Reply.Noted } // e.g. a failed resume keeps 1003
        }
    }

    /** The grant went by itself: refuse unprotected local play and end without a stopForeground. */
    private fun lost(): Reply {
        if (mode == Mode.LINE) { lineFg = false; return Reply.Noted }
        if (mode == Mode.ENDING) return Reply.Noted
        face = null; faceId = 0; faceToken = null
        if (inflight == null) return end()
        cutOwed = true; cutWhy = Block.ABORT; queue.clear()
        return Reply.Noted
    }

    companion object {
        const val LOCAL_ID = 1001
        const val FIRST_PLAYING = 1002
        const val PAUSED_ID = 1003
        const val RANGE_START = 0x40000000
        const val TURN_MS = 7_000L
        const val REFUSAL_MS = 10_000L
        private const val LOW_IDS = 8
        private const val NONE = -1L
        private val CHOICE_ENDS = setOf(LocalKind.CANCEL, LocalKind.FAIL, LocalKind.DEADLINE)
        private val PLAYER_ENDS = setOf(PlayerKind.END, PlayerKind.ERROR)
    }
}
