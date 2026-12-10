package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.playback.PlaybackNoticeOwner.Block
import org.medianexus.music.playback.PlaybackNoticeOwner.CarEdge
import org.medianexus.music.playback.PlaybackNoticeOwner.CardKind
import org.medianexus.music.playback.PlaybackNoticeOwner.Command
import org.medianexus.music.playback.PlaybackNoticeOwner.Ctl
import org.medianexus.music.playback.PlaybackNoticeOwner.Decision
import org.medianexus.music.playback.PlaybackNoticeOwner.Envelope
import org.medianexus.music.playback.PlaybackNoticeOwner.Event
import org.medianexus.music.playback.PlaybackNoticeOwner.Fence
import org.medianexus.music.playback.PlaybackNoticeOwner.Host
import org.medianexus.music.playback.PlaybackNoticeOwner.LocalKind
import org.medianexus.music.playback.PlaybackNoticeOwner.ManagerKind
import org.medianexus.music.playback.PlaybackNoticeOwner.Mode
import org.medianexus.music.playback.PlaybackNoticeOwner.PlayerKind
import org.medianexus.music.playback.PlaybackNoticeOwner.Reply
import org.medianexus.music.playback.PlaybackNoticeOwner.Result
import org.medianexus.music.playback.PlaybackNoticeOwner.TurnKind
import org.medianexus.music.playback.PlaybackNoticeOwner.View
import org.medianexus.music.playback.PlaybackNoticeOwner.Why

/*
 * B1r step 1 tests, by the spec's names. Everything expected here comes from the spec (ids 1001,
 * 1002, 1003 and the reserved range, the transition table, the fence and the hostile orders) and
 * is written as fixtures and a table, never by asking the reducer. The NoticeRig stands in for the
 * dispatcher and the platform: it runs each command, answers each receipt, and checks after
 * every step that the platform stays lawful (one row, one token, no cancel of the foreground
 * row, no render of a row that is not posted, no car admitted while a token lives).
 */

private const val LOCAL = 1001
private const val FIRST = 1002
private const val PAUSED = 1003
private const val RANGE = 0x40000000
private const val LINE_FG = -1 // the line's own foreground (Media3's 1001)
private const val NONE = -1L

internal enum class Form { CUR, STALE, FAIL }

internal fun cmdName(c: Command): String = when (c) {
    is Command.Local -> if (c.allow) "Allow" else "Deny"
    is Command.Promote -> "Promote:" + when (c.id) { LOCAL -> "local"; PAUSED -> "paused"; else -> "playing" }
    else -> c::class.simpleName ?: "?"
}

internal fun modeClass(v: View) = if (v.mode == Mode.WRITING) "W>${v.target}" else v.mode.name

internal class NoticeRig(private val autoIds: Boolean = true) {
    val o = PlaybackNoticeOwner()
    var instance = 0L
    val posted = linkedSetOf<Int>()
    val orphans = linkedSetOf<Int>()
    var fg: Int? = null
    val tokens = linkedSetOf<Int>()
    var awaiting: Command? = null
    var handback = 0
    val names = mutableListOf<String>()
    val sent = mutableListOf<Command>()
    var last = Decision(emptyList(), Reply.Noted)
    val tickets = mutableMapOf<String, Int>()
    var startIds = 0
    val markedIds = mutableSetOf<Int>()
    val stopped = mutableListOf<Int>()
    var localSeq = 100L
    var song = "song-1"
    var occurrence = 1L
    val entry = 7L
    var doors = 1L
    var nextBlock = RANGE
    private var idsOwed = false
    var refusals = 0
    var admitted = 0
    val problems = mutableListOf<String>()
    val v: View get() = o.view()
    val inFlight get() = awaiting != null || handback != 0

    fun problem(s: String) { problems += s }
    fun awaitingName() = if (handback != 0) "Handback" else awaiting?.let(::cmdName) ?: "-"
    fun mark() = names.size
    fun since(m: Int) = names.drop(m)

    fun send(e: Event): Reply {
        val wasDetached = o.view().mode == Mode.DETACHED
        if ((e is Event.Destroy || e is Event.Attach) && !wasDetached) {
            fg?.let { if (it != LINE_FG) posted -= it } // the system takes the dying service's foreground row
            orphans += posted; posted.clear(); fg = null; awaiting = null; handback = 0; tickets.clear()
        }
        val d = o.reduce(e)
        last = d
        if (wasDetached && e !is Event.Attach && d.commands.any { it !is Command.Release }) problem("commands while detached: ${d.commands}")
        d.commands.forEachIndexed { i, c -> exec(c, d.commands.getOrNull(i + 1)) }
        val r = d.reply
        if (r is Reply.RunOriginalThen) { if (inFlight) problem("two writes in flight"); handback = r.n }
        if (e is Event.Manager && r == Reply.RunOriginal) original(e.kind)
        tidyTickets()
        checkAlways(e)
        if (idsOwed && autoIds) { idsOwed = false; send(Event.Ids(nextBlock, nextBlock + 64)); nextBlock += 64; last = d }
        return r
    }

    private fun original(k: ManagerKind) {
        when (k) {
            ManagerKind.PROMOTE -> if (fg == null) fg = LINE_FG
            ManagerKind.POST, ManagerKind.COVER -> {}
            else -> if (fg == LINE_FG) fg = null
        }
    }

    private fun exec(c: Command, next: Command?) {
        names += cmdName(c); sent += c
        when (c) {
            is Command.Cancel -> { if (c.id == fg) problem("cancelled the foreground row ${c.id}"); posted -= c.id }
            is Command.Render -> if (c.id !in posted) problem("rendered row ${c.id}, which is not posted")
            is Command.StartTimer -> tickets[
                when {
                    c.ms == 10_000L -> "refusal"
                    next is Command.Promote && next.id == LOCAL -> "here"
                    else -> "entry"
                },
            ] = c.ticket
            is Command.AdmitCar -> { if (tokens.isNotEmpty()) problem("car admitted with live tokens $tokens"); admitted++ }
            is Command.Refused -> refusals++
            is Command.Release -> if (c.n == 0) tokens -= c.token
            is Command.StopSelf -> {
                if (c.startId !in markedIds) problem("stopped start ${c.startId}, which is not a marked one")
                if (c.startId in stopped) problem("stopped start ${c.startId} twice")
                stopped += c.startId
            }
            is Command.ReserveIds -> idsOwed = true
            else -> {}
        }
        if (c.n > 0) { if (inFlight) problem("two commands in flight: ${awaitingName()} and ${cmdName(c)}"); awaiting = c }
    }

    private fun tidyTickets() {
        val v = o.view()
        if (v.mode != Mode.WRITING) tickets.remove("entry")
        if (v.localGen != NONE || (v.mode != Mode.TAKEOVER && !(v.mode == Mode.WRITING && v.target == Mode.TAKEOVER))) tickets.remove("here")
        if (v.refusal == null) tickets.remove("refusal")
    }

    private fun checkAlways(e: Event) {
        val v = o.view()
        if (v.mode == Mode.DETACHED) return
        if (!v.rows.containsAll(posted)) problem("rows posted $posted, owner records ${v.rows}, after $e")
        if ((tokens - v.debt).size > 2) problem("live tokens $tokens after $e")
        if (posted.size > 2) problem("posted $posted after $e")
        if (v.mode in setOf(Mode.PLAYING, Mode.PAUSED, Mode.TAKEOVER) && !inFlight && fg != v.faceId) {
            problem("${v.mode} with the foreground on $fg but the face on ${v.faceId}, after $e")
        }
    }

    fun ack(result: Result = Result.OK): Reply {
        if (handback != 0) {
            val n = handback; handback = 0
            if (result == Result.OK) { posted -= LOCAL; fg = LINE_FG } else if (result == Result.LOST) fg = null
            return send(Event.Receipt(n, result, fg != null))
        }
        val c = awaiting ?: error("nothing in flight")
        awaiting = null
        if (result == Result.OK) {
            when (c) {
                is Command.MakeToken -> tokens += c.token
                is Command.Promote -> {
                    if (c.token != null && c.token !in tokens) problem("promoted ${c.id} with token ${c.token}, which is not live")
                    posted += c.id; fg = c.id
                }
                is Command.Release -> tokens -= c.token
                is Command.StopForeground -> { fg?.let { posted -= it }; fg = null }
                else -> {}
            }
        }
        if (result == Result.LOST) fg = null
        return send(Event.Receipt(c.n, result, fg != null))
    }

    fun settle() { var i = 0; while (inFlight) { check(i++ < 100) { "never settled" }; ack() } }

    fun lose(): Reply { fg = null; return send(Event.Receipt(0, Result.LOST, false)) }

