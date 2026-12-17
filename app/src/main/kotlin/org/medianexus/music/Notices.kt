package org.medianexus.music

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.medianexus.music.store.SettingsDamage

/** Something the app needs to tell the person, shown until they dismiss it. The words are in
 *  the string resources; this says which. */
sealed interface Notice {
    data class SettingsDamaged(val damage: SettingsDamage) : Notice

    /** Signed in, but the sign-in couldn't be kept on the phone: the next start asks again. */
    data object SignInNotKept : Notice

    /** The settings couldn't be written; they're tried again at the next change. */
    data object SettingsNotSaved : Notice
}

/** P95: core's notice about the music sign-in (C80), told as a toast once for each set of words (kept until they go),
 *  where it is seen (in front, not in the car): at once, or when next seen while still on. */
object MusicNotice {
    fun due(on: Boolean, words: String?, seen: Boolean, told: String?): Boolean = on && seen && words != null && words != told
    fun told(on: Boolean, words: String?, seen: Boolean, told: String?): String? = if (words == null) null else if (due(on, words, seen, told)) words else told
}

/** The notices waiting to be seen, oldest first. */
class Notices {
    private val waiting = MutableStateFlow<List<Notice>>(emptyList())
    val state: StateFlow<List<Notice>> = waiting.asStateFlow()

    fun post(notice: Notice) = waiting.update { if (notice in it) it else it + notice }

    fun dismiss(notice: Notice) = waiting.update { it - notice }
}

/**
 * Toasts: a few words about something that just happened ("Added to queue"), or that happened
 * out of sight (a like the server refused), shown for a moment at the foot of the screen as
 * the Windows app's toast. Unlike a notice, nothing waits to be dismissed.
 */
