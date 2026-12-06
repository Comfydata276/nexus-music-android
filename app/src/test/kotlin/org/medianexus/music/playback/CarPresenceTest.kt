package org.medianexus.music.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/** Whether the phone is in the car (design D2 4.9): Android Auto's own answer decides; a
 * controller counts only until that answer has come. */
class CarPresenceTest {
    private var now = 0L
    private val car = CarPresence { now }
    private fun seen() = car.state.value
    private val auto = Any()

    @Test fun recapKnowsNeitherProjectionNorItsAbsenceBeforeThereIsEvidence() {
        val observer = CarPresence { 1L }
        assertEquals(null, observer.recordedConnection())
        observer.controller("fixture car", true)
        assertEquals(true, observer.recordedConnection())
        observer.answered(CarPresence.NOT_CONNECTED)
        assertEquals(false, observer.recordedConnection())
        observer.answered(CarPresence.PROJECTION)
        assertEquals(true, observer.recordedConnection())
    }

    @Test
    fun androidAutoAnsweringProjectionIsTheCarAtOnceAndNotConnectedIsGone() {
        assertEquals(CarPresence.Seen(false, 0, 0), seen())
        now = 1_000
        car.answered(CarPresence.PROJECTION)
        assertEquals(CarPresence.Seen(true, 1_000, 1), seen())
        // The same answer again is not a change.
        now = 1_500
        car.answered(CarPresence.PROJECTION)
        assertEquals(CarPresence.Seen(true, 1_000, 1), seen())
        // Gone: passed on at once, with its time; core counts the five seconds.
        now = 2_000
        car.answered(CarPresence.NOT_CONNECTED)
        assertEquals(CarPresence.Seen(false, 2_000, 2), seen())
    }

    @Test
    fun beforeTheFirstAnswerAnAndroidAutoControllerIsTheCar() {
        now = 100
        car.controller(auto, connected = true)
        assertEquals(CarPresence.Seen(true, 100, 1), seen())
        now = 200
        car.controller(auto, connected = false)
        assertEquals(CarPresence.Seen(false, 200, 2), seen())
        // Connected again, and then Android Auto answers that it is projecting: one car.
        car.controller(auto, connected = true)
        now = 300
        car.answered(CarPresence.PROJECTION)
        assertEquals(CarPresence.Seen(true, 200, 3), seen())
    }

    @Test
    fun afterTheFirstAnswerAControllerLeftBoundIsNotTheCar() {
        car.controller(auto, connected = true)
        now = 50
        // Android Auto answers "not connected" while its controller is still bound.
        car.answered(CarPresence.NOT_CONNECTED)
        assertEquals(CarPresence.Seen(false, 50, 2), seen())
        // Controllers coming and going change nothing now.
        val other = Any()
        now = 60
        car.controller(other, connected = true)
        car.controller(auto, connected = false)
        car.controllersGone()
        assertEquals(CarPresence.Seen(false, 50, 2), seen())
        // Projection starts and ends: only Android Auto's answers count.
        now = 70
        car.answered(CarPresence.PROJECTION)
        car.controller(other, connected = true)
        now = 80
        car.answered(CarPresence.NOT_CONNECTED)
        assertEquals(CarPresence.Seen(false, 80, 4), seen())
    }

    @Test
    fun aStereoOrAHeadsetIsNotTheCarAndNeitherIsAnAutomotiveCar() {
        car.answered(CarPresence.NOT_CONNECTED)
        assertEquals(CarPresence.Seen(false, 0, 0), seen())
        car.answered(CarPresence.NATIVE)
        assertEquals(CarPresence.Seen(false, 0, 0), seen())
    }

    @Test
    fun flappingTenTimesIsPassedOnRawEveryChangeCountedWithItsTime() {
        repeat(20) { i ->
            now = 1_000L + i * 500
            car.answered(if (i % 2 == 0) CarPresence.PROJECTION else CarPresence.NOT_CONNECTED)
            assertEquals(CarPresence.Seen(i % 2 == 0, now, i + 1L), seen())
        }
    }

    @Test
    fun beforeTheFirstAnswerOnlyAndroidAutosOwnControllerCounts() {
        org.junit.Assert.assertTrue(CarPresence.isAndroidAuto("com.google.android.projection.gearhead"))
        // Android Automotive's media centre is not projection from the phone (the lead's ruling).
        org.junit.Assert.assertFalse(CarPresence.isAndroidAuto("com.android.car.media"))
        org.junit.Assert.assertFalse(CarPresence.isAndroidAuto("org.example.player"))
        org.junit.Assert.assertFalse(CarPresence.isAndroidAuto(null))
    }
}
