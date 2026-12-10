package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.playback.Notice.*
import org.medianexus.music.playback.Notice.Companion.LOCAL_ID
import org.medianexus.music.playback.Notice.Companion.PAUSED_ID
import org.medianexus.music.playback.Notice.Companion.RETRY_MS

/**
 * Step 1c witnesses: the designer's six CHANGE rulings, the two KEEPs' extra checks, the seven
 * gaps in receipt attribution and fact identity, and the five challenges for the reader. Each was
 * written before the owner changed and run against 25be386e's behaviour; each asserts what the
 * person gets. The rig checks the obligations after every effect and at quiet.
 */
class PlaybackNoticeRulingsTest {
    private fun pcPlaying(rig: NoticeRig = NoticeRig()): NoticeRig {
        rig.boot()
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        return rig
    }

    private fun pcPaused(rig: NoticeRig = NoticeRig()): NoticeRig {
        pcPlaying(rig).turn(Play.PAUSED, rig.look(40)).settle()
        assertEquals(PAUSED_ID, rig.fg)
        return rig
    }

    private fun linePlaying(rig: NoticeRig = NoticeRig()): NoticeRig {
        rig.boot()
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertTrue(rig.audible(1))
        return rig
    }

    /** A local choice admitted behind the bridge whose handback never comes. */
    private fun bridgedAndPlaying(): NoticeRig {
        val rig = NoticeRig()
        rig.fault<Evaluate>(Fault.DROP_CALLBACK, times = 1_000)
        pcPlaying(rig)
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(Role.BRIDGE, rig.shown().role)
        assertTrue(rig.audible(1))
        return rig
    }

    // ---- gap 1 and ruling 2: a bridge write belongs to the choice that issued it ---------------

    @Test
    fun g1_aFailedBridgeWriteIsChargedToTheChoiceThatIssuedItNotTheOneThatArrivedSince() {
        val rig = pcPlaying()
        rig.fault<Promote>(Fault.FAIL, also = { it.role == Role.BRIDGE }, inputs = *arrayOf(Ended(1), Ask(2, "ada")))
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(0, rig.starts(1))
        assertEquals(1, rig.starts(2))
        assertEquals(0, rig.refused(2))
        assertTrue(rig.audible(2))
        rig.assertClean()
    }

