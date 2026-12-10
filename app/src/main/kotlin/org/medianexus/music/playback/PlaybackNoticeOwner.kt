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
 * A receipt is read for whoever issued its effect: the instance it was issued under, and for a
 * bridge the choice it was issued for. Physical evidence of another service life (its foreground,
 * its start delivery, its loss) never settles the current one's.
 *
 * Nothing calls this yet. Consumers get the effect, the deadline and the wanted face; Media3's
 * write hook gets [lineTicket]. Nobody reads the state.
 */
class PlaybackNoticeOwner(private val ids: PlayingIds) {
    private data class Row(val instance: Int?, val role: Role, val look: Look?, val face: Int)
    private class Tok(val instance: Int?, val id: Int)
    private class Try(val n: Int, val at: Long)

    private var facts = Facts()
    private var clock = 0L

    // ---- the "is" record. Its one writer is this dispatcher: receipts and platform inputs
    // update the evidence, issuing reserves the operation slot, and caller outcomes are kept
    // beside the physical ones.
    private var op = 0
    private var call: Effect? = null
    private var callInstance: Int? = null
    private var fg: Int? = null
    private var fgLine = false
    private var dying: Pair<Int, Int>? = null
    private val rows = mutableMapOf<Int, Row>()
    private val toks = mutableMapOf<Int, Tok>()
    private val revoked = mutableSetOf<Int>()
    private var started: Int? = null
    private val due = mutableListOf<Int>()
    private val askers = linkedSetOf<Int>()
    private val admitted = mutableSetOf<Int>()
    private var failed: Int? = null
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
    private var lost: Int? = null
    private var retired: Int? = null
    private var published: Permit? = null
    private val tries = mutableMapOf<String, Try>()
    private val sups = mutableMapOf<String, Try>()
    private var again = false

    fun lineTicket() = LineTicket(facts.ctx.instance, era)

