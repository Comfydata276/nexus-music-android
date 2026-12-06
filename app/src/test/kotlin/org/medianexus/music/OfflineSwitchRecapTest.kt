package org.medianexus.music

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.nexus.RecapAction
import org.medianexus.music.nexus.RecordedActions
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** P69 Part 2: the person's Offline switch is recorded once, under the press, once the setting
 *  is on the disk; the same value again, or a change the app makes itself, is nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class OfflineSwitchRecapTest {
    @get:Rule val databasesClosed = DatabasesClosed()

    @Test
    fun onlyThePersonsSwitchIsRecordedAndOnlyOnceKept() = runBlocking<Unit> {
        val graph = RuntimeEnvironment.getApplication().graph
        graph.session.restored()
        val recap = RecordedActions()
        graph.offlineActions = recap
        graph.switchOffline(true)
        val recorded = withTimeout(30_000) { recap.arrived.receive() }
        assertEquals(recap.presses.single(), recorded.press)
        assertEquals(listOf(RecapAction.OfflineSwitched(true)), recorded.actions)
        assertEquals(true, graph.settings.state.value.offline)
        // The same value again: no press, nothing recorded.
        graph.switchOffline(true)
        // The app's own change (as a setting read at start-up) does not come this way.
        graph.settings.update { it.copy(offline = false) }
        graph.settings.flush()
        assertEquals(1, recap.presses.size)
        assertEquals(1, recap.records.size)
        // And switched back by the person: recorded.
        graph.switchOffline(true)
        assertEquals(listOf(RecapAction.OfflineSwitched(true)), withTimeout(30_000) { recap.arrived.receive() }.actions)
        graph.settings.update { it.copy(offline = false) }
        graph.settings.flush()
    }
}
