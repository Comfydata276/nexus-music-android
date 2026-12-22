package org.medianexus.music.nexus

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P39 (core C32/C34's `Press::WaitingForServer`): the person waiting for the server is said only
 * at a person's press, never by a timer, a poll, a recomposition, an effect or an answer. Like
 * Windows' `the_person_waiting_is_said_at_presses_and_never_by_a_timer`, it pins every caller:
 * a new one fails here until it is looked at and added, with the press it is made at.
 *
 * **What it sees** (the source, as text):
 * - every direct call (`waitingForServer()`, `::waitingForServer`), file by file, and that each
 *   sits in a press's handler;
 * - every indirect one: the navigator says it at `open`, `backPressed` and `select`, so their
 *   callers (`ui.open(…)`, `navigator.open(…)`, `backPressed`, `select`) are pinned file by file
 *   too;
 * - that no effect body or initialiser makes any of them: `LaunchedEffect`, `DisposableEffect`,
 *   `SideEffect`, `produceState`, `snapshotFlow` and `remember`/`rememberSaveable` initialisers,
 *   keys with parentheses included;
 * - that the timers and polls of Requests and Stats, the line driver, the link and the listening
 *   record never make it;
 * - the front door: `MainActivity.onStart` is `checkIfDown`'s one caller, and `checkIfDown` is
 *   `cameToFront`'s.
 *
 * **What it cannot see:** a call made through a function or lambda handed elsewhere and run later
 * (a `ui::open` stored and called from a coroutine, a `collect` in an ordinary function, a
 * callback of a non-Compose class): those are reached only by reading, as the review of P39 did
 * (its table). The inventories below make any new such path a change someone must look at.
 */
class WaitingForServerCallersTest {
    private val main = File("src/main/kotlin/org/medianexus/music")

    private val direct = Regex("""\bwaitingForServer\(\)|::waitingForServer\b""")
    private val navigation = Regex("""\bui\.open\(|\bnavigator\.open\(|\bit\.open\(Route|\.open\(Route\.|backPressed\b|navigator\.select\(|::select\b""")

    /** The direct calls, file by file, and the press each is made at. */
    private val directCallers = mapOf(
        // `Navigator.pressed`, set to it, and its own body (`graph.nexus?.waitingForServer()`).
        "ui/shell/Ui.kt" to 2,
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
        // Core's: `fun waitingForServer` (the definition) is not counted; `cameToFront` is below.
    )

    /** The navigator's callers (each says it: open, Back, a tab), file by file. */
    private val navigationCallers = mapOf(
        "ui/downloads/DownloadsPage.kt" to 2,
        "ui/home/HomePage.kt" to 8,
        "ui/library/LibraryPage.kt" to 12,
        "ui/lists/Pages.kt" to 9,
        "ui/lists/SongListPage.kt" to 1,
        "ui/lists/SongsPage.kt" to 3,
        "ui/menu/SongMenuSheet.kt" to 3,
        // One `ui.open` after the create answer: one per "Create" press (review of P39, small points).
        "ui/mixes/MixPage.kt" to 1,
        "ui/player/NowPlaying.kt" to 3, "ui/player/PlayerFrame.kt" to 1,
        // A toast's action (a tap).
        "ui/requests/Here.kt" to 1,
        "ui/requests/OutsidePages.kt" to 5,
        "ui/requests/RequestsPage.kt" to 3,
        "ui/requests/Suggestions.kt" to 1,
        // Search result cards share a guarded press handler. Genre tiles have their own.
        "ui/search/SearchPage.kt" to 2,
        // `fun backPressed` itself.
        "ui/shell/Navigator.kt" to 1,
        "ui/shell/Sheets.kt" to 1,
        "ui/shell/Shell.kt" to 10,
        // `navigator.open` in `Ui.open` and `Ui.openJam`.
        "ui/shell/Ui.kt" to 2,
        // Stats: Back, artist, album, playlist, genre cards, and December entry row.
        "ui/stats/StatsPage.kt" to 6,
        // December 2026: Back and row targets (artist/album/playlist/genre).
        "ui/stats/DecemberRoute.kt" to 2,
        // The Jam's page (JAM-P1): its two Backs. (The way to it is `Ui.openJam`.)
        "ui/jam/JamPage.kt" to 2,
    )

    /** A call's surroundings, as made: always a press's handler. */
    private val pressHandlers = listOf(
        "onClick", "onChoose", "onKeyboardAction", "onTryAgain", "onRefresh = {", "connectOpen = true",
        "TextButton(", "navigator.pressed = ::waitingForServer", "fun submit()",
    )

    private fun kotlinFiles() = main.walk().filter { it.extension == "kt" }

    private fun count(regex: Regex, skip: (String) -> Boolean = { false }) = kotlinFiles().map { file ->
        file.relativeTo(main).path to file.readLines().filterNot(skip).sumOf { line -> regex.findAll(line).count() }
    }.filter { it.second > 0 }.toMap()

    @Test
    fun theDirectCallersAreTheseAndEachIsAtAPress() {
        assertTrue("run from the app's folder: ${File(".").absolutePath}", main.isDirectory)
        // (Only the definitions are left out: `fun waitingForServer()` in Ui and Nexus.)
        val found = count(direct) { "fun waitingForServer()" in it }
        assertEquals("the callers of waitingForServer() (add a new one here, with the press it is made at)", directCallers, found)
        for (path in directCallers.keys) {
            val lines = File(main, path).readLines()
            lines.forEachIndexed { index, line ->
                if (!direct.containsMatchIn(line) || "fun waitingForServer()" in line) return@forEachIndexed
                // (`Ui.waitingForServer`'s own body, the one line it is: `graph.nexus?.waitingForServer()`.)
                if (path == "ui/shell/Ui.kt" && line.trim() == "graph.nexus?.waitingForServer()") return@forEachIndexed
                val around = lines.subList(maxOf(0, index - 4), index + 1).joinToString("\n")
                assertTrue("$path:${index + 1} is not at a press: $line", pressHandlers.any { it in around })
            }
        }
        // Core's own two: cameToFront and waitingForServer. (acceptRecap told it too until P72,
        // P69 ruling 4; since core C53 the Accept press itself makes core say the person is
        // waiting for the server, so the phone does not.) acceptRecap's one caller is still the
        // Accept button's onClick in Settings' notice dialog.
        val nexus = File(main, "nexus/Nexus.kt").readText()
        // H1p: and `heldPress`, for the two answers that go to the server ("Keep it", "Delete it
        // again"), each the question's button.
        assertEquals(3, Regex("""tell\(WAITING_FOR_SERVER\)""").findAll(nexus).count())
        assertEquals(listOf("heldKeep", "heldDeleteAgain"), Regex("""fun (\w+)\([^)]*\) =\s+heldPress\([^\n]*needsServer = true""").findAll(nexus).map { it.groupValues[1] }.toList())
        assertTrue("acceptRecap tells core only the Accept",
            nexus.substringAfter("internal fun acceptRecap(").substringBefore("\n").contains("recapPress(scope, \"recap_accept\")"))
        val accepts = kotlinFiles().flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                if ("acceptRecap(" in line && "fun acceptRecap(" !in line) Triple(file.relativeTo(main).path, i, file.readLines()) else null
            }
        }.toList()
        assertEquals("acceptRecap's callers", listOf("ui/settings/Listening.kt"), accepts.map { it.first })
        val (_, at, lines) = accepts.single()
        // (Through the dialog's RecapNoticeTold, whose accept is called at the Accept button only.)
        assertTrue("acceptRecap is RecapNoticeTold's accept", lines[at].trim().startsWith("override fun accept("))
        val told = lines.withIndex().filter { "told.accept(" in it.value }
        assertEquals("told.accept is called once", 1, told.size)
        assertTrue("told.accept is called from a press", told.single().value.trim().startsWith("onClick = {"))
    }

    @Test
    fun theNavigatorsCallersAreTheseAndItSaysItOnlyAtThePersonsMoves() {
        assertEquals("the navigator's callers (open, Back, a tab: each says the person is waiting; add a new one here)",
            navigationCallers, count(navigation))
        val nav = File(main, "ui/shell/Navigator.kt").readText()
        for (fn in listOf("fun open(route: Route, waits: Boolean = true) {", "fun select(chosen: Tab) {", "fun backPressed() {")) {
            assertTrue("$fn says the person is waiting", nav.substringAfter(fn).substringBefore("\n    }").contains("pressed()"))
        }
        // One page alone is opened without it: a Jam's, which is not this person's server's, and which
        // the Jam can open by itself ("Find a song").
        val quiet = kotlinFiles().flatMap { file -> file.readLines().filter { "waits = false" in it }.map { file.relativeTo(main).path to it.substringAfterLast("navigator.").trim() } }.toList()
        assertEquals(listOf("ui/shell/Ui.kt" to "open(Route.Jam, waits = false)"), quiet)
        assertTrue("back() by itself says nothing", !nav.substringAfter("    fun back() {").substringBefore("\n    }").contains("pressed()"))
    }

    @Test
    fun theFrontDoorHasOneCaller() {
        val callers = { regex: Regex -> kotlinFiles().flatMap { file -> file.readLines().mapIndexedNotNull { i, line -> if (regex.containsMatchIn(line) && "fun " !in line) "${file.relativeTo(main).path}:${i + 1}" else null } }.toList() }
        val checkIfDown = callers(Regex("""\bcheckIfDown\(\)"""))
        assertEquals("checkIfDown's callers", 1, checkIfDown.size)
        assertTrue(checkIfDown.single().startsWith("MainActivity.kt"))
        assertTrue("from onStart", File(main, "MainActivity.kt").readText().substringAfter("override fun onStart()").substringBefore("\n    }").contains("graph.checkIfDown()"))
        assertEquals("cameToFront's callers", listOf("Graph.kt"), callers(Regex("""\bcameToFront\(\)""")).map { it.substringBefore(':') })
    }

    /** The bodies of every effect and initialiser in the screens, matched by brackets (keys with
     *  parentheses included). */
    private fun effectBodies(text: String): List<String> {
        val starts = Regex("""\b(LaunchedEffect|DisposableEffect|SideEffect|produceState|snapshotFlow|remember|rememberSaveable)\b""").findAll(text)
        return starts.mapNotNull { match ->
            var i = match.range.last + 1
            while (i < text.length && text[i] == ' ') i++
            if (i < text.length && text[i] == '(') {
                var depth = 0
                while (i < text.length) {
                    if (text[i] == '(') depth++ else if (text[i] == ')') { depth--; if (depth == 0) { i++; break } }
                    i++
                }
                while (i < text.length && text[i] == ' ') i++
            }
            if (i >= text.length || text[i] != '{') return@mapNotNull null
            var depth = 0
            val start = i
            while (i < text.length) {
                if (text[i] == '{') depth++ else if (text[i] == '}') { depth--; if (depth == 0) break }
                i++
            }
            text.substring(start, minOf(i + 1, text.length))
        }.toList()
    }

    @Test
    fun noEffectTimerOrPollEverSaysThePersonIsWaiting() {
        // The refresh timers and polls of Requests and Stats, the line driver, the link and the
        // listening record: none of them makes the call, directly or through the navigator.
        for (path in listOf("requests/RequestsPages.kt", "requests/RequestsRoute.kt", "requests/ServerBatch.kt", "nexus/Listening.kt",
            "nexus/AccountListening.kt", "nexus/LiveDriver.kt", "nexus/PhoneLink.kt", "Graph.kt")) {
            val text = File(main, path).readText()
            assertTrue("$path makes the call", !direct.containsMatchIn(text) && !navigation.containsMatchIn(text))
        }
        // No effect body or initialiser in the screens: the call, or a move of the navigator's.
        val found = main.resolve("ui").walk().filter { it.extension == "kt" }.flatMap { file ->
            effectBodies(file.readText()).filter { body -> direct.containsMatchIn(body) || Regex("""\bui\.open\(|navigator\.open\(|backPressed|navigator\.select\(""").containsMatchIn(body) }
                .map { "${file.name}: ${it.take(120)}" }
        }.toList()
        assertEquals("an effect or initialiser says the person is waiting", emptyList<String>(), found)
        // The Stats page's timed read (every 20 s while it is open) is not a press.
        val stats = File(main, "ui/stats/StatsPage.kt").readText()
        assertTrue(!direct.containsMatchIn(stats.substringAfter("LaunchedEffect(session?.copy(checking = false), visible, period, held)").substringBefore("val status =")))
    }
}