    fun checkSettled(where: String) {
        val v = o.view()
        if (inFlight || v.mode == Mode.WRITING || v.mode == Mode.ENDING) { problem("$where: not settled: ${modeClass(v)} ${awaitingName()}"); return }
        val loose = tokens - v.debt
        val ok = when (v.mode) {
            Mode.PLAYING -> fg == v.faceId && posted == setOf(v.faceId) && loose == v.live && loose.size == 1 && v.faceId != LOCAL && v.faceId != PAUSED
            Mode.PAUSED -> fg == PAUSED && posted == setOf(PAUSED) && loose.isEmpty()
            Mode.TAKEOVER -> fg == LOCAL && posted == setOf(LOCAL) && loose.isEmpty()
            Mode.LINE -> posted.isEmpty() && loose.isEmpty() && (fg == null || fg == LINE_FG)
            else -> loose.isEmpty()
        }
        if (!ok) problem("$where: settled ${v.mode} with fg=$fg posted=$posted tokens=$tokens debt=${v.debt} face=${v.faceId}")
    }

    // Event helpers.
    fun boot(i: Long = 1) { instance = i; send(Event.Attach(i)) }
    fun ready() { boot(); send(Event.Blocked(Block.UNKNOWN, false)); send(Event.Visible(true)) }
    fun host(playing: Boolean, key: String = song, occ: Long = occurrence) =
        Host(playing, "pc-alpha", key, occ, "Made-up Song by Made-up Band", setOf(Ctl.PLAY, Ctl.PAUSE, Ctl.NEXT))
    fun stamp(): Fence = (send(Event.BeginTurn) as? Reply.Stamp)?.fence ?: Fence(-9, 0, 0, false, 0, 0)
    fun turnWith(f: Fence, kind: TurnKind, playing: Boolean = true, dark: Boolean = false, key: String = song, occ: Long = occurrence): Reply =
        send(Event.Turn(kind, Envelope(f, now = 1_000, deadline = if (dark) 900 else 8_000, entry = entry, host = host(playing, key, occ))))
    fun turn(kind: TurnKind, playing: Boolean = true, dark: Boolean = false, key: String = song, occ: Long = occurrence) =
        turnWith(stamp(), kind, playing, dark, key, occ)
    fun playing() = turn(TurnKind.UPDATE, true)
    fun paused() = turn(TurnKind.UPDATE, false)
    fun ask(): Reply { localSeq++; return send(Event.Local(LocalKind.ASK, localSeq)) }
    fun player(k: PlayerKind, gen: Long = v.localGen, qualifies: Boolean = true) = send(Event.Player(k, gen, qualifies))
    fun manager(k: ManagerKind, era: Long = v.era) = send(Event.Manager(k, era))
    fun card(k: CardKind, gen: Int = v.gen, ctl: Ctl? = Ctl.NEXT, key: String? = song, inst: Long = v.instance) =
        send(Event.Card(k, inst, gen, entry, ctl, key))
    fun start(marked: Boolean = true): Reply { startIds++; if (marked) markedIds += startIds; return send(Event.Started(startIds, marked)) }
    fun block(b: Block, on: Boolean = true) = send(Event.Blocked(b, on))
    fun fire(label: String): Reply = send(Event.Timer(tickets.remove(label) ?: error("no $label timer")))

    // Setups used by the named tests.
    fun toPlaying() { ready(); playing(); settle(); start() }
    fun toPaused() { ready(); paused(); settle(); start() }
    fun toTakeover() { toPlaying(); ask(); settle() }
    fun toAsked() { toTakeover(); player(PlayerKind.PLAYING) }
    fun localInLine() { ready(); ask(); manager(ManagerKind.PROMOTE); player(PlayerKind.PLAYING, gen = localSeq) }
}

// ---------------------------------------------------------------------------------------------
// The event alphabet for the enumeration: each kind with its current, stale and failure forms.

private val BLOCK_KINDS = mapOf(
    "signOut" to Block.SIGNED_OUT, "offline" to Block.OFFLINE, "driver" to Block.DRIVER, "server" to Block.SERVER,
    "linkOff" to Block.LINK_OFF, "recents" to Block.RECENTS,
)
private val TURN_KINDS = mapOf(
    "turnPlaying" to (TurnKind.UPDATE to true), "turnPaused" to (TurnKind.UPDATE to false), "turnHere" to (TurnKind.HERE to true),
    "turnAway" to (TurnKind.AWAY to true), "turnEnd" to (TurnKind.END to false),
)
private val LOCAL_KINDS = LocalKind.values().associateBy { "local" + it.name.lowercase().replaceFirstChar(Char::uppercase) }
private val PLAYER_KINDS = PlayerKind.values().associateBy { "player" + it.name.lowercase().replaceFirstChar(Char::uppercase) }
private val MANAGER_KINDS = ManagerKind.values().associateBy { "mgr" + it.name.lowercase().replaceFirstChar(Char::uppercase) }
private val CARD_KINDS = mapOf(
    "press" to CardKind.PRESS, "delete" to CardKind.DELETE, "artwork" to CardKind.ARTWORK, "refusal" to CardKind.REFUSAL,
    "mediaKey" to CardKind.MEDIA_KEY,
)
private val OTHER_KINDS = listOf(
    "attach", "destroy", "start", "bind", "unbind", "visible", "hidden", "door", "unblock", "carConnect", "carDisconnect",
    "carReply", "carQuery", "beginTurn", "timerEntry", "timerHere", "timerRefusal", "receipt", "lost", "ids",
)
private val KINDS = OTHER_KINDS + BLOCK_KINDS.keys + TURN_KINDS.keys + LOCAL_KINDS.keys + PLAYER_KINDS.keys +
    MANAGER_KINDS.keys + CARD_KINDS.keys

/** Sends one case; false when the kind has no such form in this state (nothing is sent then). */
private fun NoticeRig.deliver(k: String, x: Form): Boolean {
    val v = this.v
    val cur = x == Form.CUR
    fun only(e: () -> Unit): Boolean { if (!cur) return false; e(); return true }
    when {
        k == "attach" -> return only { boot(instance + 1) }
        k == "destroy" -> return only { send(Event.Destroy) }
        k == "start" -> when (x) { Form.CUR -> start(true); Form.STALE -> start(false); Form.FAIL -> return false }
        k == "bind" -> return only { send(Event.Bound(true)) }
        k == "unbind" -> return only { send(Event.Bound(false)) }
        k == "visible" -> return only { send(Event.Visible(true)) }
        k == "hidden" -> return only { send(Event.Visible(false)) }
        k == "door" -> return only { send(Event.Door(++doors)) }
        k in BLOCK_KINDS -> return only { block(BLOCK_KINDS.getValue(k)) }
        k == "unblock" -> {
            val b = v.blocks.firstOrNull { it != Block.CAR } ?: return false
            return only { block(b, false) }
        }
        k == "carConnect" -> return only { send(Event.Car(CarEdge.CONNECT)) }
        k == "carDisconnect" -> return only { send(Event.Car(CarEdge.DISCONNECT)) }
        k == "carQuery" -> return only { send(Event.Car(CarEdge.QUERY)) }
        k == "carReply" -> when (x) {
            Form.CUR -> send(Event.Car(CarEdge.REPLY, v.car, false))
            Form.STALE -> send(Event.Car(CarEdge.REPLY, v.car - 1, false))
            Form.FAIL -> send(Event.Car(CarEdge.REPLY, v.car, null))
        }
        k == "beginTurn" -> return only { send(Event.BeginTurn) }
        k in TURN_KINDS -> {
            val (kind, playing) = TURN_KINDS.getValue(k)
            val f = stamp()
            when (x) {
                Form.CUR -> turnWith(f, kind, playing)
                Form.STALE -> turnWith(f.copy(epoch = f.epoch - 1), kind, playing)
                Form.FAIL -> turnWith(f, kind, playing, dark = true)
            }
        }
        k in LOCAL_KINDS -> {
            val lk = LOCAL_KINDS.getValue(k)
            val fresh = lk == LocalKind.ASK || lk == LocalKind.ADOPT || lk == LocalKind.SUPERSEDE
            if (x == Form.FAIL) return false
            val gen = when {
                fresh && cur -> ++localSeq
                v.localGen != NONE -> if (cur) v.localGen else v.localGen - 1
                v.mode == Mode.LINE -> if (cur) localSeq else localSeq - 50
                else -> return false
            }
            send(Event.Local(lk, gen))
        }
        k in PLAYER_KINDS -> {
            if (x == Form.FAIL) return false
            val gen = when {
                v.localGen != NONE -> if (cur) v.localGen else v.localGen - 1
                v.mode == Mode.LINE -> if (cur) localSeq else localSeq - 50
                else -> return false
            }
            player(PLAYER_KINDS.getValue(k), gen)
        }
        k in MANAGER_KINDS -> when (x) {
            Form.CUR -> manager(MANAGER_KINDS.getValue(k), v.era)
            Form.STALE -> if (v.era >= 1) manager(MANAGER_KINDS.getValue(k), v.era - 1) else return false
            Form.FAIL -> return false
        }
        k in CARD_KINDS -> {
            val ck = CARD_KINDS.getValue(k)
            when (x) {
                Form.CUR -> card(ck)
                Form.STALE -> when (ck) {
                    CardKind.PRESS, CardKind.DELETE -> card(ck, gen = v.gen - 1)
                    CardKind.ARTWORK, CardKind.REFUSAL -> card(ck, key = "song-old")
                    else -> return false
                }
                Form.FAIL -> if (ck == CardKind.PRESS) card(ck, ctl = Ctl.PREVIOUS) else return false
            }
        }
        k.startsWith("timer") -> {
            val label = k.removePrefix("timer").lowercase()
            when (x) {
                Form.CUR -> { val t = tickets.remove(label) ?: return false; send(Event.Timer(t)) }
                Form.STALE -> send(Event.Timer(99_999))
                Form.FAIL -> return false
            }
        }
        k == "receipt" -> when (x) {
            Form.CUR -> if (inFlight) ack() else return false
            Form.STALE -> send(Event.Receipt(77_777, Result.OK, fg != null))
            Form.FAIL -> if (inFlight) ack(Result.FAILED) else return false
        }
        k == "lost" -> return only { lose() }
        k == "ids" -> when (x) {
            Form.CUR -> { send(Event.Ids(nextBlock, nextBlock + 64)); nextBlock += 64 }
            Form.STALE -> send(Event.Ids(5, 10))
            Form.FAIL -> return false
        }
        else -> error("unknown kind $k")
    }
    return true
}

