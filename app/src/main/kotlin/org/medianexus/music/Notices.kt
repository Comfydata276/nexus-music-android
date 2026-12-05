package org.medianexus.music

import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
class Toasts {
    /** One toast: its words, and what its one button says and does, if it has one (Windows'
     *  "Undo"). `shown` is told when it is actually put on the screen with the app in front
     *  (an arrival's note: only then has it been said). The button's `onAction` stays last, so a
     *  trailing block is always what the button does. */
    data class Toast(val text: String, val action: String? = null, val shown: (() -> Unit)? = null, val onAction: (() -> Unit)? = null)

    private val said = MutableSharedFlow<Toast>(extraBufferCapacity = 8)
    val all: SharedFlow<Toast> = said.asSharedFlow()
    private val linkSheets = mutableListOf<SendChannel<Toast>>()

    internal fun showLink(text: String) {
        synchronized(linkSheets) {
            if (linkSheets.lastOrNull()?.trySend(Toast(text))?.isSuccess != true) show(text)
        }
    }

    /** The last open sheet has its own window over the activity's toast host. */
    internal fun showLinkIn(sheet: SendChannel<Toast>): () -> Unit {
        synchronized(linkSheets) { linkSheets.add(sheet) }
        return { synchronized(linkSheets) { linkSheets.remove(sheet) } }
    }

    /** The words of each toast, as they are shown. */
    val shown: kotlinx.coroutines.flow.Flow<String> = kotlinx.coroutines.flow.flow { said.collect { emit(it.text) } }

    fun show(text: String) {
        said.tryEmit(Toast(text))
    }

    /** A toast with a button (shown for longer, so there's time to press it: Windows'
     *  `toast_with_undo`). */
    fun show(text: String, action: String, onAction: () -> Unit) {
        said.tryEmit(Toast(text, action, onAction = onAction))
    }

    /** The same, told when it is on the screen (see [Toast.shown]). One that never gets
     *  there (replaced before it went up, the account changed, the app hidden) is never told. */
    fun show(text: String, action: String, onAction: () -> Unit, shown: () -> Unit) {
        said.tryEmit(Toast(text, action, shown = shown, onAction = onAction))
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
