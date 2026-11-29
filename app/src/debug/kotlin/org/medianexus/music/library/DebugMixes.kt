package org.medianexus.music.library

import org.medianexus.music.AccountGraph

/** Local cost of building the Made for you mixes in the debug fixture. */
object DebugMixes {
    fun run(account: AccountGraph): String {
        val copy = account.copy.ready ?: return "no whole copy yet"
        val table = copy.songs
        val now = System.currentTimeMillis() / 1000
        val liked = account.likes.liked.value
        val recent = account.recentlyPlayed.state.value.map { it.song.id to it.at }
        val rules = account.ruleMixes.state.value.ifEmpty {
            // Mixes of one's own, of each order, as if made.
            listOf(MixRules(id = 1, name = "a", order = 0), MixRules(id = 2, name = "b", genre = "rock", order = 1, size = 3), MixRules(id = 3, name = "c", order = 2, added = 3), MixRules(id = 4, name = "d", played = 3, order = 3, size = 2))
        }
        val from = Mixes.From(table, { it in liked }, recent, rules, now)
        val out = StringBuilder()
        var made = emptyList<Mix>()
        out.append(timed("all the mixes (${rules.size} of one's own)") { made = Mixes.all(from) })
        out.append(" -> ${made.size} mixes: ${made.joinToString { "${it.id} ${it.size}" }}\n")
        out.append("library: ${table.size} songs")
        return out.toString()
    }

    private fun timed(what: String, work: () -> Unit): String {
        work()
        val runs = LongArray(7)
        val bytes = LongArray(7)
        for (n in runs.indices) {
            System.gc()
            val before = allocated()
            val started = System.nanoTime()
            work()
            runs[n] = System.nanoTime() - started
            bytes[n] = allocated() - before
        }
        runs.sort()
        bytes.sort()
        return "$what: median ${"%.1f".format(runs[3] / 1e6)} ms, slowest ${"%.1f".format(runs[6] / 1e6)} ms, allocating ${bytes[3] / 1024} KB"
    }

    private fun allocated(): Long = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0
}
