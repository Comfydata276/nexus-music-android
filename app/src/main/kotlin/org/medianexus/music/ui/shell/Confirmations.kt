package org.medianexus.music.ui.shell

import org.medianexus.music.downloads.DownloadImpact
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.medianexus.music.R
import org.medianexus.music.downloads.Downloads
import org.medianexus.music.nexus.Nexus
import org.medianexus.music.ui.parts.TextButton
import org.medianexus.music.ui.settings.ListeningDialogFrame
import org.medianexus.music.ui.settings.ListeningText

internal data class Question(val title: String, val detail: String, val action: String)

/** The deed belongs to this particular question and can be consumed only once. */
internal class Confirmations {
    class Pending(val words: Question, val valid: () -> Boolean, val deed: () -> Unit)

    var pending by mutableStateOf<Pending?>(null)
        private set

    fun ask(words: Question, valid: () -> Boolean = { true }, deed: () -> Unit) {
        pending = Pending(words, valid, deed)
    }

    fun answer(question: Pending, yes: Boolean) {
        if (pending !== question) return
        pending = null
        if (yes && question.valid()) question.deed()
    }
}

@Composable
internal fun Confirmations.Host() {
    val question = pending ?: return
    if (!question.valid()) {
        LaunchedEffect(question) { answer(question, false) }
        return
    }
    key(question) {
        ListeningDialogFrame(question.words.title, close = { answer(question, false) }, scrollAll = true, actions = {
            val cancel = remember { FocusRequester() }
            TextButton(stringResource(R.string.cancel), onClick = { answer(question, false) }, modifier = Modifier.focusRequester(cancel))
            LaunchedEffect(cancel) { cancel.requestFocus() }
            TextButton(question.words.action, danger = true, maxLines = Int.MAX_VALUE, onClick = { answer(question, true) })
        }) {
            ListeningText(question.words.detail)
        }
    }
}

internal fun Ui.ask(question: Question, deed: () -> Unit) {
    val owner = account ?: return
    confirmations.ask(question, valid = {
        account === owner && graph.accounts.state.value === owner && (graph.session.state.value as? org.medianexus.music.SessionState.SignedIn)?.api === owner.api
    }, deed = deed)
}

@Composable
internal fun rememberNexusConfirmations(nexus: Nexus, owner: String?): Confirmations {
    val sessions = remember(nexus) { nexus.appSession.map { it?.scope }.distinctUntilChanged() }
    val initialScope = remember(nexus) { nexus.appSession.value?.scope }
    val scope by sessions.collectAsStateWithLifecycle(initialScope)
    return remember(nexus, owner, scope) { Confirmations() }
}

internal fun Confirmations.askNexus(nexus: Nexus, question: Question, deed: () -> Unit) {
    val session = nexus.appSession.value?.scope
    val owner = nexus.shown.value?.who
    ask(question, valid = {
        nexus.shown.value?.screen == "signed_in" && nexus.shown.value?.who == owner &&
            nexus.appSession.value?.scope == session
    }, deed = deed)
}

internal object ConfirmWords {
    enum class DownloadAction { ALL, REMOVE, STOP }
    private fun sizeLabel(bytes: Long) = if (bytes in 1L until 1024L * 1024) {
        "${(bytes + 1023) / 1024} KB"
    } else Downloads.sizeLabel(bytes)

    private fun count(n: Int, noun: String) = "$n $noun" + if (n == 1) "" else "s"

    private fun joined(parts: List<String>): String = when (parts.size) {
        0 -> ""
        1 -> parts.single()
        2 -> parts.joinToString(" and ")
        else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last()
    }

    fun downloads(action: DownloadAction, impact: DownloadImpact, group: String? = null): Question? {
        val collection = when {
            impact.collections.isEmpty() -> null
            group == "liked" -> "stops keeping Liked songs downloaded"
            group?.startsWith("playlist:") == true -> "stops keeping this playlist downloaded"
            group?.startsWith("album:") == true -> "stops keeping this album downloaded"
            else -> {
                val kinds = buildList {
                    if (impact.collections.any { it.startsWith("album:") }) add("albums")
                    if (impact.collections.any { it.startsWith("playlist:") }) add("playlists")
                    if ("liked" in impact.collections) add("Liked songs")
                }
                "stops keeping ${joined(kinds.ifEmpty { listOf("collections") })} downloaded"
            }
        }
        val changes = buildList {
            if (impact.songs > 0 && action != DownloadAction.STOP) {
                add("removes ${count(impact.songs, "song")} (${sizeLabel(impact.bytes)}) from this phone")
            }
            if (impact.pending > 0) {
                val pending = count(impact.pending, "pending download")
                add(if (action == DownloadAction.STOP) {
                    val progress = "discards ${if (impact.pending == 1) "its" else "their"} progress"
                    if (collection == null) "stops $pending and $progress" else "stops $pending, $progress"
                } else "cancels $pending")
            }
            collection?.let(::add)
            if (action == DownloadAction.ALL && isEmpty() && impact.otherFiles) add("clears leftover download files and records")
        }
        if (changes.isEmpty()) return null
        val kept = when (action) {
            DownloadAction.ALL -> "Your library stays on the server and you can download the songs again."
            DownloadAction.REMOVE -> "The songs stay in your library and you can download them again."
            DownloadAction.STOP -> "Completed downloads stay on this phone and you can start the downloads again."
        }
        val detail = "This ${joined(changes)}. $kept"
        return when (action) {
            DownloadAction.ALL -> Question("Remove all downloads?", detail, "Remove all")
            DownloadAction.REMOVE -> Question("Remove these downloads?", detail, "Remove downloads")
            DownloadAction.STOP -> Question("Cancel these downloads?", detail, "Stop downloads")
        }
    }

