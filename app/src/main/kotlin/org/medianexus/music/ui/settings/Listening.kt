package org.medianexus.music.ui.settings

import org.medianexus.music.ui.shell.Confirmations
import org.medianexus.music.ui.shell.ConfirmWords
import org.medianexus.music.ui.shell.Host
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.medianexus.music.ui.parts.ToastDialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.medianexus.music.Graph
import org.medianexus.music.R
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.ListeningResult
import org.medianexus.music.nexus.StatsWords
import org.medianexus.music.ui.parts.retryCountdown
import org.medianexus.music.ui.parts.retryButtonWords
import org.medianexus.music.ui.parts.retryRemaining
import org.medianexus.music.ui.parts.Field
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.theme.Theme

@Composable
internal fun RecordingSetting(graph: Graph) {
    val nexus = graph.nexus ?: return
    val recap by nexus.recapStatus.collectAsStateWithLifecycle()
    val choice by nexus.recapChoice.collectAsStateWithLifecycle()
    val inFront = !org.medianexus.music.ui.shell.LocalUi.current.nowPlaying
    RecordingSetting(recap, remember(nexus) { NexusRecapTold(nexus) }, seen = graph.recapOffer::seen,
        choice = choice, choose = remember(nexus) { NexusRecapChooser(nexus) },
        noticeUp = choice?.scope?.let { it == graph.recapOffer.choiceShown } == true, inFront = inFront)
}

@Composable
internal fun RecordingSetting(
    recap: org.medianexus.music.nexus.RecapStatus?,
    told: RecapNoticeTold,
    seen: (org.medianexus.music.nexus.JournalScope) -> Unit = {},
    choice: org.medianexus.music.nexus.RecapChoiceView? = null,
    choose: RecapChooser = RecapChooser.NONE,
    /** The one-time notice is up over this (its failure line is said there, not here). */
    noticeUp: Boolean = false,
    inFront: Boolean = true,
) {
    // (Told as Settings' About section shows, as Windows tells it, row or no row: core asks only
    // when it has something to ask.)
    if (inFront) RecapRowWanted(told)
    // A2: at a server that takes choices, the two switches and Read, from core's view alone (the
    // old row's words are not drawn there: they speak of the old notice).
    if (choice != null) return RecapChoiceSetting(choice, choose, noticeUp)
    // P74 R4: no recap status from core (signed out, or no word from the server yet this run:
    // started offline or with the server down), no row, as on Windows: never a title with no
    // words, and never the sign-in notice opened from here. It appears when core gives a status.
    val status = recap ?: return
    // (Keyed by the account: another account signed in, or none, closes the dialog, and its
    // close is told as every close is: RecapNotice.)
    var open by remember(status.scope) { mutableStateOf(false) }
    // C54: core's row in core's words (`row_words`), drawn as they come. P74 R14: a press on Read
    // always asks core again (`recap_refresh`), on every row, also one that opens nothing (so Read
    // is never disabled), and opens the notice only when core says the row has one to open
    // (`RecapRow::readable`, from the bridge). Its text is core's: the offered notice, or for an
    // accepted row the accepted text (`accepted_text`).
    SettingRow(stringResource(R.string.nexus_records_title), status.rowWords.orEmpty()) {
        TextButton(stringResource(R.string.nexus_records_read), onClick = {
            told.refresh(status.scope)
            if (status.readable && recapNoticeText(status) != null) { open = true; seen(status.scope) }
        })
    }
    // (Once open it stays while core gives it text, whatever the row says meanwhile: an Accept that
    // fails leaves the offered notice up with core's words beside its buttons, and one that is
    // taken turns it into the accepted text with Done.)
    val text = recapNoticeText(status)
    if (open && text != null) RecapNotice(status, text, told, close = { open = false })
}

/** The notice's paragraphs as Read opens them, core's: offered, the notice below its heading
 *  (as the dialog's title is the row's); accepted, the accepted text core gives. */
internal fun recapNoticeText(status: org.medianexus.music.nexus.RecapStatus): String? = when {
    status.confirmed || status.row == "accepted" -> status.acceptedText
    else -> status.notice?.substringAfter("\n\n")
}

