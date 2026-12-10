package org.medianexus.music.playback

import org.medianexus.music.playback.Notice.*
import org.medianexus.music.playback.Notice.Companion.EVALUATE_MS
import org.medianexus.music.playback.Notice.Companion.LOCAL_ID
import org.medianexus.music.playback.Notice.Companion.PAUSED_ID
import org.medianexus.music.playback.Notice.Companion.REFUSAL_MS
import org.medianexus.music.playback.Notice.Companion.RETRY_MS
import org.medianexus.music.playback.Notice.Companion.TRIES

/**
 * B1r's pure notice owner. One main-looper dispatcher calls [dispatch] for every input with a
 * freshly sampled elapsed time. The input is recorded (a fact, or physical evidence in the "is"
 * record below); then the step rule compares [NoticeRules.want] with what physically is and issues
 * at most one effect. While that effect is on the stack nothing else is issued; its numbered
 * receipt updates the evidence and the rule starts again from its first precedence. There is no
 * saved plan: whatever arrived meanwhile is a fact the next run finds.
 *
 * Nothing calls this yet. Consumers get the effect, the deadline and the wanted face; Media3's
 * write hook gets [lineTicket]. Nobody reads the state.
 */
class PlaybackNoticeOwner(private val ids: PlayingIds) {
    private class Row(val instance: Int?, val role: Role, val look: Look?)
    private class Tok(val instance: Int?, val id: Int)
    private class Try(val n: Int, val at: Long)

    private var facts = Facts()

    // ---- the "is" record. Its one writer is this dispatcher: receipts and platform inputs
    // update the evidence, issuing reserves the operation slot, and caller outcomes are kept
    // beside the physical ones.
    private var op = 0
    private var call: Effect? = null
    private var callInstance: Int? = null
    private var fg: Int? = null
    private var fgLine = false
    private val rows = mutableMapOf<Int, Row>()
    private val toks = mutableMapOf<Int, Tok>()
    private var started: Int? = null
    private val due = mutableListOf<Int>()
    private val askers = linkedSetOf<Int>()
    private val admitted = mutableSetOf<Int>()
    private val cars = linkedSetOf<Int>()
    private val offers = linkedMapOf<Int, Offer>()
    private var pressDone = 0
    private var eval: Evaluate? = null
    private var evalAt = 0L
    private var era = 0
    private var holding = false
    private var lineGen: Int? = null
    private var floor = 0
    private var refusedSerial: Int? = null
    private var bridgeRefused: Int? = null
    private var published: Permit? = null
    private val tries = mutableMapOf<String, Try>()
    private var again = false

    fun lineTicket() = LineTicket(facts.ctx.instance, era)

    fun dispatch(input: Input, now: Long): Step {
        when (input) {
            is Receipt -> receipt(input, now)
            is StartDelivered -> due += input.startId
            is Offer -> offers[input.id] = input
            is Lost -> if (fg == input.id) { fg = null; fgLine = false }
            Wake -> Unit
            is LifecycleObserved -> lifecycle(input)
            is EligibilityChanged -> facts = facts.copy(elig = NoticeRules.recordElig(facts.elig, input))
            is CarObserved -> {
                facts = facts.copy(car = NoticeRules.recordCar(facts.car, input))
                if (input is CarConnect) cars += input.id
            }
            is LinkTurn -> facts = facts.copy(turns = NoticeRules.recordTurn(facts.turns, input, facts))
            is LocalChoiceChanged -> local(input, now)
            is PlayerObserved -> facts = facts.copy(player = NoticeRules.recordPlayer(facts.player, input))
            is TransferObserved -> facts = facts.copy(transfer = NoticeRules.recordTransfer(facts.transfer, input, facts, now))
            is PresentationObserved -> facts = facts.copy(press = NoticeRules.recordPress(facts.press, input, now))
        }
        return advance(now)
    }

    private fun lifecycle(e: LifecycleObserved) {
        val was = facts.ctx.instance
        facts = facts.copy(ctx = NoticeRules.recordCtx(facts.ctx, e))
        if (e is Attached) e.residual.forEach { if (it !in rows) rows[it] = Row(null, Role.NOTHING, null) }
        if (was != null && facts.ctx.instance != was) {
            // Android takes the dying grant down. Which row that was is uncertain while a call is on
            // the stack, so every row the instance may own stays owed; cancelling a removed row is harmless.
            fg = null
            fgLine = false
            started = null
            due.clear()
        }
    }