    @Test
    fun q2_anAdmittedChoiceWhoseBridgeIsRefusedFailsOnceAndIsNeverAnsweredAgain() {
        val rig = bridgedAndPlaying()
        rig.fault<Promote>(Fault.FAIL, also = { it.role == Role.BRIDGE })
        rig.demoteLate(LOCAL_ID)
        rig.settle()
        assertEquals(listOf(1), rig.fails)
        assertEquals(listOf(true), rig.admits[1])
        assertNull(rig.playing)
        assertEquals(Role.PLAYING, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun q2_aChoiceTheLineHoldsNeedsNoFailureWhenItsCardIsDemoted() {
        val rig = linePlaying()
        rig.fault<Promote>(Fault.FAIL)
        rig.demoteLate(LOCAL_ID)
        rig.settle()
        assertTrue(rig.fails.isEmpty())
        assertEquals(0, rig.count<Promote>())
        assertEquals(1, rig.playing)
        rig.assertClean()
    }

    // ---- gap 2: only the write that landed hands back ----------------------------------------

    @Test
    fun g2_aFailedHandbackWriteLeavesTheBridgeHoldingItsCardAndTriesAgain() {
        val rig = pcPlaying()
        rig.fault<Answer>(Fault.FAIL, also = { it.run })
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(LOCAL_ID, rig.fg)
        assertEquals(Role.BRIDGE, rig.shown().role)
        val stop = rig.lineOffer(Write.STOP, null)
        rig.settle()
        assertTrue("protection was dropped: the line's stop ran", stop in rig.consumedOffers)
        rig.advance(Notice.EVALUATE_MS).settle()
        assertEquals(2, rig.count<Evaluate>())
        assertEquals(Role.LINE, rig.shown().role)
        assertTrue(rig.audible(1))
        rig.assertClean()
    }

    @Test
    fun g2_aChoiceEndingAfterAFailedHandbackWriteStillTakesDownTheBridgesOwnCard() {
        val rig = pcPlaying()
        rig.fault<Answer>(Fault.FAIL, also = { it.run })
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(Role.BRIDGE, rig.shown().role)
        rig.turn(Play.END, rig.look(40)).settle()
        rig.send(Ended(1))
        rig.settle()
        assertTrue(rig.rows.toString(), rig.rows.values.none { it.b1r })
        assertNull(rig.fg)
        rig.assertClean()
    }

    // ---- gap 3 and ruling 1: only the intended PC confirms a transfer --------------------------

    @Test
    fun g3_aNewerReportFromAnotherPcCannotCompleteATransfer() {
        val rig = linePlaying()
        val s = rig.beginTurn()
        rig.send(Away(5, 1, s, 7))
        rig.settle()
        rig.send(PlayerObserved(1, false))
        rig.send(Relinquished(5))
        rig.send(TurnDone(s, Play.PLAYING, rig.look(40).copy(aim = 8), rig.now + 600_000))
        rig.settle()
        assertEquals(0, rig.count<Promote> { it.role == Role.PLAYING })
        assertEquals(LOCAL_ID, rig.fg)
        rig.turn(Play.PLAYING, rig.look(41)).settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        assertEquals(7, rig.shown().look!!.aim)
        assertNull(rig.rows[LOCAL_ID])
        rig.assertClean()
    }

    // ---- gap 4 and ruling 5: "here" and END need current authority ----------------------------

    @Test
    fun q5_aRepeatedHereCannotExtendOrReviveItsSevenSecondsButALaterTransferEarnsItsOwn() {
        val rig = pcPlaying()
        rig.here(1)
        rig.settle()
        assertEquals(Role.BRIDGE, rig.shown().role)
        rig.advance(5_000).settle()
        rig.here(1)
        rig.settle()
        rig.advance(2_000).settle()
        assertEquals("the same transfer extended its deadline", Role.PLAYING, rig.shown().role)
        rig.here(1)
        rig.settle()
        assertEquals("the same transfer revived its deadline", Role.PLAYING, rig.shown().role)
        rig.here(2)
        rig.settle()
        assertEquals(Role.BRIDGE, rig.shown().role)
        rig.advance(Notice.FIRST_START_MS).settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        assertTrue(rig.admits.isEmpty())
        rig.assertClean()
    }

    @Test
    fun g4_aHereWithdrawnByACutStaysWithdrawnWhenTheCutClears() {
        val rig = pcPlaying()
        rig.here(1)
        rig.settle()
        assertEquals(Role.BRIDGE, rig.shown().role)
        rig.send(Blocked(Block.LINK_OFF, true))
        rig.settle()
        assertEquals("a cut left the starting card up", Role.NOTHING, rig.shown().role)
        rig.send(Blocked(Block.LINK_OFF, false))
        rig.settle()
        assertEquals(Role.NOTHING, rig.shown().role)
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun g4_anEndFromATurnBegunBeforeACutWithdrawsNothing() {
        val rig = pcPlaying()
        val stale = rig.beginTurn()
        rig.send(Blocked(Block.LINK_OFF, true))
        rig.send(Blocked(Block.LINK_OFF, false))
        val fresh = rig.beginTurn()
        rig.send(TurnDone(stale, Play.END, rig.look(40), rig.now + 600_000))
        rig.send(TurnDone(fresh, Play.PLAYING, rig.look(41), rig.now + 600_000))
        rig.settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        assertEquals(41, rig.shown().look!!.entry)
        rig.assertClean()
    }

    // ---- gap 5: caller replies settle on evidence of delivery ---------------------------------

    @Test
    fun g5_anAdmissionThatWasNotDeliveredIsDeliveredOnceLater() {
        val rig = pcPlaying()
        rig.fault<Admit>(Fault.FAIL)
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(listOf(true), rig.admits[1])
        assertTrue(rig.audible(1))
        rig.assertClean()
    }

    @Test
    fun g5_aCarReplyThatWasNotDeliveredIsDeliveredOnceLater() {
        val rig = NoticeRig()
        rig.boot()
        rig.fault<CarReply>(Fault.FAIL)
        rig.send(CarEdge(true)); rig.send(CarConnect(1))
        rig.settle()
        assertEquals(listOf(true), rig.carReplies[1])
        rig.assertClean()
    }

    @Test
    fun g5_aControlThatWasNotDeliveredIsSentAgainWhileItsPressIsCurrent() {
        val rig = pcPlaying()
        rig.fault<Control>(Fault.FAIL)
        rig.press(1, Action.NEXT, 40)
        rig.settle()
        assertEquals(listOf(1), rig.controls.map { it.press })
        rig.assertClean()
    }

    @Test
    fun g5_anAdmissionThatCannotBeDeliveredIsRetiredAfterItsBoundedAttempts() {
        val rig = pcPlaying()
        rig.fault<Admit>(Fault.FAIL, times = 100)
        rig.send(Ask(1, "ada"))
        rig.settle()
        rig.advance(RETRY_MS).settle()
        assertEquals(Notice.TRIES, rig.count<Admit>())
        assertEquals(Role.PLAYING, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun c2_aDuplicateRequestDuringAFailedDeliveryIsStillAnsweredOnce() {
        val rig = pcPlaying()
        rig.fault<Admit>(Fault.FAIL, also = { it.ok }, inputs = *arrayOf(Ask(1, "ada")))
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(listOf(true), rig.admits[1])
        rig.assertClean()
    }

    // ---- ruling 3: a request bound to a destroyed service settles once ------------------------

    @Test
    fun q3_aRequestWaitingWhenItsServiceIsDestroyedIsRefusedOnceAndNotStartedOnReopen() {
        val rig = pcPlaying()
        rig.during<Promote>({ it.role == Role.BRIDGE }, Destroyed(7))
        rig.send(Ask(1, "ada"))
        rig.settle()
        rig.send(Attached(8)); rig.send(Visible(true))
        rig.settle()
        assertEquals(0, rig.starts(1))
        assertEquals(1, rig.refused(1))
        rig.send(Ask(2, "ada"))
        rig.settle()
        assertEquals(1, rig.starts(2))
        assertTrue(rig.audible(2))
        rig.assertClean()
    }

    @Test
    fun q3_anAdmissionThatRanUnderTheDyingServiceFailsOnceAndIsNotRestartedOnReopen() {
        val rig = bridgedAndPlaying()
        rig.send(Destroyed(7)); rig.send(Attached(8)); rig.send(Visible(true))
        rig.settle()
        assertEquals(listOf(1), rig.fails)
        assertEquals(listOf(true), rig.admits[1])
        assertEquals(1, rig.count<Promote> { it.role == Role.BRIDGE })
        assertEquals(Role.NOTHING, rig.shown().role)
        rig.assertClean()
    }

    // ---- ruling 4 (KEEP): a stale tap is discarded against instance and face too --------------

    @Test
    fun q4_aTapFromAnOlderServiceOrAnEarlierFaceIsDiscardedSilently() {
        val rig = pcPaused()
        val oldFace = rig.rows[PAUSED_ID]!!.face
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        assertTrue(rig.rows[PAUSED_ID]!!.face != oldFace)
        rig.send(Pressed(1, Action.NEXT, 40, 7, 7, oldFace))
        rig.settle()
        assertTrue(rig.controls.isEmpty())
        assertFalse(rig.shown().look!!.refused)
        rig.send(Destroyed(7)); rig.send(Attached(8)); rig.send(Visible(true))
        rig.settle()
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        rig.send(Pressed(2, Action.NEXT, 40, 7, 7, rig.rows[PAUSED_ID]!!.face))
        rig.settle()
        assertTrue(rig.controls.isEmpty())
        rig.press(3, Action.NEXT, 40)
        rig.settle()
        assertEquals(listOf(3), rig.controls.map { it.press })
        rig.assertClean()
    }

    // ---- ruling 6 and gap 6: a release debt ------------------------------------------------

    @Test
    fun q6_aReleaseDebtRevokesItsControlsIsNeverSelectedAgainAndRefusesNewRequestsCleanly() {
        val rig = pcPlaying()
        val debt = rig.tokens.keys.single()
        rig.fault<Release>(Fault.FAIL, times = 3)
        rig.turn(Play.PAUSED, rig.look(40)).settle(check = false)
        rig.advance(RETRY_MS).settle()
        assertEquals(setOf(debt), rig.debts)
        assertEquals(listOf(debt), rig.revokes)
        val mark = rig.effects.size
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        assertTrue(rig.effects.drop(mark).none { it is Promote && it.handle == debt })
        rig.send(CarEdge(true)); rig.send(CarConnect(1))
        rig.settle()
        assertEquals(listOf(false), rig.carReplies[1])
        rig.send(CarEdge(false))
        rig.settle()
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(0, rig.starts(1))
        assertEquals(1, rig.refused(1))
        rig.assertClean()
    }

    // ---- ruling 7: supersession is bounded and counted apart --------------------------------

    @Test
    fun q7_aWriteSupersededWithUnchangedEvidenceIsTriedOnceAgainThenVerifiedThenSettled() {
        val rig = pcPlaying()
        rig.fault<Promote>(Fault.SUPERSEDED, times = 3, also = { it.role == Role.PAUSED })
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        assertEquals(3, rig.count<Promote> { it.role == Role.PAUSED })
        assertEquals(Role.NOTHING, rig.shown().role)
        rig.send(Visible(false)); rig.send(Visible(true))
        rig.settle()
        assertEquals(Role.PAUSED, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun q7_changedEvidenceRecomputesASupersededWriteAtOnce() {
        val rig = pcPlaying()
        rig.fault<Promote>(Fault.SUPERSEDED, times = 2, also = { it.role == Role.PAUSED })
        val at = rig.now
        rig.turn(Play.PAUSED, rig.look(40))
        rig.turn(Play.PAUSED, rig.look(40, content = 2))
        assertEquals(at, rig.now)
        assertEquals(3, rig.count<Promote> { it.role == Role.PAUSED })
        rig.settle()
        assertEquals(2, rig.shown().look!!.content)
        rig.assertClean()
    }

    @Test
    fun q7_aSupersededReplyIsNeitherARefusalNorAFailure() {
        val rig = pcPlaying()
        rig.fault<Admit>(Fault.SUPERSEDED)
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(listOf(true), rig.admits[1])
        rig.assertClean()
    }

    @Test
    fun q7_supersessionIsCountedApartFromPlatformFailures() {
        val rig = pcPlaying()
        rig.fault<Release>(Fault.FAIL)
        rig.fault<Release>(Fault.SUPERSEDED)
        rig.fault<Release>(Fault.FAIL)
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        assertEquals(4, rig.count<Release>())
        assertTrue(rig.debts.isEmpty())
        assertTrue(rig.tokens.isEmpty())
        rig.assertClean()
    }

    // ---- ruling 8: bounded terminal disposition ---------------------------------------------

    @Test
    fun q8_aStopThatKeepsFailingWithNoStartIdRetiresItsServiceOnceAndASuccessorStopsNormally() {
        val rig = NoticeRig()
        rig.fault<StartSelf>(Fault.DROP_CALLBACK)
        pcPlaying(rig)
        rig.fault<StopFg>(Fault.FAIL, times = 3)
        rig.turn(Play.END, rig.look(40)).settle(check = false)
        rig.advance(RETRY_MS).settle()
        assertEquals(Notice.TRIES, rig.count<StopFg>())
        assertTrue(rig.stopSelves.isEmpty())
        assertEquals(listOf(7), rig.retires)
        rig.send(Destroyed(7)); rig.send(Attached(8)); rig.send(Visible(true))
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        assertEquals(Role.PLAYING, rig.shown().role)
        rig.turn(Play.END, rig.look(40)).settle()
        assertEquals("the successor could not stop", Role.NOTHING, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun q8_aLocalClaimDuringTheLastFailedStopIsNotRetiredAndPlays() {
        val rig = pcPlaying()
        rig.fault<StopFg>(Fault.FAIL, times = 2)
        rig.fault<StopFg>(Fault.FAIL, inputs = *arrayOf(Ask(1, "ada")))
        rig.turn(Play.END, rig.look(40)).settle()
        assertTrue(rig.retires.isEmpty())
        assertEquals(1, rig.starts(1))
        assertTrue(rig.audible(1))
        rig.assertClean()
    }

    @Test
    fun q8_aServiceWithAReleaseDebtIsRetiredOnceAndItsSuccessorServesTheCar() {
        val rig = pcPlaying()
        rig.fault<Release>(Fault.FAIL, times = 3)
        rig.turn(Play.END, rig.look(40)).settle(check = false)
        rig.advance(RETRY_MS).settle()
        assertEquals(listOf(7), rig.retires)
        rig.send(Destroyed(7)); rig.send(Attached(8))
        rig.settle()
        rig.send(CarEdge(true)); rig.send(CarConnect(1))
        rig.settle()
        assertEquals(listOf(true), rig.carReplies[1])
        rig.assertClean()
    }

    // ---- gap 7: scoped lifecycle, start and loss evidence -------------------------------------

    @Test
    fun g7_aDestroyedServicesGrantIsTouchedOnlyAfterItsOwnLossIsConfirmed() {
        val rig = pcPaused()
        val mark = rig.effects.size
        rig.send(Destroyed(7)); rig.send(Attached(8)); rig.send(Visible(true))
        rig.turn(Play.PAUSED, rig.look(40))
        assertTrue(rig.effects.drop(mark).toString(), rig.effects.drop(mark).none { it is Cancel || it is Promote || it is StartSelf })
        rig.settle()
        assertEquals(Role.PAUSED, rig.shown().role)
        assertEquals(setOf(PAUSED_ID), rig.rows.keys)
        rig.assertClean()
    }

    @Test
    fun g7_aLateLossNamingTheOldServiceCannotTakeTheNewCardWithTheSameId() {
        val rig = pcPaused()
        rig.send(Destroyed(7)); rig.send(Attached(8)); rig.send(Visible(true))
        rig.turn(Play.PAUSED, rig.look(40)).settle()
        val mark = rig.effects.size
        rig.send(Lost(7, PAUSED_ID))
        rig.settle()
        // Not even a moment's loss of the follow standing: the old service's loss issues nothing.
        assertEquals(rig.effects.drop(mark).toString(), mark, rig.effects.size)
        assertEquals(PAUSED_ID, rig.fg)
        rig.assertClean()
    }

    @Test
    fun g7_aStartDeliveredToADestroyedServiceCannotStopItsSuccessor() {
        val rig = NoticeRig()
        rig.fault<StartSelf>(Fault.DROP_CALLBACK)
        pcPlaying(rig)
        rig.send(Destroyed(7)); rig.send(Attached(8)); rig.send(Visible(true))
        rig.turn(Play.PLAYING, rig.look(40)).settle()
        rig.send(StartDelivered(7, 9))
        rig.turn(Play.END, rig.look(40)).settle()
        assertEquals(listOf(1), rig.stopSelves)
        rig.assertClean()
    }

    /** Found by the deep walk sweep (seed 2017251): the new service admitted past its unshown bridge. */
    @Test
    fun g7_aRequestTakenAwayWhileTheOldGrantIsUnconfirmedIsAdmittedOnlyBehindItsBridge() {
        val rig = linePlaying()
        val mark = rig.effects.size
        rig.send(Destroyed(7)); rig.send(Attached(8))
        // The line's own admission is not delivered; its retry comes due after the transfer began.
        rig.fault<Admit>(Fault.FAIL)
        rig.send(Ask(2, "ada"))
        rig.send(Away(5, 2, rig.beginTurn(), 7))
        rig.advance(500)
        assertEquals(0, rig.starts(2))
        rig.settle()
        val after = rig.effects.drop(mark)
        val bridge = after.indexOfFirst { it is Promote && it.role == Role.BRIDGE }
        val admit = after.indexOfLast { it is Admit && it.ok }
        assertTrue(after.toString(), bridge >= 0 && bridge < admit)
        assertEquals(1, rig.starts(2))
        rig.assertClean()
    }

    // ---- challenge 5 ---------------------------------------------------------------------------

    @Test
    fun c5_aNewLocalPlayDuringATransferAwayWinsAndWithdrawsThePort() {
        val rig = linePlaying()
        val s = rig.beginTurn()
        rig.send(Away(5, 1, s, 7))
        rig.settle()
        assertEquals(5, rig.permit!!.port)
        rig.send(Ask(2, "ada"))
        rig.settle()
        assertNull(rig.permit!!.port)
        assertEquals(1, rig.starts(2))
        rig.send(TurnDone(s, Play.PLAYING, rig.look(40), rig.now + 600_000))
        rig.settle()
        assertTrue(rig.audible(2))
        assertEquals(Role.LINE, rig.shown().role)
        rig.assertClean()
    }

    @Test
    fun c5_aStalePlayerReportDuringAHandbackCannotWithdrawTheNewChoicesQualification() {
        val rig = pcPlaying()
        rig.autoPlay = false
        rig.send(Ask(2, "ada"))
        rig.settle()
        assertEquals(Role.BRIDGE, rig.shown().role)
        rig.during<Evaluate>({ it.gen == 2 }, PlayerObserved(1, false))
        rig.send(PlayerObserved(2, true))
        rig.settle()
        assertEquals(Role.LINE, rig.shown().role)
        assertTrue(rig.audible(2))
        rig.assertClean()
    }

    @Test
    fun c5_dismissingTheFollowCardLeavesLocalPlayToTheLine() {
        val rig = pcPlaying()
        rig.send(Blocked(Block.DISMISSED, true))
        rig.settle()
        assertEquals(Role.NOTHING, rig.shown().role)
        rig.send(Ask(1, "ada"))
        rig.settle()
        assertEquals(1, rig.starts(1))
        assertTrue(rig.audible(1))
        assertEquals(Role.LINE, rig.shown().role)
        rig.assertClean()
    }
}
