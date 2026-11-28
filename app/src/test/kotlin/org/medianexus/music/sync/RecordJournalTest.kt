package org.medianexus.music.sync

import java.io.RandomAccessFile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordJournalTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun sealedCheckpointPartsReplayBeforeTheTailAndDiscardOnlyATornEntry() {
        val base = folder.root.resolve("record.json")
        val original = RecordJournal(base, "old")
        val edits = (0..256).map { value -> buildJsonObject { put("edit", value) } }
        edits.forEach(original::append)
        val tail = folder.root.resolve("record.json.journal.old.tail")
        RandomAccessFile(tail, "rw").use {
            it.seek(it.length())
            it.writeInt(20)
            it.writeByte(1)
        }
        val restarted = RecordJournal(base, "old")
        val replayed = buildList { restarted.replay { addAll(it) } }
        assertEquals(edits, replayed)
        assertEquals(edits.size, restarted.count)
        RecordJournal(base, "new").replay { error("A new base fences its old journal.") }
    }
}
