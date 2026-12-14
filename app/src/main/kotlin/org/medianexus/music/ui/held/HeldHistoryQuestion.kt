package org.medianexus.music.ui.held

import android.content.res.Configuration
import android.os.SystemClock
import android.view.View
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.nexus.HeldStatus
import org.medianexus.music.nexus.HeldWords
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.nexus.NexusShown
import org.medianexus.music.ui.parts.Field
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.settings.ListeningDialogFrame
import org.medianexus.music.ui.settings.ListeningText

/**
 * Where the question stands on the screen. Kept while the app's process lives (the screens can be
 * made anew under it), and nowhere else. Main thread only.
 */
internal class HeldPlace {
    /** The person opened it themselves: it comes up over whatever is there. */
    var opened by mutableStateOf(false)

    /** It came up. It stays until core no longer asks, giving way only to what is asked first. */
    var up by mutableStateOf(false)
        private set

    /** "Delete it again" was chosen: the password is asked for. What is typed is never here. */
    var deleting by mutableStateOf(false)

    private var said: HeldStatus? = null

    /** Told each change of what core says. Answered, put off, Offline, or another person's: what
     *  was opened or begun is over. */
    fun says(now: HeldStatus?) {
        val before = said
        said = now
        if (now?.ask == true && (before == null || before.backend == now.backend && before.account == now.account)) return
        opened = false
        up = false
        deleting = false
    }

    fun comesUp() {
        up = true
    }

    private var touching = false
    private var touchedAt = Long.MIN_VALUE / 2

    fun touch(down: Boolean, at: Long) {
        touching = down
        touchedAt = at
    }

    /** Nobody is pressing, dragging or scrolling, nor was a moment ago: what comes up is not
     *  answered by a press meant for what was there before. */
    fun handsOff(now: Long) = !touching && now - touchedAt >= HANDS_OFF_MS

    companion object {
        const val HANDS_OFF_MS = 500L
    }
}

/** The person opens the question themselves (the statistics page, "Delete history"). */
internal fun openHeld(graph: Graph) {
    val nexus = graph.nexus ?: return
    // (Pressed just as the history opened: there is nothing to open, and no later word of core's
    // to take this back.)
    if (nexus.held.value == null) return
    graph.heldPlace.opened = true
    nexus.openHeld()
}

/** What the person answers, told to core. */
internal interface HeldTold {
    fun keep()
    fun deleteAgain(password: String)
    fun later()

    /** To the password, or back from it: what was said of the try before is taken away. */
    fun turned()
}

private class NexusHeldTold(private val nexus: Nexus) : HeldTold {
    override fun keep() = nexus.heldKeep()
    override fun deleteAgain(password: String) = nexus.heldDeleteAgain(password)
    override fun later() = nexus.heldLater()
    override fun turned() = nexus.heldTurned()
}

/** The root's: whether a finger is on the screen, or was a moment ago (see [HeldPlace.handsOff]).
 *  It takes nothing of the press. */
internal fun Modifier.heldSeesTouch(place: HeldPlace): Modifier = pointerInput(place) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            place.touch(event.changes.any { it.pressed }, SystemClock.uptimeMillis())
        }
    }
}

/**
 * H1: **the question about a listening history the server holds**, over the app's window.
 *
 * Everything that asks or tells something of its own comes first: the sign-in form, the bar that
 * asks to sign in again, what the server records ([first] is false for those), and any dialog or
 * sheet of the app's or Android's. By itself it comes up only over the plain window, in front,
 * with nobody typing in a field or touching the screen. Opened by the person (the stats page,
 * Settings) it comes up over whatever is there.
 */
@Composable
internal fun HeldHistoryQuestion(graph: Graph, shown: NexusShown?, formUp: Boolean) {
    val nexus = graph.nexus ?: return
    val status by nexus.held.collectAsStateWithLifecycle()
    val told = remember(nexus) { NexusHeldTold(nexus) }
    HeldHistoryQuestion(status, graph.heldPlace, first = shown?.screen == "signed_in" && shown.notice == null && !formUp, told)
}

@Composable
internal fun HeldHistoryQuestion(status: HeldStatus?, place: HeldPlace, first: Boolean, told: HeldTold) {
    LaunchedEffect(status, place) { place.says(status) }
    if (status?.ask != true || !first) return
    if (place.up) return key(status.backend, status.account) { HeldDialog(status, place, told) }
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val opened = place.opened
    LaunchedEffect(place, view, lifecycle, opened) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // (On the main looper, whose delays go by Android's clock, as the touches' times do.)
            withContext(Dispatchers.Main.immediate) {
                // (Twice in a row: one dialog closing for the next leaves the window plain between.)
                var plain = 0
                while (!opened && plain < 2) {
                    delay(PLAIN_LOOK_MS)
                    if (plainWindow(view) && place.handsOff(SystemClock.uptimeMillis())) plain++ else plain = 0
                }
                place.comesUp()
            }
        }
    }
}

private const val PLAIN_LOOK_MS = 250L

/** The app's own window has the focus (no dialog, sheet, menu, permission question or shade over
 *  it), and nobody is typing: the keyboard is away, and with keys of the phone's own no field has
 *  them. */
internal fun plainWindow(view: View): Boolean {
    if (!view.hasWindowFocus()) return false
    if (ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true) return false
    val keys = view.resources.configuration
    val hardware = keys.keyboard == Configuration.KEYBOARD_QWERTY && keys.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES
    return !(hardware && view.onCheckIsTextEditor())
}

@Composable
private fun HeldDialog(status: HeldStatus, place: HeldPlace, told: HeldTold) {
    val password = remember { TextFieldState() }
    fun clear() {
        password.clearText()
        password.undoState.clearHistory()
    }
    DisposableEffect(password) { onDispose { clear() } }
    fun turn(deleting: Boolean) {
        clear()
        place.deleting = deleting
        told.turned()
    }
    val deleting = place.deleting
    val idle = !status.working
    ListeningDialogFrame(
        HeldWords.title,
        // The phone's Back: from the password to the three buttons, from those "Later". Not while
        // an answer is on its way: how it ended is said here.
        close = { if (idle) { if (deleting) turn(false) else told.later() } },
        dismissOutside = false,
        scrollAll = true,
        aboveKeyboard = true,
        status = if (status.working) HeldWords.working else status.words,
        actions = {
            if (deleting) {
                TextButton(stringResource(R.string.back), onClick = { turn(false) }, enabled = idle)
                TextButton(HeldWords.delete, onClick = {
                    if (password.text.isNotEmpty()) {
                        told.deleteAgain(password.text.toString())
                        clear()
                    }
                }, enabled = idle && password.text.isNotEmpty(), danger = true, loading = status.working, maxLines = Int.MAX_VALUE)
            } else {
                TextButton(HeldWords.later, onClick = told::later, enabled = idle, maxLines = Int.MAX_VALUE)
                TextButton(HeldWords.delete, onClick = { turn(true) }, enabled = idle, maxLines = Int.MAX_VALUE)
                TextButton(HeldWords.keep, onClick = told::keep, enabled = idle, maxLines = Int.MAX_VALUE)
            }
        },
    ) {
        if (deleting) {
            ListeningText(HeldWords.password)
            val label = stringResource(R.string.nexus_history_password)
            Field(password, label, placeholder = label, secret = true, enabled = idle,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done))
        } else {
            ListeningText(HeldWords.question)
            ListeningText(HeldWords.meanwhile)
        }
    }
}