/**
 * C54, C64: the app says only "in view" and "out of view", and core does the rest (it asks again
 * every 15 s while the row is in view, never while it is out). `recap_wanted` ("in view") is
 * told when the row comes into view and each time the app comes back to the front with it
 * showing (the activity's ON_START); `recap_unwanted` ("out of view") when the app goes to the
 * background or the screen turns off with it showing (ON_STOP) and when the row leaves the
 * screen (it leaves the composition), so a phone left on that screen in a pocket asks nothing.
 * From the lifecycle's own callbacks and the row joining or leaving the composition, never from
 * a recomposition (the P72 lesson). The app keeps no timer, pacing or retry of its own.
 */
@Composable
private fun RecapRowWanted(told: RecapNoticeTold) {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(told, owner) {
        val edges = RecapRowEdges(told)
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event -> edges.lifecycle(event) }
        // (Added while started, it is told ON_START at once: the row came into view.)
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            edges.left()
        }
    }
}

/** The recap row's two edges, each told once per change (main thread only). */
internal class RecapRowEdges(private val told: RecapNoticeTold) {
    private var inView = false

    fun lifecycle(event: androidx.lifecycle.Lifecycle.Event) = when (event) {
        androidx.lifecycle.Lifecycle.Event.ON_START -> shown(true)
        androidx.lifecycle.Lifecycle.Event.ON_STOP -> shown(false)
        else -> Unit
    }

    fun left() = shown(false)

    private fun shown(now: Boolean) {
        if (inView == now) return
        inView = now
        if (now) told.wanted() else told.unwanted()
    }
}

/** What the recap notice's dialog tells core (C53). Core decides; the app only says what the
 *  person did and whether the dialog is in front of them. */
internal interface RecapNoticeTold {
    /** C54: the row came into view, or the app came to the front with it showing (`recap_wanted`). */
    fun wanted() {}
    /** C64: the row left the screen, or the app went to the background or the screen turned off
     *  with it showing (`recap_unwanted`). */
    fun unwanted() {}
    fun refresh(scope: org.medianexus.music.nexus.JournalScope)
    fun accept(scope: org.medianexus.music.nexus.JournalScope)
    fun later()
    fun hidden()
    fun shown()
}

/** A2: a press, told to core through the bridge (`recap_choose`). */
internal class NexusRecapChooser(private val nexus: org.medianexus.music.nexus.Nexus) : RecapChooser {
    override fun choose(scope: org.medianexus.music.nexus.JournalScope, press: org.medianexus.music.nexus.RecapPress) =
        nexus.recapChoose(scope, press)
    override val busy: kotlinx.coroutines.flow.StateFlow<Boolean> get() = nexus.recapChoiceBusy
}

internal class NexusRecapTold(private val nexus: org.medianexus.music.nexus.Nexus) : RecapNoticeTold {
    override fun wanted() = nexus.recapWanted()
    override fun unwanted() = nexus.recapUnwanted()
    override fun refresh(scope: org.medianexus.music.nexus.JournalScope) = nexus.refreshRecap(scope)
    override fun accept(scope: org.medianexus.music.nexus.JournalScope) = nexus.acceptRecap(scope)
    override fun later() = nexus.recapLater()
    override fun hidden() = nexus.recapHidden()
    override fun shown() = nexus.recapShown()
}

/**
 * **The recap notice's dialog** (C53), while it is in the composition:
 * - every way it closes tells core `recap_later` then `recap_hidden`, once: Later, back and a
 *   tap outside (through [close]), and the dialog leaving the composition for any reason (the
 *   account changed or signed out, the screen left, the activity destroyed);
 * - while it is up, `recap_shown` when it is in front of the person and `recap_hidden` when it
 *   is not. In front means the activity is RESUMED (Android's lifecycle: in the foreground and
 *   taking input; not paused by another activity or a system dialog, the screen off, the app in
 *   the background, stopped or destroyed) **and** the dialog's own window has the input focus
 *   (Android's window focus: nothing drawn over it, such as the app's own notices, a system
 *   dialog or the notification shade). Either one alone misses a case the person would call
 *   "not on screen": a notice drawn over the dialog leaves the activity resumed, and the
 *   window's focus alone says nothing of a stopped activity at start;
 * - Later stays pressable while an Accept is out or held; Accept takes no second press then;
 * - the line beside the buttons is `recap_status.words`, core's, exactly.
 */
