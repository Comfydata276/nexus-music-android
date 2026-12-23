package org.medianexus.music.jam

import android.os.SystemClock
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.medianexus.music.core.Core
import org.medianexus.music.core.CoreException

/** One of the machine's lines, to say something on and to close. */
internal interface JamSpeaks {
    fun say(text: String)
    /** What it was given to say goes first. */
    fun close()
}

/**
 * The phone's side of core's Jam machine (`nexus/jam/joined.rs`, through `native/src/jam_guest.rs`):
 * the one that hands it everything that happens, does each thing it says in order, and comes back
 * when it says. **All of that is on one thread of its own**; whoever presses, and whichever line
 * hears something, leaves it here and goes on. Nothing is decided here, kept on disk or logged.
 *
 * The clock is the one that counts the time asleep. A thing is said to have happened when it did,
 * not when this thread came to it: a Play now is for the moment it was tapped in, whatever Android
 * did to the app since.
 */
internal class JamDesk(
    private val open: (JamDo.Open, (JamHeard) -> Unit) -> JamSpeaks,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    /** Pauses this phone's own player, as a Jam begins; and calls back once it was done, or could
     *  not be. */
    private val pauseOwn: (done: () -> Unit) -> Unit = { it() },
    /** Runs each change of what is shown (the updater's last look must see it whole). */
    private val changing: (() -> Unit) -> Unit = { it() },
) {
    private val thread = ScheduledThreadPoolExecutor(1) { Thread(it, THREAD).apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }

    private val current = MutableStateFlow<JamLink?>(null)
    /** The machine of whoever is signed in; none with nobody. */
    val link: StateFlow<JamLink?> = current

    // ----- This thread's alone
    private var words: JamWords? = null
    private var one: One? = null
    private var name: String? = null
    private val lines = HashMap<Long, JamSpeaks>()
    private var next: ScheduledFuture<*>? = null
    private var seen = true
    private var sounds = false
    /** Asked to pause, and not yet said to have been: until then it counts as sounding, whatever
     *  it did on the way (a Play tapped just before may still get there first). */
    private var pausing = 0

    /**
     * Who is signed in now, by the account's name and never its email address; null: nobody.
     * Another person begins with nothing of the last: they are out of whatever Jam that one was in.
     */
    fun account(name: String?) = thread.execute {
        this.name = name
        out()
    }

    /** Sign out was pressed: out of the Jam now, not when the server has answered. */
    fun signOut() = thread.execute(::out)

    private fun out() {
        one?.let { take(it, JamWhat.Part, clock()) }
        anew()
    }

    /** Whether anybody can see the app. */
    fun sight(seen: Boolean) {
        val now = clock()
        thread.execute {
            this.seen = seen
            one?.let { take(it, JamWhat.Sight(seen), now) }
        }
    }

    /** Whether this phone's own player sounds, or is asked to: by any way at all, the car's and
     *  the notification's too. What that means in a Jam is core's to say. */
    fun sounds(on: Boolean) {
        val now = clock()
        thread.execute {
            sounds = on
            tellSounds(now)
        }
    }

    private val sounding get() = sounds || pausing > 0

    private fun tellSounds(now: Long) {
        one?.let { take(it, JamWhat.Sounds(sounding), now) }
    }

    /** The phone's network came, or went. */
    fun network(up: Boolean) = one(JamWhat.Network(up))

    private fun one(what: JamWhat) {
        val now = clock()
        thread.execute { one?.let { take(it, what, now) } }
    }

    private inner class One(val turn: Long, first: Shown, override val words: JamWords) : JamLink {
        val state = MutableStateFlow(first)
        override val shown: StateFlow<Shown> = state
        override fun now() = clock()
        override fun press(press: Press) = happened(this, JamWhat.Pressed(press))
    }

    /** From any thread. */
    private fun happened(to: One, what: JamWhat) {
        val now = clock()
        thread.execute { take(to, what, now) }
    }

    /** A new machine, for [name]. */
    private fun anew() {
        val before = one
        one = null
        next?.cancel(false)
        next = null
        lines.values.forEach(JamSpeaks::close)
        lines.clear()
        val made = try {
            val answer = Core.jamAccount(name, before?.turn, sounding)
            answer.shown?.let { shown -> One(answer.turn, shown, words ?: Core.jamWords().also { words = it }) }
        } catch (_: CoreException) {
            null
        }
        one = made
        current.value = made
        if (made != null && !seen) take(made, JamWhat.Sight(false), clock())
    }

    private fun take(to: One, what: JamWhat, now: Long) {
        // (Another account's by now.)
        if (one !== to) return
        if (what is JamWhat.Line && (what.heard is JamHeard.Closed || what.heard is JamHeard.Refused)) lines.remove(what.line)
        val answer = try {
            Core.jamTurn(to.turn, now, what)
        } catch (_: CoreException) {
            // The library stopped in the middle of it. Nobody is left on a page that answers nothing:
            // they are out of the Jam, at the door of a new machine.
            return anew()
        }
        for (each in answer.todo) does(to, each)
        answer.shown?.let { shown ->
            val last = to.state.value.jam?.song?.picture
            changing { to.state.value = if (answer.samePicture) shown.with(last) else shown }
        }
        next?.cancel(false)
        // (Never at once again and again, and never slept through: this delay does not count the
        // time asleep, and the machine is always told the real time.)
        next = answer.due?.let { due -> thread.schedule({ take(to, JamWhat.Tick, clock()) }, (due - clock()).coerceIn(1, 60_000), MILLISECONDS) }
        // Last, as it is a turn of its own: the machine hears at once that it counts as sounding,
        // also on a phone that was silent.
        if (answer.pause) {
            pausing++
            tellSounds(now)
            pauseOwn { thread.execute { pausing--; tellSounds(clock()) } }
        }
    }

    private fun does(to: One, what: JamDo) {
        when (what) {
            is JamDo.Open -> {
                val line = what.line
                try {
                    lines[line] = open(what) { heard -> happened(to, JamWhat.Line(line, heard)) }
                } catch (_: RuntimeException) {
                    happened(to, JamWhat.Line(line, JamHeard.Closed))
                }
            }
            // (One that cannot take it any more says by itself that it is gone.)
            is JamDo.Send -> lines[what.line]?.say(what.text)
            is JamDo.Close -> lines.remove(what.line)?.close()
        }
    }

    private fun Shown.with(picture: Picture?): Shown {
        val song = jam?.song ?: return this
        return copy(jam = jam.copy(song = song.copy(picture = picture)))
    }

    companion object {
        const val THREAD = "nexus-jam"
    }
}
