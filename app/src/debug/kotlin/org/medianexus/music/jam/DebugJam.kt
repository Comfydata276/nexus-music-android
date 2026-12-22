package org.medianexus.music.jam

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Debug builds only, and only once the rig has asked for it: one of the paper's stand-ins
 * ([JamStandIns]) shown as if it had come from the Jam machine, so that its screens can be walked
 * before there is one. Kept in a file, so that it is still there after Android has stopped the app.
 *
 *     adb shell am broadcast -n org.medianexus.music/.playback.DebugControl --es jam steering
 *     adb shell am broadcast -n org.medianexus.music/.playback.DebugControl --es jam off
 */
object DebugJam {
    private val current = MutableStateFlow<JamLink?>(null)
    val link: StateFlow<JamLink?> = current

    private fun file(context: Context) = File(context.filesDir, "debug-jam.txt")

    fun load(context: Context) {
        val name = runCatching { file(context).readText().trim() }.getOrNull() ?: return
        current.value = JamStandIns.named(name)?.let(::StandInJam)
    }

    /** Shows the stand-in of that name ("off": none). The one already there changes in place, as
     *  the machine's own view does. */
    fun set(context: Context, name: String): String {
        val shown = JamStandIns.named(name)
        runCatching { if (shown == null) file(context).delete() else file(context).writeText(name) }
        val before = current.value as? StandInJam
        if (shown == null) current.value = null
        else if (before != null) before.show(shown)
        else current.value = StandInJam(shown)
        return if (shown == null) "no jam (there are: ${JamStandIns.names.joinToString(" ")})" else "jam: $name"
    }
}

/** A stand-in for the Jam machine: it shows what it is given and keeps the presses it is handed. Of
 *  those it answers only what moves between the pages: Join, Leave and Dismiss. */
class StandInJam(first: Shown = JamStandIns.door, private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }) : JamLink {
    private val state = MutableStateFlow(first)
    private var said = 0L
    override val shown: StateFlow<Shown> = state
    override val words: JamWords = StandInWords
    val presses = java.util.concurrent.CopyOnWriteArrayList<Press>()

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

/** Core's table as it was frozen (`words.rs`, `FIXED`, 9e6bbcc8), for the stand-ins only: the real
 *  one comes from core with the machine. */
val StandInWords = JamWords(
    mapOf(
        "JOIN_A_JAM" to "Join a Jam",
        "JAM_LINK" to "Jam link",
        "PASTE" to "Paste",
        "YOUR_NAME" to "Your name",
        "NAME_RULE" to "Up to 24 characters. Any name will do.",
        "WHERE_IT_PLAYS" to "The music plays on the host's computer. Yours pauses.",
        "MAY_BE_KEPT" to "The host's server may keep a history of the Jam: your name, and what you add or change.",
        "JOIN" to "Join",
        "JOINING" to "Joining…",
        "CANCEL" to "Cancel",
        "OFFLINE" to "Offline mode is on. Turn it off to join a Jam.",
        "HOSTING" to "You're hosting a Jam. End it before you join another.",
        "IN_ONE" to "You're in a Jam. Leave it before you start one.",
        "OPEN_IN_BROWSER" to "Open in browser",
        "JOIN_AGAIN" to "Join again",
        "IN_A_JAM" to "In a Jam",
        "IN_AS" to "You're in as {}.",
        "LEAVE" to "Leave",
        "HERE_NOW" to "Here now",
        "HOST" to "Host",
        "HOST_DOES" to "plays the music",
        "YOU" to "You",
        "GONE" to "Someone who left",
        "PICKED_BY" to "Picked by",
        "TAKE_BACK" to "Take back",
        "TAKING_BACK" to "Taking back…",
        "PLAY_NOW" to "Play now",
        "PLAY_NEXT" to "Play next",
        "ADD_TO_QUEUE" to "Add to queue",
        "REMOVE" to "Remove",
        "CLEAR_QUEUE" to "Clear queue",
        "CLEAR_QUESTION" to "Clear the whole queue? Songs from everyone go.",
        "CLEAR" to "Clear",
        "QUEUE_EMPTY" to "The queue is empty.",
        "MORE_AFTER" to "and {} more after these",
        "FIND_A_SONG" to "Find a song",
        "FIND_HINT" to "Title or artist",
        "TRY_AGAIN" to "Try again",
        "ADD" to "Add",
        "ADDING" to "Adding…",
        "ADDED" to "Added",
        "LEAVE_QUESTION" to "Leave the Jam and play here?",
        "LEAVE_AND_PLAY" to "Leave and play",
        "STAY" to "Stay",
        "ONE_AT_A_TIME" to "Add songs to a Jam one at a time.",
    ),
)
