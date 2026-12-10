package org.medianexus.music.playback

import org.medianexus.music.playback.Notice.*
import org.medianexus.music.playback.Notice.Companion.FIRST_START_MS
import org.medianexus.music.playback.Notice.Companion.REFUSAL_MS

/**
 * The facts' writers and the wanted face. Each `record*` function is the sole writer of one fact
 * and is called only by the owner's dispatcher for that fact's event family. [want] reads facts
 * and nothing else: nothing is decided when an event arrives except recording the fact.
 */
object NoticeRules {
    fun carAsking(c: Car) = c.asking != null && c.askGen >= c.offGen

    /** Following is allowed at all: attached, signed in, no named block, the car trusted absent. */
    fun permitted(f: Facts) = f.ctx.instance != null && f.elig.account != null && f.elig.blocks.isEmpty() &&
        f.car.seen == Seen.ABSENT && !carAsking(f.car)

    fun stamp(f: Facts) = Stamp(f.ctx.instance, f.elig.account, f.elig.door, f.elig.epoch, permitted(f), f.car.gen, f.car.change)

    fun recordCtx(c: Ctx, e: LifecycleObserved): Ctx = when (e) {
        is Attached -> if (c.instance == e.instance) c else c.copy(instance = e.instance)
        is Destroyed -> if (c.instance == e.instance) c.copy(instance = null) else c
        is Visible -> c.copy(visible = e.visible, serial = if (e.visible && !c.visible) c.serial + 1 else c.serial)
    }

    fun recordElig(el: Elig, e: EligibilityChanged): Elig = when (e) {
        is Account -> if (e.name == el.account) el else el.copy(account = e.name, epoch = el.epoch + 1, accountRev = el.accountRev + 1)
        is Door -> if (e.door == el.door) el else el.copy(door = e.door, epoch = el.epoch + 1)
        is Blocked -> if ((e.block in el.blocks) == e.on) el else el.copy(
            blocks = if (e.on) el.blocks + e.block else el.blocks - e.block,
            epoch = el.epoch + 1,
            offlineRev = if (e.on && e.block == Block.OFFLINE) el.offlineRev + 1 else el.offlineRev,
        )
    }

    fun recordCar(c: Car, e: CarObserved): Car = when (e) {
        is CarEdge -> {
            val seen = if (e.connected) Seen.PRESENT else Seen.ABSENT
            c.copy(
                gen = c.gen + 1,
                offGen = if (e.connected) c.offGen else c.gen + 1,
                seen = seen,
                change = if (seen == c.seen) c.change else c.change + 1,
                evidence = c.evidence + 1,
            )
        }
        is CarQuery -> if (e.serial > c.query) c.copy(query = e.serial) else c
        is CarRead -> if (e.gen != c.gen || e.serial != c.query) c else {
            val seen = when (e.present) { true -> Seen.PRESENT; false -> Seen.ABSENT; null -> Seen.UNKNOWN }
            c.copy(
                seen = seen,
                change = if (seen == c.seen) c.change else c.change + 1,
                evidence = if (e.present == null) c.evidence else c.evidence + 1,
            )
        }
        is CarConnect -> c.copy(asking = e.id, askGen = c.gen)
    }

    /**
     * A turn's stamp is taken at begin; only a newer completion can replace the one host record.
     * An end withdraws authority, so it needs current authority as a grant does.
     */
    fun recordTurn(t: Turns, e: LinkTurn, f: Facts): Turns = when (e) {
        is TurnBegun -> if (e.seq <= t.seq || e.seq in t.begun) t else t.copy(begun = t.begun + (e.seq to stamp(f)))
        is TurnDone -> {
            val s = t.begun[e.seq]
            val stale = e.play == Play.END && !(s?.allowed == true && s == stamp(f))
            if (s == null || e.seq <= t.seq || stale) t else t.copy(
                begun = t.begun.filterKeys { it > e.seq },
                seq = e.seq,
                host = if (e.play == Play.END) null else Host(e.seq, s, e.play, e.look, e.until),
            )
        }
    }