    fun dispatch(input: Input, now: Long): Step {
        clock = now
        // New evidence lets a superseded effect be recomputed at once.
        if (input !is Receipt && input !is Wake) sups.clear()
        when (input) {
            is Receipt -> receipt(input)
            is StartDelivered -> if (input.instance == facts.ctx.instance) due += input.startId
            is Offer -> offers[input.id] = input
            is Lost -> lostGrant(input)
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
        if (e is Attached) e.residual.forEach { if (it !in rows) rows[it] = Row(null, Role.NOTHING, null, 0) }
        if (was == null || facts.ctx.instance == was) return
        // The dying grant stays physical evidence until the platform confirms its own loss, and
        // every row and handle of the dying service stays owed.
        fg?.let { dying = was to it }
        fg = null
        fgLine = false
        started = null
        due.clear()
        // A request bound to the dying service settles once: refused if it was never admitted,
        // failed if it was admitted and still depended on this service's protection.
        facts.local?.let { c -> if (c.gen in askers || (c.gen in admitted && lineGen != c.gen)) lost = NoticeRules.choice(c) }
    }

    /** A loss counts only for the grant it names: its own service life and ID. */
    private fun lostGrant(e: Lost) {
        if (dying == e.instance to e.id) dying = null
        if (e.instance == facts.ctx.instance && fg == e.id) {
            fg = null
            fgLine = false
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
        return Standing(role, lineGen, floor, refusedSerial, lost)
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

    /** Reserves the operation slot. An effect whose bounded retry is not yet due waits for its wake. */
    private fun issue(make: (Int) -> Effect): Effect? {
        val e = make(op + 1)
        if (!ready(key(e))) return null
        op++
        call = e
        callInstance = facts.ctx.instance
        return e
    }

    // ---- receipts: only the number on the stack settles it, for whoever issued it ------------

    private fun receipt(r: Receipt) {
        val e = call ?: return
        if (r.op != e.op) return
        call = null
        val inst = callInstance
        val wasFg = fg
        val wasLine = fgLine
        // The sample is the issuing service's: the current one's foreground, or a dying one's loss.
        if (inst == facts.ctx.instance) {
            fg = r.fg
            if (fg == null || fg != wasFg) fgLine = false
        } else if (r.fg == null && dying?.first == inst) dying = null
        val k = key(e, inst)
        // A stop that leaves foreground held has failed; one that finds it gone lets cleanup go on.
        val bad = if (e is StopFg) r.fg != null && r.outcome != Outcome.SUPERSEDED else r.outcome == Outcome.FAILED
        if (e !is Answer) when {
            r.outcome == Outcome.SUPERSEDED -> count(sups, k, 0)
            bad && e !is Promote && e !is MakeToken -> count(tries, k, if (e is StopFg || e is StartSelf) 0 else 1)
            !bad -> { tries.remove(k); sups.remove(k) }
        }
        val ok = r.outcome == Outcome.OK
        // Delivered, or retired once its bounded attempts are spent.
        val done = ok || dead(k)
        when (e) {
            is Permit -> if (done) published = e
            is Admit -> if (done) {
                askers.remove(e.gen)
                if (ok && e.ok) admitted += e.gen else lose(e.gen)
            }
            is CarReply -> if (done) cars.remove(e.id)
            is Answer -> answered(e, r)
            is StartSelf -> if (ok) started = inst else if (bad) refuse()
            is MakeToken -> {
                // A returned handle is owned whatever the outcome; a failure still refuses this entry.
                r.handle?.let { toks[it] = Tok(inst, e.id) }
                if (bad || dead(k)) refuse()
            }
            is Promote -> promoted(e, r, inst, wasFg, wasLine, bad || dead(k))
            is Render -> rows[e.id]?.let { if (ok) rows[e.id] = it.copy(look = e.look) }
            is Release -> if (ok) {
                // A released token's ID may be reposted, so it stays a possible residual row until cancelled.
                val t = toks.remove(e.handle)
                if (t != null && t.id !in rows) rows[t.id] = Row(t.instance, Role.NOTHING, null, 0)
            }
            is Revoke -> if (done) revoked += e.handle
            is Cancel -> if (ok) rows.remove(e.id)
            // A stopped row stays owed too: releasing its token can repost it, so it is cancelled explicitly.
            is StopFg -> Unit
            is StopSelf -> if (done) { due.remove(e.startId); started = null }
            is Retire -> if (done) retired = e.instance
            is Evaluate -> if (done) { eval = e; evalAt = clock }
            is Control -> if (done) pressDone = maxOf(pressDone, e.press)
            is Fail -> if (done) failed = e.gen
        }
        // A settled one-shot forgets its count; a disposal's spent count is its retained debt.
        if (done && e !is Release && e !is Cancel && e !is Render && e !is StopFg && e !is StartSelf) {
            tries.remove(k)
            sups.remove(k)
        }
    }

    /** What a retry is counted against: the target, and for service-wide calls the service life. */
    private fun key(e: Effect, inst: Int? = facts.ctx.instance): String = when (e) {
        is Permit -> "permit"
        is Admit -> "a${e.gen}"
        is CarReply -> "k${e.id}"
        is Answer -> "o${e.offer}"
        is StartSelf -> "start$inst"
        is MakeToken -> "token"
        is Promote -> "f${e.role}"
        is Render -> "n${e.id}"
        is Release -> "r${e.handle}"
        is Revoke -> "v${e.handle}"
        is Cancel -> "c${e.id}"
        is StopFg -> "stop$inst"
        is StopSelf -> "s${e.startId}"
        is Retire -> "x${e.instance}"
        is Evaluate -> "e"
        is Control -> "p${e.press}"
        is Fail -> "l${e.gen}"
    }

    private fun refuse() { refusedSerial = facts.ctx.serial }

    /** Only the current choice can lose protection; an older one is already settled by its own rule. */
    private fun lose(choice: Int?) {
        if (choice != null && facts.local?.let(NoticeRules::choice) == choice) lost = choice
    }

    /**
     * Failures and supersessions are counted apart. The first retry of a stop or a supersession is
     * immediate, of a failure the next turn; the second is deferred; the third spends the count.
     */
    private fun count(m: MutableMap<String, Try>, key: String, first: Long) {
        val n = (m[key]?.n ?: 0) + 1
        m[key] = Try(n, clock + if (n == 1) first else RETRY_MS)
    }

    private fun ready(key: String) = listOf(tries, sups).all { m -> m[key]?.let { it.n < TRIES && clock >= it.at } ?: true }
    private fun dead(key: String) = listOf(tries, sups).any { (it[key]?.n ?: 0) >= TRIES }

    /** An ID still on screen under some service: the current grant or a dying one not yet confirmed gone. */
    private fun held(id: Int) = id == fg || id == dying?.second

    /** A row waits for its token's release, unless that release has become a retained debt. */
    private fun tokened(id: Int) = toks.any { (h, k) -> k.id == id && !dead("r$h") }

    /** This service holds a handle whose release became a retained debt. */
    private fun debt() = toks.any { (h, k) -> k.instance == facts.ctx.instance && dead("r$h") }

    /** No follower handle is unresolved, apart from debts the executor keeps for services already gone. */
    private fun disposed() = toks.all { (h, k) -> k.instance != facts.ctx.instance && dead("r$h") }

    private fun promoted(e: Promote, r: Receipt, inst: Int?, wasFg: Int?, wasLine: Boolean, settle: Boolean) {
        if (r.fg == e.id && inst == facts.ctx.instance) {
            rows[e.id] = Row(inst, e.role, e.look, e.op)
            // The line's card this face displaced is now a residual row the owner must cancel.
            if (wasLine && wasFg == LOCAL_ID && e.id != LOCAL_ID) rows[LOCAL_ID] = Row(inst, Role.LINE, null, 0)
            lineGen = null
            return
        }
        // A write that may have posted stays owed as a possible residual row.
        if (r.outcome != Outcome.SUPERSEDED && (e.id != LOCAL_ID || !fgLine)) rows[e.id] = Row(inst, e.role, e.look, e.op)
        // A refusal is charged to what issued it: a bridge to its own choice, a follow face to entry.
        if (settle) if (e.role == Role.BRIDGE) lose(e.choice) else refuse()
    }

    /**
     * A Media3 write ran or was consumed. The line's own untagged row on 1001 shows its write landed;
     * a tagged one means the bridge still holds the card. Only a landed, successful, qualifying write
     * for a choice still valid hands back.
     */
    private fun answered(e: Answer, r: Receipt) {
        val o = offers.remove(e.offer) ?: return
        if (!e.run || r.fg != LOCAL_ID || r.ours != false) return
        fgLine = true
        rows.remove(LOCAL_ID)
        val c = NoticeRules.validLocal(facts, clock) ?: return
        if (r.outcome != Outcome.OK || !qualifies(o, c)) return
        lineGen = c.gen
        floor = maxOf(facts.turns.seq, facts.turns.begun.keys.maxOrNull() ?: 0)
        started = null
        due.clear()
        eval = null
        era++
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

        // 1. Permissions first, then every displaced or invalid request settled exactly once. A new
        // request also needs every follower disposed of: a retained release debt refuses it.
        val t = NoticeRules.lawful(f, now, c)
        val port = t?.takeIf { !it.relinquished && started == cur && (fgLine || fgRow?.role == Role.BRIDGE) }?.ticket
        val following = (w.role == Role.PLAYING || w.role == Role.PAUSED) && fgRow?.role == w.role
        val permit = Permit(0, NoticeRules.stamp(f), f.car.evidence, following, port)
        if (published?.copy(op = 0) != permit) return issue { permit.copy(op = it) }
        askers.firstOrNull { it != c?.gen || c.until != null || debt() }?.let { g -> return issue { Admit(it, g, false) } }
        cars.firstOrNull { it != f.car.asking || !NoticeRules.carAsking(f.car) }?.let { id -> return issue { CarReply(it, id, false) } }
        // An admitted choice that lost its protection gets one playback failure, never a second verdict.
        f.local?.takeIf { it.gen in admitted && !it.ended && lost == NoticeRules.choice(it) && failed != it.gen }
            ?.let { l -> return issue { Fail(it, l.gen) } }
        // Media3 write offers: stock runs verbatim while nothing is protected; a protected interval
        // consumes everything but the exact qualifying handback, which waits for rule 6.
        val stock = !holding && w.role != Role.BRIDGE && w.role != Role.PLAYING && w.role != Role.PAUSED
        for (o in offers.values) {
            val current = o.instance == cur && o.era == era
            if (current && stock) return issue { Answer(it, o.id, true) }
            val handback = c != null && w.role == Role.BRIDGE && qualifies(o, c)
            if (!handback) return issue { Answer(it, o.id, false) }
        }

        // 2. Resources of retired instances or processes once their grant is confirmed gone, the
        // controls of any retained debt, then the car's admission.
        toks.entries.firstOrNull { (h, k) -> k.instance != cur && !held(k.id) && ready("r$h") }?.let { (h, _) -> return issue { Release(it, h) } }
        toks.keys.firstOrNull { dead("r$it") && it !in revoked }?.let { h -> return issue { Revoke(it, h) } }
        rows.entries.firstOrNull { (id, r) -> r.instance != cur && !held(id) && !tokened(id) && ready("c$id") }
            ?.let { (id, _) -> return issue { Cancel(it, id) } }
        f.car.asking?.takeIf { it in cars }?.let { id ->
            if (debt()) return issue { CarReply(it, id, false) }
            if (disposed() && (c == null || fg == LOCAL_ID)) return issue { CarReply(it, id, true) }
        }

        // 3. Lawful started standing before any follow face, the transfer reservation included. A new
        // service touches no face while an old one's grant is still unconfirmed.
        val entering = w.role == Role.PLAYING || w.role == Role.PAUSED || (w.role == Role.BRIDGE && t != null)
        if (entering && dying == null && started != cur && ready("start$cur")) return issue { StartSelf(it) }

        // 4. Replace foreground before releasing a token or cancelling its row. A wanted face waits,
        // and nothing after it runs, while an old service's grant is unconfirmed.
        val face = w.role == Role.PLAYING || w.role == Role.PAUSED || (w.role == Role.BRIDGE && !fgLine)
        if (face && fgRow?.role != w.role && dying != null) return null
        when (w.role) {
            Role.PLAYING -> if (fgRow?.role != Role.PLAYING) {
                // A handle whose release ever failed is never selected again.
                val spare = toks.entries.firstOrNull { (h, k) -> k.instance == cur && k.id !in rows && "r$h" !in tries }
                if (spare != null) return issue { Promote(it, spare.value.id, Role.PLAYING, w.look, spare.key) }
                if (!ready("token")) return null
                val id = ids.claim() ?: run { refuse(); again = true; return null }
                return issue { MakeToken(it, id) }
            }
            Role.PAUSED -> if (fgRow?.role != Role.PAUSED) return issue { Promote(it, PAUSED_ID, Role.PAUSED, w.look, null) }
            Role.BRIDGE -> if (fgRow?.role != Role.BRIDGE && !fgLine) {
                // The bridge is bound to the choice it protects: the reserved transfer's source if none is valid.
                return issue { Promote(it, LOCAL_ID, Role.BRIDGE, null, null, c?.let(NoticeRules::choice) ?: t?.source) }
            }
            else -> Unit
        }

        // 5. Release followers clear of foreground, cancel superseded rows, render the whole revision.
        toks.entries.firstOrNull { (h, k) -> !held(k.id) && ready("r$h") }?.let { (h, _) -> return issue { Release(it, h) } }
        rows.entries.firstOrNull { (id, _) -> !held(id) && !tokened(id) && ready("c$id") }
            ?.let { (id, _) -> return issue { Cancel(it, id) } }
        val look = w.look
        if (fgRow != null && fgRow.role == w.role && look != null && fgRow.look != look && ready("n$fg")) {
            return issue { Render(it, fg!!, look) }
        }

        // 6. Admit the current request once behind a verified 1001, then seek its exact handback.
        if (c != null && c.until == null && c.gen in askers) {
            val clean = disposed() && rows.none { (id, r) -> (r.role == Role.PLAYING || r.role == Role.PAUSED) && !dead("c$id") }
            val bridge = w.role == Role.BRIDGE && (fgRow?.role == Role.BRIDGE || fgLine) && clean
            if (lineGen == c.gen || bridge) return issue { Admit(it, c.gen, true) }
        }
        val p = f.player
        if (w.role == Role.BRIDGE && c != null && c.gen in admitted && lineGen != c.gen && p != null && p.gen == c.gen && p.playing) {
            val ev = eval
            if (ev == null || ev.gen != c.gen || ev.rev != p.rev || now >= evalAt + EVALUATE_MS) return issue { Evaluate(it, c.gen, p.rev) }
            offers.values.firstOrNull { qualifies(it, c) }?.let { o -> return issue { Answer(it, o.id, true) } }
        }
        // A press counts only on the card it was made on: same service life, face, entry and aim.
        f.press?.takeIf { it.id > pressDone }?.let { pr ->
            val shown = fgRow?.look
            val live = shown != null && fgRow.role == w.role && pr.instance == cur && pr.face == fgRow.face &&
                pr.entry == shown.entry && pr.aim == shown.aim && pr.action in shown.controls &&
                now < pr.at + REFUSAL_MS && NoticeRules.validHost(f, now) != null
            if (live) return issue { Control(it, pr.id, pr.action, pr.entry, pr.aim) }
            pressDone = pr.id
        }

        // 7. Exit: stop foreground (release and cancel follow above), then pay each due start. A
        // service that cannot stop or dispose is retired once, unless a local claim arrived meanwhile.
        val stuck = dead("stop$cur")
        if (w.role == Role.NOTHING && fg != null && !fgLine && ready("stop$cur")) return issue { StopFg(it) }
        if (w.role == Role.NOTHING && (fg == null || fgLine || stuck)) due.firstOrNull()?.let { id -> return issue { StopSelf(it, id) } }
        if (w.role == Role.NOTHING && cur != null && retired != cur && (stuck || debt()) && c == null && askers.isEmpty()) {
            return issue { Retire(it, cur) }
        }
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
        (tries.values + sups.values).filter { it.n < TRIES }.forEach { times += it.at }
        if (eval != null) times += evalAt + EVALUATE_MS
        return times.filter { it > now }.minOrNull()
    }
}
