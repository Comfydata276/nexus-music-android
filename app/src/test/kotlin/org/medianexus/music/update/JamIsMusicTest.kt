package org.medianexus.music.update

import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.App
import org.medianexus.music.graph
import org.medianexus.music.jam.InTheApp
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Being in a Jam, or on the way into one, is music playing to the updater, which knows all of what
 *  that means already ([UpdaterTest]): both what it asks and what it is told say so. */
@RunWith(RobolectricTestRunner::class)
@Config(application = App::class)
class JamIsMusicTest {
    private val app = ApplicationProvider.getApplicationContext<App>()

    @Test
    fun aJamCountsFromTheJoinUntilItIsLeftAndNothingElseOfItDoes() {
        val told = CopyOnWriteArrayList<Boolean>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            scope.launch { Updates.musics(app.graph).collect { told += it } }
            for ((shown, counts) in listOf("off" to false, "door" to false, "joining" to true, "steering" to true, "reconnecting" to true,
                "waiting" to true, "ended" to false, "door" to false, "joining" to true, "door" to false)) {
                InTheApp.set(app, shown)
                assertEquals(shown, counts, Updates.music(app.graph))
                assertEquals("$shown, as told", counts, told.last())
            }
            assertEquals("told as it changes, and only then", listOf(false, true, false, true, false), told.toList())
            // Leaving one with the phone's own music on is no quiet.
            InTheApp.set(app, "steering")
            app.graph.sounding.value = true
            InTheApp.set(app, "door")
            assertEquals(true, Updates.music(app.graph))
            assertEquals(listOf(false, true, false, true, false, true), told.toList())
        } finally {
            app.graph.sounding.value = false
            InTheApp.set(app, "off")
            scope.cancel()
        }
    }
}