    fun cache(artAndPages: Long?, songs: Long?): Question {
        fun size(bytes: Long?) = bytes?.let { " (about ${sizeLabel(it)})" }.orEmpty()
        return Question("Clear the cache?",
            "This clears cached cover art and pages${size(artAndPages)} and kept songs${size(songs)}. Downloaded songs stay on this phone and the cache fills again as you use the app.",
            "Clear cache")
    }

    fun limit(current: Long, limit: Long): Question? {
        if (current <= limit) return null
        val detail = if (limit == 0L) {
            "This turns off keeping songs and removes about ${sizeLabel(current)} of streaming copies."
        } else {
            "This reduces the kept songs cache from about ${sizeLabel(current)} to at most ${sizeLabel(limit)}, removing streaming copies."
        }
        return Question("Reduce space for kept songs?", "$detail Downloaded songs stay on this phone.", "Reduce space")
    }

    fun limitUnknown(limit: Long): Question {
        val detail = if (limit == 0L) {
            "This turns off keeping songs and removes streaming copies."
        } else {
            "This reduces the kept songs cache to at most ${sizeLabel(limit)} and may remove streaming copies."
        }
        return Question("Reduce space for kept songs?", "$detail Downloaded songs stay on this phone.", "Reduce space")
    }

    fun signOut(hasPending: Boolean): Question {
        val changes = if (hasPending) {
            "Your saved queue and local recent history are cleared, playback stops, and downloads still in progress pause until you sign in again."
        } else {
            "Your saved queue and local recent history are cleared, and playback stops."
        }
        return Question("Sign out of this phone?",
            "$changes Completed downloads stay on this phone, and pending play uploads can resume when you sign back in.", "Sign out")
    }

    fun device(name: String) = Question("Sign out “$name”?",
        "This ends that device’s session immediately. This phone stays signed in, and the other device can sign in again.", "Sign out")

    fun passwordChange() = "Other devices will be signed out."

    const val HISTORY_TITLE = "Delete your listening history?"

    /** `jams`: the server offers Jams, so what it kept of those this person hosted goes too. */
    fun history(jams: Boolean): Question {
        val hosted = if (jams) " and the history of the Jams you hosted" else ""
        val ends = if (jams) " A Jam that is on ends, if a history of it is being kept." else ""
        return Question(HISTORY_TITLE,
            "This deletes listening history and app activity, including search words$hosted, for your account across all your devices.$ends This can't be undone. Your library and downloads stay, and backups can retain this history for seven nights.",
            "Delete history")
    }

    fun historyPassword() = "Enter your Nexus password to confirm."

    fun playlist(name: String) = Question("Delete this playlist?",
        "This deletes “$name” and its song list from your music server. This can't be undone. The songs stay in your library.", "Delete playlist")

    fun queue(queued: Boolean, songs: Int?) = Question(if (queued) "Clear the queue?" else "Clear what’s next?",
        "This removes ${songs?.let { count(it, "song") } ?: "the upcoming songs"} from ${if (queued) "the queue" else "what’s next"}. The song playing now stays.",
        if (queued) "Clear queue" else "Clear")

    fun queueChanged() = "The queue changed. Check it and try again."
    fun deviceUnavailable(name: String) = "$name isn’t answering."

    fun request(name: String) = Question("Take this request off the list?",
        "This cancels the request for “$name”. Music already in your library stays, and you can request the album again.", "Take off the list")

    fun mix(name: String) = Question("Delete this mix?",
        "This deletes “$name” and its saved rules. This can't be undone. Your library and playlists stay.", "Delete mix")

    fun deletePreset(name: String) = Question("Delete this preset?",
        "This deletes the saved preset “$name”. This can't be undone. Your current equaliser settings stay.", "Delete preset")

    fun replacePreset(name: String) = Question("Replace this preset?",
        "This replaces “$name” with your current equaliser settings. The previous curve will be lost.", "Replace preset")

    fun forgetApp(name: String, allowed: Boolean): Question {
        val change = if (allowed) "removes the app from this list and revokes its playback permission" else "removes the app from this list"
        return Question("Forget “$name”?", "This $change. It can ask again.", "Forget")
    }
}
