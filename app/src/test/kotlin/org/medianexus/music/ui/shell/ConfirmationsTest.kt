package org.medianexus.music.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.medianexus.music.downloads.DownloadImpact
import org.medianexus.music.ui.shell.ConfirmWords.DownloadAction

class ConfirmationsTest {
    private val mb = 1024L * 1024L

    @Test
    fun cacheSizesAreIndependentlyOptional() {
        val stay = "Downloaded songs stay on this phone and the cache fills again as you use the app."
        val cases = listOf(
            Triple(2L * mb, 8L * mb, "cached cover art and pages (about 2 MB) and kept songs (about 8 MB)"),
            Triple(null, 8L * mb, "cached cover art and pages and kept songs (about 8 MB)"),
            Triple(2L * mb, null, "cached cover art and pages (about 2 MB) and kept songs"),
            Triple(null, null, "cached cover art and pages and kept songs"),
            Triple(1024L, 0L, "cached cover art and pages (about 1 KB) and kept songs (about 0 MB)"),
        )
        for ((browsing, songs, cleared) in cases) {
            assertEquals(Question("Clear the cache?", "This clears $cleared. $stay", "Clear cache"), ConfirmWords.cache(browsing, songs))
        }
    }

    @Test
    fun everyCombinationOfCompletedPendingAndKeptDownloads() {
        val all = "Your library stays on the server and you can download the songs again."
        val selected = "The songs stay in your library and you can download them again."
        val remove = "removes 1 song (2 MB) from this phone"
        val cancel = "cancels 2 pending downloads"
        val forget = "stops keeping playlists downloaded"
        val cases = listOf(
            DownloadImpact() to null,
            DownloadImpact(songs = 1, bytes = 2 * mb) to remove,
            DownloadImpact(pending = 2) to cancel,
            DownloadImpact(collections = setOf("playlist:p")) to forget,
            DownloadImpact(songs = 1, bytes = 2 * mb, pending = 2) to "$remove and $cancel",
            DownloadImpact(songs = 1, bytes = 2 * mb, collections = setOf("playlist:p")) to "$remove and $forget",
            DownloadImpact(pending = 2, collections = setOf("playlist:p")) to "$cancel and $forget",
            DownloadImpact(songs = 1, bytes = 2 * mb, pending = 2, collections = setOf("playlist:p")) to "$remove, $cancel and $forget",
        )
        for ((impact, changes) in cases) {
            assertEquals(changes?.let { Question("Remove all downloads?", "This $it. $all", "Remove all") },
                ConfirmWords.downloads(DownloadAction.ALL, impact))
            assertEquals(changes?.let { Question("Remove these downloads?", "This $it. $selected", "Remove downloads") },
                ConfirmWords.downloads(DownloadAction.REMOVE, impact))
        }
        assertEquals("This clears leftover download files and records. $all",
            ConfirmWords.downloads(DownloadAction.ALL, DownloadImpact(otherFiles = true))?.detail)
        assertEquals("This removes 2 songs (3 MB) from this phone and cancels 1 pending download. $selected",
            ConfirmWords.downloads(DownloadAction.REMOVE, DownloadImpact(songs = 2, bytes = 3 * mb, pending = 1))?.detail)
        assertEquals("This stops keeping albums, playlists and Liked songs downloaded. $all",
            ConfirmWords.downloads(DownloadAction.ALL, DownloadImpact(collections = setOf("liked", "playlist:p", "album:a")))?.detail)
        assertEquals("This stops keeping collections downloaded. $all",
            ConfirmWords.downloads(DownloadAction.ALL, DownloadImpact(collections = setOf("other")))?.detail)
        assertEquals("This stops keeping this playlist downloaded. $selected",
            ConfirmWords.downloads(DownloadAction.REMOVE, DownloadImpact(collections = setOf("playlist:p")), "playlist:p")?.detail)
        assertEquals("This stops keeping this album downloaded. $selected",
            ConfirmWords.downloads(DownloadAction.REMOVE, DownloadImpact(collections = setOf("album:a")), "album:a")?.detail)
    }

