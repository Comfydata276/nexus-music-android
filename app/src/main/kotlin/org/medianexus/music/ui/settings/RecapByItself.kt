package org.medianexus.music.ui.settings

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.medianexus.music.Graph
import org.medianexus.music.nexus.JournalScope
import org.medianexus.music.nexus.NexusShown
import org.medianexus.music.nexus.RecapStatus
import org.medianexus.music.ui.held.HeldPlace
import org.medianexus.music.ui.held.plainWindow

/**
 * RECAP-A1: **the yearly recap notice opens by itself once**, as Windows opens it (`RECAP_OFFERED`
 * in signin.rs): once per account and sign-in life while this process lives, while core offers it
 * and the device records. Later closes it for the run; Read in Settings still opens it. Accepted,
 * a later notice may open once again (as Windows). Kept while the process lives, nowhere else.
 * Main thread only.
 */
internal class RecapOffer {
    private var offered: JournalScope? = null

    /** The account and life it is open for, having opened by itself. */
    var open by mutableStateOf<JournalScope?>(null)
        private set

    fun offered(scope: JournalScope) = offered == scope

    /** Told each change of core's status: another account's, or none, ends what was open. */
    fun says(status: RecapStatus?) {
        if (status?.confirmed == true) offered = null
        if (status?.scope != open) open = null
    }

    fun opens(scope: JournalScope) {
        if (offered == scope) return
        offered = scope
        open = scope
    }

    fun closed() {
        open = null
    }

    /** Hidden while up (the sign-in's own screens, or not recording): not yet had, so it comes back
     *  only as it first opens, through the wait. */
    fun hidden(scope: JournalScope) {
        if (open != scope) return
        open = null
        offered = null
    }

    /** A2: the one-time notice's account and life, open having come up by itself. Whether it is
     *  wanted at all is core's (`notice_wanted`); this only keeps it up across a recreation. */
    var choiceOpen by mutableStateOf<JournalScope?>(null)
        private set

    /** The view it was closed on (back, a tap outside): it does not come up again until core's
     *  view changes (core puts it off for the run on that close, or, with a press out, answers). */
    private var dismissed: org.medianexus.music.nexus.RecapChoiceView? = null

    /** A2: the account and life whose one-time notice is on screen now (Settings says its failure
     *  line there, not under the switch). */
    var choiceShown by mutableStateOf<JournalScope?>(null)
        private set

    fun choiceShows(scope: JournalScope?) {
        choiceShown = scope
    }

    fun choiceSays(view: org.medianexus.music.nexus.RecapChoiceView?) {
        if (view == null || !view.noticeWanted || view.scope != choiceOpen) choiceOpen = null
        if (dismissed != view) dismissed = null
    }

    fun choiceOpens(scope: JournalScope) {
        choiceOpen = scope
    }

    fun choiceClosed(view: org.medianexus.music.nexus.RecapChoiceView) {
        choiceOpen = null
        dismissed = view
    }

    fun choiceDismissed(view: org.medianexus.music.nexus.RecapChoiceView) = dismissed == view

    fun choiceHidden(scope: JournalScope) {
        if (choiceOpen == scope) choiceOpen = null
    }

    /** Opened from Read in Settings: had this run, as one opened by itself. */
    fun seen(scope: JournalScope) {
        offered = scope
    }
}

/** Core offers this account the notice with Later and Accept, as Read would open it. */
internal fun recapOffered(status: RecapStatus?): Boolean =
    status != null && status.readable && !status.confirmed && status.row != "accepted" && status.notice != null

internal const val CAR_SETTLE_WAIT_MS = 2_000L

/** Outcome of checking Android Auto's connection state before opening the recap notice by itself. */
internal enum class RecapCarGate { BLOCK, WAIT_SETTLE, ALLOW }

/** Pure decision for opening the recap notice by itself given Android Auto's state:
 *  - connected (`true`): BLOCK (never open, never spend the once)
 *  - not connected (`false`): ALLOW
 *  - unknown (`null`) after the initial read settled or after [boundMs]: ALLOW (behaves as today)
 *  - unknown (`null`) before the initial read settles and within [boundMs]: WAIT_SETTLE. */
internal fun recapCarGate(
    carConnected: Boolean?,
    carSettled: Boolean,
    unknownElapsedMs: Long = 0L,
    boundMs: Long = CAR_SETTLE_WAIT_MS,
): RecapCarGate = when {
    carConnected == true -> RecapCarGate.BLOCK
    carConnected == false -> RecapCarGate.ALLOW
    carSettled || unknownElapsedMs >= boundMs -> RecapCarGate.ALLOW
    else -> RecapCarGate.WAIT_SETTLE
}

