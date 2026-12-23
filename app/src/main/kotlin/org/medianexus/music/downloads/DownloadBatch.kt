package org.medianexus.music.downloads

/** Counts membership against committed catalogue changes, independent of Media3's events. */
internal class DownloadBatch {
    private val ids = LinkedHashSet<String>()
    private val edited = HashSet<String>()
    private val saved = HashSet<String>()
    private val failed = HashSet<String>()
    /** Asked for again by the app itself (the start-up retry): its failing again is not said. */
    private val quiet = HashSet<String>()

    val size: Int get() = ids.size
    val done: Int get() = saved.size
    val failures: Int get() = failed.count { it !in quiet }
    /** Failed again and not said: done with all the same, for how far the batch has got. */
    val quietFailures: Int get() = failed.size - failures
    fun isEmpty(): Boolean = ids.isEmpty()

    fun addAll(added: Collection<String>, quietly: Boolean = false) {
        for (id in added) {
            if (ids.add(id)) edited += id
            if (quietly) quiet += id else quiet -= id
        }
    }

    fun removeAll(removed: Collection<String>) {
        for (id in removed) {
            ids.remove(id)
            saved.remove(id)
            failed.remove(id)
            edited.remove(id)
            quiet.remove(id)
        }
    }

    fun retainAll(kept: Set<String>) = removeAll(ids.filterNot(kept::contains))

    fun clear() {
        ids.clear()
        saved.clear()
        failed.clear()
        edited.clear()
        quiet.clear()
    }

    fun update(snapshot: Catalogue.Snapshot, changed: Set<String>, visited: (() -> Unit)?) {
        fun updateOne(id: String) {
            if (id !in ids) return
            visited?.invoke()
            if (snapshot.songs[id]?.stale == false) saved.add(id) else saved.remove(id)
            if (id in snapshot.failed) failed.add(id) else failed.remove(id)
        }
        for (id in edited) updateOne(id)
        for (id in changed) if (id !in edited) updateOne(id)
        edited.clear()
    }
}

/**
 * Songs listed as failed that the app is trying again by itself. The catalogue's own list lets
 * go of a failure as its song is asked for; these are kept here (in memory) for as long as
 * nothing has come of it, so that the person goes on seeing what they saw: a song that
 * couldn't be downloaded, with Retry, not a download they never asked for. Main thread.
 */
internal class SecondTries {
    private val listed = LinkedHashMap<String, Failed>()
    /** Failed again, and that not written yet: still shown, no longer under way. */
    private val ending = HashSet<String>()

    /** The last listed first, as the catalogue's failures are shown. */
    var rows: List<Failed> = emptyList()
        get() {
            if (changed) field = listed.values.toList().asReversed()
            changed = false
            return field
        }
        private set
    private var changed = false

    /** [rows], less any already back in the catalogue's list, `failed`: no song is shown twice. */
    fun besides(failed: Map<String, Failed>): List<Failed> =
        if (ending.none(failed::containsKey)) rows else rows.filterNot { it.song.id in failed }

    operator fun contains(id: String): Boolean = id in listed && id !in ending

    /** Whether they are all there is among the `asked` songs under way. */
    fun areAll(asked: Int): Boolean = asked > 0 && listed.size - ending.size == asked

    fun begin(again: Collection<Failed>) {
        for (failed in again) {
            ending -= failed.song.id
            listed[failed.song.id] = failed
            changed = true
        }
    }

    /** It came, was cancelled or removed, or the person has asked for it. */
    fun end(id: String) {
        ending -= id
        if (listed.remove(id) != null) changed = true
    }

    fun failedAgain(id: String) {
        if (id in listed) ending += id
    }

    /** Its failure is in the catalogue's list again. (Asked for once more meanwhile, it stays.) */
    fun written(id: String) {
        if (id in ending) end(id)
    }

    fun keepOnly(asked: Set<String>) = listed.keys.filterNot(asked::contains).forEach(::end)
}
