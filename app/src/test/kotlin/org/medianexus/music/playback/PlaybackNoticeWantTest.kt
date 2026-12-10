package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Test
import org.medianexus.music.playback.Notice.*

/**
 * Oracle (a): the reshape's wanted-face table, first match wins, written from the spec text
 * ("The full wanted-face table") before the owner existed. Every guard has its own classes,
 * deadlines are tried at equality (expired) and one millisecond before (live). Step 1c adds a
 * "here" whose turn fence is stale, a host from a PC other than the transfer's destination, and
 * the rule that a "here" needs current authority like any grant.
 */
class PlaybackNoticeWantTest {
    private val now = 100_000L
    private val look = Look(entry = 40, aim = 9, content = 3, controls = setOf(Action.PAUSE, Action.NEXT))

    private enum class C { DETACHED, VISIBLE, DARK }
    private enum class B { CLEAR, LINK_OFF, CAR }
    private enum class L { NONE, HANDED, BRIDGED, HERE_LIVE, HERE_AT_DEADLINE, HERE_OLD_FENCE, ENDED, OLD_ACCOUNT, OFFLINE_ONLINE, BRIDGE_REFUSED }
    private enum class H { NONE, PLAYING, PAUSED, OTHER_PC, AT_DEADLINE, STALE_STAMP, BELOW_FLOOR }
    private enum class T { NONE, ALIVE, RELINQUISHED, AT_DEADLINE, STALE_STAMP }

    private val fresh = Stamp(instance = 7, account = "ada", door = 1, epoch = 5, allowed = true, carGen = 2, carChange = 3)

    private fun facts(c: C, b: B, fg: Role, refused: Boolean, l: L, h: H, t: T): Facts {
        val elig = Elig(
            account = "ada", door = 1, epoch = if (b == B.LINK_OFF) 6 else 5,
            blocks = if (b == B.LINK_OFF) setOf(Block.LINK_OFF) else emptySet(),
            accountRev = 4, offlineRev = 2,
        )
        val car = if (b == B.CAR) Car(gen = 3, offGen = 1, seen = Seen.PRESENT, change = 4) else Car(gen = 2, offGen = 1, seen = Seen.ABSENT, change = 3)
        val ctx = when (c) {
            C.DETACHED -> Ctx(instance = null, visible = true, serial = 2)
            C.VISIBLE -> Ctx(instance = 7, visible = true, serial = 2)
            C.DARK -> Ctx(instance = 7, visible = false, serial = 2)
        }
        val local = when (l) {
            L.NONE -> null
            L.HANDED, L.BRIDGED, L.BRIDGE_REFUSED -> Local(11, "ada", false, 4, 2, bridged = l != L.HANDED)
            L.HERE_LIVE -> Local(0, "ada", false, 4, 2, bridged = true, until = now + 1, fence = fresh, here = 3)
            L.HERE_AT_DEADLINE -> Local(0, "ada", false, 4, 2, bridged = true, until = now, fence = fresh, here = 3)
            L.HERE_OLD_FENCE -> Local(0, "ada", false, 4, 2, bridged = true, until = now + 1, fence = fresh.copy(epoch = 4), here = 3)
            L.ENDED -> Local(11, "ada", false, 4, 2, bridged = true, ended = true)
            L.OLD_ACCOUNT -> Local(11, "ada", false, 3, 2, bridged = true)
            L.OFFLINE_ONLINE -> Local(11, "ada", true, 4, 1, bridged = true)
        }
        val host = when (h) {
            H.NONE -> null
            H.PLAYING -> Host(20, fresh, Play.PLAYING, look, now + 1)
            H.PAUSED -> Host(20, fresh, Play.PAUSED, look, now + 1)
            H.OTHER_PC -> Host(20, fresh, Play.PLAYING, look.copy(aim = 8), now + 1)
            H.AT_DEADLINE -> Host(20, fresh, Play.PLAYING, look, now)
            H.STALE_STAMP -> Host(20, fresh.copy(epoch = 4), Play.PLAYING, look, now + 1)
            H.BELOW_FLOOR -> Host(15, fresh, Play.PLAYING, look, now + 1)
        }
        val transfer = when (t) {
            T.NONE -> null
            T.ALIVE -> Transfer(5, 11, 19, 9, fresh, now + 1)
            T.RELINQUISHED -> Transfer(5, 11, 19, 9, fresh, now + 1, relinquished = true)
            T.AT_DEADLINE -> Transfer(5, 11, 19, 9, fresh, now, relinquished = true)
            T.STALE_STAMP -> Transfer(5, 11, 19, 9, fresh.copy(door = 0), now + 1, relinquished = true)
        }
        val standing = Standing(
            fg = fg,
            lineGen = if (l == L.HANDED) 11 else null,
            floor = 16,
            refusedSerial = if (refused) 2 else 1,
            lost = if (l == L.BRIDGE_REFUSED) 11 else null,
        )
        return Facts(ctx, elig, car, Turns(seq = 20, host = host), local, null, transfer, null, standing)
    }