@Composable
internal fun RecapNotice(
    status: org.medianexus.music.nexus.RecapStatus?,
    /** Its paragraphs, core's words (see [recapNoticeText]). */
    text: String,
    told: RecapNoticeTold,
    close: () -> Unit,
    /** True when the host (such as [RecapNoticeByItself]) keeps the dialog open across an
     *  activity configuration change: recreation must not tell core hidden or later and drop an
     *  Accept waiting on the server. */
    survivesRecreation: Boolean = false,
) {
    val recreating = rememberRecreating(survivesRecreation)
    val edges = remember(told) { RecapNoticeEdges(told) }
    DisposableEffect(edges) { onDispose { if (!recreating()) edges.closed() } }
    val dismiss = { edges.closed(); close() }
    // The activity's lifecycle (taken outside the dialog: a dialog's own lifecycle does not follow
    // the activity's pause), told from its own callback the moment it moves: an activity in the
    // background draws no frames, so nothing told on it may wait for a recomposition.
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(edges, owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { source, _ ->
            val now = source.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            if (now || !recreating()) edges.resumed(now)
        }
        // (Added, it is told the state as it is now.)
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val ask = status?.takeIf { !it.confirmed && it.notice != null }
    ListeningDialogFrame(stringResource(R.string.nexus_records_title), dismiss, status = ask?.words, actions = {
        if (ask == null) {
            TextButton(stringResource(R.string.nexus_listening_done), onClick = dismiss, primary = true)
        } else {
            TextButton(stringResource(R.string.nexus_recap_later), onClick = dismiss)
            TextButton(
                stringResource(R.string.nexus_recap_accept),
                enabled = !ask.accepting,
                onClick = { told.accept(ask.scope) },
                primary = true,
            )
        }
    }) {
        // The dialog window's focus (this view is in the dialog's window, not the activity's),
        // from the window's own listener, for the same reason.
        val view = androidx.compose.ui.platform.LocalView.current
        DisposableEffect(edges, view) {
            val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { has ->
                if (has || !recreating()) edges.focused(has)
            }
            view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            edges.focused(view.hasWindowFocus())
            onDispose { view.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(listener) }
        }
        text.split("\n\n").forEach { paragraph ->
            ListeningText(paragraph)
        }
    }
}

/** Tells each edge once, in the order seen: in front / not, and the close (after which
 *  nothing more is told for this dialog). Main thread only. */
private class RecapNoticeEdges(private val told: RecapNoticeTold) {
    private var closed = false
    private var inFront: Boolean? = null
    private var resumed: Boolean? = null
    private var focused: Boolean? = null

    fun resumed(now: Boolean) { resumed = now; update() }
    fun focused(now: Boolean) { focused = now; update() }

    /** In front: the activity resumed and the dialog's window focused (each known). */
    private fun update() {
        val resumed = resumed ?: return
        val focused = focused ?: return
        inFront(resumed && focused)
    }

    private fun inFront(now: Boolean) {
        if (closed || inFront == now) return
        inFront = now
        if (now) told.shown() else told.hidden()
    }

    fun closed() {
        if (closed) return
        closed = true
        told.later()
        told.hidden()
    }
}

internal data class HistoryMessage(val scope: AppScope, val words: String, val until: Long = 0)

/**
 * The words under the history row: for the session shown, or (P80 closing round C1) with no
 * usable session shown at all (its sign-in could not be kept after a delete was done), the last
 * words this row was given, so a delete's end is never closed without words.
 */
/** How the sheet that started a delete ends it: the words it leaves under the row, and whether it
 *  closes. It never closes without words, except for a signed-out account's end (a toast). */
internal data class DeleteSheetEnd(val message: HistoryMessage?, val closes: Boolean)

internal fun deleteSheetEnd(
    outcome: ListeningResult<AppScope>, now: AppScope?, deletion: AppScope, deleted: String, nowMs: Long,
): DeleteSheetEnd = when {
    // Done for this session: said under the row (at its new life), and the sheet closes; with
    // no usable session shown (its sign-in could not be kept, closing round C1), said still.
    outcome is ListeningResult.Done -> DeleteSheetEnd(HistoryMessage(outcome.value, deleted), true)
    // Said for the account signed out of, as a toast: its sheet closes.
    outcome is ListeningResult.Error && outcome.elsewhere -> DeleteSheetEnd(null, true)
    outcome is ListeningResult.Error && now != null && now == outcome.owner ->
        DeleteSheetEnd(HistoryMessage(now, outcome.words), true)
    outcome is ListeningResult.Error && now == deletion ->
        DeleteSheetEnd(HistoryMessage(deletion, outcome.words, outcome.waitS?.let { nowMs + it * 1_000 } ?: 0L), false)
    // Not done or not known, for this session at another life or with its check under way.
    outcome is ListeningResult.Error && now != null && now.sameSession(deletion) ->
        DeleteSheetEnd(HistoryMessage(now, outcome.words), true)
    // No usable session shown (C1): the delete's own words stay under the row.
    outcome is ListeningResult.Error && now == null -> DeleteSheetEnd(HistoryMessage(deletion, outcome.words), true)
    else -> DeleteSheetEnd(null, true)
}

internal fun historyMessageShown(message: HistoryMessage?, scope: AppScope?): HistoryMessage? =
    message?.takeIf { scope == null || it.scope == scope }

@Composable
internal fun HistorySetting(graph: Graph) {
    val nexus = graph.nexus ?: return
    // (The session without `checking`: this setting does not show it, so a flip of it alone does
    // not redraw it. Review of P39, M3.)
    val whole = nexus.appSession.collectAsStateWithLifecycle()
    val session by remember(whole) { derivedStateOf { whole.value?.copy(checking = false) } }
    val scope = session?.scope
    val recap = nexus.recapStatus.collectAsStateWithLifecycle()
    val accountFull by remember(recap) { derivedStateOf { recap.value?.accountFull == true } }
    val work = rememberCoroutineScope()
    var message by remember { mutableStateOf<HistoryMessage?>(null) }
    var deleteOpen by remember { mutableStateOf<AppScope?>(null) }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(scope, deleting) {
        if (!deleting && deleteOpen != scope) deleteOpen = null
    }

    // A delete's end is said by the sheet that started it while it lives; a toast otherwise
    // (P80 N2, closing round C2): a row made anew is not the receiver of a delete it did not start.
    val receiver = remember(nexus) { org.medianexus.music.nexus.AccountListening.Receiver() }
    DisposableEffect(receiver) { onDispose { receiver.gone() } }
    val confirmation = remember(nexus) { Confirmations() }
    confirmation.Host()
    val currentMessage = historyMessageShown(message, scope)
    val waitUntil = currentMessage?.until ?: 0L
    val waiting = retryCountdown(waitUntil)
    SettingRow(stringResource(R.string.nexus_history_title), stringResource(R.string.nexus_history_setting_detail)) {
        TextButton(StatsWords["delete_history"], onClick = {
            // H1: while the server holds a history it had back, there is one question about it, and
            // deleting it is an answer to that one.
            if (nexus.held.value != null) org.medianexus.music.ui.held.openHeld(graph)
            else confirmation.ask(ConfirmWords.history(nexus.offersJams.value), valid = { scope != null && nexus.appSession.value?.scope == scope }) {
                message = null
                deleteOpen = scope
            }
        },
            enabled = session?.verified == true && session?.offline == false && !deleting && waiting == 0L,
            danger = true)
    }
    // Under the history's row, as Windows shows it (core's `account_full`); not the recap row's
    // words, which are core's own (C54).
    if (accountFull) ListeningText(stringResource(R.string.nexus_recap_full))
    val deletion = deleteOpen
    if (deletion == null) {
        currentMessage?.let { ListeningText(it.words, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        return
    }
    if (!deleting && deletion != scope) return
    DeleteHistory(deleting, currentMessage?.words.orEmpty(), waiting, waitUntil,
        close = { if (!deleting) { deleteOpen = null; if (waiting == 0L) message = null } },
        delete = { password ->
            if (!deleting && nexus.appSession.value?.scope == deletion) {
                deleting = true
                message = null
                work.launch {
                    // (Runs to its end even if this screen goes: AccountListening.delete.)
                    val outcome = nexus.listening.delete(deletion, password, receiver)
                    val end = deleteSheetEnd(outcome, nexus.appSession.value?.scope, deletion,
                        StatsWords["deleted"], android.os.SystemClock.elapsedRealtime())
                    message = end.message
                    if (end.closes) deleteOpen = null
                    deleting = false
                }
            }
        },
    )
}

@Composable
internal fun DeleteHistory(
    working: Boolean, words: String, wait: Long, waitUntil: Long, close: () -> Unit, delete: (String) -> Unit,
) {
    val password = remember { TextFieldState() }
    fun clear() {
        password.clearText()
        password.undoState.clearHistory()
    }
    DisposableEffect(password) { onDispose { clear() } }
    val submit = {
        if (!working && retryRemaining(waitUntil) == 0L && password.text.isNotEmpty()) {
            delete(password.text.toString())
            clear()
        }
    }
    ListeningDialogFrame(ConfirmWords.HISTORY_TITLE, close, dismissible = false, scrollAll = true, aboveKeyboard = true, actions = {
        TextButton(stringResource(R.string.cancel), onClick = close, enabled = !working)
        TextButton(
            if (wait > 0L) remember(wait) { retryButtonWords(wait) }
            else stringResource(if (working) R.string.nexus_history_deleting else R.string.nexus_history_delete),
            onClick = submit, enabled = !working && wait == 0L && password.text.isNotEmpty(), danger = true, loading = working, maxLines = Int.MAX_VALUE,
        )
    }) {
        ListeningText(ConfirmWords.historyPassword())
        val label = stringResource(R.string.nexus_history_password)
        Field(password, label, placeholder = label, secret = true, enabled = !working,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done))
        if (words.isNotEmpty()) ListeningText(words, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ListeningDialogFrame(
    title: String,
    close: () -> Unit,
    dismissible: Boolean = true,
    scrollAll: Boolean = false,
    status: String? = null,
    dismissOutside: Boolean = dismissible,
    // The box keeps to what the keyboard, the bars and a cutout leave, and scrolls within that:
    // its window fills the screen then, so nothing beside the box is "outside". (Without it
    // Android moves a box up for the keyboard only as far as the field: the buttons stay under.)
    aboveKeyboard: Boolean = false,
    // A2 (R-A2P must fix 4): the title, the text and the line beside the buttons scroll together,
    // and only the buttons stay out of the scroll: on a small phone on its side at large text, with
    // a failure line, there is no height for a fixed title and line above two rows of buttons.
    scrollText: Boolean = false,
    actions: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    ToastDialog(
        onDismissRequest = close,
        properties = DialogProperties(dismissOnBackPress = dismissible, dismissOnClickOutside = dismissOutside,
            usePlatformDefaultWidth = !aboveKeyboard, decorFitsSystemWindows = !aboveKeyboard),
        modifier = if (aboveKeyboard) Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp) else Modifier,
    ) {
        val scroll = rememberScrollState()
        val frameScroll = if (scrollAll) Modifier.verticalScroll(scroll) else Modifier
        Column(
            Modifier.then(if (aboveKeyboard) Modifier.widthIn(max = 320.dp) else Modifier).fillMaxWidth().heightIn(max = 620.dp)
                .background(Theme.colors.raised, RoundedCornerShape(12.dp))
                .then(frameScroll)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (scrollText && !scrollAll) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    BasicText(title, Modifier.semantics { heading() }, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
                    status?.let { ListeningText(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                }
            } else {
                BasicText(title, Modifier.semantics { heading() }, style = Theme.type.rowTitle.copy(color = Theme.colors.text))
                val bodyScroll = if (scrollAll) Modifier else Modifier.weight(1f, fill = false).verticalScroll(scroll)
                Column(bodyScroll, verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
                // A line beside the buttons, outside the scroll, so it is seen when it changes.
                status?.let { ListeningText(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { actions() }
        }
    }
}

@Composable
internal fun ListeningText(text: String, modifier: Modifier = Modifier) {
    BasicText(text, modifier, style = Theme.type.rowDetail.copy(color = Theme.colors.muted))
}
