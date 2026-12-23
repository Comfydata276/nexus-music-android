package org.medianexus.music.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Android Auto's car connection state, read as the car library reads it (design D2 4.9). */
@RunWith(RobolectricTestRunner::class)
class CarConnectionReadTest {
    class Auto : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? {
            asked++
            return when (val type = answer) {
                null -> null
                -1 -> MatrixCursor(arrayOf("Something")).apply { addRow(arrayOf<Any>(2)) }
                -2 -> MatrixCursor(arrayOf("CarConnectionState"))
                else -> MatrixCursor(arrayOf("CarConnectionState")).apply { addRow(arrayOf<Any>(type)) }
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

        companion object {
            @Volatile var answer: Any? = 0
            @Volatile var asked = 0
        }
    }

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    /** The stand-in provider, and the package manager saying which app it belongs to. */
    private fun auto(owner: String = "com.google.android.projection.gearhead") {
        Robolectric.setupContentProvider(Auto::class.java, "androidx.car.app.connection")
        shadowOf(app.packageManager).addOrUpdateProvider(android.content.pm.ProviderInfo().apply {
            authority = "androidx.car.app.connection"
            packageName = owner
            name = Auto::class.java.name
        })
    }

    @Test
    fun aProviderThatIsNotAndroidAutosIsNotRead() {
        auto(owner = "org.example.impostor")
        Auto.answer = CarPresence.PROJECTION
        org.junit.Assert.assertNull(CarPresence.read(app))
    }

    /** For the updater (review of P41, round 2, M2): no Android Auto is "absent", which is not
     *  in the car; one that cannot be read is "unreadable", which is never "not connected". */
    @Test
    fun forTheUpdaterNoAndroidAutoIsAbsent() {
        assertEquals(CarPresence.Reading.Absent, CarPresence.ask(app))
    }

    @Test
    fun forTheUpdaterAnImpostorIsAbsent() {
        auto(owner = "org.example.impostor")
        Auto.answer = CarPresence.PROJECTION
        assertEquals(CarPresence.Reading.Absent, CarPresence.ask(app))
    }

    @Test
    fun forTheUpdaterAndroidAutosAnswerOrUnreadableNeverNotConnected() {
        auto()
        Auto.answer = CarPresence.PROJECTION
        assertEquals(CarPresence.Reading.Answer(CarPresence.PROJECTION), CarPresence.ask(app))
        Auto.answer = CarPresence.NOT_CONNECTED
        assertEquals(CarPresence.Reading.Answer(CarPresence.NOT_CONNECTED), CarPresence.ask(app))
        for (unreadable in listOf(null, -1, -2)) {
            Auto.answer = unreadable
            assertEquals("$unreadable", CarPresence.Reading.Unreadable, CarPresence.ask(app))
        }
        Auto.answer = 0
    }

    @Test
    fun invalidConnectionStateIsUnreadable() {
        auto()
        for (invalid in listOf(19, 1L shl 32, "unknown", 0.5)) {
            Auto.answer = invalid
            assertEquals("$invalid", CarPresence.Reading.Unreadable, CarPresence.ask(app))
        }
        Auto.answer = 0
    }

    @Test
    fun installedAndroidAutoWithMissingAuthorityIsUnreadable() {
        shadowOf(app.packageManager).installPackage(android.content.pm.PackageInfo().apply {
            packageName = CarPresence.ANDROID_AUTO
            applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = CarPresence.ANDROID_AUTO }
        })
        assertEquals(CarPresence.Reading.Unreadable, CarPresence.ask(app))
    }

    @Test
    fun noAndroidAutoIsNoAnswer() {
        org.junit.Assert.assertNull(CarPresence.read(app))
    }

    @Test
    fun androidAutosAnswerIsReadAndAReadThatFailsIsNoAnswer() {
        auto()
        Auto.answer = CarPresence.PROJECTION
        assertEquals(CarPresence.PROJECTION, CarPresence.read(app))
        Auto.answer = CarPresence.NOT_CONNECTED
        assertEquals(CarPresence.NOT_CONNECTED, CarPresence.read(app))
        // A null cursor, no such column, no row: the question could not be answered. That is
        // not "not connected" (review of P24, MUST).
        for (unreadable in listOf(null, -1, -2)) {
            Auto.answer = unreadable
            org.junit.Assert.assertNull("$unreadable", CarPresence.read(app))
        }
    }