    @Test
    fun stoppingNamesIncompleteProgressAndKeepsCompletedFiles() {
        val stay = "Completed downloads stay on this phone and you can start the downloads again."
        assertNull(ConfirmWords.downloads(DownloadAction.STOP, DownloadImpact(songs = 1)))
        val single = ConfirmWords.downloads(DownloadAction.STOP, DownloadImpact(pending = 1))
        assertEquals(Question("Cancel these downloads?", "This stops 1 pending download and discards its progress. $stay", "Stop downloads"), single)
        assertEquals("This stops 3 pending downloads, discards their progress and stops keeping Liked songs downloaded. $stay",
            ConfirmWords.downloads(DownloadAction.STOP, DownloadImpact(pending = 3, collections = setOf("liked")), "liked")?.detail)
        assertEquals("This stops keeping this playlist downloaded. $stay",
            ConfirmWords.downloads(DownloadAction.STOP, DownloadImpact(collections = setOf("playlist:p")), "playlist:p")?.detail)
    }

    @Test
    fun onlyALimitThatEvictsKnownBytesAsks() {
        val stay = "Downloaded songs stay on this phone."
        assertNull(ConfirmWords.limit(0, 0))
        assertNull(ConfirmWords.limit(2 * mb, 2 * mb))
        assertNull(ConfirmWords.limit(2 * mb, 3 * mb))
        assertEquals(Question("Reduce space for kept songs?",
            "This reduces the kept songs cache from about 2 MB to at most 1 MB, removing streaming copies. $stay", "Reduce space"),
            ConfirmWords.limit(2 * mb, mb))
        assertEquals("This turns off keeping songs and removes about 2 MB of streaming copies. $stay", ConfirmWords.limit(2 * mb, 0)?.detail)
        assertEquals("This turns off keeping songs and removes streaming copies. $stay", ConfirmWords.limitUnknown(0).detail)
        assertEquals("This reduces the kept songs cache to at most 1 MB and may remove streaming copies. $stay", ConfirmWords.limitUnknown(mb).detail)
    }

    @Test
    fun signOutSaysWhatHappensToTransfers() {
        val stay = "Completed downloads stay on this phone, and pending play uploads can resume when you sign back in."
        assertEquals(Question("Sign out of this phone?", "Your saved queue and local recent history are cleared, and playback stops. $stay", "Sign out"), ConfirmWords.signOut(false))
        assertEquals("Your saved queue and local recent history are cleared, playback stops, and downloads still in progress pause until you sign in again. $stay", ConfirmWords.signOut(true).detail)
        assertEquals(Question("Sign out “Paper Phone”?",
            "This ends that device’s session immediately. This phone stays signed in, and the other device can sign in again.", "Sign out"),
            ConfirmWords.device("Paper Phone"))
        assertEquals("Other devices will be signed out.", ConfirmWords.passwordChange())
    }