/** The enumeration's state: the class of the mode and what holds there. */
private fun NoticeRig.key(): String {
    val v = v
    val flags = when (v.mode) {
        Mode.LINE -> listOf(v.blocks.isNotEmpty(), v.visible, v.localActive, v.lineFg, v.inhibited, v.canPlay, v.debt.isNotEmpty(), v.carIn)
        Mode.PLAYING, Mode.PAUSED -> listOf(v.canPlay, v.refusal != null)
        Mode.TAKEOVER -> listOf(v.localGen != NONE, v.lookup, v.askedPromotion, v.candidate, v.blocks.isNotEmpty(), v.canPlay, v.debt.isNotEmpty())
        Mode.WRITING -> listOf(v.localGen != NONE, v.blocks.isNotEmpty(), v.refusal != null, v.canPlay, v.debt.isNotEmpty())
        else -> emptyList()
    }
    return modeClass(v) + "|" + awaitingName() + "|" + flags.joinToString("") { if (it) "1" else "0" }
}

// ---------------------------------------------------------------------------------------------
// The expectation table, written from the spec's transition table. First matching row wins;
// a case no row matches fails the test.

private class Snap(val v: View, val inflight: String) { val cls = modeClass(v) }
private typealias At = (Snap) -> Boolean
private typealias On = (String, Form) -> Boolean

private infix fun At.and(o: At): At = { this(it) && o(it) }
private infix fun At.or(o: At): At = { this(it) || o(it) }
private val any: At = { true }
private val det: At = { it.v.mode == Mode.DETACHED }
private val line: At = { it.v.mode == Mode.LINE }
private val playingS: At = { it.v.mode == Mode.PLAYING }
private val pausedS: At = { it.v.mode == Mode.PAUSED }
private val face: At = playingS or pausedS
private val take: At = { it.v.mode == Mode.TAKEOVER }
private val writing: At = { it.v.mode == Mode.WRITING }
private val wFace: At = writing and { it.v.target == Mode.PLAYING || it.v.target == Mode.PAUSED }
private val wTake: At = writing and { it.v.target == Mode.TAKEOVER }
private val wLine: At = writing and { it.v.target == Mode.LINE }
private val ending: At = { it.v.mode == Mode.ENDING }
private val blocked: At = { it.v.blocks.isNotEmpty() }
private val unblocked: At = { it.v.blocks.isEmpty() }
private val chosen: At = { it.v.localGen != NONE }
private val provisional: At = { it.v.localGen == NONE }
private val noDebt: At = { it.v.debt.isEmpty() }
private val canPlay: At = { it.v.canPlay }

private fun ev(kinds: Set<String>?, vararg vs: Form): On = { k, x -> (kinds == null || k in kinds) && x in vs }
private val MGR = MANAGER_KINDS.keys
private val LOC = LOCAL_KINDS.keys
private val PLY = PLAYER_KINDS.keys
private val BLK = BLOCK_KINDS.keys
private val TRN = TURN_KINDS.keys
private val CARDS = CARD_KINDS.keys
private val STARTS = setOf("localAsk", "localAdopt")
private val ENDS_ON: On = { k, x -> x == Form.CUR && k in setOf("localCancel", "localFail", "localDeadline", "playerEnd", "playerError") }
private val END_TURN: On = { k, x -> k in TRN && (x == Form.FAIL || (k == "turnEnd" && x == Form.CUR)) }
private val WORKING = setOf("LINE", "PLAYING", "PAUSED", "TAKEOVER", "W>PLAYING", "W>PAUSED", "W>TAKEOVER", "W>LINE", "ENDING")
private val SAME = setOf("=")
private val NOTHING = emptySet<String>()

private class Row(
    val name: String, val at: At, val on: On, val reply: Set<String>, val next: Set<String>,
    val must: List<String>, val only: Set<String>?, val never: Set<String>,
) {
    fun check(b: Snap, r: NoticeRig): String? {
        val d = r.last
        val replyName = d.reply::class.simpleName
        if (replyName !in reply) return "reply $replyName, expected $reply"
        val after = modeClass(r.v)
        val want = next.map { if (it == "=") b.cls else it }
        if (after !in want) return "next $after, expected $want"
        val got = d.commands.map(::cmdName)
        if (only != null && got.any { it !in only }) return "commands $got, only $only allowed"
        if (got.any { it in never }) return "commands $got include one of $never"
        if (got.count { it == "Refused" } > 1) return "refusal reported more than once: $got"
        var i = 0
        for (c in got) if (i < must.size && c == must[i]) i++
        if (i < must.size) return "commands $got lack $must in that order"
        return null
    }
}

private fun row(
    name: String, at: At, on: On, reply: String, next: Set<String> = SAME, must: List<String> = emptyList(),
    only: Set<String>? = NOTHING, never: Set<String> = emptySet(), replies: Set<String>? = null,
) = Row(name, at, on, replies ?: setOf(reply), next, must, only, never)

