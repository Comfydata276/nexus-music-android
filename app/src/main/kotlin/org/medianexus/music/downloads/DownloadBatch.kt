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