    /**
     * [bridged] is the dispatcher's stamp: the request arrived inside a follow ownership interval.
     * A "here" counts once per transfer: its first observation inside a running turn is stamped with
     * that turn's fence and starts the one seven-second deadline; a repeat neither extends nor revives it.
     */
    fun recordLocal(l: Local?, e: LocalChoiceChanged, f: Facts, bridged: Boolean, now: Long): Local? = when (e) {
        is Ask -> if (l != null && l.until == null && e.gen <= l.gen) l
        else Local(e.gen, e.account, e.online, f.elig.accountRev, f.elig.offlineRev, bridged, here = l?.here ?: 0)
        is Here -> {
            val fence = f.turns.begun[e.seq]
            when {
                fence == null || e.ticket <= (l?.here ?: 0) -> l
                l == null || l.ended || l.until != null -> Local(
                    0, f.elig.account, false, f.elig.accountRev, f.elig.offlineRev,
                    bridged = true, until = now + FIRST_START_MS, fence = fence, here = e.ticket,
                )
                else -> l.copy(here = e.ticket)
            }
        }
        is Ended -> if (l != null && l.gen == e.gen && l.until == null) l.copy(ended = true) else l
    }

    /** An older selection's report takes the line's stock path without touching a newer one. */
    fun recordPlayer(p: Player?, e: PlayerObserved) = if (p != null && e.gen < p.gen) p else Player(e.gen, e.playing, (p?.rev ?: 0) + 1)

    fun recordTransfer(t: Transfer?, e: TransferObserved, f: Facts, now: Long): Transfer? = when (e) {
        is Away -> Transfer(e.ticket, e.source, e.seq, e.dest, stamp(f), now + FIRST_START_MS)
        is Relinquished -> if (t != null && t.ticket == e.ticket) t.copy(relinquished = true) else t
    }

    fun recordPress(p: Press?, e: PresentationObserved, now: Long): Press? = when (e) {
        is Pressed -> if (p != null && e.id <= p.id) p else Press(e.id, e.action, e.entry, e.aim, e.instance, e.face, now)
        is PressAnswered -> if (p != null && p.id == e.id && p.ok == null) p.copy(ok = e.ok) else p
    }

    /** A choice's identity: a request's generation, or minus the ticket of a provisional "here". */
    fun choice(c: Local) = if (c.until != null) -c.here else c.gen

    /** The current local choice if the line still holds it valid; deadlines are expired at equality. */
    fun validLocal(f: Facts, now: Long): Local? = f.local?.takeIf { c ->
        val t = f.transfer
        !c.ended && (c.until == null || now < c.until) &&
            c.account == f.elig.account && c.accountRev == f.elig.accountRev &&
            (!c.online || c.offlineRev == f.elig.offlineRev) &&
            (c.fence == null || (c.fence.allowed && c.fence == stamp(f))) &&
            f.standing.lost != choice(c) &&
            (t == null || !(t.relinquished && t.source == c.gen))
    }

    fun validHost(f: Facts, now: Long): Host? = f.turns.host?.takeIf { h ->
        now < h.until && h.stamp.allowed && h.stamp == stamp(f) && h.seq > f.standing.floor
    }

    /** A committed transfer away that is still lawful and still has its local source or let it go. */
    fun lawful(f: Facts, now: Long, c: Local?): Transfer? = f.transfer?.takeIf { t ->
        now < t.until && t.stamp.allowed && t.stamp == stamp(f) && f.standing.lost != t.source &&
            (t.relinquished || c?.gen == t.source)
    }

    private fun refused(f: Facts, look: Look, now: Long) = f.press?.let {
        it.ok == false && it.entry == look.entry && it.aim == look.aim && now < it.at + REFUSAL_MS
    } ?: false

    /** The reshape's wanted-face table, first match wins. */
    fun want(f: Facts, now: Long): Want {
        if (f.ctx.instance == null) return Want(Role.NOTHING)
        val c = validLocal(f, now)
        val h = validHost(f, now)
        val t = lawful(f, now, c)
        // Only a newer report from the transfer's own destination confirms it.
        if (t != null && !(t.relinquished && h != null && h.seq >= t.seq && h.look.aim == t.dest)) return Want(Role.BRIDGE)
        if (c != null) return Want(if (f.standing.lineGen == c.gen) Role.LINE else Role.BRIDGE)
        if (h != null) {
            val look = h.look.copy(refused = refused(f, h.look, now))
            val entry = f.ctx.visible || f.standing.fg != Role.NOTHING
            if (entry && f.standing.refusedSerial != f.ctx.serial) {
                return Want(if (h.play == Play.PLAYING) Role.PLAYING else Role.PAUSED, look)
            }
            if (f.standing.fg == Role.PAUSED) return Want(Role.PAUSED, look)
        }
        return Want(if (f.standing.fg == Role.LINE) Role.LINE else Role.NOTHING)
    }
}