private val ROWS: List<Row> = listOf(
    // Lifetime and Detached.
    row("attach makes a new instance in the line, eligibility unknown", any, ev(setOf("attach"), Form.CUR), "Noted", setOf("LINE"), listOf("ReserveIds"), setOf("Release", "ReserveIds")),
    row("destroy detaches first, then release-only cleanup", any, ev(setOf("destroy"), Form.CUR), "Noted", setOf("DETACHED"), only = setOf("Release")),
    row("Detached: the manager runs its original", det, ev(MGR, *Form.values()), "RunOriginal"),
    row("Detached has no writer", det, ev(null, *Form.values()), "Ignored"),
    // Stale forms.
    row("a stale manager continuation is consumed", any, ev(MGR, Form.STALE), "Consume"),
    row("the line runs its own older local and player facts", line, ev(LOC + PLY, Form.STALE), "RunOriginal"),
    row("a null or replayed start runs the original", any, ev(setOf("start"), Form.STALE), "RunOriginal"),
    row("an id range below the current one changes nothing", any, ev(setOf("ids"), Form.STALE), "Noted"),
    row("every other stale input changes nothing and commands nothing", any, ev(null, Form.STALE), "Ignored"),
    // Lifecycle and eligibility.
    row("a marked start in the line is settled by its id", line, ev(setOf("start"), Form.CUR), "Consume", only = setOf("StopSelf")),
    row("a marked start while protected is kept for the final exit", any, ev(setOf("start"), Form.CUR), "Consume"),
    row("home, screen-off, bind and unbind keep the standing", any, ev(setOf("bind", "unbind", "visible", "hidden", "door"), Form.CUR), "Noted"),
    row("a block in the line or during a write is noted (a write owes the cut)", line or ending or writing, ev(BLK, Form.CUR), "Noted"),
    row("a block on a PC face revokes it and ends: stopForeground first", face, ev(BLK, Form.CUR), "Noted", setOf("ENDING"), listOf("StopForeground"), setOf("StopForeground")),
    row("sign-out cancels the departing account's local choice", take, ev(setOf("signOut"), Form.CUR), "Noted", setOf("ENDING"), listOf("StopForeground"), setOf("Deny", "StopForeground")),
    row("manual Offline supersedes an online lookup", take and { it.v.lookup }, ev(setOf("offline"), Form.CUR), "Noted", setOf("ENDING"), listOf("StopForeground"), setOf("Deny", "StopForeground")),
    row("other blocks keep the surviving local choice", take, ev(BLK, Form.CUR), "Noted", setOf("TAKEOVER", "W>TAKEOVER"), only = setOf("Release", "Cancel", "Allow")),
    row("a clear is noted", any, ev(setOf("unblock"), Form.CUR), "Noted"),
    // The car.
    row("a car query is stamped", any, ev(setOf("carQuery"), Form.CUR), "CarTicket"),
    row("a disconnection edge alone is not trusted: read again", any, ev(setOf("carDisconnect"), Form.CUR), "Noted", must = listOf("ReadCar"), only = setOf("ReadCar")),
    row("a current trusted disconnection clears and wakes a turn", any, ev(setOf("carReply"), Form.CUR), "Noted", must = listOf("WakeTurn"), only = setOf("WakeTurn")),
    row("unreadable provider evidence is read again", any, ev(setOf("carReply"), Form.FAIL), "Noted", must = listOf("ReadCar"), only = setOf("ReadCar")),
    row("a car in the line is admitted at once", line and noDebt, ev(setOf("carConnect"), Form.CUR), "CarTicket", must = listOf("AdmitCar"), only = setOf("AdmitCar")),
    row("a car in the line retries a failed release before admission", line, ev(setOf("carConnect"), Form.CUR), "CarTicket", setOf("W>LINE", "LINE"), listOf("Release"), setOf("Release", "AdmitCar")),
    row("a car during a takeover keeps the local choice and is admitted", take and noDebt, ev(setOf("carConnect"), Form.CUR), "CarTicket", setOf("TAKEOVER"), listOf("AdmitCar"), setOf("Allow", "AdmitCar")),
    row("a car during a takeover with debt retries first", take, ev(setOf("carConnect"), Form.CUR), "CarTicket", setOf("TAKEOVER", "W>TAKEOVER"), listOf("Release"), setOf("Allow", "Release", "AdmitCar")),
    row("a car on a PC face ends it before admission", face, ev(setOf("carConnect"), Form.CUR), "CarTicket", setOf("ENDING"), listOf("StopForeground"), setOf("StopForeground")),
    row("a car during a write or exit waits for disposal", writing or ending, ev(setOf("carConnect"), Form.CUR), "CarTicket"),
    // Turns: the host's end and a deadline that elapsed in the dark.
    row("begin turn stamps the fence", any, ev(setOf("beginTurn"), Form.CUR), "Stamp"),
    row("the host's end in the line", line, END_TURN, "Noted"),
    row("the host's end in a takeover leaves the local choice", take or wTake, END_TURN, "Noted"),
    row("the host's end on a PC face ends it", face, END_TURN, "Noted", setOf("ENDING"), listOf("StopForeground"), setOf("StopForeground")),
    row("the host's end during a write is owed", writing or ending, END_TURN, "Noted"),
    // Turns: current host facts.
    row("a turn under any block is refused", blocked, ev(TRN, Form.CUR), "Refused"),
    row("a turn in a takeover only updates the recovery candidate", take or wTake, ev(TRN, Form.CUR), "Noted"),
    row("here in the line waits for the local start", line, ev(setOf("turnHere"), Form.CUR), "Noted"),
    row("refused follow re-entry is inhibited until a visible edge", line and { it.v.inhibited }, ev(TRN, Form.CUR), "Refused"),
    row("a committed transfer away keeps the line's foreground", line and { it.v.localActive && it.v.lineFg } and canPlay, ev(setOf("turnAway"), Form.CUR), "Accepted", setOf("W>PLAYING"), listOf("StartTimer", "MakeToken"), setOf("StartTimer", "MakeToken", "ReserveIds")),
    row("no playing id: a refused entry", line and { it.v.localActive && it.v.lineFg }, ev(setOf("turnAway"), Form.CUR), "Refused", only = setOf("ReserveIds")),
    row("away without local play to carry is refused", line, ev(setOf("turnAway"), Form.CUR), "Refused"),
    row("local play in the line is not displaced", line and { it.v.localActive }, ev(TRN, Form.CUR), "Refused"),
    row("a hidden line without a foreground refuses", line and { !it.v.visible && !it.v.lineFg }, ev(TRN, Form.CUR), "Refused"),
    row("entry playing: marked self-start first", line and canPlay, ev(setOf("turnPlaying"), Form.CUR), "Accepted", setOf("W>PLAYING"), listOf("StartTimer", "SelfStart"), setOf("StartTimer", "SelfStart", "ReserveIds")),
    row("entry playing without an id is refused", line, ev(setOf("turnPlaying"), Form.CUR), "Refused", only = setOf("ReserveIds")),
    row("entry paused: marked self-start, then 1003", line, ev(setOf("turnPaused"), Form.CUR), "Accepted", setOf("W>PAUSED"), listOf("StartTimer", "SelfStart"), setOf("StartTimer", "SelfStart")),
    row("here on a PC face: a provisional takeover, 1001 first", face, ev(setOf("turnHere"), Form.CUR), "Accepted", setOf("W>TAKEOVER"), listOf("StartTimer", "Promote:local"), setOf("StartTimer", "Promote:local")),
    row("the same playing face updates in place", playingS, ev(setOf("turnPlaying", "turnAway"), Form.CUR), "Accepted", must = listOf("Render"), only = setOf("Render")),
    row("the same paused face updates in place", pausedS, ev(setOf("turnPaused"), Form.CUR), "Accepted", must = listOf("Render"), only = setOf("Render")),
    row("pause: promote 1003 first", playingS, ev(setOf("turnPaused"), Form.CUR), "Accepted", setOf("W>PAUSED"), listOf("Promote:paused"), setOf("Promote:paused")),
    row("resume: a fresh token first", pausedS and canPlay, ev(setOf("turnPlaying", "turnAway"), Form.CUR), "Accepted", setOf("W>PLAYING"), listOf("MakeToken"), setOf("MakeToken", "ReserveIds")),
    row("resume without an id is refused and keeps the verified 1003", pausedS, ev(setOf("turnPlaying", "turnAway"), Form.CUR), "Accepted", must = listOf("Refused", "Render"), only = setOf("Refused", "Render", "ReserveIds")),
    row("a turn during a face write is taken for the commit", wFace, ev(TRN, Form.CUR), "Accepted"),
    row("a turn while the follow ends is refused", wLine or ending, ev(TRN, Form.CUR), "Refused"),
    // Local requests.
    row("the line runs local requests as its own", line, ev(LOC, Form.CUR), "RunOriginal"),
    row("a local ask on a PC face: 1001 first", face, ev(STARTS, Form.CUR), "Accepted", setOf("W>TAKEOVER"), listOf("Promote:local"), setOf("Promote:local")),
    row("a local ask during a face write is taken at the commit", wFace, ev(STARTS, Form.CUR), "Accepted"),
    row("no local start while the follow ends", wLine or ending, ev(STARTS, Form.CUR), "Refused"),
    row("a newer ask or supersede in a takeover is allowed", take, ev(STARTS + "localSupersede", Form.CUR), "Accepted", must = listOf("Allow"), only = setOf("Allow")),
    row("a newer ask during the takeover write is allowed at the commit", wTake, ev(STARTS + "localSupersede", Form.CUR), "Accepted"),
    row("the current choice ends: restore a permitted host or end", take and chosen and { it.v.candidate } and unblocked, ENDS_ON, "Noted", setOf("W>PLAYING", "W>PAUSED", "ENDING"), listOf("Deny"), setOf("Deny", "MakeToken", "Promote:paused", "StopForeground", "ReserveIds")),
    row("the current choice ends with nothing to restore", take and chosen, ENDS_ON, "Noted", setOf("ENDING"), listOf("Deny", "StopForeground"), setOf("Deny", "StopForeground")),
    row("a choice ending during the takeover write is held", wTake, ENDS_ON, "Noted"),
    row("a lookup is noted", take or wTake, ev(setOf("localLookup"), Form.CUR), "Noted"),
    row("other local facts outside a takeover are ignored", any, ev(LOC, Form.CUR), "Ignored"),
    // The local player.
    row("the line runs player facts as its own", line, ev(PLY, Form.CUR), "RunOriginal"),
    row("qualifying playback asks for the local promotion once", take and { !it.v.askedPromotion }, ev(setOf("playerPlaying", "playerAdvanced"), Form.CUR), "Noted", must = listOf("AskLocalPromotion"), only = setOf("AskLocalPromotion")),
    row("lookups, buffering and pauses keep 1001", take or wTake, ev(PLY, Form.CUR), "Noted"),
    row("player facts outside a takeover are ignored", any, ev(PLY, Form.CUR), "Ignored"),
    // The manager.
    row("the line runs the manager's original", line, ev(MGR, Form.CUR), "RunOriginal"),
    row("the takeover's qualifying promotion runs, its receipt owed", take and { it.v.askedPromotion }, ev(setOf("mgrPromote"), Form.CUR), "RunOriginalThen", setOf("W>LINE")),
    row("protected states consume the manager's writes and demotions", any, ev(MGR, Form.CUR), "Consume"),
    // The card.
    row("media keys route to local", any, ev(setOf("mediaKey"), Form.CUR), "RunOriginal"),
    row("a press on the current face is dispatched once", face, ev(setOf("press"), Form.CUR), "Accepted", must = listOf("Control"), only = setOf("Control")),
    row("a delete of the current face is a dismissal: end", face, ev(setOf("delete"), Form.CUR), "Noted", setOf("ENDING"), listOf("StopForeground"), setOf("StopForeground")),
    row("artwork for the current song renders", face, ev(setOf("artwork"), Form.CUR), "Noted", must = listOf("Render"), only = setOf("Render")),
    row("a refusal shows on the face for 10 s", face, ev(setOf("refusal"), Form.CUR), "Noted", must = listOf("StartTimer", "Render"), only = setOf("StartTimer", "Render")),
    row("a refusal during a face write is kept for the commit", wFace, ev(setOf("refusal"), Form.CUR), "Noted", must = listOf("StartTimer"), only = setOf("StartTimer")),
    row("card input elsewhere, or for a control not offered, is ignored", any, ev(CARDS, Form.CUR, Form.FAIL), "Ignored"),
    // Timers.
    row("the one-turn deadline aborts a slow entry write; once the entry committed it is spent", writing, ev(setOf("timerEntry"), Form.CUR), "Noted", replies = setOf("Noted", "Ignored")),
    row("a provisional here expires: restore or end", take and provisional, ev(setOf("timerHere"), Form.CUR), "Noted", setOf("W>PLAYING", "W>PAUSED", "ENDING"), only = setOf("MakeToken", "Promote:paused", "StopForeground", "ReserveIds")),
    row("a provisional here expiring during its write is held", wTake, ev(setOf("timerHere"), Form.CUR), "Noted"),
    row("the refusal's 10 s end renders", face, ev(setOf("timerRefusal"), Form.CUR), "Noted", must = listOf("Render"), only = setOf("Render")),
    row("the refusal's end off a face is noted", any, ev(setOf("timerRefusal"), Form.CUR), "Noted"),
    // Receipts.
    row("a receipt advances the write (a resume at its commit may be refused for want of an id)", any, ev(setOf("receipt"), Form.CUR), "Noted", WORKING, only = null),
    row("a failed release becomes debt; a failed stopForeground goes on", { it.inflight == "Release" || it.inflight == "StopForeground" }, ev(setOf("receipt"), Form.FAIL), "Noted", WORKING, only = null, never = setOf("Refused")),
    row("a failed handback keeps 1001", { it.inflight == "Handback" }, ev(setOf("receipt"), Form.FAIL), "Noted", setOf("TAKEOVER"), listOf("Refused"), setOf("Refused")),
    row("a refused write is reported once, then a lawful face or the end", any, ev(setOf("receipt"), Form.FAIL), "Noted", WORKING, listOf("Refused"), only = null, never = setOf("SelfStart")),
    row("a lost grant in the line or the exit", line or ending, ev(setOf("lost"), Form.CUR), "Noted"),
    row("a lost grant during a write waits for its receipt", writing, ev(setOf("lost"), Form.CUR), "Noted"),
    row("a lost grant ends without a stopForeground", face or take, ev(setOf("lost"), Form.CUR), "Noted", setOf("ENDING", "LINE"), only = null, never = setOf("StopForeground", "SelfStart", "MakeToken", "Promote:local", "Promote:paused", "Promote:playing")),
    row("a new id range is noted", any, ev(setOf("ids"), Form.CUR), "Noted"),
)