    /** The spec table, restated over the classes. */
    private fun oracle(c: C, b: B, fg: Role, refused: Boolean, l: L, h: H, t: T): Want {
        if (c == C.DETACHED) return Want(Role.NOTHING)
        val clear = b == B.CLEAR
        val sourceGone = t == T.RELINQUISHED || t == T.AT_DEADLINE || t == T.STALE_STAMP
        // A "here" is stamped with its turn's fence: any blocker or car change withdraws it.
        val here = l == L.HERE_LIVE && clear
        val local = (l in setOf(L.HANDED, L.BRIDGED) && !sourceGone) || here
        val host = clear && h in setOf(H.PLAYING, H.PAUSED, H.OTHER_PC)
        // A transfer whose source lost its bridge is given up; only its destination PC confirms it.
        val transfer = clear && l != L.BRIDGE_REFUSED && (t == T.RELINQUISHED || (t == T.ALIVE && local && !here))
        val matching = t == T.RELINQUISHED && host && h != H.OTHER_PC
        if (transfer && !matching) return Want(Role.BRIDGE)
        if (local) return Want(if (l == L.HANDED) Role.LINE else Role.BRIDGE)
        val entry = c == C.VISIBLE || fg != Role.NOTHING
        val shows = if (h == H.OTHER_PC) look.copy(aim = 8) else look
        if (host && entry && !refused) return Want(if (h == H.PAUSED) Role.PAUSED else Role.PLAYING, shows)
        if (host && fg == Role.PAUSED) return Want(Role.PAUSED, shows)
        return Want(if (fg == Role.LINE) Role.LINE else Role.NOTHING)
    }

    @Test
    fun everyGuardClassFirstMatchWins() {
        var cases = 0
        val seen = mutableMapOf<Role, Int>()
        for (c in C.entries) for (b in B.entries) for (fg in Role.entries) for (refused in listOf(false, true))
            for (l in L.entries) for (h in H.entries) for (t in T.entries) {
                val expected = oracle(c, b, fg, refused, l, h, t)
                val actual = NoticeRules.want(facts(c, b, fg, refused, l, h, t), now)
                assertEquals("$c $b fg=$fg refused=$refused $l $h $t", expected, actual)
                seen.merge(expected.role, 1, Int::plus)
                cases++
            }
        assertEquals(3 * 3 * 5 * 2 * 10 * 7 * 5, cases)
        assertEquals(Role.entries.toSet(), seen.keys)
    }

    @Test
    fun aRefusalShowsForTenSecondsOnTheSameEntryAndAimOnly() {
        val base = facts(C.VISIBLE, B.CLEAR, Role.PLAYING, false, L.NONE, H.PLAYING, T.NONE)
        fun at(press: Press, time: Long) = NoticeRules.want(base.copy(press = press), time).look!!.refused
        val refusedAt = now - 10_000L
        fun press(entry: Int, aim: Int, at: Long, ok: Boolean?) = Press(1, Action.NEXT, entry, aim, 7, 3, at, ok)
        assertEquals(true, at(press(40, 9, refusedAt + 1, ok = false), now))
        assertEquals(false, at(press(40, 9, refusedAt, ok = false), now))
        assertEquals(false, at(press(41, 9, refusedAt + 1, ok = false), now))
        assertEquals(false, at(press(40, 8, refusedAt + 1, ok = false), now))
        assertEquals(false, at(press(40, 9, refusedAt + 1, ok = true), now))
        assertEquals(false, at(press(40, 9, refusedAt + 1, ok = null), now))
    }

    @Test
    fun aDeadlineReachedExactlyHasExpired() {
        val live = facts(C.VISIBLE, B.CLEAR, Role.PLAYING, false, L.NONE, H.PLAYING, T.NONE)
        assertEquals(Role.PLAYING, NoticeRules.want(live, now).role)
        assertEquals(Role.NOTHING, NoticeRules.want(live, now + 1).role)
    }
}
