package org.medianexus.music.playback

import org.medianexus.music.playback.Notice.*
import org.medianexus.music.playback.Notice.Companion.LOCAL_ID
import org.medianexus.music.playback.Notice.Companion.RETRY_MS

/** Installation-wide allocator fake: 1002 once, then fresh IDs; everything handed out is burned. */
internal class NoticeIdsFake(private val last: Int = 0x7fffffff) : Notice.PlayingIds {
    private var first = true
    private var next = 0x40000000
    val handedOut = mutableListOf<Int>()
    override fun claim(): Int? {
        val id = if (first) 1002.also { first = false } else if (next <= last) next++ else return null
        handedOut += id
        return id
    }
}

/** What the fake platform does to one call. */
internal enum class Fault { FAIL, FAIL_AFTER_SIDE_EFFECT, SUPERSEDED, REPOST, STALE_RECEIPT, DROP_CALLBACK }

internal class NoticeFault(
    val name: String,
    val kind: Fault?,
    val inline: List<Input>,
    var times: Int,
    val afterSideEffect: Boolean = false,
    val match: (Effect) -> Boolean,
)

/**
 * Oracle (b): an independent fake of what Android, Media3 and the line did in the spikes, written
 * from the spec and the read, plus the driver that feeds the owner. The platform keeps rows, the
 * foreground ID, token handles and start IDs; it can demote late by ID, repost a released row,
 * apply a side effect and still report failure, drop a callback, and deliver an old completion
 * while a new call is on the stack. The person-facing ledger records admissions, car replies,
 * presses and what was shown and heard. Oracle (d) runs after every single effect.
 *
 * Step 1c: every service instance has its own foreground. A destroyed service's grant is taken
 * down by the platform and confirmed later by a scoped loss; a write to a destroyed service posts
 * its row without granting foreground; a receipt samples the issuing service only. A caller reply
 * that reached its caller is delivered whatever happened after; a failed or superseded one did not.
 */
