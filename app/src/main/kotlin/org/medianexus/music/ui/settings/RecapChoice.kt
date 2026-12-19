package org.medianexus.music.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import org.medianexus.music.R
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.RecapChoiceView
import org.medianexus.music.nexus.RecapPress
import org.medianexus.music.nexus.RecapWords
import org.medianexus.music.ui.held.HeldPlace
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.parts.Toggle

/** A2: what the person pressed, told to core for this account and life. */
internal fun interface RecapChooser {
    fun choose(scope: JournalScope, press: RecapPress)
}

/**
 * A2: **Settings, About, at a server that takes choices**, in place of the recap row: "Yearly recap
 * recording" as a switch with core's line under it, "Include me in comparisons" under it while
 * core shows it, and "Read what is recorded". Each switch stands where the server last said
 * (core's view), never where it was pressed: a press is told and the switch moves when the answer
 * comes. While the state is not known the row has no position, with core's why under it.
 */
@Composable
internal fun RecapChoiceSetting(view: RecapChoiceView, choose: RecapChooser) {
    val words = view.words
    val scope = view.scope
    // (Under the switch: core's line, then whichever of its passing lines applies now.)
    val passing = when {
        view.switchOn == null -> view.unknownLine
        view.working -> words.saving
        else -> view.line
    }
    SettingRow(words.recordingRow, listOfNotNull(words.recordingLine, passing).joinToString("\n")) {
        view.switchOn?.let { on ->
            Toggle(
                on,
                { want -> choose.choose(scope, if (want) RecapPress.SWITCH_ON else RecapPress.SWITCH_OFF) },
                words.recordingRow,
                Modifier.semantics { stateDescription = if (on) words.on else words.off },
                enabled = !view.working,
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
                enabled = !view.working,
            )
        }
    }
    var reading by remember(scope) { mutableStateOf(false) }
    // (Stacked: the button's words are long, and at large text they would squeeze the row's name.)
    SettingRow(recordedHeading(words), "", stacked = true) {
        TextButton(words.read, onClick = { reading = true })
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
 * language) is not: the notice comes straight back in the new screen with the press still out.
 */
@Composable
internal fun RecapChoiceNotice(view: RecapChoiceView, choose: RecapChooser, close: () -> Unit) {
    val words = view.words
    val scope = view.scope
    val recreating = rememberRecreating(survives = true)
    val finishing = rememberFinishing()
    val latestChoose by rememberUpdatedState(choose)
    DisposableEffect(scope) {
        onDispose { if (!recreating() && finishing()) latestChoose.choose(scope, RecapPress.CLOSED) }
    }
    val dismiss = { choose.choose(scope, RecapPress.CLOSED); close() }
    var reading by remember(scope) { mutableStateOf(false) }
    ListeningDialogFrame(words.title, dismiss, status = if (view.working) words.saving else view.line, actions = {
        TextButton(words.read, onClick = { reading = true }, maxLines = 2)
        TextButton(words.switchOff, onClick = { choose.choose(scope, RecapPress.SWITCH_OFF) }, enabled = !view.working)
        TextButton(words.ok, onClick = { choose.choose(scope, RecapPress.OK) }, enabled = !view.working, primary = true)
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
    LaunchedEffect(view, offer) { offer.choiceSays(view) }
    val showing = first && view.noticeWanted && offer.choiceOpen == view.scope
    // Up in this screen and then hidden by `first` going false under it: it comes back only
    // through the wait (as A1b's notice). A screen made anew starts with nothing up.
    val wasUp = remember(offer) { mutableStateOf(false) }
    LaunchedEffect(showing, view.scope) {
        if (showing) wasUp.value = true
        else if (wasUp.value) { wasUp.value = false; offer.choiceHidden(view.scope) }
    }
    if (!first) return
    if (showing) return RecapChoiceNotice(view, choose, close = { offer.choiceClosed(view) })
    if (!view.noticeWanted || offer.choiceDismissed(view) || !heldQuiet || place.up || carConnected == true) return
    OpensByItself(view.scope, offer, place, carConnected, carSettled) { offer.choiceOpens(view.scope) }
}
