package org.medianexus.music.downloads

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import org.medianexus.music.net.Song

/** Captures Media3's row changes on its application looper. */
@OptIn(UnstableApi::class)
internal class DownloadQueue {
    internal data class Position(val fetching: Boolean, val start: Long, val tie: Long) : Comparable<Position> {
        override fun compareTo(other: Position): Int {
            if (fetching != other.fetching) return if (fetching) -1 else 1
            val startOrder = start.compareTo(other.start)
            return if (startOrder != 0) startOrder else tie.compareTo(other.tie)
        }
    }

    private data class Row(val position: Position, val active: Active?)
    private val positions = HashMap<String, Row>()
    private val fetching = LinkedHashMap<String, Download>()
    private var byId = RankedTree<String, Active>()
    private var byPosition = RankedTree<Position, Active>()
    private var beforeTies = 0L
    private var afterTies = 0L
    private var last: ActiveRows? = null

    val hasTransfers: Boolean get() = fetching.isNotEmpty()

    fun reset(downloads: List<Download>, song: (Download) -> Song?) {
        positions.clear()
        fetching.clear()
        beforeTies = 0L
        afterTies = 0L
        last = null
        val ids = ArrayList<Pair<String, Active>>(downloads.size)
        val ordered = ArrayList<Pair<Position, Active>>(downloads.size)
        for (download in downloads) {
            if (download.isTerminalState) continue
            val id = download.request.id
            val row = row(download, song(download), afterTies++)
            positions[id] = row
            row.active?.let {
                ids.add(id to it)
                ordered.add(row.position to it)
            }
        }
        ids.sortBy { it.first }
        ordered.sortBy { it.first }
        byId = RankedTree.fromSorted(ids)
        byPosition = RankedTree.fromSorted(ordered)
    }

    fun change(download: Download, song: Song?) {
        val id = download.request.id
        if (download.isTerminalState) {
            remove(id)
            return
        }
        val previous = positions[id]?.position
        val started = download.startTimeMs
        // Media3 sorts by start time, keeping equal starts in their existing order.
        val tie = when {
            previous == null -> afterTies++
            previous.start == started -> previous.tie
            previous.start < started -> --beforeTies
            else -> afterTies++
        }
        replace(id, row(download, song, tie))
    }

    private fun row(download: Download, song: Song?, tie: Long): Row {
        val id = download.request.id
        val arriving = download.state == Download.STATE_DOWNLOADING && song != null
        if (arriving) fetching[id] = download else fetching.remove(id)
        val position = Position(arriving, download.startTimeMs, tie)
        val active = if (song == null || download.state == Download.STATE_REMOVING) null
            else Active(song, if (arriving) progress(download) else SongState.Waiting)
        return Row(position, active)
    }

    fun remove(id: String) {
        fetching.remove(id)
        val before = positions.remove(id) ?: return
        if (before.active != null) {
            byId = byId.remove(id)
            byPosition = byPosition.remove(before.position)
            last = null
        }
    }

    fun snapshot(visited: (() -> Unit)?): ActiveRows {
        var partial = 0.0
        for ((id, download) in fetching) {
            visited?.invoke()
            val before = checkNotNull(positions[id])
            val state = progress(download)
            partial += state.fraction.coerceAtLeast(0f)
            val entry = checkNotNull(before.active)
            if (entry.state != state) replace(id, before.copy(active = entry.copy(state = state)))
        }
        return last ?: ActiveRows(byPosition, byId, partial).also { last = it }
    }

    private fun replace(id: String, next: Row) {
        val before = positions.put(id, next)
        if (before == next) return
        if (before?.active != null && (next.active == null || before.position != next.position)) {
            byPosition = byPosition.remove(before.position)
        }
        if (next.active == null) byId = byId.remove(id)
        else {
            byId = byId.put(id, next.active)
            byPosition = byPosition.put(next.position, next.active)
        }
        last = null
    }

    private fun progress(download: Download): SongState.Fetching {
        val percent = download.percentDownloaded
        return SongState.Fetching(if (percent == C.PERCENTAGE_UNSET.toFloat()) -1f else (percent / 100f).coerceIn(0f, 0.99f))
    }
}

internal class ActiveRows(
    private val ordered: RankedTree<DownloadQueue.Position, Active>,
    private val indexed: RankedTree<String, Active>,
    val partial: Double,
) : AbstractList<Active>(), SongRows<Active> {
    override val size: Int get() = ordered.size
    override fun get(index: Int): Active = ordered.at(index)
    override fun iterator(): Iterator<Active> = ordered.rows()
    override fun forId(id: String): Active? = indexed[id]

    override fun equals(other: Any?): Boolean =
        when {
            this === other -> true
            other !is ActiveRows -> super.equals(other)
            ordered.listHash != other.ordered.listHash -> false
            else -> ordered.sameRows(other.ordered) || super.equals(other)
        }

    override fun hashCode(): Int = ordered.listHash
}
