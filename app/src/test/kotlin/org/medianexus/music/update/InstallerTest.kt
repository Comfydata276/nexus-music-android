package org.medianexus.music.update

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The real installer (update/Installer.kt) against Android's PackageInstaller as Robolectric
 * has it (review of P41, round 2: tests at the production boundary): the slow facts are read
 * before the last look, and **the last look and the commit run under the gate** — a Play asked
 * for meanwhile waits for the commit; a reason at the last look commits nothing.
 */
@RunWith(RobolectricTestRunner::class)
class InstallerTest {
    @get:Rule val temp = TemporaryFolder()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val bytes = "an APK, as far as this test goes".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun apk() = File(temp.root, "u.apk").apply { writeBytes(bytes) }

    @Test
    fun the_slow_facts_come_first_then_the_last_look_and_the_commit_under_the_gate() {
        val gate = InstallGate()
        val order = mutableListOf<String>()
        val played = AtomicBoolean(false)
        var player: Thread? = null
        val done = Installer(app, gate).commit(apk(), sha, opened = { order += "opened" }, committed = {
            assertTrue(gate.lockedHere())
            order += "committed"
        }, slow = {
            assertFalse("not under the gate", gate.lockedHere())
            order += "slow"
            Updater.Slow(Car.NOT_CONNECTED, true)
        }) { facts ->
            order += "last look"
            assertEquals(Car.NOT_CONNECTED, facts.car)
            assertTrue("under the gate", gate.lockedHere())
            // A Play asked for now (the player's thread) waits until the commit is made.
            player = Thread { gate.playAsked(); played.set(true) }.apply { start() }
            Thread.sleep(150)
            assertFalse(played.get())
            null
        }
        player!!.join(5_000)
        assertTrue(played.get())
        assertTrue(gate.playWaited)
        assertTrue(done.toString(), done is Updater.Committed.Done)
        assertEquals(listOf("opened", "slow", "last look", "committed"), order)
    }

    @Test
    fun a_reason_at_the_last_look_commits_nothing() {
        val done = Installer(app, InstallGate()).commit(apk(), sha, opened = {}, committed = {}, slow = { Updater.Slow(Car.UNKNOWN, true) }) { "car unknown" }
        assertEquals(Updater.Committed.NotNow("car unknown"), done)
    }

    @Test
    fun other_bytes_are_never_looked_at_or_committed() {
        var looked = false
        val done = Installer(app, InstallGate()).commit(apk(), "00".repeat(32), opened = {}, committed = {}, slow = { Updater.Slow(Car.NOT_CONNECTED, true) }) { looked = true; null }
        assertEquals(Updater.Committed.NotTheBytes, done)
        assertFalse(looked)
    }
}
