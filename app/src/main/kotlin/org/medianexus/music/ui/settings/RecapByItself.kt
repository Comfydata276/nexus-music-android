package org.medianexus.music.ui.settings

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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

    /** Opened from Read in Settings: had this run, as one opened by itself. */
    fun seen(scope: JournalScope) {
        offered = scope
    }
}

/** Core offers this account the notice with Later and Accept, as Read would open it. */
internal fun recapOffered(status: RecapStatus?): Boolean =
    status != null && status.readable && !status.confirmed && status.row != "accepted" && status.notice != null

/** Whether Android Auto's car state allows the recap notice to open by itself: false while
 *  connected to the car, true when not connected or unknown (unknown behaves as today). */
internal fun recapCarAllows(carConnected: Boolean?): Boolean = carConnected != true

@Composable
internal fun RecapNoticeByItself(graph: Graph, shown: NexusShown?, formUp: Boolean) {
    val nexus = graph.nexus ?: return
    val recap by nexus.recapStatus.collectAsStateWithLifecycle()
    val records by nexus.recordsNow.collectAsStateWithLifecycle()
    val held by nexus.held.collectAsStateWithLifecycle()
    val car by graph.car.state.collectAsStateWithLifecycle()
    val carConnected = remember(car) { graph.car.recordedConnection() }
    val told = remember(nexus) { NexusRecapTold(nexus) }
    // After the sign-in form, its bar and the sign-in notice, as the held-history question waits.
    val signedIn = shown?.screen == "signed_in" && shown.notice == null && !formUp
    RecapNoticeByItself(recap, graph.recapOffer, signedIn && records, held?.ask != true, graph.heldPlace, told, carConnected)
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
) {
    LaunchedEffect(status, offer) { offer.says(status) }
    // RECAP-A1b: up in this screen and then hidden by `first` going false under it. (A screen made
    // anew starts with nothing up, so its first frames, before `shown` arrives, hide nothing.)
    val showing = status != null && first && offer.open == status.scope && recapNoticeText(status) != null
    val wasUp = remember(offer) { mutableStateOf(false) }
    LaunchedEffect(showing, status?.scope) {
        if (showing) wasUp.value = true
        else if (wasUp.value) { wasUp.value = false; status?.scope?.let(offer::hidden) }
    }
    if (status == null || !first) return
    val text = recapNoticeText(status)
    if (showing && text != null) return RecapNotice(status, text, told, close = offer::closed, survivesRecreation = true)
    if (!recapOffered(status) || offer.offered(status.scope) || !heldQuiet || place.up || !recapCarAllows(carConnected)) return
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(status.scope, offer, view, lifecycle) {
        // In front, over the plain window, with nobody touching it (as the held-history question):
        // a press meant for what was there never answers it.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            withContext(Dispatchers.Main.immediate) {
                var plain = 0
                while (plain < 2) {
                    delay(250)
                    if (plainWindow(view) && place.handsOff(SystemClock.uptimeMillis())) plain++ else plain = 0
                }
                offer.opens(status.scope)
            }
        }
    }
}
