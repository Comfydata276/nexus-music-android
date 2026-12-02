package org.medianexus.music.nexus

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P39 (core C32's `Press::WaitingForServer`): the person waiting for the server is said only at
 * a person's press, never by a timer, a poll, a recomposition or a worker. Like Windows'
 * `the_person_waiting_is_said_at_presses_and_never_by_a_timer`, this pins every caller: a new
 * one fails here until it is looked at and added, with why it is a press.
 */
class WaitingForServerCallersTest {
    private val main = File("src/main/kotlin/org/medianexus/music")

    /** Every place the call is made, and the press it is made at. */
    private val callers = mapOf(
        // `Navigator.pressed`, set to it (every page opened, the person's Back, a tab).
        "ui/shell/Ui.kt" to 1,
        // The Connect sheet opened by a tap (Now Playing's button and line, the queue's line).
        "ui/player/NowPlaying.kt" to 4,
        "ui/player/QueueSheet.kt" to 1,
        // Every pull to refresh (`Refreshable`), and a page's "Try again".
        "ui/parts/Shelves.kt" to 1,
        "ui/parts/Page.kt" to 1,
        // The Requests pages' "Try again" (`Said`).
        "ui/requests/OutsidePages.kt" to 1,
        // Search: the search key, and the outside part's "Try again".
        "ui/search/SearchPage.kt" to 2,
        // Stats: a period chosen (the chips, the year filters).
        "ui/stats/StatsPage.kt" to 2,
        // The offline/unreachable sheet's "Try again".
        "ui/shell/Sheets.kt" to 1,
        // Account: the devices list shown (two buttons), a device forced out, the password.
        "ui/settings/NexusAccount.kt" to 4,
    )

    /** A call's line, as it is made: always inside a press's handler. */
    private val pressHandlers = listOf(
        "onClick", "onChoose", "onKeyboardAction", "onTryAgain", "Refreshable(", "connectOpen = true",
        "TextButton(", "navigator.pressed = ::waitingForServer", "onRefresh = {",
    )

    private fun calls(file: File) = Regex("""\bwaitingForServer\(\)|::waitingForServer""").findAll(file.readText()).count() -
        Regex("""fun waitingForServer\(\)""").findAll(file.readText()).count() -
        Regex("""nexus\?\.waitingForServer\(\)""").findAll(file.readText()).count()

    @Test
    fun thePersonWaitingIsSaidOnlyAtPresses() {
        assertTrue("run from the app's folder: ${File(".").absolutePath}", main.isDirectory)
        val found = main.walk().filter { it.extension == "kt" }
            .map { it.relativeTo(main).path to calls(it) }.filter { it.second > 0 }.toMap()
        assertEquals("the callers of waitingForServer() (add a new one here, with the press it is made at)", callers, found - "nexus/Nexus.kt")
        for ((path, _) in callers) {
            val lines = File(main, path).readLines()
            lines.forEachIndexed { index, line ->
                if (!Regex("""\bwaitingForServer\(\)|::waitingForServer""").containsMatchIn(line) || "fun waitingForServer" in line || "nexus?.waitingForServer()" in line) return@forEachIndexed
                val around = lines.subList(maxOf(0, index - 3), index + 1).joinToString("\n") + "\n" + lines.getOrElse(index + 1) { "" }
                assertTrue("$path:${index + 1} is not at a press: $line", pressHandlers.any { it in around } || "fun submit()" in lines.subList(maxOf(0, index - 4), index).joinToString("\n"))
            }
        }
        // Core's own: only coming to the front (the person's hand: `MainActivity.onStart`).
        val nexus = File(main, "nexus/Nexus.kt").readText()
        assertEquals("Nexus tells core the person is waiting in two places: cameToFront and waitingForServer", 2, Regex("""tell\(WAITING_FOR_SERVER\)""").findAll(nexus).count())
    }

    @Test
    fun theNavigatorSaysItOnlyAtThePersonsOwnMoves() {
        // open, the person's Back and a tab say it; Back by the app itself (a page whose list
        // was deleted, a LaunchedEffect) does not.
        val nav = File(main, "ui/shell/Navigator.kt").readText()
        for (fn in listOf("fun open(route: Route) {", "fun select(chosen: Tab) {", "fun backPressed() {")) {
            assertTrue("$fn says the person is waiting", nav.substringAfter(fn).substringBefore("\n    }").contains("pressed()"))
        }
        assertTrue("back() by itself says nothing", !nav.substringAfter("    fun back() {").substringBefore("\n    }").contains("pressed()"))
        val programmatic = main.resolve("ui").walk().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line -> if ("navigator.backPressed()" in line && "LaunchedEffect" in line) "${file.name}:${i + 1}" else null }
        }.toList()
        assertEquals("a LaunchedEffect goes back as a press", emptyList<String>(), programmatic)
    }

    @Test
    fun noTimerOrPollEverSaysThePersonIsWaiting() {
        // The refresh timers and polls of Requests and Stats, the line driver, the link and the
        // listening record: none of them makes the call.
        for (path in listOf("requests/RequestsPages.kt", "requests/RequestsRoute.kt", "requests/ServerBatch.kt", "nexus/Listening.kt",
            "nexus/AccountListening.kt", "nexus/LiveDriver.kt", "nexus/PhoneLink.kt", "Graph.kt")) {
            assertTrue("$path makes the call", "waitingForServer" !in File(main, path).readText())
        }
        // The Stats page's timed read (every 20 s while it is open) is not a press.
        val stats = File(main, "ui/stats/StatsPage.kt").readText()
        val timed = stats.substringAfter("LaunchedEffect(session, visible, period)").substringBefore("val status =")
        assertTrue("the Stats page's timed read says the person is waiting", "waitingForServer" !in timed)
        // `rememberPageFeed` (every page's refresh, the music server's) and every LaunchedEffect
        // in the screens: no call.
        main.resolve("ui").walk().filter { it.extension == "kt" }.forEach { file ->
            Regex("""LaunchedEffect\([^)]*\)\s*\{""").findAll(file.readText()).forEach { match ->
                val body = file.readText().substring(match.range.last).let { text ->
                    var depth = 0
                    val end = text.indexOfFirst { c -> if (c == '{') depth++ else if (c == '}') depth--; depth == 0 }
                    text.substring(0, if (end < 0) text.length else end)
                }
                assertTrue("${file.name}: a LaunchedEffect says the person is waiting", "waitingForServer" !in body)
            }
        }
    }
}
