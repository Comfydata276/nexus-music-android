package org.medianexus.music.ui.settings

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.medianexus.music.nexus.AppScope
import org.medianexus.music.nexus.ListeningResult

/**
 * P80 closing round (C1): the sheet that started a delete never closes without words, also when
 * the phone could not keep its sign-in at the delete's new life (storage full) and so shows no
 * usable session: core's verdict ("deleted") stays under the row, as do words of an end not done
 * or not known.
 */
class DeleteSheetEndTest {
    private val asked = AppScope(buildJsonObject {
        put("generation", 2); put("backend", "01".repeat(16)); put("account", 7)
        put("session", 11); put("restore", 1); put("life", 1)
    })
    private val moved = AppScope(JsonObject(asked.wire + ("life" to JsonPrimitive(2))))

    @Test
    fun aDoneDeleteIsSaidWithNoUsableSessionShown() {
        val end = deleteSheetEnd(ListeningResult.Done(moved), now = null, deletion = asked, deleted = "deleted", nowMs = 0)
        assertTrue(end.closes)
        assertEquals("deleted", historyMessageShown(end.message, scope = null)?.words)
        // Shown again once the session at that life is: the same words; another session's row: none.
        assertEquals("deleted", historyMessageShown(end.message, scope = moved)?.words)
        assertEquals(null, historyMessageShown(end.message, scope = asked))
    }

    @Test
    fun anEndNotDoneOrNotKnownIsSaidWithNoUsableSessionShown() {
        val end = deleteSheetEnd(ListeningResult.Error("couldn't confirm"), now = null, deletion = asked, deleted = "deleted", nowMs = 0)
        assertTrue(end.closes)
        assertEquals("couldn't confirm", historyMessageShown(end.message, scope = null)?.words)
    }

    @Test
    fun aSignedOutAccountsEndClosesTheSheetAndIsAToast() {
        val end = deleteSheetEnd(ListeningResult.Error("signed out", elsewhere = true), now = null, deletion = asked, deleted = "deleted", nowMs = 0)
        assertEquals(DeleteSheetEnd(null, true), end)
    }
}