    @Test
    fun aReadThatFailsLeavesAndroidAutosControllerDecidingAndAControllerAsksAgain() {
        auto()
        Auto.answer = -2
        Auto.asked = 0
        val car = CarPresence { 7 }
        car.controller("auto", connected = true)
        car.listen(app)
        // (The read taken, not only asked: P36.)
        org.junit.Assert.assertTrue(waitFor { car.reads >= 1 })
        // The read failed: the bound Android Auto controller still decides.
        org.junit.Assert.assertTrue(car.state.value.connected)
        // Another controller connecting asks again; now Android Auto answers.
        Auto.answer = CarPresence.PROJECTION
        val reads = car.reads
        car.controller("auto-2", connected = true)
        org.junit.Assert.assertTrue(waitFor { car.reads > reads })
        org.junit.Assert.assertTrue(car.state.value.connected)
        // An answer "not connected" now decides, controllers or not.
        Auto.answer = CarPresence.NOT_CONNECTED
        app.sendBroadcast(Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        org.junit.Assert.assertTrue(waitFor { !car.state.value.connected })
    }

    @Test
    fun itAsksAtOnceAndAgainWhenAndroidAutoSaysTheConnectionChanged() {
        auto()
        Auto.answer = CarPresence.PROJECTION
        Auto.asked = 0
        val car = CarPresence { 7 }
        car.listen(app)
        org.junit.Assert.assertTrue(waitFor { car.state.value.connected })
        Auto.answer = CarPresence.NOT_CONNECTED
        app.sendBroadcast(Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        org.junit.Assert.assertTrue(waitFor { !car.state.value.connected })
        assertEquals(CarPresence.Seen(false, 7, 2), car.state.value)
        assertEquals(2, Auto.asked)
    }

    /** The later asks [CarPresence] planned (the beat, a retry), with their delays: the test
     *  sees each delay and runs the ask itself, rather than wait it out (P36). */
    private class Plan {
        class Ask(val delay: Long, val task: Runnable, val future: java.util.concurrent.CompletableFuture<Unit> = java.util.concurrent.CompletableFuture())
        val asks = java.util.concurrent.LinkedBlockingQueue<Ask>()
        fun later(delay: Long, task: Runnable): java.util.concurrent.Future<*> = Ask(delay, task).also { asks += it }.future
        /** The next ask planned; it must come within ten seconds. */
        fun next(): Ask = checkNotNull(asks.poll(10, java.util.concurrent.TimeUnit.SECONDS)) { "no later ask was planned" }
    }

    @Test
    fun inTheCarAndroidAutoIsAskedAgainEveryFiveSecondsAndAFailedReadChangesNothing() {
        auto()
        Auto.answer = CarPresence.PROJECTION
        Auto.asked = 0
        var now = 1_000L
        val car = CarPresence { now }
        val plan = Plan()
        car.listen(app, plan::later)
        org.junit.Assert.assertTrue(waitFor { car.state.value.connected })
        // In the car: asked again five seconds on.
        var beat = plan.next()
        assertEquals(5_000L, beat.delay)
        // Android Auto stops answering (its process died): the ask on the beat changes nothing,
        // and the beat goes on.
        Auto.answer = -2
        val asked = Auto.asked
        beat.task.run()
        org.junit.Assert.assertTrue(Auto.asked > asked)
        org.junit.Assert.assertTrue(car.state.value.connected)
        beat = plan.next()
        assertEquals(5_000L, beat.delay)
        // It says "not connected", with no broadcast (it died, or the broadcast is held back):
        // read on the beat, a disconnect at the read's own time.
        Auto.answer = CarPresence.NOT_CONNECTED
        now = 9_000
        beat.task.run()
        org.junit.Assert.assertFalse(car.state.value.connected)
        assertEquals(9_000L, car.state.value.atMs)
    }

    @Test
    fun aFailedReadIsToldOnlyOnceAndroidAutoHasAnswered() {
        auto()
        Auto.answer = -2
        var told = 0
        val car = CarPresence(unread = { told++ }) { 1 }
        val plan = Plan()
        car.listen(app, plan::later)
        var next = plan.next()
        assertEquals("no answer yet: as on a phone without Android Auto", 0, told)
        Auto.answer = CarPresence.PROJECTION
        next.task.run()
        next = plan.next()
        assertEquals("an answer", 0, told)
        Auto.answer = -2
        next.task.run()
        assertEquals("the read that failed", 1, told)
        plan.next().task.run()
        assertEquals("and each one after it", 2, told)
    }

    @Test
    fun anErrorWhereAFailedReadIsToldDoesNotStopTheAsking() {
        auto()
        Auto.answer = CarPresence.PROJECTION
        val car = CarPresence(unread = { error("the telling failed") }) { 1 }
        val plan = Plan()
        car.listen(app, plan::later)
        val beat = plan.next()
        Auto.answer = -2
        runCatching { beat.task.run() }
        assertEquals("the next ask is planned all the same", 5_000L, plan.next().delay)
        assertEquals(2, car.reads)
    }

    @Test
    fun outOfTheCarWithNoControllerNothingIsAskedOnABeat() {
        auto()
        Auto.answer = CarPresence.NOT_CONNECTED
        // (Listeners left by earlier tests in this process, in the car when they ended, read the
        // stand-in on their own five-second beat until they hear "not connected": let them hear
        // it and stop before counting, so only this test's reads are counted.)
        Thread.sleep(6_000)
        Auto.asked = 0
        val car = CarPresence { 1 }
        val plan = Plan()
        car.listen(app, plan::later)
        // The first read taken, and what follows it planned: nothing at all.
        org.junit.Assert.assertTrue(waitFor { car.reads == 1 })
        assertEquals(1, Auto.asked)
        org.junit.Assert.assertTrue("a later ask was planned: ${plan.asks.map { it.delay }}", plan.asks.isEmpty())
    }

    private fun waitFor(ms: Long = 5_000, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }
}
