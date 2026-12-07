package org.medianexus.music

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The app's detailed log ([Diagnostics], `diagnostics.txt`) as the export shows it (P77): only
 * the kinds of line about the player, a car, updates and the sound, each through [mask]; the
 * rest counted and left out. The file is read as any version since it began writes it (the
 * format has not changed: first, last, count and text, by tabs), so an update shows the lines
 * the version before it wrote.
 *
 * The lines were written to hold nothing private; this is a second guard all the same, for
 * words that came from elsewhere (an exception's message, a server's detail): an address, a
 * path, an email or anything in quotes is masked.
 */
object KeptLines {
    /** The kinds of line shown, by how they begin. */
    val SHOWN = listOf(
        "connection from ", "library opened by ", "player started by ", "refused caller ",
        "Update: ", "Update now: ", "foreground: ", "sound: ", "audio focus: ",
        "playing could not be started", "a media button", "asked to play with nothing",
        "playback error: ", "the server was out of reach", "a song chosen with the server out of reach",
        "listening: media resumption requested",
    )

    private val URL = Regex("""[A-Za-z][A-Za-z0-9+.-]*://\S+""")
    private val EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+""")
    private val IPV4 = Regex("""\b\d{1,3}(\.\d{1,3}){3}(:\d+)?\b""")
    private val IPV6 = Regex("""\b[0-9A-Fa-f]{1,4}(:[0-9A-Fa-f]{0,4}){3,7}\b""")
    private val PATH = Regex("""(?<![\w.])/[^\s,;)]+""")
    private val QUOTED = Regex(""""[^"]*"|“[^”]*”|(?<!\w)'[^']*'(?!\w)|‘[^’]*’""")
    private val HOST = Regex("""\b[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.(org|net|io|lan|local|home|arpa|app|dev|me|info|au|uk|nz)(:\d+)?\b""")

    /** `text` with anything that could name a place or a person masked. */
    fun mask(text: String): String {
        var out = text
        out = URL.replace(out, "[address]")
        out = EMAIL.replace(out, "[address]")
        out = IPV4.replace(out, "[address]")
        out = IPV6.replace(out, "[address]")
        out = HOST.replace(out) { if (it.value.startsWith("com.") || it.value.startsWith("org.medianexus")) it.value else "[address]" }
        out = PATH.replace(out, "[path]")
        out = QUOTED.replace(out, "[words]")
        return out
    }

    /** The log's lines to show, oldest first, and the number left out. */
    fun shown(entries: List<Diagnostics.Entry>): Pair<List<Diagnostics.Entry>, Int> {
        val kept = entries.filter { entry -> SHOWN.any { entry.text.startsWith(it) } }
        return kept.map { it.copy(text = mask(it.text)) } to (entries.size - kept.size)
    }

    private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)

    /** The section of the export. */
    fun section(entries: List<Diagnostics.Entry>): String = buildString {
        val (kept, left) = shown(entries)
        appendLine("The app's detailed log, kept on this phone across updates (times in UTC; the player, car apps, updates and sound only):")
        if (kept.isEmpty()) appendLine("  (nothing of those kinds)")
        for (entry in kept) {
            append("  ").append(DAY.format(Instant.ofEpochMilli(entry.last))).append("  ").append(entry.text)
            if (entry.count > 1) append("  (").append(entry.count).append(" times since ").append(DAY.format(Instant.ofEpochMilli(entry.first))).append(')')
            appendLine()
        }
        if (left > 0) appendLine("  ($left lines of other kinds left out)")
    }.trimEnd()
}