private fun step(n: String, f: NoticeRig.() -> Unit): Pair<String, NoticeRig.() -> Unit> = n to f

class PlaybackNoticeOwnerTest {

    private fun replay(path: List<Pair<String, Form>>): NoticeRig {
        val r = NoticeRig(autoIds = false)
        r.boot()
        for ((k, x) in path) check(r.deliver(k, x)) { "path step $k $x has no form" }
        return r
    }

    /**
     * Every reachable state × every event × (current, stale, failure). Reachability is computed by
     * a breadth-first walk from a fresh attach over the whole alphabet (every kind in every form,
     * receipts included, so writes are entered at each command awaiting its receipt); a state is
     * the mode class, the command in flight and the flags that change a transition. The walk runs
     * to a fixed point. Each case is checked against the table, then settled and checked lawful.
     */
    @Test
    fun everyStateEvent() {
        val paths = linkedMapOf<String, List<Pair<String, Form>>>()
        paths[replay(emptyList()).key()] = emptyList()
        val todo = ArrayDeque(listOf(emptyList<Pair<String, Form>>()))
        val perVariant = IntArray(Form.values().size)
        val noForm = IntArray(Form.values().size)
        val problems = linkedSetOf<String>()
        val rowsUsed = mutableSetOf<String>()
        while (todo.isNotEmpty()) {
            val path = todo.removeFirst()
            for (k in KINDS) for (x in Form.values()) {
                val r = replay(path)
                val seen = r.problems.size
                val before = Snap(r.v, r.awaitingName())
                val sent = try { r.deliver(k, x) } catch (t: Throwable) { problems += "threw on ${before.cls} $k $x: $t (path $path)"; continue }
                if (!sent) { noForm[x.ordinal]++; continue }
                perVariant[x.ordinal]++
                val key = r.key()
                if (key !in paths) { paths[key] = path + (k to x); todo += path + (k to x) }
                val row = ROWS.firstOrNull { it.at(before) && it.on(k, x) }
                if (row == null) { problems += "no row for ${before.cls}/${before.inflight} $k $x"; continue }
                rowsUsed += row.name
                row.check(before, r)?.let { problems += "${row.name}: $it [${before.cls}/${before.inflight} $k $x, path $path]" }
                try { r.settle() } catch (t: Throwable) { problems += "settle threw after $k $x: $t (path $path)" }
                r.checkSettled("after $k $x")
                r.problems.drop(seen).forEach { problems += "$it [path $path, case $k $x]" }
            }
        }
        val modes = paths.keys.map { it.substringBefore('|') }.toSet()
        println(
            "everyStateEvent: ${paths.size} reachable states (${modes.size} mode classes: $modes); " +
                "cases current=${perVariant[0]} stale=${perVariant[1]} failure=${perVariant[2]} total=${perVariant.sum()}; " +
                "forms that do not exist there: current=${noForm[0]} stale=${noForm[1]} failure=${noForm[2]}; rows used ${rowsUsed.size}/${ROWS.size}",
        )
        println("states: " + paths.keys.sorted().joinToString(" "))
        assertTrue(problems.take(40).joinToString("\n"), problems.isEmpty())
        for (m in listOf("DETACHED", "LINE", "PLAYING", "PAUSED", "TAKEOVER", "W>PLAYING", "W>PAUSED", "W>TAKEOVER", "W>LINE", "ENDING")) {
            assertTrue("never reached $m", m in modes)
        }
        val unused = ROWS.map { it.name } - rowsUsed
        assertTrue("table rows never exercised: $unused", unused.isEmpty())
    }

    private class Hostile(
        val name: String, val setup: NoticeRig.() -> Unit, val a: NoticeRig.() -> Unit, val b: NoticeRig.() -> Unit,
        val ab: Set<Mode>, val ba: Set<Mode>, val also: (NoticeRig) -> String? = { null },
    )