    private fun local(e: LocalChoiceChanged, now: Long) {
        val before = NoticeRules.want(facts, now).role
        val bridged = (fg != null && !fgLine) || before == Role.PLAYING || before == Role.PAUSED || before == Role.BRIDGE
        val old = facts.local
        facts = facts.copy(local = NoticeRules.recordLocal(old, e, facts, bridged, now))
        if (e is Ask) askers += e.gen
        val c = facts.local
        // An ordinary request in delegated Line runs stock: the line holds it from arrival.
        if (e is Ask && c != old && c != null && !c.bridged) lineGen = c.gen
    }

    private fun standing(): Standing {
        val role = when {
            fg == null -> Role.NOTHING
            fgLine -> Role.LINE
            else -> rows[fg]?.role ?: Role.NOTHING
        }
        return Standing(role, lineGen, floor, refusedSerial, bridgeRefused)
    }

    private fun advance(now: Long): Step {
        while (true) {
            facts = facts.copy(standing = standing())
            val w = NoticeRules.want(facts, now)
            // The line generation advances whenever the owner takes or gives up foreground.
            val held = fg != null && !fgLine
            if (held != holding) { holding = held; era++ }
            val e = if (call == null) next(w, now) else null
            if (e == null && again) { again = false; continue }
            return Step(e, wake(now), w)
        }
    }

    private fun issue(make: (Int) -> Effect): Effect {
        val e = make(++op)
        call = e
        callInstance = facts.ctx.instance
        return e
    }

    // ---- receipts: only the number on the stack settles it ------------------------------------

    private fun receipt(r: Receipt, now: Long) {
        val e = call ?: return
        if (r.op != e.op) return
        call = null
        val inst = callInstance
        val wasFg = fg
        val wasLine = fgLine
        fg = r.fg
        if (fg == null || fg != wasFg) fgLine = false
        val ok = r.outcome == Outcome.OK
        val bad = r.outcome == Outcome.FAILED
        when (e) {
            is Permit -> published = e
            is Admit -> { askers.remove(e.gen); if (e.ok) admitted += e.gen }
            is CarReply -> cars.remove(e.id)
            is Answer -> answered(e, r)
            is StartSelf -> if (ok) started = inst else if (bad) { retry("start", now, 0); refuse() }
            is MakeToken -> {
                // A returned handle is owned whatever the outcome; a failure still refuses this entry.
                r.handle?.let { toks[it] = Tok(inst, e.id) }
                if (bad) refuse()
            }
            is Promote -> promoted(e, r, inst, wasFg, wasLine)
            is Render -> {
                val row = rows[e.id]
                if (ok && row != null) rows[e.id] = Row(row.instance, row.role, e.look) else if (bad) retry("n${e.id}", now, 1)
            }
            is Release -> if (ok) {
                // A released token's ID may be reposted, so it stays a possible residual row until cancelled.
                val t = toks.remove(e.handle)
                if (t != null && t.id !in rows) rows[t.id] = Row(t.instance, Role.NOTHING, null)
            } else if (bad) retry("r${e.handle}", now, 1)
            is Cancel -> if (ok) rows.remove(e.id) else if (bad) retry("c${e.id}", now, 1)
            // A stopped row stays owed too: releasing its token can repost it, so it is cancelled explicitly.
            is StopFg -> if (r.fg != null && r.outcome != Outcome.SUPERSEDED) retry("stop", now, 0)
            is StopSelf -> { due.remove(e.startId); started = null }
            is Evaluate -> { eval = e; evalAt = now }
            is Control -> pressDone = e.press
        }
        if (ok) tries.remove(key(e))
    }

    private fun key(e: Effect) = when (e) {
        is Release -> "r${e.handle}"
        is Cancel -> "c${e.id}"
        is Render -> "n${e.id}"
        is StopFg -> "stop"
        is StartSelf -> "start"
        else -> ""
    }

    private fun refuse() { refusedSerial = facts.ctx.serial }

    /** The first retry of a stop is immediate, of anything else the next turn; the second is deferred. */
    private fun retry(key: String, now: Long, first: Long) {
        val n = (tries[key]?.n ?: 0) + 1
        tries[key] = Try(n, now + if (n == 1) first else RETRY_MS)
    }

    /** A row waits for its token's release, unless that release has become a retained debt. */
    private fun tokened(id: Int) = toks.any { (h, k) -> k.id == id && !dead("r$h") }