@Composable
internal fun RecapNoticeByItself(graph: Graph, shown: NexusShown?, formUp: Boolean) {
    val nexus = graph.nexus ?: return
    val recap by nexus.recapStatus.collectAsStateWithLifecycle()
    val choice by nexus.recapChoice.collectAsStateWithLifecycle()
    val choose = remember(nexus) { NexusRecapChooser(nexus) }
    val records by nexus.recordsNow.collectAsStateWithLifecycle()
    val held by nexus.held.collectAsStateWithLifecycle()
    val car by graph.car.state.collectAsStateWithLifecycle()
    val carSettled by graph.car.settled.collectAsStateWithLifecycle()
    val carConnected = remember(car, carSettled) { graph.car.recordedConnection() }
    val told = remember(nexus) { NexusRecapTold(nexus) }
    // After the sign-in form, its bar and the sign-in notice, as the held-history question waits.
    val signedIn = shown?.screen == "signed_in" && shown.notice == null && !formUp
    RecapNoticeByItself(recap, graph.recapOffer, signedIn && records, held?.ask != true, graph.heldPlace, told, carConnected, carSettled, choice, choose)
}

/** [first]: nothing of the sign-in's is in front, and the device records. [heldQuiet]: the
 *  held-history question is not asking; it goes first, and opens only over a plain window. */
@Composable
internal fun RecapNoticeByItself(
    status: RecapStatus?,
    offer: RecapOffer,
    first: Boolean,
    heldQuiet: Boolean,
    place: HeldPlace,
    told: RecapNoticeTold,
    carConnected: Boolean? = null,
    carSettled: Boolean = true,
    choice: org.medianexus.music.nexus.RecapChoiceView? = null,
    choose: RecapChooser = RecapChooser.NONE,
) {
    // A2: a server that takes choices has the one-time notice instead (core offers no other there).
    // Told every view, none included: a view lost lets go of what was open for it (R-A2P must fix 1).
    LaunchedEffect(choice, offer) { offer.choiceSays(choice) }
    if (choice != null) return RecapChoiceByItself(choice, offer, first, heldQuiet, place, choose, carConnected, carSettled)
    LaunchedEffect(status, offer) { offer.says(status) }
    // RECAP-A1b: up in this screen and then hidden by `first` going false under it. (A screen made
    // anew starts with nothing up, so its first frames, before `shown` arrives, hide nothing.)
    val owned = status != null && first && offer.open == status.scope && recapNoticeText(status) != null
    val wasUp = remember(offer) { mutableStateOf(false) }
    // R-A2P round 2, item 3: as the one-time notice, a window is not made with the car in the way
    // (a car not known yet is, unless this screen's own wait opened it); one already up stays.
    // Blocked at its making, it lets go, and comes back only through the wait.
    val waited = remember(offer) { mutableStateOf(false) }
    val carInTheWay = carConnected == true || carConnected == null && !carSettled && !waited.value
    val showing = owned && (wasUp.value || !carInTheWay)
    LaunchedEffect(showing, owned, status?.scope) {
        if (showing) wasUp.value = true
        else if (wasUp.value || owned) { wasUp.value = false; waited.value = false; status?.scope?.let(offer::hidden) }
    }
    if (status == null || !first) return
    val text = recapNoticeText(status)
    if (showing && text != null) return RecapNotice(status, text, told, close = offer::closed, survivesRecreation = true)
    if (!recapOffered(status) || offer.offered(status.scope) || !heldQuiet || place.up || carConnected == true) return
    OpensByItself(status.scope, offer, place, carConnected, carSettled) { waited.value = true; offer.opens(status.scope) }
}

/**
 * The wait both notices open through: in front, over the plain window, with nobody touching it (as
 * the held-history question), and after CarPresence's initial read settles (or CAR_SETTLE_WAIT_MS
 * elapses): a press meant for what was there never answers it, and cold-starting in a car never
 * opens it. A car connecting meanwhile takes the caller out of the composition, and the wait with it.
 */
@Composable
internal fun OpensByItself(
    key: JournalScope,
    offer: RecapOffer,
    place: HeldPlace,
    carConnected: Boolean?,
    carSettled: Boolean,
    opens: () -> Unit,
) {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestCarConnected by rememberUpdatedState(carConnected)
    val latestCarSettled by rememberUpdatedState(carSettled)
    val latestOpens by rememberUpdatedState(opens)
    LaunchedEffect(key, offer, view, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            withContext(Dispatchers.Main.immediate) {
                var plain = 0
                val settleStart = SystemClock.uptimeMillis()
                while (plain < 2) {
                    delay(250)
                    val now = SystemClock.uptimeMillis()
                    val gate = recapCarGate(latestCarConnected, latestCarSettled, now - settleStart)
                    if (gate == RecapCarGate.ALLOW && plainWindow(view) && place.handsOff(now)) plain++ else plain = 0
                }
                latestOpens()
            }
        }
    }
}