    private val hostile = listOf(
        Hostile("host pause vs local ask", { toPlaying() }, { paused() }, { ask() }, setOf(Mode.TAKEOVER), setOf(Mode.TAKEOVER)),
        Hostile("host turn vs first buffering", { toTakeover() }, { playing() }, { player(PlayerKind.BUFFERING) }, setOf(Mode.TAKEOVER), setOf(Mode.TAKEOVER)),
        Hostile("host pause vs local error", { toTakeover() }, { paused() }, { player(PlayerKind.ERROR) }, setOf(Mode.PAUSED), setOf(Mode.PAUSED)),
        Hostile("host turn vs successful handback", { toAsked() }, { playing() }, { manager(ManagerKind.PROMOTE); ack() }, setOf(Mode.LINE), setOf(Mode.LINE)) {
            if (it.fg == LINE_FG) null else "the line does not hold the foreground: ${it.fg}"
        },
        Hostile("reverse transfer vs manager demotion", { localInLine() }, { turn(TurnKind.AWAY) }, { manager(ManagerKind.DETACH) }, setOf(Mode.PLAYING), setOf(Mode.LINE)),
        Hostile("old lookup timeout vs newer start", { toTakeover() }, { send(Event.Local(LocalKind.DEADLINE, localSeq)) }, { send(Event.Local(LocalKind.SUPERSEDE, localSeq + 1)) }, setOf(Mode.PLAYING), setOf(Mode.TAKEOVER)),
        Hostile("old lookup timeout vs newer host", { toTakeover(); localSeq++; send(Event.Local(LocalKind.SUPERSEDE, localSeq)) }, { send(Event.Local(LocalKind.DEADLINE, localSeq - 1)) }, { playing() }, setOf(Mode.TAKEOVER), setOf(Mode.TAKEOVER)),
        Hostile("host expires during recovery", { toTakeover() }, { turn(TurnKind.END) }, { player(PlayerKind.ERROR) }, setOf(Mode.LINE), setOf(Mode.LINE)),
        Hostile("late stopSelf after another accepted start", { toPlaying() }, { block(Block.LINK_OFF) }, { start(false) }, setOf(Mode.LINE), setOf(Mode.LINE)) {
            if (it.stopped == listOf(1)) null else "stops ${it.stopped}, expected only the marked start 1"
        },
        Hostile("cut vs turn sampling", { ready() }, { block(Block.SIGNED_OUT) }, { playing() }, setOf(Mode.LINE), setOf(Mode.LINE)),
        Hostile("car admission vs a surviving local choice", { toTakeover() }, { send(Event.Car(CarEdge.CONNECT)) }, { player(PlayerKind.PLAYING) }, setOf(Mode.TAKEOVER), setOf(Mode.TAKEOVER)) {
            if (it.admitted == 1) null else "car admitted ${it.admitted} times"
        },
        Hostile("old-id demotion vs a new playing commit", { toPaused() }, { manager(ManagerKind.DETACH, v.era - 2) }, { playing() }, setOf(Mode.PLAYING), setOf(Mode.PLAYING)),
        Hostile("stale cover vs swap", { toPlaying() }, { manager(ManagerKind.COVER) }, { paused() }, setOf(Mode.PAUSED), setOf(Mode.PAUSED)),
        Hostile("refusal vs swap", { toPlaying() }, { card(CardKind.REFUSAL) }, { paused() }, setOf(Mode.PAUSED), setOf(Mode.PAUSED)) {
            if (it.v.face?.refusal == Ctl.NEXT) null else "the refusal did not survive the swap: ${it.v.face}"
        },
        Hostile("refusal vs takeover", { toPlaying() }, { card(CardKind.REFUSAL) }, { ask() }, setOf(Mode.TAKEOVER), setOf(Mode.TAKEOVER)) {
            if (it.v.face?.refusal == null) null else "1001 shows a PC refusal"
        },
        Hostile("takeover write vs host end", { toPlaying() }, { ask() }, { turn(TurnKind.END) }, setOf(Mode.TAKEOVER), setOf(Mode.LINE)),
        Hostile("takeover write vs sign-out", { toPlaying() }, { ask() }, { block(Block.SIGNED_OUT) }, setOf(Mode.LINE), setOf(Mode.LINE)),
        Hostile("entry vs here", { ready() }, { playing() }, { turn(TurnKind.HERE) }, setOf(Mode.TAKEOVER), setOf(Mode.PLAYING)),
        Hostile("dark deadline vs pause", { toPlaying() }, { turn(TurnKind.UPDATE, dark = true) }, { paused() }, setOf(Mode.LINE), setOf(Mode.LINE)),
    )

    private val flows: List<Pair<String, NoticeRig.() -> Unit>> = listOf(
        step("entry playing") { ready(); playing() },
        step("entry paused") { ready(); paused() },
        step("transfer away") { localInLine(); turn(TurnKind.AWAY) },
        step("pause") { toPlaying(); paused() },
        step("resume") { toPaused(); playing() },
        step("takeover") { toPlaying(); ask() },
        step("restore") { toTakeover(); player(PlayerKind.ERROR) },
        step("handback") { toAsked(); manager(ManagerKind.PROMOTE) },
        step("end") { toPlaying(); block(Block.LINK_OFF) },
    )

    private val interrupts: List<Pair<String, NoticeRig.() -> Unit>> = listOf(
        step("sign-out") { block(Block.SIGNED_OUT) },
        step("link off") { block(Block.LINK_OFF) },
        step("offline") { block(Block.OFFLINE) },
        step("car") { send(Event.Car(CarEdge.CONNECT)) },
        step("host end") { turn(TurnKind.END) },
        step("lost grant") { lose() },
        step("recreate") { send(Event.Destroy); boot(instance + 1) },
        step("local ask") { ask() },
        step("host playing") { playing() },
        step("host paused") { paused() },
        step("entry deadline") { tickets["entry"]?.let { send(Event.Timer(it)) } },
        step("failed receipt") { if (inFlight) ack(Result.FAILED) },
    )

    /** The spec's hostile orders, both ways round, with an interruption before every receipt of every write. */
    @Test
    fun bothOrdersAndReentry() {
        val problems = mutableListOf<String>()
        for (h in hostile) for (abFirst in listOf(true, false)) {
            val r = NoticeRig()
            h.setup(r)
            r.settle()
            if (abFirst) { h.a(r); h.b(r) } else { h.b(r); h.a(r) }
            r.settle()
            val order = if (abFirst) "a,b" else "b,a"
            r.checkSettled("${h.name} $order")
            val want = if (abFirst) h.ab else h.ba
            if (r.v.mode !in want) problems += "${h.name} $order: ended in ${r.v.mode}, expected $want"
            h.also(r)?.let { problems += "${h.name} $order: $it" }
            problems += r.problems.map { "${h.name} $order: $it" }
        }
        var interruptions = 0
        for ((flow, go) in flows) {
            val dry = NoticeRig().apply(go)
            var receipts = 0
            while (dry.inFlight) { dry.ack(); receipts++ }
            for (i in 0..receipts) for ((what, cut) in interrupts) {
                val r = NoticeRig().apply(go)
                repeat(i) { if (r.inFlight) r.ack() }
                r.cut()
                r.settle()
                r.checkSettled("$flow, $what before receipt ${i + 1}")
                problems += r.problems.map { "$flow, $what before receipt ${i + 1}: $it" }
                interruptions++
            }
        }
        println("bothOrdersAndReentry: ${hostile.size} hostile pairs both ways; $interruptions interruptions")
        assertTrue(problems.take(30).joinToString("\n"), problems.isEmpty())
    }