internal class NoticeRig(
    val ids: NoticeIdsFake = NoticeIdsFake(),
    private val owner: PlaybackNoticeOwner = PlaybackNoticeOwner(ids),
) {
    data class Row(val b1r: Boolean, val role: Role, val look: Look?, val face: Int = 0)

    var now = 1_000_000L
    var fg: Int? = null
    val rows = mutableMapOf<Int, Row>()
    val tokens = mutableMapOf<Int, Int>()
    val debts = mutableSetOf<Int>()
    private var handles = 100
    private var startIds = 0
    private var offers = 0
    private var seq = 0
    var controlOk = true
    var autoPlay = true
    var instance: Int? = null

    val effects = mutableListOf<Effect>()
    val issued = mutableListOf<Triple<Role, Role, Effect>>()
    val trace = mutableListOf<String>()
    val violations = mutableListOf<String>()
    val async = ArrayDeque<Input>()
    val pendingOffers = mutableMapOf<Int, Offer>()
    val faults = mutableListOf<NoticeFault>()

    val admits = mutableMapOf<Int, MutableList<Boolean>>()
    val asked = mutableListOf<Int>()
    val ended = mutableSetOf<Int>()
    val carReplies = mutableMapOf<Int, MutableList<Boolean>>()
    val carsAsked = mutableListOf<Int>()
    val ranOffers = mutableListOf<Offer>()
    val consumedOffers = mutableListOf<Offer>()
    val stopSelves = mutableListOf<Int>()
    val fails = mutableListOf<Int>()
    val revokes = mutableListOf<Int>()
    val retires = mutableListOf<Int>()
    val controls = mutableListOf<Control>()
    private val pressedOn = mutableMapOf<Int, Pair<Int, Int>>()
    private val undelivered = mutableMapOf<String, Int>()
    var playing: Int? = null
    private var stopFailures = 0
    private val releaseFailures = mutableMapOf<Int, Int>()
    var permit: Permit? = null
    lateinit var last: Step
    private var inCall: Effect? = null

    // ---- driving ----------------------------------------------------------------------------

    fun send(input: Input): Step {
        if (input is Notice.Ask) asked += input.gen
        if (input is Ended) ended += input.gen
        if (input is Notice.CarConnect) carsAsked += input.id
        if (input is PlayerObserved) playing = if (input.playing) input.gen else playing.takeUnless { it == input.gen }
        if (input is Attached) instance = input.instance
        if (input is Notice.Destroyed && instance == input.instance) destroyPlatform(input.instance)
        if (input is Pressed) pressedOn[input.id] = input.instance to input.face
        trace += "in $input"
        if (inCall != null) {
            val s = owner.dispatch(input, now)
            if (s.effect != null) violations += "nested writer ${s.effect} while ${inCall} was on the stack"
            last = s
            return s
        }
        var s = owner.dispatch(input, now)
        while (true) {
            last = s
            val e = s.effect ?: break
            issued += Triple(shown().role, s.want.role, e)
            s = owner.dispatch(call(e), now)
        }
        return last
    }

    private fun call(e: Effect): Receipt {
        effects += e
        trace += "  do $e"
        val fault = faults.firstOrNull { it.times > 0 && it.match(e) }?.also { it.times-- }
        val callInst = instance
        inCall = e
        if (fault?.afterSideEffect != true) fault?.inline?.forEach { send(it) }
        if (fault?.kind == Fault.STALE_RECEIPT) send(Receipt(e.op - 1, Outcome.OK, (e as? Promote)?.id ?: fg))
        val before = fg
        val doIt = fault?.kind != Fault.FAIL && fault?.kind != Fault.SUPERSEDED
        val handle = if (doIt) apply(e, fault?.kind, callInst != null && callInst == instance) else null
        val afterInline = fg
        if (fault?.afterSideEffect == true) fault.inline.forEach { send(it) }
        inCall = null
        val reply = e is Permit || e is Admit || e is CarReply || e is Control || e is Fail
        val outcome = when (fault?.kind) {
            Fault.FAIL -> Outcome.FAILED
            Fault.FAIL_AFTER_SIDE_EFFECT -> if (reply) Outcome.OK else Outcome.FAILED
            Fault.SUPERSEDED -> Outcome.SUPERSEDED
            else -> Outcome.OK
        }
        if (outcome != Outcome.OK) when (e) {
            is Admit -> undelivered.merge("a${e.gen}", 1, Int::plus)
            is CarReply -> undelivered.merge("k${e.id}", 1, Int::plus)
            else -> Unit
        }
        if (before != null && afterInline == null && e !is StopFg && !(e is Answer && e.run)) violations += "foreground lost by $e"
        admits.forEach { (g, l) -> if (l.size > 1) violations += "request $g answered ${l.size} times" }
        carReplies.forEach { (id, l) -> if (l.size > 1) violations += "car $id answered ${l.size} times" }
        if (fails.size != fails.distinct().size) violations += "a playback failure reported twice: $fails"
        if (retires.size != retires.distinct().size) violations += "a service retired twice: $retires"
        if (e is Release && outcome == Outcome.FAILED) {
            val n = releaseFailures.merge(e.handle, 1, Int::plus)!!
            if (n >= Notice.TRIES) debts += e.handle
        }
        if (e is StopFg) stopFailures = if (fg != null && outcome != Outcome.SUPERSEDED) stopFailures + 1 else 0
        val sample = if (callInst == instance) fg else null
        val r = Receipt(e.op, outcome, sample, handle, sample?.let { rows[it]?.b1r })
        trace += "  got $r"
        return r
    }

    private fun apply(e: Effect, kind: Fault?, alive: Boolean): Int? {
        when (e) {
            is Permit -> permit = e
            is Admit -> {
                admits.getOrPut(e.gen) { mutableListOf() } += e.ok
                if (e.ok) {
                    if (autoPlay) async += PlayerObserved(e.gen, true)
                    lineOffer(Write.PROMOTE, null)
                }
            }
            is CarReply -> carReplies.getOrPut(e.id) { mutableListOf() } += e.ok
            is Answer -> {
                val o = pendingOffers.remove(e.offer)
                if (o == null) violations += "answered unknown offer ${e.offer}"
                else if (e.run) { ranOffers += o; lineWrite(o.write, alive) } else consumedOffers += o
            }
            is StartSelf -> if (kind != Fault.DROP_CALLBACK && alive) async += StartDelivered(instance!!, ++startIds)
            is MakeToken -> { val h = ++handles; tokens[h] = e.id; return h }
            is Promote -> {
                if (e.role == Role.PLAYING && (e.handle == null || tokens[e.handle] != e.id)) violations += "playing promote without its live token: $e"
                if (e.role != Role.PLAYING && e.handle != null) violations += "token on a token-free face: $e"
                if (e.role == Role.PLAYING && e.id in retired) violations += "playing ID ${e.id} reused"
                if (e.handle != null && e.handle in debts) violations += "debt handle ${e.handle} selected again: $e"
                rows[e.id] = Row(true, e.role, e.look, e.op)
                // A destroyed service can still post its row, but it holds no foreground.
                if (alive) fg = e.id
            }
            is Render -> {
                val r = rows[e.id]
                if (r == null || !r.b1r) violations += "render of a row the owner does not hold: $e" else rows[e.id] = r.copy(look = e.look)
            }
            is Revoke -> if (e.handle !in tokens) violations += "revoke of a handle that is not live: $e" else revokes += e.handle
            is Release -> {
                val id = tokens[e.handle]
                if (id == null) { if (e.handle !in released) violations += "release of unknown handle ${e.handle}" }
                else {
                    if (id == fg) violations += "follower ${e.handle} released while its row $id is foreground"
                    tokens.remove(e.handle)
                    released += e.handle
                    retired += id
                    if (kind == Fault.REPOST) rows[id] = Row(true, Role.PLAYING, null)
                }
            }
            is Cancel -> {
                if (e.id == fg) violations += "cancelled the foreground row ${e.id}"
                rows.remove(e.id)
            }
            is StopFg -> if (alive) { fg?.let { rows.remove(it) }; fg = null }
            is StopSelf -> stopSelves += e.startId
            is Retire -> retires += e.instance
            is Evaluate -> if (kind != Fault.DROP_CALLBACK) lineOffer(Write.PROMOTE, e.op)
            is Control -> {
                val on = pressedOn[e.press]
                if (on == null || on.first != instance || fg?.let { rows[it]?.face } != on.second) violations += "stale press dispatched: $e from $on"
                controls += e
                async += PressAnswered(e.press, controlOk)
            }
            is Fail -> { fails += e.gen; if (playing == e.gen) playing = null }
        }
        return null
    }

    private val retired = mutableSetOf<Int>()
    private val released = mutableSetOf<Int>()

    /** Media3 schedules a write now, stamped with the line ticket it reads at scheduling. */
    fun lineOffer(write: Write, ticket: Int?): Offer {
        val t = owner.lineTicket()
        val o = Offer(++offers, t.instance, t.era, ticket, write)
        pendingOffers[o.id] = o
        async += o
        return o
    }

    /** The line's own write; run for a destroyed service it can post its row but grants no foreground. */
    private fun lineWrite(w: Write, alive: Boolean) {
        when (w) {
            Write.PROMOTE -> { rows[LOCAL_ID] = Row(false, Role.LINE, null); if (alive) fg = LOCAL_ID }
            Write.NOTIFY -> if (rows[LOCAL_ID]?.b1r != true) rows[LOCAL_ID] = Row(false, Role.LINE, null)
            Write.DEMOTE -> if (alive && fg == LOCAL_ID) fg = null
            Write.STOP -> if (alive && fg == LOCAL_ID) { fg = null; rows.remove(LOCAL_ID) }
        }
    }

    /** Android removes a dying service's foreground row and confirms it later; other rows and live handles stay. */
    private fun destroyPlatform(inst: Int) {
        fg?.let { rows.remove(it); async += Notice.Lost(inst, it) }
        fg = null
        instance = null
    }

    /** A late platform demotion naming [id]; it takes effect only if that ID is still foreground. */
    fun demoteLate(id: Int) {
        val inst = instance ?: return
        if (fg == id) { fg = null; rows.remove(id) }
        send(Notice.Lost(inst, id))
    }

    fun deliverAll(): NoticeRig { while (deliverNext()) Unit; return this }

    fun deliverNext(): Boolean {
        val i = async.removeFirstOrNull() ?: return false
        if (i is Offer && i.id !in pendingOffers) return true
        send(i)
        return true
    }

    /** Deliver every later input, take due retries, then check quiet obligations. */
    fun settle(check: Boolean = true): NoticeRig {
        var guard = 0
        while (guard++ < 500) {
            if (deliverNext()) continue
            val w = last.wake
            if (w != null && w <= now + RETRY_MS) { now = maxOf(now, w); send(Wake); continue }
            break
        }
        if (guard >= 500) violations += "did not settle"
        if (check) checkQuiet()
        return this
    }

    fun advance(ms: Long): NoticeRig { now += ms; send(Wake); return this }

    // ---- fault arming -----------------------------------------------------------------------

    inline fun <reified E : Effect> during(noinline also: (E) -> Boolean = { true }, vararg inputs: Input) {
        faults += NoticeFault("during", null, inputs.toList(), 1) { e -> e is E && also(e) }
    }

    /** Deliver [inputs] while the [k]-th effect of this run (from 0) is on the stack. */
    fun atEffect(k: Int, inputs: List<Input>, after: Boolean = false, kind: Fault? = null) {
        faults += NoticeFault("at $k", kind, inputs, 1, after) { effects.size == k + 1 }
    }

    inline fun <reified E : Effect> fault(kind: Fault, times: Int = 1, noinline also: (E) -> Boolean = { true }, vararg inputs: Input) {
        faults += NoticeFault("$kind", kind, inputs.toList(), times) { e -> e is E && also(e) }
    }

    // ---- scenario helpers -------------------------------------------------------------------

    fun look(entry: Int, content: Int = 1, controls: Set<Action> = setOf(Action.PAUSE, Action.NEXT)) = Look(entry, 7, content, controls)

    fun boot(instance: Int = 7): NoticeRig {
        send(Attached(instance)); send(Account("ada")); send(Door(1)); send(Blocked(Block.UNKNOWN, false))
        send(CarQuery(1)); send(CarRead(0, 1, false)); send(Visible(true))
        return settle()
    }

    fun turn(play: Play, look: Look, until: Long = now + 600_000L): NoticeRig {
        val s = ++seq
        send(TurnBegun(s)); send(TurnDone(s, play, look, until))
        return this
    }

    fun turnInputs(play: Play, look: Look, until: Long = now + 600_000L): Array<Input> {
        val s = ++seq
        return arrayOf(TurnBegun(s), TurnDone(s, play, look, until))
    }

    fun beginTurn(): Int = (++seq).also { send(TurnBegun(it)) }

    /** The PC reports, inside a running turn, that transfer [ticket] moved playback here. */
    fun here(ticket: Int): Int = beginTurn().also { send(Notice.Here(it, ticket)) }

    /** A press on the card now shown: its instance and face are the ones the card carries. */
    fun press(id: Int, action: Action, entry: Int, aim: Int = 7) =
        send(Pressed(id, action, entry, aim, instance ?: 0, fg?.let { rows[it]?.face } ?: 0))

    fun shown(): Want {
        val id = fg ?: return Want(Role.NOTHING)
        val r = rows[id] ?: return Want(Role.NOTHING)
        return if (r.b1r) Want(r.role, r.look) else Want(Role.LINE)
    }

    fun audible(gen: Int) = playing == gen && fg != null

    fun starts(gen: Int) = admits[gen].orEmpty().count { it }
    fun refused(gen: Int) = admits[gen].orEmpty().count { !it }
    inline fun <reified E : Effect> count(also: (E) -> Boolean = { true }) = effects.count { it is E && also(it) }

    fun strayRows() = rows.filter { (id, r) -> r.b1r && id != fg && id !in debts }.keys
    fun strayTokens() = tokens.filter { (h, id) -> id != fg && h !in debts }.keys

    /** Oracle (d) at quiet: the full wanted face equals the actual one, nothing unowned, no waits on nothing. */
    fun checkQuiet() {
        val want = last.want
        val actual = shown()
        val same = want == actual || (want.role == Role.BRIDGE && actual.role == Role.LINE) ||
            (want.role == Role.LINE && actual.role == Role.NOTHING)
        // A stop that failed every try ends in one scoped retirement of that service (Q8).
        val terminal = want.role == Role.NOTHING && stopFailures >= Notice.TRIES
        if (terminal && instance !in retires) violations += "stop failed $stopFailures times and the service was not retired"
        if (!same && !terminal && last.wake == null && async.isEmpty()) violations += "quiet with want $want but shown $actual and nothing to wait for"
        if (!same && last.wake != null && last.wake!! <= now) violations += "quiet with a wake already due"
        if (same) {
            strayRows().takeIf { it.isNotEmpty() }?.let { violations += "rows nobody shows: $it" }
            strayTokens().takeIf { it.isNotEmpty() }?.let { violations += "live tokens off the card: $it" }
        }
        if (instance == null && same) {
            if (rows.any { (id, r) -> r.b1r && id !in debts }) violations += "rows left after detach: ${rows.keys}"
            if (tokens.keys.any { it !in debts }) violations += "tokens left after detach: ${tokens.keys}"
        }
        for (g in asked.distinct()) {
            val n = admits[g].orEmpty().size
            val pending = g == asked.last() && g !in ended && (want.role == Role.BRIDGE || instance == null)
            val retired = (undelivered["a$g"] ?: 0) >= Notice.TRIES
            if (n > 1 || (n == 0 && !pending && !retired)) violations += "request $g answered $n times"
        }
        for (id in carsAsked.distinct()) {
            val n = carReplies[id].orEmpty().size
            val retired = (undelivered["k$id"] ?: 0) >= Notice.TRIES
            if (n > 1 || (n == 0 && id != carsAsked.last() && !retired)) violations += "car $id answered $n times"
        }
    }

    fun assertClean() {
        if (violations.isNotEmpty()) throw AssertionError(violations.joinToString("\n") + "\n--- trace ---\n" + trace.joinToString("\n"))
    }
}
