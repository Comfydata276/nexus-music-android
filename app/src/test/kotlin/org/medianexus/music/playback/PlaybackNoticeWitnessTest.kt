package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.playback.Notice.*
import org.medianexus.music.playback.Notice.Companion.LOCAL_ID
import org.medianexus.music.playback.Notice.Companion.PAUSED_ID

/**
 * Oracle (c): each must-fix order from the read and should-knows 1, 2 and 4, written against the
 * event API before the owner existed. Every test asserts what the person gets; the rig checks the
 * obligations after every single effect and at quiet.
 */
class PlaybackNoticeWitnessTest {
    private fun pcPlaying(rig: NoticeRig = NoticeRig()): NoticeRig {
        rig.boot()
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        assertEquals(1002, rig.fg)
        return rig
    }

    private fun pcPaused(rig: NoticeRig = NoticeRig()): NoticeRig {
        pcPlaying(rig).turn(Play.PAUSED, rig.look(40)).settle()
        assertEquals(PAUSED_ID, rig.fg)
        return rig
    }

    /** Local music already playing in the line, on the line's own 1001. */
    private fun linePlaying(rig: NoticeRig = NoticeRig()): NoticeRig {
        rig.boot()
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertTrue(rig.audible(1))
        assertEquals(Role.LINE, rig.shown().role)
        return rig
    }

    // ---- M1 ----------------------------------------------------------------------------------

    @Test
    fun m1_aCutWhileTheStartIsSecuredKeepsLocalMusicOnItsCard() {
        val rig = linePlaying()
        val s = rig.beginTurn()
        rig.during<StartSelf>({ true }, Blocked(Block.LINK_OFF, true))
        rig.send(Away(5, 1, s, 7))
        rig.settle()
        assertTrue(rig.audible(1))
        assertEquals(Role.LINE, rig.shown().role)
        assertEquals(0, rig.count<Promote>())
        assertNull(rig.permit!!.port)
        assertEquals(1, rig.starts(1))
        rig.assertClean()
    }

    @Test
    fun m1_aCutAfterThePortWasAllowedButBeforeItLetGoRevokesItAndKeepsLocal() {
        val rig = linePlaying()
        val s = rig.beginTurn()
        rig.send(Away(5, 1, s, 7))
        rig.settle()
        assertEquals(5, rig.permit!!.port)
        rig.send(Blocked(Block.LINK_OFF, true))
        rig.settle()
        assertNull(rig.permit!!.port)
        assertTrue(rig.audible(1))
        assertEquals(Role.LINE, rig.shown().role)
        assertEquals(0, rig.count<StopFg>())
        rig.assertClean()
    }

    @Test
    fun m1_aCutDuringThePcPromoteAfterLocalLetGoEndsCleanlyWithoutInventingALocalRestart() {
        val rig = linePlaying()
        val s = rig.beginTurn()
        rig.send(Away(5, 1, s, 7))
        rig.settle()
        rig.send(PlayerObserved(1, false))
        rig.send(Relinquished(5))
        rig.during<Promote>({ it.role == Role.PLAYING }, Blocked(Block.LINK_OFF, true))
        rig.send(TurnDone(s, Play.PLAYING, rig.look(40), rig.now + 600_000))
        rig.settle()
        assertEquals(1, rig.count<Promote> { it.role == Role.PLAYING })
        assertEquals(Role.NOTHING, rig.shown().role)
        assertTrue(rig.rows.isEmpty())
        assertTrue(rig.tokens.isEmpty())
        assertEquals(1, rig.starts(1))
        rig.assertClean()
    }

    @Test
    fun m1_aCompletedTransferAwayShowsThePcAndRemovesTheLocalCard() {
        val rig = linePlaying()
        val s = rig.beginTurn()
        rig.send(Away(5, 1, s, 7))
        rig.settle()
        assertEquals(1, rig.count<StartSelf>())
        assertEquals(0, rig.count<Promote>())
        rig.send(PlayerObserved(1, false))
        rig.send(Relinquished(5))
        rig.send(TurnDone(s, Play.PLAYING, rig.look(40), rig.now + 600_000))
        rig.settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        assertNull(rig.rows[LOCAL_ID])
        rig.assertClean()
    }

    // ---- M2 ----------------------------------------------------------------------------------

    @Test
    fun m2_aCarDuringThePauseWriteKeepsTheAcceptedPlayHere() {
        val rig = pcPlaying()
        rig.during<Promote>({ it.role == Role.PAUSED }, Ask(1, "ada"), CarEdge(true), CarConnect(1))
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        assertEquals(1, rig.starts(1))
        assertEquals(0, rig.refused(1))
        assertTrue(rig.audible(1))
        assertEquals(listOf(true), rig.carReplies[1])
        assertTrue(rig.tokens.isEmpty())
        rig.assertClean()
    }

