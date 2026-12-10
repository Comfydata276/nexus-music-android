package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.playback.Notice.*
import org.medianexus.music.playback.Notice.Companion.LOCAL_ID
import org.medianexus.music.playback.Notice.Companion.PAUSED_ID
import kotlin.random.Random

/**
 * The owner against the oracles: the exact physical steps for every reachable change of face,
 * the legality of every issued effect for the face shown and the face wanted, bounded exhaustive
 * interleavings around each call, and seeded long walks that print their seed and shrink.
 */
class PlaybackNoticeOwnerTest {
    // ---- shared setups ---------------------------------------------------------------------

    private fun pcPlaying(rig: NoticeRig) = rig.also { it.boot(); it.turn(Play.PLAYING, it.look(40)).settle() }
    private fun pcPaused(rig: NoticeRig) = pcPlaying(rig).also { it.turn(Play.PAUSED, it.look(40)).settle() }
    private fun linePlaying(rig: NoticeRig) = rig.also { it.boot(); it.send(Ask(1, "ada")); it.settle() }

    private fun physical(e: Effect): String? = when (e) {
        is StartSelf -> "start"
        is MakeToken -> "token"
        is Promote -> "promote ${e.role}" + if (e.role == Role.PLAYING) "" else " ${e.id}"
        is Render -> "render"
        is Release -> "release"
        is Cancel -> "cancel ${if (e.id == LOCAL_ID || e.id == PAUSED_ID || e.id == 1002) e.id else "pc"}"
        is StopFg -> "stop"
        is StopSelf -> "stopSelf"
        else -> null
    }

    private fun stepsOf(rig: NoticeRig, from: Int) = rig.effects.drop(from).mapNotNull { physical(it) }

    /** Independent statement of which effects each (face shown, face wanted) pair may issue. */
    private fun allowed(shown: Role, want: Role, e: Effect): Boolean {
        val owner = shown == Role.BRIDGE || shown == Role.PLAYING || shown == Role.PAUSED
        return when (e) {
            is Promote -> e.role == want && shown != want && !(want == Role.BRIDGE && shown == Role.LINE)
            is MakeToken -> want == Role.PLAYING && shown != Role.PLAYING
            is StopFg -> want == Role.NOTHING && owner
            is Render -> shown == want && (want == Role.PLAYING || want == Role.PAUSED)
            is StartSelf -> want == Role.PLAYING || want == Role.PAUSED || want == Role.BRIDGE
            is Admit -> !e.ok || want == Role.LINE || (want == Role.BRIDGE && (shown == Role.BRIDGE || shown == Role.LINE))
            is Evaluate -> want == Role.BRIDGE && (shown == Role.BRIDGE || shown == Role.LINE)
            is Control -> shown == want && (want == Role.PLAYING || want == Role.PAUSED)
            is StopSelf -> want == Role.NOTHING
            else -> true
        }
    }

    private fun audit(rig: NoticeRig, seen: MutableSet<Pair<Role, Role>>) {
        for ((shown, want, e) in rig.issued) {
            seen += shown to want
            if (!allowed(shown, want, e)) rig.violations += "$e issued while showing $shown and wanting $want"
        }
    }

    // ---- exact steps per change of face -------------------------------------------------------

    private class Change(val name: String, val from: (NoticeRig) -> Unit, val to: (NoticeRig) -> Unit, val steps: List<String>)

