package org.medianexus.music.ui.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P64 second closing round, rule A: every control on the screens that sends an aimed press takes
 * its aim from one shared piece ([PaintedAt]): what was painted when the gesture's finger went
 * down. A new aimed control that reads the aim painted at finger up instead fails here.
 *
 * **What it sees** (the source, as text): every call on the screens of an aimed press of the
 * player connection (`playPause`, `next`, `previous`, `setShuffle`, `setRepeat`, `cycleRepeat`,
 * `linkedControl`) and of a collection's Shuffle (`toggleListShuffle`), and that its aim comes
 * from `forPress()` (in the call, or a value bound from it just before), and that every
 * [PaintedAt] a screen keeps is noted at finger down there (`aimAtFingerDown`).
 *
 * **Exempt, with the reason:** `seek` (the seek bar takes its aim when the drag starts, and a
 * lyric line's seek names its song); `queueSongs` (a menu takes its aim when it opens, and the
 * songs are named); `Ui.toggleListShuffle`'s own `setShuffle` (its callers hand it `forPress()`);
 * the queue's drag and step moves (`send`: a move is worked out on the rows a view gave, and the
 * press names that same view). The queue's row actions (`remoteRowControl`) are handed their aim
 * by their callers, which are pinned here.
 */
class AimedControlsTest {
    private val screens = File("src/main/kotlin/org/medianexus/music/ui")
    private val aimed = Regex("""\.(playPause|next|previous|setShuffle|setRepeat|cycleRepeat|linkedControl|toggleListShuffle)\(""")
    private val receivers = Regex("""(?:\bplayer|\bui\.player|\bui)$""")

    private val exempt = mapOf(
        "shell/Ui.kt" to setOf("setShuffle"), // toggleListShuffle's own; its callers hand it forPress()
    )

    private fun argumentsAt(text: String, open: Int): String {
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return text.substring(open + 1, i)
            }
        }
        return text.substring(open + 1)
    }

    /** The name of the class-member or local `fun` a position is in (for the `send` exemption). */
    private fun enclosingFun(text: String, at: Int): String? =
        Regex("""fun (\w+)\(""").findAll(text.substring(0, at)).lastOrNull()?.groupValues?.get(1)

    @Test
    fun everyAimedControlOnTheScreensTakesItsAimAtFingerDown() {
        val wrong = mutableListOf<String>()
        var seen = 0
        for (file in screens.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val text = file.readText()
            val name = file.relativeTo(screens).path
            for (call in aimed.findAll(text)) {
                val receiver = text.substring(maxOf(0, call.range.first - 20), call.range.first)
                if (!receivers.containsMatchIn(receiver)) continue
                val function = call.groupValues[1]
                if (function in exempt[name].orEmpty()) continue
                if (name == "player/QueueSheet.kt" && function == "linkedControl" && enclosingFun(text, call.range.first) == "send") continue
                // The queue's row actions are handed their aim by the caller (checked below).
                if (name == "player/QueueSheet.kt" && function == "linkedControl" && enclosingFun(text, call.range.first) == "remoteRowControl") continue
                if (text.substring(maxOf(0, call.range.first - 30), call.range.first).contains("fun ")) continue
                seen++
                val args = argumentsAt(text, call.range.last)
                if (args.contains("forPress()")) continue
                // A value bound from forPress() just before, used in the call.
                val before = text.substring(maxOf(0, call.range.first - 1500), call.range.first)
                val bound = Regex("""val (?:(\w+)|\((\w+), *\w+\)) = \w+\.forPress\(\)""").findAll(before)
                    .map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toSet()
                if (bound.any { Regex("""\b$it\b""").containsMatchIn(args) }) continue
                val line = text.substring(0, call.range.first).count { it == '\n' } + 1
                wrong += "$name:$line $function(${args.take(60)})"
            }
            // Every PaintedAt kept on a screen is noted at finger down there.
            for (kept in Regex("""val (\w+) = rememberPaintedAt\(""").findAll(text)) {
                val at = kept.groupValues[1]
                if (!text.contains("aimAtFingerDown($at)")) wrong += "$name: $at is never noted at finger down"
            }
        }
        // The queue's row actions: a tap hands over forPress(); a swipe (SwipeAway keeps the
        // removal it saw at finger down), a menu (made when it opened) and an accessibility action
        // (its one moment) hand over what their own moment captured, never the paint at the press.
        val queue = File(screens, "player/QueueSheet.kt").readText()
        val rowCalls = Regex("""remoteRowControl\(("\w+"), row, ([^)]*\)?)\)""").findAll(queue).map { it.groupValues[1] to it.groupValues[2] }.toList()
        if (rowCalls != listOf("\"remove\"" to "painted", "\"jump\"" to "pressedRows.forPress()")) wrong += "QueueSheet row actions: $rowCalls"
        assertEquals("aimed presses that read the aim painted at finger up", emptyList<String>(), wrong)
        assertTrue("the scan found the aimed controls ($seen)", seen >= 20)
    }

    @Test
    fun thePlayersAndHeadersKeepWhatTheyPaintedAtFingerDown() {
        // Each surface named by the rule keeps its aim in a PaintedAt and notes it at finger down.
        for (surface in listOf(
            "player/NowPlaying.kt", "player/MiniPlayer.kt", "player/HostMiniPlayer.kt", "player/QueueSheet.kt",
            "player/SoundOnNowPlaying.kt", "lists/SongListPage.kt", "lists/SongsPage.kt",
            "downloads/DownloadsPage.kt", "downloads/DownloadedListPage.kt",
        )) {
            val text = File(screens, surface).readText()
            assertTrue("$surface keeps a PaintedAt", text.contains("rememberPaintedAt("))
            assertTrue("$surface notes it at finger down", text.contains(".aimAtFingerDown("))
        }
    }
}