    private fun fixedQuestions() = listOf(
        Question("Delete your listening history?",
            "This deletes listening history and app activity, including search words, for your account across all your devices. This can't be undone. Your library and downloads stay, and backups can retain this history for seven nights.",
            "Delete history") to ConfirmWords.history(jams = false),
        // H1p: the sentence Windows has, word for word, where the server offers Jams.
        Question("Delete your listening history?",
            "This deletes listening history and app activity, including search words and the history of the Jams you hosted, for your account across all your devices. A Jam that is on ends, if a history of it is being kept. This can't be undone. Your library and downloads stay, and backups can retain this history for seven nights.",
            "Delete history") to ConfirmWords.history(jams = true),
        Question("Delete this playlist?",
            "This deletes “Paper Lanterns” and its song list from your music server. This can't be undone. The songs stay in your library.",
            "Delete playlist") to ConfirmWords.playlist("Paper Lanterns"),
        Question("Clear the queue?", "This removes 1 song from the queue. The song playing now stays.", "Clear queue") to ConfirmWords.queue(true, 1),
        Question("Clear what’s next?", "This removes 3 songs from what’s next. The song playing now stays.", "Clear") to ConfirmWords.queue(false, 3),
        Question("Clear the queue?", "This removes the upcoming songs from the queue. The song playing now stays.", "Clear queue") to ConfirmWords.queue(true, null),
        Question("Take this request off the list?",
            "This cancels the request for “Paper Lanterns”. Music already in your library stays, and you can request the album again.",
            "Take off the list") to ConfirmWords.request("Paper Lanterns"),
        Question("Delete this mix?",
            "This deletes “Paper Lanterns” and its saved rules. This can't be undone. Your library and playlists stay.",
            "Delete mix") to ConfirmWords.mix("Paper Lanterns"),
        Question("Delete this preset?",
            "This deletes the saved preset “Paper Lanterns”. This can't be undone. Your current equaliser settings stay.",
            "Delete preset") to ConfirmWords.deletePreset("Paper Lanterns"),
        Question("Replace this preset?",
            "This replaces “Paper Lanterns” with your current equaliser settings. The previous curve will be lost.",
            "Replace preset") to ConfirmWords.replacePreset("Paper Lanterns"),
        Question("Forget “Paper App”?",
            "This removes the app from this list and revokes its playback permission. It can ask again.",
            "Forget") to ConfirmWords.forgetApp("Paper App", true),
        Question("Forget “Paper App”?", "This removes the app from this list. It can ask again.", "Forget") to ConfirmWords.forgetApp("Paper App", false),
    )

    @Test
    fun namedAndFixedQuestions() {
        for ((expected, actual) in fixedQuestions()) assertEquals(expected, actual)
        assertEquals("Enter your Nexus password to confirm.", ConfirmWords.historyPassword())
        assertEquals("The queue changed. Check it and try again.", ConfirmWords.queueChanged())
        assertEquals("Paper Phone isn’t answering.", ConfirmWords.deviceUnavailable("Paper Phone"))
    }

    @Test
    fun everyQuestionRunsItsDeedOnlyAfterYesAndOnlyOnce() {
        val questions = fixedQuestions().map { it.second } + listOf(
            ConfirmWords.cache(mb, mb),
            ConfirmWords.limit(2 * mb, mb)!!,
            ConfirmWords.signOut(false),
            ConfirmWords.device("Paper Phone"),
            ConfirmWords.downloads(DownloadAction.ALL, DownloadImpact(songs = 1))!!,
            ConfirmWords.downloads(DownloadAction.REMOVE, DownloadImpact(songs = 1))!!,
            ConfirmWords.downloads(DownloadAction.STOP, DownloadImpact(pending = 1))!!,
        )
        for (question in questions) {
            val confirmation = Confirmations()
            val effects = mutableListOf<Question>()
            val deed = { effects += question }
            confirmation.ask(question, deed = deed)
            assertEquals(question.title, emptyList<Question>(), effects)
            val cancelled = checkNotNull(confirmation.pending)
            confirmation.answer(cancelled, false)
            confirmation.answer(cancelled, true)
            assertEquals(question.title, emptyList<Question>(), effects)
            confirmation.ask(question, deed = deed)
            val accepted = checkNotNull(confirmation.pending)
            confirmation.answer(accepted, true)
            confirmation.answer(accepted, true)
            assertEquals(question.title, listOf(question), effects)
            assertNull(confirmation.pending)
        }
    }

    @Test
    fun aReplacedOrStaleQuestionCannotRun() {
        val confirmation = Confirmations()
        var accountIsCurrent = true
        var runs = 0
        confirmation.ask(ConfirmWords.cache(null, null), { accountIsCurrent }) { runs++ }
        val first = checkNotNull(confirmation.pending)
        confirmation.ask(ConfirmWords.history(false), { accountIsCurrent }) { runs++ }
        confirmation.answer(first, true)
        accountIsCurrent = false
        confirmation.answer(checkNotNull(confirmation.pending), true)
        assertEquals(0, runs)
        assertNull(confirmation.pending)
    }
}