    private fun ready(key: String, now: Long) = tries[key]?.let { it.n < TRIES && now >= it.at } ?: true
    private fun dead(key: String) = (tries[key]?.n ?: 0) >= TRIES

    private fun promoted(e: Promote, r: Receipt, inst: Int?, wasFg: Int?, wasLine: Boolean) {
        if (r.fg == e.id) {
            rows[e.id] = Row(inst, e.role, e.look)
            // The line's card this face displaced is now a residual row the owner must cancel.
            if (wasLine && wasFg == LOCAL_ID && e.id != LOCAL_ID) rows[LOCAL_ID] = Row(inst, Role.LINE, null)
            lineGen = null
        } else if (r.outcome == Outcome.FAILED) {
            if (e.role == Role.BRIDGE) bridgeRefused = facts.local?.gen else refuse()
            if (e.id != LOCAL_ID || !fgLine) rows[e.id] = Row(inst, e.role, e.look)
        }
    }

    /** A Media3 write ran or was consumed; only the exact qualifying promotion hands back. */
    private fun answered(e: Answer, r: Receipt) {
        val o = offers.remove(e.offer) ?: return
        if (!e.run) return
        // Only the line's own write ran: whatever now holds 1001 is the line's card.
        if (r.fg == LOCAL_ID) {
            fgLine = true
            rows.remove(LOCAL_ID)
        }
        val c = facts.local
        if (r.fg == LOCAL_ID && c != null && qualifies(o, c)) {
            lineGen = c.gen
            floor = maxOf(facts.turns.seq, facts.turns.begun.keys.maxOrNull() ?: 0)
            started = null
            due.clear()
            eval = null
            era++
        }
    }

    private fun qualifies(o: Offer, c: Local): Boolean {
        val ev = eval ?: return false
        val p = facts.player ?: return false
        return o.write == Write.PROMOTE && o.ticket == ev.op && o.instance == facts.ctx.instance && o.era == era &&
            ev.gen == c.gen && p.gen == c.gen && p.rev == ev.rev && p.playing
    }

    // ---- the step rule: at most one effect, in precedence order ------------------------------

