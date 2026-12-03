package org.medianexus.music.playback

import java.util.UUID
import org.medianexus.music.library.ListView

/** One browser connection's unspent Order menus. Used on the session looper. */
internal class CarOrderMenus(private val clock: () -> Long) {
    private class Menu(val ticket: String, val shown: ListView, val until: Long, var overtaken: Boolean = false)
    private val menus = HashMap<ListRef, Menu>()
    private var retireAfter = clock() + LIFE_MILLIS

    /** A legacy browser can disappear without a disconnect callback. */
    fun expired(): Boolean = clock() >= retireAfter

    fun offer(list: ListRef, shown: ListView): String? {
        val now = clock()
        expire(now)
        val before = menus[list]
        if (before != null && before.shown == shown && !before.overtaken) return before.ticket
        // Keep already issued menus usable and refreshable even if a host asks for many more.
        if (before == null && menus.size >= MOST_MENUS) return null
        retireAfter = now + LIFE_MILLIS
        return UUID.randomUUID().toString().also { menus[list] = Menu(it, shown, retireAfter) }
    }

    fun take(choice: CarNode.OrderChoice, live: ListView): ListView? {
        expire(clock())
        val menu = menus[choice.list]?.takeIf { it.ticket == choice.ticket } ?: return null
        if (menu.overtaken || menu.shown != live) {
            menu.overtaken = true
            return null
        }
        menus.remove(choice.list)
        return live.sortedBy(choice.sort)
    }

    /** Before notifying, retire the choices from overtaken views, even if the view later
     *  changes back. Keep their menu IDs for notices until replaced or expired. */
    fun changed(live: ListView, matches: (ListRef) -> Boolean): List<ListRef> {
        expire(clock())
        return menus.keys.filter(matches).onEach { list ->
            val menu = menus.getValue(list)
            if (menu.shown != live) menu.overtaken = true
        }
    }

    private fun expire(now: Long) {
        menus.values.removeAll { it.until <= now }
    }

    companion object {
        internal const val LIFE_MILLIS = 2 * 60_000L
        private const val MOST_MENUS = 128
    }
}