    @Test
    fun m2_aHostEndDuringThePauseWriteKeepsTheAcceptedPlayHere() {
        val rig = pcPlaying()
        val pause = rig.turnInputs(Play.PAUSED, rig.look(40))
        rig.during<Promote>({ it.role == Role.PAUSED }, Ask(1, "ada"), *rig.turnInputs(Play.END, rig.look(40)))
        pause.forEach { rig.send(it) }
        rig.settle()
        assertEquals(1, rig.starts(1))
        assertEquals(0, rig.refused(1))
        assertTrue(rig.audible(1))
        assertEquals(Role.LINE, rig.shown().role)
        rig.assertClean()
    }

    // ---- M3 ----------------------------------------------------------------------------------

    @Test
    fun m3_aChoiceCancelledDuringThePauseWriteNeverStarts() {
        val rig = pcPlaying()
        rig.during<Promote>({ it.role == Role.PAUSED }, Ask(1, "ada"), Ended(1))
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        assertEquals(0, rig.starts(1))
        assertEquals(1, rig.refused(1))
        assertEquals(Role.PAUSED, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun m3_aReplacementDuringTheBridgeWriteStartsExactlyOnce() {
        val rig = pcPlaying()
        rig.during<Promote>({ it.role == Role.BRIDGE }, Ended(1), Ask(2, "ada"))
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(0, rig.starts(1))
        assertEquals(1, rig.starts(2))
        assertEquals(0, rig.refused(2))
        assertTrue(rig.audible(2))
        rig.assertClean()
    }

    @Test
    fun m3_cutsOnASettledTakeoverNeverAdmitTheChoiceAgain() {
        val rig = pcPlaying()
        rig.fault<Evaluate>(Fault.DROP_CALLBACK, times = 100)
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(1, rig.starts(1))
        assertEquals(Role.BRIDGE, rig.shown().role)
        rig.send(CarEdge(true)); rig.send(CarConnect(1))
        rig.settle()
        rig.send(Blocked(Block.LINK_OFF, true))
        rig.settle()
        assertEquals(1, rig.starts(1))
        assertEquals(listOf(true), rig.carReplies[1])
        assertTrue(rig.audible(1))
        rig.assertClean()
    }

    // ---- M4 ----------------------------------------------------------------------------------

    @Test
    fun m4_anOldPromotionCannotHandBackANewerChoice() {
        val rig = pcPlaying()
        rig.send(Ask(1, "ada"))
        while (rig.count<Evaluate>() == 0 && rig.deliverNext()) Unit
        val first = rig.effects.filterIsInstance<Evaluate>().single()
        rig.autoPlay = false
        rig.send(Ask(2, "ada"))
        rig.settle()
        assertTrue(rig.ranOffers.none { it.ticket == first.op })
        assertTrue(rig.consumedOffers.any { it.ticket == first.op })
        assertEquals(Role.BRIDGE, rig.shown().role)
        assertEquals(1, rig.starts(2))
        rig.send(PlayerObserved(2, true))
        rig.settle()
        assertEquals(Role.LINE, rig.shown().role)
        assertTrue(rig.ranOffers.single { it.ticket != null }.ticket in rig.effects.filterIsInstance<Evaluate>().filter { it.gen == 2 }.map { it.op })
        rig.assertClean()
    }

    @Test
    fun m4_anErrorDuringTheHandbackWriteKeepsProtection() {
        val rig = pcPlaying()
        rig.during<Answer>({ it.run }, PlayerObserved(1, false))
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(LOCAL_ID, rig.fg)
        val stop = rig.lineOffer(Write.STOP, null)
        rig.settle()
        assertTrue(stop in rig.consumedOffers)
        assertEquals(LOCAL_ID, rig.fg)
        rig.send(PlayerObserved(1, true))
        rig.settle()
        assertEquals(2, rig.count<Evaluate>())
        val late = rig.lineOffer(Write.STOP, null)
        rig.settle()
        assertTrue(late in rig.ranOffers)
        rig.assertClean()
    }

    // ---- M5 ----------------------------------------------------------------------------------

    @Test
    fun m5_aLineCallbackFromBeforeTheFollowCannotDemoteTheNewLocalGrant() {
        val rig = NoticeRig()
        rig.boot()
        val old = rig.lineOffer(Write.STOP, null)
        rig.async.remove(old)
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(Role.LINE, rig.shown().role)
        rig.send(old)
        rig.settle()
        assertTrue(old in rig.consumedOffers)
        assertTrue(rig.audible(1))
        assertEquals(LOCAL_ID, rig.fg)
        rig.assertClean()
    }

    // ---- M6 ----------------------------------------------------------------------------------

    @Test
    fun m6_aTrackChangeDuringTheResumeWriteShowsTheNewTrack() {
        val rig = pcPaused()
        val a = rig.turnInputs(Play.PLAYING, rig.look(41))
        rig.during<Promote>({ it.role == Role.PLAYING }, *rig.turnInputs(Play.PLAYING, rig.look(42)))
        a.forEach { rig.send(it) }
        rig.settle()
        assertEquals(42, rig.shown().look!!.entry)
        rig.assertClean()
    }

    @Test
    fun m6_aTrackChangeDuringTokenCreationShowsTheNewTrack() {
        val rig = pcPaused()
        val a = rig.turnInputs(Play.PLAYING, rig.look(41))
        rig.during<MakeToken>({ true }, *rig.turnInputs(Play.PLAYING, rig.look(42)))
        a.forEach { rig.send(it) }
        rig.settle()
        assertEquals(42, rig.shown().look!!.entry)
        rig.assertClean()
    }

    @Test
    fun m6_newWordsDuringThePauseWriteShowTheNewWords() {
        val rig = pcPlaying()
        val a = rig.turnInputs(Play.PAUSED, rig.look(40))
        rig.during<Promote>({ it.role == Role.PAUSED }, *rig.turnInputs(Play.PAUSED, rig.look(40, content = 2, controls = setOf(Action.PLAY))))
        a.forEach { rig.send(it) }
        rig.settle()
        assertEquals(rig.look(40, content = 2, controls = setOf(Action.PLAY)), rig.shown().look)
        rig.assertClean()
    }

    // ---- M7 ----------------------------------------------------------------------------------

    @Test
    fun m7_aLocalFailureAfterTheHoldExpiredInTheDarkDoesNotRestoreThePc() {
        for (late in listOf(0L, 1L)) {
            val rig = pcPlaying()
            rig.autoPlay = false
            rig.send(Visible(false))
            rig.send(Ask(1, "ada"))
            rig.settle()
            val until = rig.now + 5_000
            rig.turn(Play.PLAYING, rig.look(40), until).settle()
            val promotes = rig.count<Promote> { it.role == Role.PLAYING }
            rig.now = until + late
            rig.send(Ended(1))
            rig.settle()
            assertEquals(promotes, rig.count<Promote> { it.role == Role.PLAYING })
            assertEquals(Role.NOTHING, rig.shown().role)
            rig.assertClean()
        }
    }

    @Test
    fun m7_aLocalFailureBeforeTheHoldExpiresRestoresThePc() {
        val rig = pcPlaying()
        rig.autoPlay = false
        rig.send(Ask(1, "ada"))
        rig.settle()
        rig.turn(Play.PLAYING, rig.look(40), rig.now + 5_000).settle()
        rig.send(Ended(1))
        rig.settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        assertEquals(1, rig.starts(1))
        rig.assertClean()
    }

    // ---- M8 ----------------------------------------------------------------------------------

    @Test
    fun m8_destroyDuringTheResidualReleaseLeavesNoOrphanRow() {
        val rig = pcPlaying()
        rig.during<Release>({ true }, Destroyed(7))
        rig.turn(Play.PAUSED, rig.look(40)).settle(check = false)
        rig.send(Attached(8))
        rig.settle()
        assertTrue("rows ${rig.rows}", rig.rows.isEmpty())
        assertTrue(rig.tokens.isEmpty())
        rig.assertClean()
    }

    @Test
    fun m8_aTokenMadeAcrossDestroyAndReattachIsDisposed() {
        val rig = NoticeRig()
        rig.boot()
        rig.during<MakeToken>({ true }, Destroyed(7), Attached(8))
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        assertTrue(rig.tokens.isEmpty())
        assertTrue(rig.rows.isEmpty())
        rig.assertClean()
    }

    @Test
    fun m8_coldAttachCancelsAResidualRowFromThePreviousProcess() {
        val rig = NoticeRig()
        rig.rows[1002] = NoticeRig.Row(true, Role.PLAYING, null)
        rig.send(Attached(7, residual = setOf(1002)))
        rig.settle()
        assertTrue(rig.rows.isEmpty())
        rig.assertClean()
    }

    // ---- should-knows 1, 2 and 4 -------------------------------------------------------------

    @Test
    fun s1_aFailedStopThatAlreadyLostForegroundFinishesCleanup() {
        val rig = pcPlaying()
        rig.fault<StopFg>(Fault.FAIL_AFTER_SIDE_EFFECT)
        rig.turn(Play.END, rig.look(40)).settle()
        assertEquals(Role.NOTHING, rig.shown().role)
        assertEquals(1, rig.count<StopFg>())
        assertTrue(rig.rows.isEmpty())
        assertTrue(rig.tokens.isEmpty())
        rig.assertClean()
    }

    @Test
    fun s1_aFailedStopStillHoldingForegroundRetriesOnceAtOnce() {
        val rig = pcPlaying()
        rig.fault<StopFg>(Fault.FAIL)
        rig.turn(Play.END, rig.look(40)).settle()
        assertEquals(2, rig.count<StopFg>())
        assertTrue(rig.rows.isEmpty())
        rig.assertClean()
    }

    @Test
    fun s1_aStopThatKeepsFailingIsBoundedAndEndsInATerminalStop() {
        val rig = pcPlaying()
        rig.fault<StopFg>(Fault.FAIL, times = 100)
        rig.turn(Play.END, rig.look(40)).settle(check = false)
        rig.advance(Notice.RETRY_MS).settle(check = false)
        assertEquals(Notice.TRIES, rig.count<StopFg>())
        assertTrue(rig.count<StopSelf>() >= 1)
        assertEquals(1002, rig.fg)
        assertEquals(listOf(7), rig.retires)
    }

    @Test
    fun s2_signOutThenCarDuringTheBridgeWriteNeverAdmitsTheDepartingChoice() {
        val rig = pcPlaying()
        rig.during<Promote>({ it.role == Role.BRIDGE }, Account(null), CarEdge(true))
        rig.send(Ask(1, "ada"))
        rig.settle()
        rig.send(Account("ada"))
        rig.settle()
        assertEquals(0, rig.starts(1))
        assertEquals(1, rig.refused(1))
        assertFalse(rig.audible(1))
        rig.assertClean()
    }

    @Test
    fun s4_anOlderCarReplyCannotClearANewerPresence() {
        val rig = NoticeRig()
        rig.boot()
        rig.send(CarQuery(2)); rig.send(CarQuery(3))
        rig.send(CarRead(0, 3, true))
        rig.send(CarRead(0, 2, false))
        rig.settle()
        assertFalse(rig.permit!!.stamp.allowed)
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        assertEquals(Role.NOTHING, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun s4_aDisconnectAnswersTheWaitingCarAndANewOneIsAdmittedByIdentity() {
        val rig = pcPlaying()
        rig.fault<Release>(Fault.FAIL, times = 1)
        rig.during<Release>({ true }, CarEdge(false))
        rig.send(CarEdge(true)); rig.send(CarConnect(1))
        rig.settle()
        assertEquals(listOf(false), rig.carReplies[1])
        rig.send(CarEdge(true)); rig.send(CarConnect(2))
        rig.settle()
        assertEquals(listOf(true), rig.carReplies[2])
        assertTrue(rig.tokens.isEmpty())
        rig.assertClean()
    }

    @Test
    fun s4_aTrustedAbsentToAbsentReplyWakesATurn() {
        val rig = NoticeRig()
        rig.boot()
        val permits = rig.count<Permit>()
        rig.send(CarQuery(2)); rig.send(CarRead(0, 2, false))
        rig.settle()
        assertEquals(permits + 1, rig.count<Permit>())
        rig.assertClean()
    }

    // ---- mutation witnesses and the rulings ---------------------------------------------------

    @Test
    fun aPressSteersTheEntryAndAimItWasMadeOn() {
        val rig = pcPlaying()
        rig.controlOk = false
        rig.press(1, Action.NEXT, 40)
        rig.press(2, Action.NEXT, 39)
        rig.settle()
        val control = rig.effects.filterIsInstance<Control>()
        assertEquals(listOf(Triple(1, 40, 7)), control.map { Triple(it.press, it.entry, it.aim) })
        assertTrue(rig.shown().look!!.refused.not())
        rig.press(3, Action.NEXT, 40)
        rig.settle()
        assertTrue(rig.shown().look!!.refused)
        rig.advance(Notice.REFUSAL_MS).settle()
        assertFalse(rig.shown().look!!.refused)
        rig.assertClean()
    }

    @Test
    fun anOldCompletionDuringANewWriteDoesNotSettleIt() {
        val rig = pcPlaying()
        rig.fault<Promote>(Fault.STALE_RECEIPT)
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        assertEquals(Role.PAUSED, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun q1_aLateDemotionNamingAnEarlierPlayingIdCannotTouchTheCurrentCard() {
        val rig = pcPaused()
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        val current = rig.fg!!
        assertTrue(current != 1002)
        rig.demoteLate(1002)
        rig.settle()
        assertEquals(current, rig.fg)
        rig.send(Destroyed(7)); rig.send(Attached(8)); rig.send(Visible(true))
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        assertEquals(1, rig.ids.handedOut.count { it == 1002 })
        assertFalse(rig.fg in setOf(1002, current))
        rig.assertClean()
    }

    @Test
    fun q4_aReleaseThatKeepsFailingRejectsTheCarWithoutAnotherEvent() {
        val rig = pcPlaying()
        rig.fault<Release>(Fault.FAIL, times = 100)
        rig.send(CarEdge(true)); rig.send(CarConnect(1))
        rig.settle(check = false)
        rig.advance(Notice.RETRY_MS).settle(check = false)
        assertEquals(Notice.TRIES, rig.count<Release>())
        assertEquals(listOf(false), rig.carReplies[1])
    }

    @Test
    fun q5_aProvisionalHereGivesWayAfterSevenSecondsAndNeverPlays() {
        val rig = pcPlaying()
        rig.here(1)
        rig.settle()
        assertEquals(Role.BRIDGE, rig.shown().role)
        rig.advance(Notice.FIRST_START_MS).settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        assertTrue(rig.admits.isEmpty())
        rig.assertClean()
    }

    @Test
    fun q6_aLateMarkedStartIsStoppedOnlyWhenNoLocalOwnerSurvives() {
        val rig = NoticeRig()
        rig.boot()
        rig.fault<StartSelf>(Fault.DROP_CALLBACK)
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        rig.turn(Play.END, rig.look(40)).settle()
        rig.send(StartDelivered(7, 1))
        rig.settle()
        assertEquals(listOf(1), rig.stopSelves)
        rig.fault<StartSelf>(Fault.DROP_CALLBACK)
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        rig.turn(Play.END, rig.look(40)).settle()
        rig.send(Ask(1, "ada"))
        rig.settle()
        rig.send(StartDelivered(7, 2))
        rig.settle()
        assertEquals(listOf(1), rig.stopSelves)
        assertTrue(rig.trace.joinToString("\n"), rig.audible(1))
        rig.assertClean()
    }

    @Test
    fun q7_playAskedDuringTheExitStopStartsOnce() {
        val rig = pcPlaying()
        rig.during<StopFg>({ true }, Ask(1, "ada"))
        rig.turn(Play.END, rig.look(40)).settle()
        assertEquals(1, rig.starts(1))
        assertTrue(rig.audible(1))
        rig.assertClean()
    }

    @Test
    fun q8_offlineCancelsAnOnlineLookupButLinkOffKeepsIt() {
        val rig = pcPlaying()
        rig.autoPlay = false
        rig.send(Ask(1, "ada", online = true))
        rig.settle()
        rig.send(Blocked(Block.LINK_OFF, true))
        rig.settle()
        assertEquals(Role.BRIDGE, rig.shown().role)
        rig.send(Blocked(Block.OFFLINE, true))
        rig.settle()
        rig.send(Blocked(Block.OFFLINE, false))
        rig.settle()
        assertEquals(Role.NOTHING, rig.shown().role)
        assertEquals(1, rig.starts(1))
        rig.assertClean()
    }

    @Test
    fun q13_aSupersededWriteIsRetriedWithoutARefusal() {
        val rig = pcPlaying()
        rig.fault<Promote>(Fault.SUPERSEDED)
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        assertEquals(Role.PAUSED, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun d6_aRefusedResumeKeepsThePausedNoticeAndWaitsForTheNextVisibleEdge() {
        val rig = pcPaused()
        rig.send(Visible(false))
        rig.fault<Promote>(Fault.FAIL, also = { it.role == Role.PLAYING })
        rig.turn(Play.PLAYING, rig.look(40, content = 5)).settle()
        assertEquals(Role.PAUSED, rig.shown().role)
        assertEquals(5, rig.shown().look!!.content)
        val tried = rig.count<Promote> { it.role == Role.PLAYING }
        rig.turn(Play.PLAYING, rig.look(40, content = 6)).settle()
        assertEquals(tried, rig.count<Promote> { it.role == Role.PLAYING })
        assertEquals(6, rig.shown().look!!.content)
        rig.send(Visible(true))
        rig.settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        rig.assertClean()
    }
}
