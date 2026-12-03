package org.medianexus.music.downloads

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.medianexus.music.net.Song
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class DownloadQueueTest {
    @Test
    fun equalStartsFetchingAndRestartingFollowMedia3sOrder() {
        val active = DownloadQueue()
        val expected = mutableListOf<Download>()

        fun check() {
            val order = expected.filterNot { it.isTerminalState || it.state == Download.STATE_REMOVING }
                .sortedBy { if (it.state == Download.STATE_DOWNLOADING) 0 else 1 }
                .map { it.request.id }
            assertEquals(order, active.snapshot(null).map { it.song.id })
        }

        fun change(id: String, state: Int, time: Long) {
            val row = Download(DownloadRequest.Builder(id, Uri.parse("file:///fixture/$id")).build(),
                state, time, time, 100, Download.STOP_REASON_NONE, Download.FAILURE_REASON_NONE)
            val i = expected.indexOfFirst { it.request.id == id }
            if (row.isTerminalState) expected.removeAt(i)
            else if (i < 0) expected.add(row)
            else expected[i] = row
            expected.sortBy { it.startTimeMs }
            active.change(row, Song(id = id))
            check()
        }

        change("a1", Download.STATE_QUEUED, 1)
        change("a2", Download.STATE_QUEUED, 1)
        change("b1", Download.STATE_QUEUED, 2)
        change("b2", Download.STATE_QUEUED, 2)
        change("c1", Download.STATE_QUEUED, 3)
        change("b2", Download.STATE_DOWNLOADING, 2)
        change("a1", Download.STATE_REMOVING, 1)
        change("b2", Download.STATE_COMPLETED, 2)
        change("a1", Download.STATE_RESTARTING, 2)
        change("c1", Download.STATE_RESTARTING, 2)
        expected.removeAll { it.request.id == "a2" }
        active.remove("a2")
        check()
        active.reset(expected) { Song(id = it.request.id) }
        check()
    }
}
