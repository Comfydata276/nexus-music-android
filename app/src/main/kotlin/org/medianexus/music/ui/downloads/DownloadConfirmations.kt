package org.medianexus.music.ui.downloads

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.medianexus.music.R
import org.medianexus.music.downloads.DownloadImpact
import org.medianexus.music.downloads.DownloadPages
import org.medianexus.music.ui.shell.ConfirmWords
import org.medianexus.music.ui.shell.ConfirmWords.DownloadAction
import org.medianexus.music.ui.shell.Ui
import org.medianexus.music.ui.shell.ask

private fun Ui.askDownloads(
    action: DownloadAction,
    impact: () -> DownloadImpact,
    group: String? = null,
    nothingChanged: () -> Int = { R.string.nothing_downloaded },
    deed: () -> Unit,
) {
    val question = ConfirmWords.downloads(action, impact(), group)
    if (question == null) {
        toast(graph.resources.getString(nothingChanged()))
        return
    }
    ask(question) {
        if (ConfirmWords.downloads(action, impact(), group) == question) {
            deed()
        } else {
            toast(graph.resources.getString(R.string.downloads_changed_try_again))
        }
    }
}

internal fun Ui.askRemoveAllDownloads() {
    val owner = account ?: return
    val downloads = owner.downloads ?: return
    val res = graph.resources
    askDownloads(DownloadAction.ALL, downloads::allImpact) {
        owner.scope.launch(Dispatchers.Main.immediate) {
            toast(res.getString(if (downloads.removeAll()) R.string.downloads_removed else R.string.couldnt_remove_all_downloads))
        }
    }
}

internal fun Ui.askCancelAllDownloads() {
    val downloads = account?.downloads ?: return
    val res = graph.resources
    askDownloads(DownloadAction.STOP, downloads::cancelAllImpact) {
        downloads.cancelAll { done -> toast(res.getString(if (done) R.string.downloads_cancelled else R.string.couldnt_cancel_downloads)) }
    }
}

internal fun Ui.askSelectedDownloads(ids: Set<String>) {
    val downloads = account?.downloads ?: return
    val res = graph.resources
    askDownloads(DownloadAction.REMOVE, { downloads.selectionImpact(ids, files = true) }) {
        downloads.remove(ids) { done -> toast(res.getString(if (done) R.string.downloads_removed else R.string.couldnt_change_downloads)) }
    }
}

internal fun Ui.changeGroupDownloads(context: Context, key: String, shown: List<String>, cancelOnly: Boolean) {
    val owner = account ?: return
    val downloads = owner.downloads ?: return
    val change = {
        owner.scope.launch(Dispatchers.Main.immediate) {
            DownloadPages.removeGroup(context, owner, key, shown, cancelOnly)?.let(::toast)
        }
        Unit
    }
    if (cancelOnly) {
        change()
        return
    }
    askDownloads(
        DownloadAction.REMOVE,
        { downloads.groupRemovalImpact(key, shown) },
        key,
        nothingChanged = {
            val copies = downloads.selectionImpact(shown.toSet(), files = true)
            if (copies.songs > 0 || copies.pending > 0) R.string.still_downloaded_elsewhere else R.string.nothing_downloaded
        },
        deed = change,
    )
}
