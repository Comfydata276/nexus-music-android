package org.medianexus.music.nexus

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review of P39, M3: a flip of `app_session.checking` alone reaches the screens that show it
 * (Stats, the Requests pages, and Settings' devices list, whose words are core's own state) and
 * nothing else: no Requests probe, no Stats read, no sharing machinery (`watchSharing`'s record,
 * queue and `liveUseChanged`).
 *
 * How: every subscriber to `appSession` either reads it once (`.value`), or keys on a projection
 * without `checking` (`map { it?.scope }`, `map { it?.copy(checking = false) }` then
 * `distinctUntilChanged`, or in composition a `derivedStateOf` of the same), or is one of the
 * two screens that draw it. The sharing session is built
 * without `checking`, so it does not change on a flip (`LiveDriverSeriesTest`'s long-phase test watches
 * that it does not, across real flips).
 */
class CheckingFlipTest {
    private val main = File("src/main/kotlin/org/medianexus/music")

    private val projection = Regex("""appSession\??\.map \{ it\?\.(scope|copy\(checking = false\)) \}\.distinctUntilChanged\(\)""")

    @Test
    fun onlyTheScreensThatShowCheckingSeeAFlipOfIt() {
        val whole = mutableListOf<String>()
        main.walk().filter { it.extension == "kt" }.forEach { file ->
            val path = file.relativeTo(main).path
            val lines = file.readLines()
            lines.forEachIndexed { i, line ->
                if (!Regex("""\bappSession\b""").containsMatchIn(line)) return@forEachIndexed
                val kind = when {
                    "val appSession:" in line -> "definition"
                    projection.containsMatchIn(line) -> "projection"
                    // In composition: the whole state read only through a projection without it.
                    Regex("""val (\w+) = \w+\.appSession\.collectAsStateWithLifecycle\(\)""").find(line)?.let { m ->
                        "derivedStateOf { ${m.groupValues[1]}.value?.copy(checking = false) }" in lines.getOrElse(i + 1) { "" } &&
                            lines.count { Regex("""\b${m.groupValues[1]}\b""").containsMatchIn(it) } == 2
                    } == true -> "projection"
                    Regex("""appSession\??\.value\b""").containsMatchIn(line) && !Regex("""appSession\??\.collect""").containsMatchIn(line) -> "read once"
                    else -> "whole"
                }
                if (kind == "whole") whole += "$path:${i + 1}"
            }
        }
        assertEquals("the subscribers to the whole session (a flip of checking reaches them)",
            listOf("ui/requests/RequestsPage.kt", "ui/stats/StatsPage.kt"), whole.map { it.substringBefore(':') }.sorted())
        // They draw it, and key their work on the session without it.
        val stats = File(main, "ui/stats/StatsPage.kt").readText()
        assertTrue("Stats' read keyed without checking", "LaunchedEffect(session?.copy(checking = false), visible, period, held)" in stats)
        assertEquals("Stats has one effect on the session", 1, Regex("""LaunchedEffect\(session\b""").findAll(stats).count())
        val requests = File(main, "ui/requests/RequestsPage.kt").readText()
        val notHere = requests.substringAfter("internal fun RequestsNotHere(").substringBefore("\n}")
        assertTrue("the Requests pages only draw words from it", "LaunchedEffect" !in notHere && "DisposableEffect" !in notHere)
        // The Requests probe keys on the session without it.
        assertTrue(projection.containsMatchIn(File(main, "requests/RequestsRoute.kt").readText()))
        // The sharing session is built without it.
        val nexus = File(main, "nexus/Nexus.kt").readText()
        assertTrue("SharingSession is made without checking", Regex("""SharingSession\(\s*app\.copy\(checking = false\)""").containsMatchIn(nexus))
        assertEquals("one place makes the sharing session", 1, Regex("""\bSharingSession\(""").findAll(nexus).count())
        // Settings' devices list draws core's own state for it (C34 M3), not the session.
        val account = File(main, "ui/settings/NexusAccount.kt").readText()
        assertTrue("devices list draws core's words", "devices.words" in account && "appSession" !in account)
    }
}