    private fun next(w: Want, now: Long): Effect? {
        val f = facts
        val cur = f.ctx.instance
        val c = NoticeRules.validLocal(f, now)
        val fgRow = fg?.takeIf { !fgLine }?.let { rows[it] }

        // 1. Permissions first, then every displaced or invalid request settled exactly once.
        val t = NoticeRules.lawful(f, now, c)
        val port = t?.takeIf { !it.relinquished && started == cur && (fgLine || fgRow?.role == Role.BRIDGE) }?.ticket
        val following = (w.role == Role.PLAYING || w.role == Role.PAUSED) && fgRow?.role == w.role
        val permit = Permit(0, NoticeRules.stamp(f), f.car.evidence, following, port)
        if (published?.copy(op = 0) != permit) return issue { permit.copy(op = it) }
        askers.firstOrNull { it != c?.gen || c.until != null }?.let { g -> return issue { Admit(it, g, false) } }
        cars.firstOrNull { it != f.car.asking || !NoticeRules.carAsking(f.car) }?.let { id -> return issue { CarReply(it, id, false) } }
        // Media3 write offers: stock runs verbatim while nothing is protected; a protected interval
        // consumes everything but the exact qualifying handback, which waits for rule 6.
        val stock = !holding && w.role != Role.BRIDGE && w.role != Role.PLAYING && w.role != Role.PAUSED
        for (o in offers.values) {
            val current = o.instance == cur && o.era == era
            if (current && stock) return issue { Answer(it, o.id, true) }
            val handback = c != null && w.role == Role.BRIDGE && qualifies(o, c)
            if (!handback) return issue { Answer(it, o.id, false) }
        }

        // 2. Resources of retired instances or processes, then the car's admission.
        toks.entries.firstOrNull { (h, k) -> k.instance != cur && k.id != fg && ready("r$h", now) }?.let { (h, _) -> return issue { Release(it, h) } }
        rows.entries.firstOrNull { (id, r) -> r.instance != cur && id != fg && !tokened(id) && ready("c$id", now) }
            ?.let { (id, _) -> return issue { Cancel(it, id) } }
        f.car.asking?.takeIf { it in cars }?.let { id ->
            if (toks.keys.any { dead("r$it") }) return issue { CarReply(it, id, false) }
            if (toks.isEmpty() && (c == null || fg == LOCAL_ID)) return issue { CarReply(it, id, true) }
        }

        // 3. Lawful started standing before any follow face, the transfer reservation included.
        val entering = w.role == Role.PLAYING || w.role == Role.PAUSED || (w.role == Role.BRIDGE && t != null)
        if (entering && started != cur && ready("start", now)) return issue { StartSelf(it) }

        // 4. Replace foreground before releasing a token or cancelling its row.
        when (w.role) {
            Role.PLAYING -> if (fgRow?.role != Role.PLAYING) {
                val spare = toks.entries.firstOrNull { (_, k) -> k.instance == cur && k.id !in rows }
                if (spare != null) return issue { Promote(it, spare.value.id, Role.PLAYING, w.look, spare.key) }
                val id = ids.claim() ?: run { refuse(); again = true; return null }
                return issue { MakeToken(it, id) }
            }
            Role.PAUSED -> if (fgRow?.role != Role.PAUSED) return issue { Promote(it, PAUSED_ID, Role.PAUSED, w.look, null) }
            Role.BRIDGE -> if (fgRow?.role != Role.BRIDGE && !fgLine) return issue { Promote(it, LOCAL_ID, Role.BRIDGE, null, null) }
            else -> Unit
        }

        // 5. Release followers clear of foreground, cancel superseded rows, render the whole revision.
        toks.entries.firstOrNull { (h, k) -> k.id != fg && ready("r$h", now) }?.let { (h, _) -> return issue { Release(it, h) } }
        rows.entries.firstOrNull { (id, _) -> id != fg && !tokened(id) && ready("c$id", now) }
            ?.let { (id, _) -> return issue { Cancel(it, id) } }
        val look = w.look
        if (fgRow != null && fgRow.role == w.role && look != null && fgRow.look != look && ready("n$fg", now)) {
            return issue { Render(it, fg!!, look) }
        }

        // 6. Admit the current request once behind a verified 1001, then seek its exact handback.
        if (c != null && c.until == null && c.gen in askers) {
            val clean = toks.keys.all { dead("r$it") } &&
                rows.none { (id, r) -> (r.role == Role.PLAYING || r.role == Role.PAUSED) && !dead("c$id") }
            val bridge = w.role == Role.BRIDGE && (fgRow?.role == Role.BRIDGE || fgLine) && clean
            if (lineGen == c.gen || bridge) return issue { Admit(it, c.gen, true) }
        }
        val p = f.player
        if (w.role == Role.BRIDGE && c != null && c.gen in admitted && lineGen != c.gen && p != null && p.gen == c.gen && p.playing) {
            val ev = eval
            if (ev == null || ev.gen != c.gen || ev.rev != p.rev || now >= evalAt + EVALUATE_MS) return issue { Evaluate(it, c.gen, p.rev) }
            offers.values.firstOrNull { qualifies(it, c) }?.let { o -> return issue { Answer(it, o.id, true) } }
        }
        f.press?.takeIf { it.id > pressDone }?.let { pr ->
            val shown = fgRow?.look
            val live = shown != null && fgRow.role == w.role && pr.entry == shown.entry && pr.aim == shown.aim &&
                pr.action in shown.controls && now < pr.at + REFUSAL_MS && NoticeRules.validHost(f, now) != null
            if (live) return issue { Control(it, pr.id, pr.action, pr.entry, pr.aim) }
            pressDone = pr.id
        }

        // 7. Exit: stop foreground (release and cancel follow above), then pay each due start.
        if (w.role == Role.NOTHING && fg != null && !fgLine && ready("stop", now)) return issue { StopFg(it) }
        if (w.role == Role.NOTHING && (fg == null || fgLine || dead("stop"))) due.firstOrNull()?.let { id -> return issue { StopSelf(it, id) } }
        if (w.role == Role.LINE) {
            // A surviving local owner takes over the started standing; late starts are its own.
            started = null
            due.clear()
        }
        return null
    }

    private fun wake(now: Long): Long? {
        val f = facts
        val times = mutableListOf<Long>()
        NoticeRules.validHost(f, now)?.let { times += it.until }
        f.transfer?.let { times += it.until }
        f.local?.until?.let { times += it }
        f.press?.let { if (it.ok == false) times += it.at + REFUSAL_MS }
        tries.values.filter { it.n < TRIES }.forEach { times += it.at }
        if (eval != null) times += evalAt + EVALUATE_MS
        return times.filter { it > now }.minOrNull()
    }
}
