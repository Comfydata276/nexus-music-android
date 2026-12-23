package org.medianexus.music.jam

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.medianexus.music.core.Core
import org.medianexus.music.graph

/** A stand-in for the Jam machine: it shows what it is given and keeps the presses it is handed. Of
 *  those it answers only what moves between the pages: Join, Leave and Dismiss. */
class StandInJam(first: Shown = JamStandIns.door, private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }) : JamLink {
    private val state = MutableStateFlow(first)
    private var said = 0L
    override val shown: StateFlow<Shown> = state
    override val words: JamWords = StandInWords
    val presses = CopyOnWriteArrayList<Press>()

    override fun now(): Long = clock()

    fun show(next: Shown) {
        state.value = next
    }

    override fun press(press: Press) {
        presses += press
        when (press) {
            is Press.Join -> state.value = JamStandIns.joining
            // Cancel says nothing; somebody who was in reads that they left. Both are at the door.
            Press.Leave -> state.value = when (state.value.stage) {
                Stage.IN -> JamStandIns.left.copy(message = Message(++said, "You left the Jam."))
                Stage.JOINING -> JamStandIns.left
                else -> state.value
            }
            Press.Dismiss -> state.value = JamStandIns.door
            else -> Unit
        }
    }
}

/** Core's own table. (Off the main thread, which may not be the one that loads the library.) */
val StandInWords: JamWords by lazy {
    lateinit var words: JamWords
    thread { words = Core.jamWords() }.join()
    words
}

/** Shows the app one of the paper's stand-ins ("off": none) as if it came from the machine, which an
 *  app built without `-PnexusJamGuest=true` does not have. The one already there changes in place. */
object InTheApp {
    fun link(app: Context): MutableStateFlow<JamLink?> = app.graph.jams.link as MutableStateFlow<JamLink?>

    fun set(app: Context, name: String) {
        val shown = JamStandIns.named(name)
        val before = link(app).value as? StandInJam
        if (shown == null) link(app).value = null
        else if (before != null) before.show(shown)
        else link(app).value = StandInJam(shown)
    }
}
