package org.medianexus.music.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.medianexus.music.R
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.RecapChoiceView
import org.medianexus.music.nexus.RecapPress
import org.medianexus.music.nexus.RecapWords
import org.medianexus.music.ui.held.HeldPlace
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.Toggle

/** A2: what the person pressed, told to core for this account and life. */
internal interface RecapChooser {
    fun choose(scope: JournalScope, press: RecapPress)

    /** A write press of this phone's is out and not yet answered ([org.medianexus.music.nexus.RecapPressGate]):
     *  the notice's OK and Switch off and both switches take no press meanwhile. */
    val busy: StateFlow<Boolean> get() = NOT_BUSY

    companion object {
        val NOT_BUSY: StateFlow<Boolean> = MutableStateFlow(false)
        val NONE: RecapChooser = object : RecapChooser {
            override fun choose(scope: JournalScope, press: RecapPress) {}
        }
    }
}

/**
 * A2: **Settings, About, at a server that takes choices**, in place of the recap row: "Yearly recap
 * recording" as a switch with core's line under it, "Include me in comparisons" under it while
 * core shows it, and "Read what is recorded". Each switch stands where the server last said
 * (core's view), never where it was pressed: a press is told and the switch moves when the answer
 * comes. While the state is not known the row has no position, with core's why under it.
 */
@Composable
internal fun RecapChoiceSetting(view: RecapChoiceView, choose: RecapChooser, noticeUp: Boolean = false) {
    val words = view.words
    val scope = view.scope
    val busy by choose.busy.collectAsStateWithLifecycle()
    val takes = !view.working && !busy
    // (Under the switch: core's line, then whichever of its passing lines applies now. A failure
    // line is said on the notice while the notice is up, as that is where its press was made.)
    val passing = when {
        view.switchOn == null -> view.unknownLine
        view.working -> words.saving
        noticeUp -> null
        else -> view.line
    }
    SettingRow(words.recordingRow, listOfNotNull(words.recordingLine, passing).joinToString("\n")) {
        view.switchOn?.let { on ->
            Toggle(
                on,
                { want -> choose.choose(scope, if (want) RecapPress.SWITCH_ON else RecapPress.SWITCH_OFF) },
                words.recordingRow,
                Modifier.semantics { stateDescription = if (on) words.on else words.off },
                enabled = takes,
            )
        }
    }
    view.comparisons?.let { isIn ->
        SettingRow(words.comparisonsRow, "", nested = true) {
            Toggle(
                isIn,
                { want -> choose.choose(scope, if (want) RecapPress.REJOIN_COMPARISONS else RecapPress.LEAVE_COMPARISONS) },
                words.comparisonsRow,
                Modifier.semantics { stateDescription = if (isIn) words.on else words.off },
                enabled = takes,
            )
        }
    }
    var reading by remember(scope) { mutableStateOf(false) }
    // Titled as Windows titles it: the first line of core's words.recorded ("What this server
    // records"), with core's words.read on the button beside it (the lead's ruling of 20 Dec).
    SettingRow(recordedHeading(words), "") {
        TextButton(words.read, onClick = { reading = true }, maxLines = 2)
    }
    if (reading) RecapRecorded(words, close = { reading = false })
}

/** The existing text of what is recorded, heading first, as "Read what is recorded" opens it:
 *  no Accept, and nothing told. */
@Composable
internal fun RecapRecorded(words: RecapWords, close: () -> Unit) {
    ListeningDialogFrame(recordedHeading(words), close, actions = {
        TextButton(stringResource(R.string.nexus_listening_done), onClick = close, primary = true)
    }) {
        recordedBody(words).split("\n\n").forEach { ListeningText(it) }
    }
}

private fun recordedHeading(words: RecapWords) = words.recorded.substringBefore("\n\n")
private fun recordedBody(words: RecapWords) = words.recorded.substringAfter("\n\n", words.recorded)

/**
 * A2: **the one-time notice**, core's words: OK and Switch off are told to core and settle it only
 * when core's view says so (the notice goes when `notice_wanted` does); "Read what is recorded"
 * opens the text over it and tells nothing. Back or a tap outside tells Closed (core puts it off
 * for this run). While a press is out its buttons take no press and core's saving word shows; a
 * failure shows core's line and the notice stays.
 *
 * The activity finishing for good is a close too ("the app closing"), but a recreation (text size,
 * language) is not: the press stays out in core, and the new screen shows the notice again at
 * once if nothing is in the way, or through the wait if something is (see [RecapChoiceByItself]).
 */
