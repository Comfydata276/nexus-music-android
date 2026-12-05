package org.medianexus.music.ui.downloads

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.medianexus.music.R
import org.medianexus.music.downloads.DownloadImpact
import org.medianexus.music.downloads.DownloadPages
import org.medianexus.music.ui.shell.ConfirmWords
import org.medianexus.music.ui.shell.ConfirmWords.DownloadAction
import org.medianexus.music.ui.shell.Question
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.shell.ask

private fun Ui.askDownloads(
    action: DownloadAction,
    impact: DownloadImpact,
    group: String? = null,
    nothingChanged: () -> Int = { R.string.nothing_downloaded },
    deed: () -> Unit,
) {
    val question = ConfirmWords.downloads(action, impact, group)
    if (question == null) {
        toast(graph.resources.getString(nothingChanged()))
        return
    }
    ask(question, deed)
}

internal fun Ui.askRemoveAllDownloads() {
    val owner = account ?: return
    val downloads = owner.downloads ?: return
    val res = graph.resources
    askDownloads(DownloadAction.ALL, downloads.allImpact()) {
        owner.scope.launch(Dispatchers.Main.immediate) {
            toast(res.getString(if (downloads.removeAll()) R.string.downloads_removed else R.string.couldnt_remove_all_downloads))
        }
    }
}

internal fun Ui.askCancelAllDownloads() {
    val downloads = account?.downloads ?: return
    val res = graph.resources
    val captured = downloads.pendingIds()
    askDownloads(DownloadAction.STOP, downloads.cancelAllImpact(captured)) {
        downloads.cancelAll(captured) { done -> toast(res.getString(if (done) R.string.downloads_cancelled else R.string.couldnt_cancel_downloads)) }
    }
}

/** Keep the named IDs with the question even if the selection changes while it is open. */
internal fun askSelectedDownloadRemoval(
    ids: Set<String>,
    impact: (Set<String>) -> DownloadImpact,
    ask: (Question, () -> Unit) -> Unit,
    remove: (Set<String>) -> Unit,
): Boolean {
    val captured = ids.toSet()
    val question = ConfirmWords.downloads(DownloadAction.REMOVE, impact(captured)) ?: return false
    ask(question) { remove(captured) }
    return true
}

internal fun Ui.askSelectedDownloads(ids: Set<String>, onConfirmed: () -> Unit) {
    val downloads = account?.downloads ?: return
    val res = graph.resources
    val asked = askSelectedDownloadRemoval(ids, { downloads.selectionImpact(it, files = true) }, this::ask) { captured ->
        downloads.remove(captured) { done ->
            toast(res.getString(if (done) R.string.downloads_removed else R.string.couldnt_change_downloads))
            onConfirmed()
        }
    }
    if (!asked) toast(res.getString(R.string.nothing_downloaded))
}

internal fun Ui.changeGroupDownloads(context: Context, key: String, shown: List<String>, cancelOnly: Boolean) {
    val owner = account ?: return
    val downloads = owner.downloads ?: return
    if (cancelOnly) {
        owner.scope.launch(Dispatchers.Main.immediate) {
            DownloadPages.removeGroup(context, owner, key, shown, cancelOnly = true)?.let(::toast)
        }
        return
    }
    val members = downloads.membersOf(key, shown)
    val impact = downloads.groupRemovalImpact(key, members)
    askDownloads(
        DownloadAction.REMOVE,
        impact,
        key,
        nothingChanged = {
            val copies = downloads.selectionImpact(members.toSet(), files = true)
            if (copies.songs > 0 || copies.pending > 0) R.string.still_downloaded_elsewhere else R.string.nothing_downloaded
        },
    ) {
        owner.scope.launch(Dispatchers.Main.immediate) {
            DownloadPages.removeGroup(context, owner, key, members, membersCaptured = true,
                registeredAtConfirmation = key in impact.collections)?.let(::toast)
        }
    }
}