    /** A phone that never follows: every manager or stop event runs the original, nothing consumed. */
    @Test
    fun neverFollowedParity() {
        val steps: List<Pair<String, NoticeRig.() -> Unit>> = MANAGER_KINDS.map { (n, k) -> step(n) { manager(k) } } + listOf(
            step("unmarked start") { start(false) },
            step("local ask") { ask() },
            step("local cancel") { send(Event.Local(LocalKind.CANCEL, localSeq)) },
            step("player playing") { player(PlayerKind.PLAYING, gen = localSeq) },
            step("player ended") { player(PlayerKind.END, gen = localSeq) },
            step("visible") { send(Event.Visible(true)) },
            step("hidden") { send(Event.Visible(false)) },
            step("car in") { send(Event.Car(CarEdge.CONNECT)) },
            step("car out") { send(Event.Car(CarEdge.REPLY, v.car, false)) },
            step("offline") { block(Block.OFFLINE) },
            step("offline off") { block(Block.OFFLINE, false) },
            step("recreate") { send(Event.Destroy); boot(instance + 1); block(Block.UNKNOWN, false) },
        )
        val problems = mutableListOf<String>()
        var checked = 0
        for (s1 in steps) for (s2 in steps) for (s3 in steps) {
            val r = NoticeRig()
            r.ready()
            for ((n, s) in listOf(s1, s2, s3)) {
                r.s()
                val d = r.last
                val stopOrManager = n.startsWith("mgr") || n == "unmarked start"
                if (stopOrManager) {
                    checked++
                    if (d.reply != Reply.RunOriginal || d.commands.isNotEmpty()) problems += "${s1.first},${s2.first},${s3.first}: $n gave ${d.reply} ${d.commands}"
                }
                if (d.reply == Reply.Consume) problems += "${s1.first},${s2.first},${s3.first}: $n was consumed"
                if (d.commands.any { cmdName(it) in setOf("SelfStart", "MakeToken", "Promote:local", "Promote:paused", "Promote:playing", "Release", "Cancel", "StopForeground", "StopSelf") }) {
                    problems += "${s1.first},${s2.first},${s3.first}: $n commanded ${d.commands}"
                }
            }
            if (r.v.mode != Mode.LINE) problems += "${s1.first},${s2.first},${s3.first}: left the line"
        }
        // The late cover during a local start, named in the spec.
        val r = NoticeRig()
        r.ready()
        r.ask()
        val era = r.v.era
        r.manager(ManagerKind.PROMOTE, era)
        assertEquals(Reply.RunOriginal, r.manager(ManagerKind.COVER, era))
        assertEquals(Reply.RunOriginal, r.manager(ManagerKind.REMOVE, era))
        assertTrue(r.last.commands.isEmpty())
        println("neverFollowedParity: ${steps.size}^3 sequences, $checked manager or stop events checked")
        assertTrue(problems.take(30).joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun slowTakeover() {
        val r = NoticeRig()
        r.toPlaying()
        val pcId = r.v.faceId
        val m = r.mark()
        assertEquals(Reply.Accepted, r.ask())
        r.settle()
        // Fixture: 1001 first, then the follower released, then the PC row cancelled, then local allowed.
        assertEquals(listOf("Promote:local", "Release", "Cancel", "Allow"), r.since(m))
        assertEquals(Command.Cancel(pcId), r.sent.filterIsInstance<Command.Cancel>().last())
        assertEquals(Mode.TAKEOVER, r.v.mode)
        val gen = r.v.localGen
        // Lookups and buffering keep 1001, however long.
        val m2 = r.mark()
        assertEquals(Reply.Noted, r.send(Event.Local(LocalKind.LOOKUP, gen)))
        assertEquals(Reply.Noted, r.player(PlayerKind.BUFFERING))
        assertEquals(Reply.Noted, r.player(PlayerKind.READY))
        assertEquals(Reply.Noted, r.playing()) // a host turn only updates the candidate
        assertEquals(Reply.Noted, r.player(PlayerKind.PLAYING, qualifies = false))
        assertEquals(Reply.Ignored, r.player(PlayerKind.PLAYING, gen = gen - 1)) // a stale generation
        assertEquals(emptyList<String>(), r.since(m2))
        assertEquals(LOCAL, r.fg)
        // The qualifying fact asks once; a stale-era promotion is consumed; the current one runs.
        r.player(PlayerKind.PLAYING)
        assertEquals(listOf("AskLocalPromotion"), r.since(m2))
        r.player(PlayerKind.ADVANCED)
        assertEquals(listOf("AskLocalPromotion"), r.since(m2))
        assertEquals(Reply.Consume, r.manager(ManagerKind.PROMOTE, r.v.era - 1))
        val reply = r.manager(ManagerKind.PROMOTE)
        assertTrue(reply is Reply.RunOriginalThen)
        assertEquals(Reply.Refused(Why.NOT_NOW), r.playing()) // nothing re-enters during the handback
        r.ack()
        assertEquals(Mode.LINE, r.v.mode)
        assertEquals(LINE_FG, r.fg)
        assertEquals(emptySet<Int>(), r.posted)
        assertEquals(emptySet<Int>(), r.tokens)
        // Remote re-entry needs local relinquishment first.
        assertEquals(Reply.Refused(Why.LOCAL_BUSY), r.playing())
        assertEquals(Reply.RunOriginal, r.player(PlayerKind.END, gen = gen))
        r.manager(ManagerKind.DETACH)
        assertEquals(Reply.Accepted, r.playing())
        r.settle()
        assertEquals(Mode.PLAYING, r.v.mode)
        // A failed handback keeps 1001 and asks again on the next qualifying fact.
        val f = NoticeRig()
        f.toAsked()
        f.manager(ManagerKind.PROMOTE)
        f.ack(Result.FAILED)
        assertEquals(Mode.TAKEOVER, f.v.mode)
        assertEquals(1, f.refusals)
        val m3 = f.mark()
        f.player(PlayerKind.PLAYING)
        assertEquals(listOf("AskLocalPromotion"), f.since(m3))
        assertTrue(r.problems.toString(), r.problems.isEmpty())
        assertTrue(f.problems.toString(), f.problems.isEmpty())
    }

    @Test
    fun forcedRelease() {
        val r = NoticeRig()
        r.toPlaying()
        val id = r.v.faceId
        val m = r.mark()
        r.block(Block.SIGNED_OUT)
        r.settle()
        // Fixture: the final exit order.
        assertEquals(listOf("StopForeground", "Release", "Cancel", "StopSelf", "RefreshLine"), r.since(m))
        assertEquals(Command.Cancel(id), r.sent.filterIsInstance<Command.Cancel>().last())
        assertEquals(listOf(1), r.stopped)
        r.checkSettled("after sign-out")
        // A release that fails is debt: the car waits for it.
        val f = NoticeRig()
        f.toPlaying()
        f.block(Block.LINK_OFF)
        f.ack() // stopForeground
        f.ack(Result.FAILED) // release
        f.settle()
        assertEquals(Mode.LINE, f.v.mode)
        assertEquals(1, f.v.debt.size)
        assertEquals(0, f.refusals)
        val ticket = f.send(Event.Car(CarEdge.CONNECT)) as Reply.CarTicket
        assertTrue(!ticket.admitted)
        assertEquals("Release", f.names.last())
        f.ack(Result.FAILED)
        assertEquals(0, f.admitted)
        f.send(Event.Car(CarEdge.REPLY, f.v.car, false)) // a trusted disconnection
        f.send(Event.Car(CarEdge.CONNECT))
        f.ack()
        assertEquals(1, f.admitted)
        assertEquals(emptySet<Int>(), f.tokens)
        // A car on a PC face: the face ends before the car is admitted.
        val c = NoticeRig()
        c.toPlaying()
        val t = c.send(Event.Car(CarEdge.CONNECT)) as Reply.CarTicket
        assertTrue(!t.admitted)
        assertEquals(0, c.admitted)
        c.settle()
        assertEquals(1, c.admitted)
        for (x in listOf(r, f, c)) assertTrue(x.problems.toString(), x.problems.isEmpty())
    }

    @Test
    fun fenceAndUnplug() {
        val r = NoticeRig()
        r.ready()
        // Each cut before sampling, during native work, after publication.
        r.block(Block.LINK_OFF)
        assertEquals(Reply.Refused(Why.BLOCKED), r.playing())
        val stampedBlocked = r.stamp()
        r.block(Block.LINK_OFF, false)
        assertEquals(Reply.Ignored, r.turnWith(stampedBlocked, TurnKind.UPDATE)) // unblock with an old turn outstanding
        val inWork = r.stamp()
        r.block(Block.RECENTS)
        r.block(Block.RECENTS, false)
        assertEquals(Reply.Ignored, r.turnWith(inWork, TurnKind.UPDATE))
        val older = r.stamp()
        val newer = r.stamp()
        assertEquals(Reply.Accepted, r.turnWith(newer, TurnKind.UPDATE))
        assertEquals(Reply.Ignored, r.turnWith(older, TurnKind.UPDATE)) // only newer turns
        r.settle()
        r.block(Block.DRIVER) // after publication
        r.settle()
        assertEquals(Mode.LINE, r.v.mode)
        r.block(Block.DRIVER, false)
        val beforeDoor = r.stamp()
        r.send(Event.Door(9))
        assertEquals(Reply.Ignored, r.turnWith(beforeDoor, TurnKind.UPDATE))
        val beforeRestart = r.stamp()
        r.send(Event.Destroy); r.boot(2); r.block(Block.UNKNOWN, false); r.send(Event.Visible(true))
        assertEquals(Reply.Ignored, r.turnWith(beforeRestart.copy(epoch = r.v.epoch), TurnKind.UPDATE))
        // Car: admission blocks at once; an edge alone is not trusted; an old reply after unplug/replug is ignored.
        val query = r.send(Event.Car(CarEdge.QUERY)) as Reply.CarTicket
        r.send(Event.Car(CarEdge.CONNECT))
        assertEquals(Reply.Refused(Why.BLOCKED), r.playing())
        val m = r.mark()
        r.send(Event.Car(CarEdge.DISCONNECT))
        assertEquals(listOf("ReadCar"), r.since(m))
        r.send(Event.Car(CarEdge.CONNECT))
        assertEquals(Reply.Ignored, r.send(Event.Car(CarEdge.REPLY, query.gen, false)))
        assertTrue(Block.CAR in r.v.blocks)
        val m2 = r.mark()
        r.send(Event.Car(CarEdge.REPLY, r.v.car, null)) // unreadable: read again
        assertEquals(listOf("ReadCar"), r.since(m2))
        r.send(Event.Car(CarEdge.REPLY, r.v.car, false))
        assertEquals(listOf("ReadCar", "WakeTurn"), r.since(m2))
        assertTrue(Block.CAR !in r.v.blocks)
        r.send(Event.Car(CarEdge.REPLY, r.v.car, false)) // false -> false still wakes a turn
        assertEquals("WakeTurn", r.names.last())
        assertEquals(Reply.Accepted, r.playing())
        r.settle()
        // A deadline that elapsed in the dark is the host's end, checked on the first executable turn.
        r.turn(TurnKind.UPDATE, dark = true)
        r.settle()
        assertEquals(Mode.LINE, r.v.mode)
        assertTrue(r.problems.toString(), r.problems.isEmpty())
    }

    @Test
    fun lateDemotionId() {
        val r = NoticeRig()
        r.toPlaying()
        assertEquals(FIRST, r.v.faceId)
        val firstEra = r.v.era
        var m = r.mark()
        r.paused(); r.settle()
        assertEquals(listOf("Promote:paused", "Release", "Cancel"), r.since(m))
        assertEquals(Command.Cancel(FIRST), r.sent.last())
        m = r.mark()
        r.playing(); r.settle()
        assertEquals(listOf("MakeToken", "Promote:playing", "Cancel"), r.since(m))
        assertEquals(Command.Cancel(PAUSED), r.sent.last())
        val second = r.v.faceId
        assertTrue(second >= RANGE)
        // The old token's late demotion and cover land after the new commit: consumed, nothing written.
        assertEquals(Reply.Consume, r.manager(ManagerKind.DETACH, firstEra))
        assertEquals(Reply.Consume, r.manager(ManagerKind.POST, firstEra))
        assertEquals(second, r.fg)
        r.paused(); r.settle(); r.playing(); r.settle()
        val third = r.v.faceId
        assertTrue(third > second)
        // After handback to the line the old continuations stay retired.
        r.block(Block.LINK_OFF); r.settle()
        assertEquals(Reply.Consume, r.manager(ManagerKind.PROMOTE, firstEra))
        // Q1: a new instance starts at 1002 again; within an instance ids only rise.
        r.send(Event.Destroy); r.boot(2); r.block(Block.UNKNOWN, false); r.send(Event.Visible(true))
        r.playing(); r.settle()
        assertEquals(FIRST, r.v.faceId)
        r.paused(); r.settle(); r.playing(); r.settle()
        assertTrue(r.v.faceId >= RANGE && r.v.faceId != third)
        // Without a reserved range a resume is a refused entry and keeps the verified 1003.
        val n = NoticeRig(autoIds = false)
        n.toPlaying(); n.paused(); n.settle()
        m = n.mark()
        n.playing()
        assertEquals(listOf("Refused", "Render"), n.since(m).filter { it != "ReserveIds" })
        assertEquals(Mode.PAUSED, n.v.mode)
        n.send(Event.Ids(RANGE, RANGE + 4))
        n.playing(); n.settle()
        assertEquals(RANGE, n.v.faceId)
        for (x in listOf(r, n)) assertTrue(x.problems.toString(), x.problems.isEmpty())
    }

    @Test
    fun oldActionDeleteCover() {
        val r = NoticeRig()
        r.toPlaying()
        val oldGen = r.v.gen
        r.paused(); r.settle()
        val m = r.mark()
        assertEquals(Reply.Ignored, r.card(CardKind.PRESS, gen = oldGen, ctl = Ctl.PAUSE))
        assertEquals(Reply.Ignored, r.card(CardKind.DELETE, gen = oldGen))
        assertEquals(Reply.Consume, r.manager(ManagerKind.COVER))
        assertEquals(emptyList<String>(), r.since(m))
        assertEquals(Mode.PAUSED, r.v.mode)
        // Play on the paused face goes once to the PC; after the swap the old Play is stale.
        val pausedGen = r.v.gen
        assertEquals(Reply.Accepted, r.card(CardKind.PRESS, ctl = Ctl.PLAY))
        assertEquals(Command.Control(Ctl.PLAY, r.entry), r.sent.last())
        r.playing(); r.settle()
        assertEquals(Reply.Ignored, r.card(CardKind.PRESS, gen = pausedGen, ctl = Ctl.PLAY))
        // Across a restart, the old instance's intents are stale.
        val oldInstance = r.v.instance
        val restartGen = r.v.gen
        r.send(Event.Destroy); r.boot(5); r.block(Block.UNKNOWN, false); r.send(Event.Visible(true))
        r.paused(); r.settle()
        assertEquals(Reply.Ignored, r.card(CardKind.PRESS, gen = restartGen, ctl = Ctl.PLAY, inst = oldInstance))
        assertEquals(Reply.Ignored, r.card(CardKind.DELETE, gen = r.v.gen, inst = oldInstance))
        assertEquals(Mode.PAUSED, r.v.mode)
        // A current delete is a dismissal: the follow ends and stays blocked until reopen.
        r.card(CardKind.DELETE)
        r.settle()
        assertEquals(Mode.LINE, r.v.mode)
        assertEquals(Reply.Refused(Why.BLOCKED), r.paused())
        r.block(Block.DISMISSED, false)
        assertEquals(Reply.Accepted, r.paused())
        r.settle()
        assertTrue(r.problems.toString(), r.problems.isEmpty())
    }

    @Test
    fun previewRefusal() {
        val r = NoticeRig()
        r.toPlaying()
        var m = r.mark()
        r.card(CardKind.REFUSAL, ctl = Ctl.NEXT)
        assertEquals(listOf("StartTimer", "Render"), r.since(m))
        assertEquals(Ctl.NEXT, (r.sent.last() as Command.Render).face.refusal)
        // A refusal during the swap is kept for the new face.
        r.paused()
        r.card(CardKind.REFUSAL, ctl = Ctl.PLAY)
        r.settle()
        assertEquals(Ctl.PLAY, r.v.face?.refusal)
        // Its 10 s end clears it.
        m = r.mark()
        r.fire("refusal")
        assertEquals(listOf("Render"), r.since(m))
        assertEquals(null, r.v.face?.refusal)
        // A changed song retires the refusal and its timer.
        r.card(CardKind.REFUSAL)
        val ticket = r.tickets.getValue("refusal")
        r.song = "song-2"
        r.paused()
        assertEquals(null, r.v.face?.refusal)
        assertEquals(Reply.Ignored, r.send(Event.Timer(ticket)))
        // An old song's refusal is ignored.
        assertEquals(Reply.Ignored, r.card(CardKind.REFUSAL, key = "song-1"))
        // A duplicate recording (same song, a new occurrence) retires it too.
        r.card(CardKind.REFUSAL)
        r.occurrence = 2
        r.paused()
        assertEquals(null, r.v.face?.refusal)
        // An id-less preview is keyed by title and artist.
        r.song = "Made-up Title|Made-up Artist"
        r.paused()
        r.card(CardKind.REFUSAL)
        assertEquals(Ctl.NEXT, r.v.face?.refusal)
        r.song = "Made-up Title (live)|Made-up Artist"
        r.paused()
        assertEquals(null, r.v.face?.refusal)
        // During a takeover there is no PC face to refuse on.
        r.ask(); r.settle()
        assertEquals(Reply.Ignored, r.card(CardKind.REFUSAL))
        assertEquals(null, r.v.face?.refusal)
        assertTrue(r.problems.toString(), r.problems.isEmpty())
    }

    @Test
    fun failedWriteAndRestart() {
        // The entry's self-start is refused: reported once, back to the line, inhibited until a visible edge.
        val a = NoticeRig()
        a.ready()
        a.playing()
        val m = a.mark()
        a.ack(Result.FAILED)
        a.settle()
        assertEquals(listOf("Refused", "RefreshLine"), a.since(m))
        assertEquals(Mode.LINE, a.v.mode)
        assertEquals(Reply.Refused(Why.INHIBITED), a.playing())
        a.send(Event.Visible(true))
        assertEquals(Reply.Refused(Why.INHIBITED), a.playing()) // not an edge
        a.send(Event.Visible(false)); a.send(Event.Visible(true))
        assertEquals(Reply.Accepted, a.playing())
        a.settle()
        // The entry's promotion is refused: the provisional token is disposed.
        val b = NoticeRig()
        b.ready(); b.playing(); b.ack(); b.ack()
        b.ack(Result.FAILED)
        b.settle()
        assertEquals(Mode.LINE, b.v.mode)
        assertEquals(emptySet<Int>(), b.tokens)
        assertEquals(1, b.refusals)
        // A failed resume keeps the verified 1003 and releases the new token.
        val c = NoticeRig()
        c.toPaused(); c.playing(); c.ack()
        c.ack(Result.FAILED)
        c.settle()
        assertEquals(Mode.PAUSED, c.v.mode)
        assertEquals(PAUSED, c.fg)
        assertEquals(emptySet<Int>(), c.tokens)
        assertEquals(Reply.Accepted, c.playing()) // the next turn tries again
        c.settle()
        assertEquals(Mode.PLAYING, c.v.mode)
        // A failed pause ends the stale Playing.
        val d = NoticeRig()
        d.toPlaying(); d.paused()
        d.ack(Result.FAILED)
        d.settle()
        assertEquals(Mode.LINE, d.v.mode)
        // A refused takeover denies local play and keeps the PC face.
        val e = NoticeRig()
        e.toPlaying(); e.ask()
        val m2 = e.mark()
        e.ack(Result.FAILED)
        e.settle()
        assertEquals(listOf("Refused", "Deny"), e.since(m2).take(2))
        assertEquals(Mode.PLAYING, e.v.mode)
        // Destroy and recreate before a receipt: the old receipt, timer and card are stale.
        val f = NoticeRig()
        f.toPlaying(); f.paused()
        val inFlight = f.awaiting!!
        val oldTimer = 1
        val oldGen = f.v.gen
        val m3 = f.mark()
        f.send(Event.Destroy)
        assertEquals(listOf("Release"), f.since(m3))
        f.boot(2); f.block(Block.UNKNOWN, false); f.send(Event.Visible(true))
        assertEquals(Reply.Ignored, f.send(Event.Receipt(inFlight.n, Result.OK, true)))
        assertEquals(Reply.Ignored, f.send(Event.Timer(oldTimer)))
        assertEquals(Reply.Ignored, f.card(CardKind.PRESS, gen = oldGen, inst = 1))
        assertEquals(Mode.LINE, f.v.mode)
        assertEquals(Reply.Accepted, f.playing())
        f.settle()
        assertEquals(FIRST, f.v.faceId)
        // A receipt that finds the grant gone ends without a stopForeground.
        val g = NoticeRig()
        g.toPlaying(); g.paused()
        val m4 = g.mark()
        g.ack(Result.LOST)
        g.settle()
        assertTrue("StopForeground" !in g.since(m4))
        assertEquals(Mode.LINE, g.v.mode)
        for (x in listOf(a, b, c, d, e, f, g)) assertTrue(x.problems.toString(), x.problems.isEmpty())
        assertNotEquals(0, a.refusals)
    }
}