@Composable
internal fun RecapChoiceNotice(view: RecapChoiceView, choose: RecapChooser, close: () -> Unit) {
    val words = view.words
    val scope = view.scope
    val busy by choose.busy.collectAsStateWithLifecycle()
    val takes = !view.working && !busy
    val recreating = rememberRecreating(survives = true)
    val finishing = rememberFinishing()
    val latestChoose by rememberUpdatedState(choose)
    DisposableEffect(scope) {
        onDispose { if (!recreating() && finishing()) latestChoose.choose(scope, RecapPress.CLOSED) }
    }
    val dismiss = { choose.choose(scope, RecapPress.CLOSED); close() }
    var reading by remember(scope) { mutableStateOf(false) }
    ListeningDialogFrame(words.title, dismiss, status = if (view.working || busy) words.saving else view.line, scrollText = true, actions = {
        TextButton(words.read, onClick = { reading = true }, maxLines = 2)
        TextButton(words.switchOff, onClick = { choose.choose(scope, RecapPress.SWITCH_OFF) }, enabled = takes)
        TextButton(words.ok, onClick = { choose.choose(scope, RecapPress.OK) }, enabled = takes, primary = true)
    }) {
        words.body.split("\n\n").forEach { ListeningText(it) }
    }
    if (reading) RecapRecorded(words, close = { reading = false })
}

/**
 * A2: the one-time notice **through the same host** as the recap notice opens by itself: wanted by
 * core (`notice_wanted`: this run's `not_told`, not put off), after the sign-in's own screens and
 * the held-history question, over the plain window with nobody touching it, never while a car is
 * connected. Whether it is wanted is core's alone; the host only finds the moment.
 *
 * R-A2P must fix 1: **a window is only ever made with nothing in the way.** Every blocker (a car
 * connected or not yet known, the held-history question, its place up) is checked again in the very
 * composition that would make the window, including one restored after a recreation from Graph's
 * [RecapOffer.choiceOpen]. Blocked there, the ownership is let go (nothing is told: no Closed, and a
 * press that is out stays out in core) and it comes back only through the wait. A window already
 * up in this screen is not closed by a car arriving.
 */
@Composable
internal fun RecapChoiceByItself(
    view: RecapChoiceView,
    offer: RecapOffer,
    first: Boolean,
    heldQuiet: Boolean,
    place: HeldPlace,
    choose: RecapChooser,
    carConnected: Boolean?,
    carSettled: Boolean,
) {
    val owned = first && view.noticeWanted && offer.choiceOpen == view.scope
    // Up in THIS screen: made with nothing in the way, it stays (a screen made anew starts with
    // nothing up, so a restored notice is checked again).
    val wasUp = remember(offer) { mutableStateOf(false) }
    // Opened by this screen's own wait, which has just found the car settled (or waited out its
    // bound): a car not known yet is not in the way then; restored from Graph, it is.
    val waited = remember(offer) { mutableStateOf(false) }
    val carInTheWay = carConnected == true || carConnected == null && !carSettled && !waited.value
    val blocked = !heldQuiet || place.up || carInTheWay
    val showing = owned && (wasUp.value || !blocked)
    SideEffect { if (showing && !wasUp.value) wasUp.value = true }
    // Not shown while this screen holds its ownership (hidden by the sign-in's screens, blocked at
    // its making, or no longer wanted): let go, so it comes back only through the wait.
    LaunchedEffect(showing, owned, view.scope) {
        if (!showing && (wasUp.value || owned)) {
            wasUp.value = false
            waited.value = false
            offer.choiceHidden(view.scope)
        }
    }
    if (!first) return
    if (showing) {
        DisposableEffect(view.scope) {
            offer.choiceShows(view.scope)
            onDispose { offer.choiceShows(null) }
        }
        return RecapChoiceNotice(view, choose, close = { offer.choiceClosed(view) })
    }
    if (!view.noticeWanted || offer.choiceDismissed(view) || carConnected == true || !heldQuiet || place.up) return
    OpensByItself(view.scope, offer, place, carConnected, carSettled) {
        waited.value = true
        offer.choiceOpens(view.scope)
    }
}