class Toasts(
    private val account: () -> String? = { null },
    private val person: () -> String? = { null },
    private val onNotice: () -> Unit = {},
) {
    /** `shown` runs once when the words reach the screen, even if the window changes later. */
    data class Toast(
        val text: String, val action: String? = null, val shown: (() -> Unit)? = null, val onAction: (() -> Unit)? = null,
        /** A take's end, "nothing was moved" (core's `Said::take_end`): untrue once this phone plays. */
        val takeEnd: Boolean = false,
        /** P80 closing round (C3): kept when the account changes (a delete's end said for the
         *  account just signed out of names that account itself). */
        val acrossAccounts: Boolean = false,
        /** Scoped to this Nexus person rather than the music account: survives the music login
         *  arriving, failing or being retried for the same person, and drops as soon as the
         *  signed-in Nexus person is no longer this person. */
        val ownerPerson: String? = null,
    )

    internal class Presentation(val window: Any, val toast: Toast, val actionTaken: Boolean)
    private class Pending(val toast: Toast, var announced: Boolean = false, var actionTaken: Boolean = false)
    private data class Window(val id: Any, val modal: Boolean)

    private val lock = Any()
    private val pending = ArrayDeque<Pending>()
    private val windows = mutableListOf<Window>()
    private var owner: String? = null
    private val current = MutableStateFlow<Presentation?>(null)
    internal val presentation = current.asStateFlow()

    private val arrivals = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Observe new words independently of how long or where they are painted. */
    val shown: kotlinx.coroutines.flow.Flow<String> = arrivals

    fun show(text: String, acrossAccounts: Boolean = false) = offer(Toast(text, acrossAccounts = acrossAccounts))

    /** Shown only while [expectedPerson] is the Nexus person signed in; survives music-login
     *  changes for that same person, and drops immediately on sign-out or person switch. */
    fun showForPerson(text: String, expectedPerson: String?) = synchronized(lock) {
        clearFormerAccount()
        val now = person()
        if (now == null || expectedPerson == null || now != expectedPerson) return
        pending.addLast(Pending(Toast(text, ownerPerson = expectedPerson)))
        onNotice()
        arrivals.tryEmit(text)
        present()
    }

    /** Retire just this request's progress, even if the phone was locked before it was shown. */
    internal fun whileAsking(text: String): () -> Unit {
        val toast = Toast(text)
        offer(toast)
        return {
            synchronized(lock) {
                clearFormerAccount()
                pending.removeAll { it.toast === toast }
                present()
            }
        }
    }

    /** A take's end (core's "nothing was moved"): shown as any other, until [playsHere]. */
    fun showTakeEnd(text: String) = offer(Toast(text, takeEnd = true))

    /** P74 (F16 M6, Windows' `KeptNotice::plays_here`): this phone now plays, so every take's
     *  end, on screen or waiting, is no longer true and goes. The rest stay as they were. */
    fun playsHere() = synchronized(lock) {
        clearFormerAccount()
        pending.removeAll { it.toast.takeEnd }
        present()
    }

    fun show(text: String, action: String, onAction: () -> Unit) =
        offer(Toast(text, action, onAction = onAction))

    fun show(text: String, action: String, onAction: () -> Unit, shown: () -> Unit) =
        offer(Toast(text, action, shown, onAction))

    private fun offer(toast: Toast) = synchronized(lock) {
        clearFormerAccount()
        pending.addLast(Pending(toast))
        onNotice()
        arrivals.tryEmit(toast.text)
        present()
    }

    /** Modal windows enter in window order. The activity is underneath even if it recomposes. */
    internal fun open(window: Any, modal: Boolean): () -> Unit {
        val entry = Window(window, modal)
        synchronized(lock) {
            windows.add(entry)
            clearFormerAccount()
            present()
        }
        return {
            synchronized(lock) {
                windows.remove(entry)
                clearFormerAccount()
                present()
            }
        }
    }

    internal fun accountChanged() = synchronized(lock) {
        clearFormerAccount()
        present()
    }

    private fun clearFormerAccount() {
        val now = account()
        if (now != owner) {
            owner = now
            pending.removeAll { !it.toast.acrossAccounts && it.toast.ownerPerson == null }
        }
        val currentPerson = person()
        pending.removeAll { it.toast.ownerPerson != null && it.toast.ownerPerson != currentPerson }
    }

    private fun present() {
        val window = (windows.lastOrNull { it.modal } ?: windows.lastOrNull())?.id
        val head = pending.firstOrNull()
        val before = current.value
        if (before?.window !== window || before?.toast !== head?.toast) {
            current.value = if (window != null && head != null) Presentation(window, head.toast, head.actionTaken) else null
        }
    }

    internal fun painted(presentation: Presentation): Boolean {
        val announce = synchronized(lock) {
            clearFormerAccount()
            present()
            if (current.value !== presentation) return false
            pending.first().takeUnless { it.announced }?.also { it.announced = true }?.toast?.shown
        }
        announce?.invoke()
        return true
    }

    internal fun takeAction(presentation: Presentation): Boolean {
        val act = synchronized(lock) {
            clearFormerAccount()
            present()
            if (current.value !== presentation) return false
            val head = pending.first()
            if (head.actionTaken) return false
            val action = head.toast.onAction ?: return false
            head.actionTaken = true
            action
        }
        act()
        return true
    }

    internal fun finish(presentation: Presentation): Boolean = synchronized(lock) {
        clearFormerAccount()
        present()
        if (current.value !== presentation) return false
        pending.removeFirst()
        present()
        true
    }
}

/**
 * What the person's own server said when it refused something asked of it from somewhere the
 * words can't be shown: a car above all. The car, and the media session every other app with
 * a controller can read, are told the kind of failure in the app's own words; what the server
 * itself said is kept here, inside the app and in memory only, for the phone's own screens to
 * show the person whose server it is (see docs/DESIGN.md, "What a server says is the
 * person's").
 */
class Refusals(private val clock: () -> Long = System::currentTimeMillis) {
    /** The words (as `ApiError` gives them, already stripped of anything that names the
     *  address, account or sign-in), and when. */
    data class Refusal(val words: String, val at: Long)

    private val said = MutableStateFlow<Refusal?>(null)

    /** The last thing the server refused, or null. */
    val last: StateFlow<Refusal?> = said.asStateFlow()

    fun said(words: String) {
        if (words.isNotBlank()) said.value = Refusal(words, clock())
    }

    fun clear() {
        said.value = null
    }
}
