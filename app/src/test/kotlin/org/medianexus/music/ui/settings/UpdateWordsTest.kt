package org.medianexus.music.ui.settings

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.jam.JamLink
import org.medianexus.music.jam.JamSide
import org.medianexus.music.jam.JamStandIns
import org.medianexus.music.jam.StandInJam
import org.medianexus.music.ui.ComposeAwake
import org.medianexus.music.update.Moment
import org.medianexus.music.update.Updater
import org.medianexus.music.update.Version
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What Settings says an update waits for. A Jam counts as music to the updater, but "once the music
 *  stops" would not be true in one: this phone's own music has stopped already. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UpdateWordsTest {
    @get:Rule val composeAwake = ComposeAwake()

    private val music = "It installs once the music stops and you leave the app."
    private val jam = "It installs once you've left the Jam and the app."

    @Test
    fun inAJamItWaitsForThePersonToLeaveIt() {
        val link = MutableStateFlow<JamLink?>(null)
        var said = ""
        val view = androidx.compose.runtime.mutableStateOf(Updater.View(beta = true, installed = "0.9.1", status = Updater.Status.Idle(0)))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val jams = JamSide(link)
            controller.get().setContent { said = updateWords(view.value, installerUnanswered = false, jams) }
            fun line(now: Updater.View): String {
                view.value = now
                shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
                return said.lines().last()
            }
            fun ready(why: Moment.Why) = view.value.copy(status = Updater.Status.Ready(Version(0, 9, 2), beta = true, why = why), heldBy = null)
            // Waiting by itself, and "Update now" pressed and held by it: the same line.
            fun held() = listOf(line(ready(Moment.Why.SOUNDING)), line(ready(Moment.Why.SOUNDING).copy(heldBy = Moment.Why.SOUNDING)))

            assertEquals("a build without Jams", listOf(music, music), held())
            for ((shown, words) in listOf(
                JamStandIns.door to music, JamStandIns.joining to jam, JamStandIns.inJam(JamStandIns.on) to jam,
                JamStandIns.inJam(JamStandIns.reconnecting) to jam, JamStandIns.left to music,
            )) {
                link.value = StandInJam(shown)
                assertEquals("${shown.stage}", listOf(words, words), held())
            }
            // What else it waits for in a Jam is said as ever.
            link.value = StandInJam(JamStandIns.inJam(JamStandIns.on))
            assertEquals("It installs once the phone is out of the car.", line(ready(Moment.Why.IN_CAR)))
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }
}