    private val changes = listOf(
        Change("nothing to playing", { it.boot() }, { it.turn(Play.PLAYING, it.look(40)) }, listOf("start", "token", "promote PLAYING")),
        Change("nothing to paused", { it.boot() }, { it.turn(Play.PAUSED, it.look(40)) }, listOf("start", "promote PAUSED 1003")),
        Change("playing to paused", ::pcPlaying, { it.turn(Play.PAUSED, it.look(40)) }, listOf("promote PAUSED 1003", "release", "cancel 1002")),
        Change("paused to playing", ::pcPaused, { it.turn(Play.PLAYING, it.look(40)) }, listOf("token", "promote PLAYING", "cancel 1003")),
        Change("playing refresh", ::pcPlaying, { it.turn(Play.PLAYING, it.look(40, content = 2)) }, listOf("render")),
        Change("paused refresh", ::pcPaused, { it.turn(Play.PAUSED, it.look(40, content = 2)) }, listOf("render")),
        Change("playing to bridge", ::pcPlaying, { it.send(Ask(1, "ada")) }, listOf("promote BRIDGE 1001", "release", "cancel 1002")),
        Change("paused to bridge", ::pcPaused, { it.send(Ask(1, "ada")) }, listOf("promote BRIDGE 1001", "cancel 1003")),
        Change("playing to nothing", ::pcPlaying, { it.turn(Play.END, it.look(40)) }, listOf("stop", "release", "cancel 1002", "stopSelf")),
        Change("paused to nothing", ::pcPaused, { it.turn(Play.END, it.look(40)) }, listOf("stop", "cancel 1003", "stopSelf")),
        Change(
            "bridge to playing",
            { pcPlaying(it); it.here(1); it.settle() },
            { it.advance(Notice.FIRST_START_MS) },
            listOf("token", "promote PLAYING", "cancel 1001"),
        ),
        Change(
            "bridge to paused",
            { pcPaused(it); it.here(1); it.settle() },
            { it.advance(Notice.FIRST_START_MS) },
            listOf("promote PAUSED 1003", "cancel 1001"),
        ),
        Change(
            "bridge to nothing",
            { pcPlaying(it); it.autoPlay = false; it.send(Ask(1, "ada")); it.settle(); it.turn(Play.END, it.look(40)).settle() },
            { it.send(Ended(1)) },
            listOf("stop", "cancel 1001", "stopSelf"),
        ),
        Change("bridge to line", { pcPlaying(it); it.autoPlay = false; it.send(Ask(1, "ada")); it.settle() }, { it.send(PlayerObserved(1, true)) }, listOf()),
        Change("nothing to line", { it.boot() }, { it.send(Ask(1, "ada")) }, listOf()),
        Change("line to transfer reserve", ::linePlaying, { it.send(Away(5, 1, it.beginTurn(), 7)) }, listOf("start")),
        Change(
            "transfer reserve to playing",
            { linePlaying(it); val s = it.beginTurn(); it.send(Away(5, 1, s, 7)); it.settle(); it.send(PlayerObserved(1, false)); it.send(Relinquished(5)); it.settle() },
            { it.send(TurnDone(1, Play.PLAYING, it.look(40), it.now + 600_000)) },
            listOf("token", "promote PLAYING", "cancel 1001"),
        ),
    )

    @Test
    fun everyReachableChangeOfFaceTakesItsExactSteps() {
        for (c in changes) {
            val rig = NoticeRig()
            c.from(rig)
            rig.settle()
            val mark = rig.effects.size
            c.to(rig)
            rig.settle()
            assertEquals(c.name, c.steps, stepsOf(rig, mark))
            audit(rig, mutableSetOf())
            rig.assertClean()
        }
    }

    // ---- bounded exhaustive interleavings around each call and receipt -----------------------

    private class Base(val name: String, val setup: (NoticeRig) -> Unit, val act: (NoticeRig) -> Unit)

    private val bases = listOf(
        Base("entry", { it.boot() }, { it.turn(Play.PLAYING, it.look(40)) }),
        Base("pause", ::pcPlaying, { it.turn(Play.PAUSED, it.look(40)) }),
        Base("resume", ::pcPaused, { it.turn(Play.PLAYING, it.look(41)) }),
        Base("takeover", ::pcPlaying, { it.send(Ask(1, "ada")) }),
        Base("exit", ::pcPlaying, { it.turn(Play.END, it.look(40)) }),
        Base("here", ::pcPlaying, { it.here(1) }),
        Base("transfer", ::linePlaying, {
            val s = it.beginTurn()
            it.send(Away(5, 1, s, 7)); it.deliverAll()
            it.send(PlayerObserved(1, false)); it.send(Relinquished(5))
            it.send(TurnDone(s, Play.PLAYING, it.look(40), it.now + 600_000))
        }),
    )

