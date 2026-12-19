package org.medianexus.music.nexus

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A2 (R-A2P must fix 2): one write press at a time, freed only by core's answer to it. */
class RecapPressGateTest {
    private val scope = FakeRecapBridge.SCOPE
    private val gate = RecapPressGate()
    private val waiting = FakeRecapBridge.State(scope, "not_told").view()
    private val out = FakeRecapBridge.State(scope, "not_told", working = true).view()
    private val failed = FakeRecapBridge.State(scope, "not_told", notSaved = true).view()

    @Test
    fun aSecondTapBeforeTheAnswerIsNotTold() {
        assertTrue(gate.take(RecapPress.SWITCH_OFF))
        assertFalse("the second tap", gate.take(RecapPress.SWITCH_OFF))
        assertFalse("nor OK", gate.take(RecapPress.OK))
        assertTrue("Closed is not a write", gate.take(RecapPress.CLOSED))
        assertTrue(gate.busy.value)
    }

    /** The first answer held behind the journal: a view from an earlier turn, published late, is
     *  not the answer; the press's own turn (working) is not; the answer's is. */
    @Test
    fun onlyAViewFromThePressOrLaterWithNothingWorkingFreesIt() {
        assertTrue(gate.take(RecapPress.OK))
        gate.told(5)
        gate.published(4, waiting)
        assertTrue("an earlier turn's view does not free it", gate.busy.value)
        assertFalse(gate.take(RecapPress.OK))
        gate.published(5, out)
        assertTrue("its own turn, sent", gate.busy.value)
        gate.published(6, out)
        assertTrue("still out", gate.busy.value)
        gate.published(7, failed)
        assertFalse("answered (failed)", gate.busy.value)
        assertTrue(gate.take(RecapPress.OK))
    }

    /** A failed answer that comes back equal to the view before still frees it. */
    @Test
    fun aFailedAnswerEqualToTheViewBeforeStillFreesIt() {
        assertTrue(gate.take(RecapPress.OK))
        gate.told(3)
        gate.published(3, failed)
        assertFalse("core sent nothing, or failed at once: the view is the same as before", gate.busy.value)
        assertTrue(gate.take(RecapPress.OK))
        gate.told(4)
        gate.published(4, out)
        gate.published(5, failed)
        assertFalse(gate.busy.value)
    }

    @Test
    fun aPressNotToldFreesItAtOnce() {
        assertTrue(gate.take(RecapPress.SWITCH_ON))
        gate.dropped()
        assertFalse(gate.busy.value)
        assertTrue(gate.take(RecapPress.SWITCH_ON))
    }

    @Test
    fun aViewLostFreesIt() {
        assertTrue(gate.take(RecapPress.OK))
        gate.told(2)
        gate.published(2, null)
        assertFalse("another account, or a server without choices: nothing of this is out", gate.busy.value)
    }
}