    private fun turn(seq: Int, play: Play, entry: Int, aim: Int = 7) =
        listOf(TurnBegun(seq), TurnDone(seq, play, Look(entry, aim, 1, setOf(Action.PAUSE, Action.NEXT)), 1_600_000L))

    private val disruptions: List<Pair<String, List<Input>>> = listOf(
        "ask" to listOf(Ask(9, "ada")),
        "end1" to listOf(Ended(1)),
        "end9" to listOf(Ended(9)),
        "linkOff" to listOf(Blocked(Block.LINK_OFF, true)),
        "linkOn" to listOf(Blocked(Block.LINK_OFF, false)),
        "car" to listOf(CarEdge(true), CarConnect(4)),
        "unplug" to listOf(CarEdge(false)),
        "signOut" to listOf(Account(null)),
        "dark" to listOf(Visible(false)),
        "here" to listOf(TurnBegun(150), Here(150, 9)),
        "stopPlayer" to listOf(PlayerObserved(1, false)),
        "destroy" to listOf(Destroyed(7), Attached(8)),
        "turnPaused" to turn(101, Play.PAUSED, 41),
        "turnPlaying" to turn(102, Play.PLAYING, 42),
        "turnEnd" to turn(103, Play.END, 42),
        "otherPc" to turn(104, Play.PLAYING, 43, aim = 8),
    )

    private fun runBase(b: Base, at: Int?, inputs: List<Input>, after: Boolean): NoticeRig {
        val rig = NoticeRig()
        b.setup(rig)
        rig.settle()
        if (at != null) rig.atEffect(rig.effects.size + at, inputs, after)
        b.act(rig)
        rig.settle()
        rig.advance(700_001L).settle()
        return rig
    }

    @Test
    fun everyShortHistoryAroundEveryCallKeepsTheObligations() {
        val seen = mutableSetOf<Pair<Role, Role>>()
        var runs = 0
        val seqs = disruptions.map { listOf(it) } + disruptions.flatMap { a -> disruptions.map { b -> listOf(a, b) } }
        for (b in bases) {
            val plain = runBase(b, null, emptyList(), false)
            plain.assertClean()
            val calls = plain.effects.size - NoticeRig().also { b.setup(it); it.settle() }.effects.size
            for (k in 0 until calls) for (after in listOf(false, true)) for (seq in seqs) {
                val rig = runBase(b, k, seq.flatMap { it.second }, after)
                audit(rig, seen)
                runs++
                if (rig.violations.isNotEmpty()) {
                    throw AssertionError("${b.name} at call $k ${if (after) "after" else "before"} its side effect with ${seq.map { it.first }}:\n" +
                        rig.violations.joinToString("\n") + "\n--- trace ---\n" + rig.trace.joinToString("\n"))
                }
            }
        }
        println("interleavings: $runs runs; shown x wanted reached: ${seen.sortedBy { it.toString() }}")
        assertTrue(runs > 10_000)
        assertTrue(seen.containsAll(REACHED))
        assertTrue(seen.none { it in UNREACHABLE })
    }

    // ---- seeded long walks -------------------------------------------------------------------

    private sealed interface Move
    private data class Send(val inputs: List<Input>) : Move
    private data class TurnRel(val seq: Int, val play: Play, val entry: Int, val ms: Long, val aim: Int = 7) : Move
    private data class AwayRel(val ticket: Int, val source: Int, val dest: Int) : Move
    private data class HereRel(val seq: Int, val ticket: Int) : Move
    private data class PressRel(val id: Int, val action: Action, val entry: Int, val stale: Boolean) : Move
    private data object DeliverOne : Move
    private data class Tick(val ms: Long) : Move
    private data class Arm(val kind: Fault, val target: String) : Move
    private data object Demote : Move

    /** Physical calls and Media3's own work can fail or vanish, and since step 1c a caller reply can go undelivered. */
    private val targets = listOf(
        "Promote", "Release", "Cancel", "StopFg", "MakeToken", "Render", "StartSelf", "Evaluate",
        "Admit", "CarReply", "Control", "Fail", "Permit", "Answer", "Revoke", "Retire", "StopSelf",
    )

    private fun walk(seed: Long, length: Int): List<Move> {
        val r = Random(seed)
        var gen = 0
        var seq = 0
        var inst = 7
        var car = 0
        var carGen = 0
        var query = 1
        var press = 0
        var ticket = 0
        var here = 0
        val moves = mutableListOf<Move>()
        repeat(length) {
            moves += when (r.nextInt(24)) {
                0, 1, 2 -> TurnRel(++seq, Play.entries[r.nextInt(3)], 40 + r.nextInt(3), listOf(5_000L, 600_000L)[r.nextInt(2)], if (r.nextInt(5) == 0) 8 else 7)
                3, 4 -> Send(listOf(Ask(++gen, "ada", online = r.nextBoolean())))
                5 -> Send(listOf(Ended(gen)))
                6 -> HereRel(++seq, if (here > 0 && r.nextBoolean()) here else ++here)
                7 -> Send(listOf(PlayerObserved(gen, r.nextBoolean())))
                8 -> Send(listOf(Blocked(listOf(Block.LINK_OFF, Block.OFFLINE, Block.DRIVER)[r.nextInt(3)], r.nextBoolean())))
                9 -> Send(listOf(Account(if (r.nextInt(3) == 0) null else "ada")))
                10 -> { carGen++; Send(listOf(CarEdge(r.nextBoolean()))) }
                11 -> Send(listOf(CarConnect(++car)))
                12 -> { query++; Send(listOf(CarQuery(query), CarRead(carGen, query - r.nextInt(2), if (r.nextInt(4) == 0) null else r.nextBoolean()))) }
                13 -> Send(listOf(Visible(r.nextBoolean())))
                14 -> { inst++; Send(listOf(Destroyed(inst - 1), Attached(inst))) }
                15 -> AwayRel(++ticket, gen, if (r.nextInt(4) == 0) 8 else 7)
                16 -> Send(listOf(Relinquished(ticket)))
                17 -> PressRel(++press, Action.entries[r.nextInt(4)], 40 + r.nextInt(3), r.nextInt(3) == 0)
                18, 19 -> DeliverOne
                20 -> Tick(listOf(1L, 500L, 1_000L, 3_000L, 7_000L, 10_000L)[r.nextInt(6)])
                21 -> Arm(Fault.entries[r.nextInt(Fault.entries.size)], targets[r.nextInt(targets.size)])
                22 -> Demote
                else -> DeliverOne
            }
        }
        return moves
    }

    private fun play(moves: List<Move>, seen: MutableSet<Pair<Role, Role>>? = null): NoticeRig {
        val rig = NoticeRig()
        rig.boot()
        var lastSeq = 0
        for (m in moves) when (m) {
            is Send -> m.inputs.forEach { rig.send(it) }
            is TurnRel -> {
                lastSeq = m.seq
                rig.send(TurnBegun(m.seq))
                rig.send(TurnDone(m.seq, m.play, rig.look(m.entry).copy(aim = m.aim), rig.now + m.ms))
            }
            is AwayRel -> rig.send(Away(m.ticket, m.source, lastSeq, m.dest))
            is HereRel -> { lastSeq = m.seq; rig.send(TurnBegun(m.seq)); rig.send(Here(m.seq, m.ticket)) }
            is PressRel -> if (m.stale) {
                // A tap on an older card: another service life or an earlier face.
                rig.send(Pressed(m.id, m.action, m.entry, 7, (rig.instance ?: 0) - 1, (rig.fg?.let { rig.rows[it]?.face } ?: 0) - 1))
            } else rig.press(m.id, m.action, m.entry)
            DeliverOne -> rig.deliverNext()
            is Tick -> rig.advance(m.ms)
            is Arm -> rig.faults += NoticeFault("walk ${m.kind}", m.kind, emptyList(), 1) { it::class.simpleName == m.target }
            Demote -> rig.demoteLate(rig.fg ?: 1002)
        }
        rig.settle()
        rig.advance(700_001L).settle()
        seen?.let { audit(rig, it) }
        return rig
    }

    private fun shrink(moves: List<Move>): List<Move> {
        var best = moves
        var changed = true
        while (changed) {
            changed = false
            var i = best.size - 1
            while (i >= 0) {
                val candidate = best.filterIndexed { j, _ -> j != i }
                if (play(candidate, mutableSetOf()).violations.isNotEmpty()) { best = candidate; changed = true }
                i--
            }
        }
        return best
    }

    @Test
    fun seededLongWalksKeepTheObligations() {
        val seen = mutableSetOf<Pair<Role, Role>>()
        val base = System.getProperty("noticeSeed")?.toLong() ?: 1L
        val walks = 1_500
        for (seed in base until base + walks) {
            val moves = walk(seed, 160)
            val rig = play(moves, seen)
            if (rig.violations.isNotEmpty()) {
                val small = shrink(moves)
                val again = play(small, mutableSetOf())
                throw AssertionError("seed $seed fails; shortest history (${small.size} moves):\n" + small.joinToString("\n") +
                    "\n--- violations ---\n" + again.violations.joinToString("\n") + "\n--- trace ---\n" + again.trace.joinToString("\n"))
            }
        }
        println("walks: $walks seeds from $base; shown x wanted reached: ${seen.sortedBy { it.toString() }}")
        assertTrue(seen.containsAll(REACHED))
        assertTrue(seen.none { it in UNREACHABLE })
    }

    private companion object {
        /** Every pair of face shown and face wanted the step rule must handle (21 of 25). */
        val REACHED: Set<Pair<Role, Role>> = setOf(
            Role.NOTHING to Role.NOTHING, Role.NOTHING to Role.LINE, Role.NOTHING to Role.BRIDGE,
            Role.NOTHING to Role.PLAYING, Role.NOTHING to Role.PAUSED,
            Role.LINE to Role.LINE, Role.LINE to Role.BRIDGE, Role.LINE to Role.PLAYING, Role.LINE to Role.PAUSED,
            Role.BRIDGE to Role.NOTHING, Role.BRIDGE to Role.BRIDGE, Role.BRIDGE to Role.PLAYING, Role.BRIDGE to Role.PAUSED,
            Role.PLAYING to Role.NOTHING, Role.PLAYING to Role.BRIDGE, Role.PLAYING to Role.PLAYING, Role.PLAYING to Role.PAUSED,
            Role.PAUSED to Role.NOTHING, Role.PAUSED to Role.BRIDGE, Role.PAUSED to Role.PLAYING, Role.PAUSED to Role.PAUSED,
        )

        /**
         * Unreachable by construction: Line is wanted only for a choice the line verifiably holds (set by
         * an ordinary request, which cannot arrive while the owner holds foreground, or by a handback,
         * which leaves the line holding it) or when the line already shows its card.
         */
        val UNREACHABLE: Set<Pair<Role, Role>> = setOf(
            Role.LINE to Role.NOTHING, Role.BRIDGE to Role.LINE, Role.PLAYING to Role.LINE, Role.PAUSED to Role.LINE,
        )
    }
}
