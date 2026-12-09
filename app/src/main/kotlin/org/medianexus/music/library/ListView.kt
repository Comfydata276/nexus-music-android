package org.medianexus.music.library

import java.time.Instant
import java.time.ZoneId
import org.medianexus.music.net.Song
import org.medianexus.music.store.ListPrefs
import org.medianexus.music.store.SongTable

/**
 * How a list of songs is shown (Windows' `TrackView`): in what order, and narrowed to what
 * was typed in its find box. A playlist, Liked songs and the Songs page each remember their
 * order (in [ListPrefs], under the list's key, with Windows' numbers, so the choice can go
 * between devices later); what was typed is forgotten when the page closes, as on Windows.
 */
data class ListView(val sort: Int = OWN, val descending: Boolean = false, val filter: String = "") {
    /** The list as it comes, nothing left out. */
    val isDefault: Boolean get() = sort == OWN && filter.isBlank()

    /** Picking the order already in use turns it round; another starts its own way (dates
     *  newest first), and the list's own order has no other way (Windows' `set_track_sort`). */
    fun sortedBy(choice: Int): ListView {
        val sort = choice.coerceIn(0, SORTS - 1)
        val descending = when {
            sort == OWN -> false
            sort == this.sort -> !this.descending
            else -> startsDescending(sort)
        }
        return copy(sort = sort, descending = descending)
    }

    companion object {
        // The orders, by Windows' numbers (`TRACK_SORTS`): the list's own, title, artist,
        // album, duration, date added.
        const val OWN = 0
        const val TITLE = 1
        const val ARTIST = 2
        const val ALBUM = 3
        const val DURATION = 4
        const val ADDED = 5
        const val SORTS = 6

        /**
         * Which reading of the dates an arrangement of a list is for: `dated` (which moves
         * on whenever a date changes, `Added.version`) for a list in order of date added,
         * and always the same for any other order. A list that is open is arranged again
         * when this changes: so a date that arrives from another device re-sorts a list
         * sorted by date, and disturbs no other.
         */
        fun datesKey(view: ListView, dated: Long): Long = if (view.sort == ADDED) dated else 0L

        /** The most characters a find box takes, and so the most of them a list is narrowed
         *  by: on screen and in what is handed to the player alike. */
        const val MOST_FILTER = 200

        /** Whether an order starts out reversed when first chosen: dates do, newest first. */
        fun startsDescending(sort: Int): Boolean = sort == ADDED

        /**
         * The order a list opens in: the one it was last left in (Windows' `list_sort`). A
         * playlist or Liked songs nobody has sorted yet opens with the songs added most
         * recently at the top.
         */
        fun opening(key: String, prefs: ListPrefs?): ListView {
            val p = prefs ?: ListPrefs()
            if (!p.sortChosen && p.sort == 0 && (key.startsWith("playlist:") || key == "liked")) return ListView(ADDED, true)
            if (!p.sortChosen && p.sort == 0 && key.startsWith(Library.ARTIST_SONGS_PREFIX)) return ListView(TITLE, false)
            val sort = p.sort.coerceIn(0, SORTS - 1)
            return ListView(sort, sort != OWN && p.descending)
        }

        /** The prefs with this order remembered as chosen, at `at` (seconds): kept even when
         *  back to the usual, so other devices hear of the change. */
        fun remember(prefs: ListPrefs?, view: ListView, at: Long): ListPrefs =
            (prefs ?: ListPrefs()).copy(sort = view.sort, descending = view.descending, sortChosen = true, at = at)

        /**
         * How a queue started from a list follows it as it changes (Windows' `order_for`): in
         * the order the list remembers now, narrowed to what was typed in its find box when
         * the queue was started (`filter`). A song that joins the list and doesn't match it
         * doesn't join the queue.
         */
        fun following(key: String, prefs: ListPrefs?, filter: String): ListView =
            (if (findable(key)) opening(key, prefs) else ListView()).copy(filter = filter)

        /** Whether a list's key is one of the lists that can be found in and sorted. */
        fun findable(key: String): Boolean =
            key.startsWith("playlist:") || key == "liked" || key == Library.SONGS || key.startsWith(Library.ARTIST_SONGS_PREFIX)
    }
}

/**
 * **The one place a list's order is decided**, wherever the list is shown or played: the
 * phone's own page of it, the car, and a queue that follows its list as it changes. A list
 * the phone lets the person sort (a playlist, Liked songs, the Songs page) is in the order
 * chosen for it (or, never chosen, the one it opens in: date added, newest first, for a
 * playlist or Liked songs); any other list is as it comes. The order itself is
 * [Arrange.arrange]'s; nothing else sorts a list's songs (P37: the car showed playlists in
 * the server's order while the phone showed the order chosen).
 */
object ListOrder {
    /** Places of `songs` in the order `view` shows them; null: as they come. `dates` is
     *  asked (once) only for an order by date added. */
    fun places(songs: List<Song>, view: ListView, dates: (List<Song>) -> LongArray, cancelled: () -> Boolean = { false }): IntArray? {
        if (view.isDefault) return null
        val added = if (view.sort == ListView.ADDED) dates(songs) else null
        return Arrange.arrange(songs.arrangeable(), view, cancelled) { added?.get(it) ?: 0 }
    }

    /** The list under `key` in the order chosen for it (`prefs`, the list's own in
     *  Settings), where nothing narrows it (the car; a queue started without a find):
     *  places, or null for as it comes. */
    fun chosen(key: String, prefs: ListPrefs?, songs: List<Song>, dates: (List<Song>) -> LongArray): IntArray? =
        places(songs, ListView.following(key, prefs, ""), dates)

    /**
     * When each of a list's songs was added to it, in seconds (0 where that isn't known), for
     * "Date added" (Windows' `added_dates`): a playlist's own notes (`noted`, by the
     * playlist's id), else the day the song joined the library, the nearest thing the server
     * knows; Liked songs, when each was liked; the Songs page, the day each joined the
     * library. All of it is kept with a download too (the song's own record), so a list
     * downloaded and played with no signal is in the same order.
     */
    fun dates(key: String, songs: List<Song>, noted: (String, List<Song>) -> LongArray): LongArray {
        val day = { song: Song -> Arrange.dayStart(Arrange.parseTime(song.created)) }
        return when {
            key.startsWith("playlist:") -> {
                val notes = noted(key.removePrefix("playlist:"), songs)
                LongArray(songs.size) { if (notes[it] > 0) notes[it] else day(songs[it]) }
            }
            key == "liked" -> LongArray(songs.size) { Arrange.parseTime(songs[it].starred) }
            // (The Songs and artist-songs lists are places in the copy: read without making each a song.)
            (key == Library.SONGS || key.startsWith(Library.ARTIST_SONGS_PREFIX)) && songs is PlacedSongs -> LongArray(songs.size) { Arrange.dayStart(songs.createdSeconds(it)) }
            key == Library.SONGS || key.startsWith(Library.ARTIST_SONGS_PREFIX) -> LongArray(songs.size) { day(songs[it]) }
            else -> LongArray(songs.size)
        }
    }

    /** The arrangement a list's page draws (its order and find box, `view`), as the page
     *  works it out: [Shown] with the list as it comes when nothing changes it. The phone's
     *  page and the tests use this one path. */
    fun shown(songs: List<Song>, view: ListView, dates: (List<Song>) -> LongArray, cancelled: () -> Boolean = { false }): Shown<List<Song>> {
        var added: LongArray? = null
        val order = places(songs, view, { list -> dates(list).also { added = it } }, cancelled)
        return Shown(songs, view, order ?: IntArray(songs.size) { it }, added)
    }
}

/**
 * One arrangement of a list as a screen shows it: which list (`list`, the very copy it was
 * worked out from), how (`view`), and the result (`order`, places in the list). A screen
 * keeps showing the last arrangement while a newer one is worked out off the main thread,
 * and a tap meanwhile plays what it shows: this arrangement is what is handed to the player.
 * `added`, for an arrangement by date added, is when each song (by place in the list) was
 * added. Nothing in it is changed once it is made.
 */
class Shown<L>(val list: L, val view: ListView, val order: IntArray, val added: LongArray? = null)

/** What arranging a list needs of its songs, by place. */
interface SongColumns {
    val size: Int
    fun title(i: Int): String
    fun artistLabel(i: Int): String
    fun album(i: Int): String
    fun disc(i: Int): Int
    fun track(i: Int): Int
    fun duration(i: Int): Int
}

/** A list of songs as it is. */
fun List<Song>.columns(): SongColumns = object : SongColumns {
    override val size get() = this@columns.size
    override fun title(i: Int) = this@columns[i].title
    override fun artistLabel(i: Int) = this@columns[i].artistLabel
    override fun album(i: Int) = this@columns[i].album
    override fun disc(i: Int) = this@columns[i].discNumber
    override fun track(i: Int) = this@columns[i].track
    override fun duration(i: Int) = this@columns[i].duration
}

/** The phone's copy of the library, in the order of `order` (its places in the table). */
fun SongTable.columns(order: IntArray): SongColumns = object : SongColumns {
    override val size get() = order.size
    override fun title(i: Int) = this@columns.title(order[i])
    override fun artistLabel(i: Int) = this@columns.artistLabel(order[i])
    override fun album(i: Int) = this@columns.album(order[i])
    override fun disc(i: Int) = this@columns.disc(order[i])
    override fun track(i: Int) = this@columns.track(order[i])
    override fun duration(i: Int) = this@columns.duration(order[i])
}

object Arrange {
    /**
     * Which songs to show, and in what order, as places in the list (Windows'
     * `TrackView::arrange`). `added` says when the song at a place was added to the list, in
     * seconds (0 where that isn't known). What was typed is looked for in the title, the
     * artist and the album, whatever the case. A sort is stable, so songs that tie keep the
     * list's own order; reversed, the whole of it is reversed, ties too, as Windows does.
     * `cancelled` is asked every so often: once it says so, the arrangement stops with a
     * [kotlinx.coroutines.CancellationException].
     */
    fun arrange(songs: SongColumns, view: ListView, cancelled: () -> Boolean = { false }, added: (Int) -> Long = { 0 }): IntArray {
        // A newer find or order has taken this one's place: it stops where it is, inside each
        // pass, rather than running to the end of 50,000 songs for nobody.
        fun check(i: Int) {
            if (i and CHECK_EVERY == 0 && cancelled()) throw kotlinx.coroutines.CancellationException("a newer arrangement replaced it")
        }
        val needle = view.filter.trim()
        val shown = ArrayList<Int>(songs.size)
        for (i in 0 until songs.size) {
            check(i)
            if (needle.isEmpty() || songs.title(i).contains(needle, ignoreCase = true) ||
                songs.artistLabel(i).contains(needle, ignoreCase = true) || songs.album(i).contains(needle, ignoreCase = true)
            ) {
                shown += i
            }
        }
        if (view.sort != ListView.OWN) {
            // Each song's key worked out once (Windows' `sort_by_cached_key`).
            val words = arrayOfNulls<String>(songs.size)
            val numbers = LongArray(songs.size)
            for ((n, i) in shown.withIndex()) {
                check(n)
                when (view.sort) {
                    ListView.TITLE -> words[i] = songs.title(i).lowercase()
                    ListView.ARTIST -> words[i] = songs.artistLabel(i).lowercase()
                    ListView.ALBUM -> {
                        words[i] = songs.album(i).lowercase()
                        numbers[i] = songs.disc(i) * 1000L + songs.track(i)
                    }
                    ListView.DURATION -> numbers[i] = songs.duration(i).toLong()
                    else -> numbers[i] = added(i)
                }
            }
            var compared = 0
            shown.sortWith { a, b ->
                check(++compared)
                val byWord = (words[a] ?: "").compareTo(words[b] ?: "")
                if (byWord != 0) byWord else numbers[a].compareTo(numbers[b])
            }
            if (view.descending) shown.reverse()
        }
        return shown.toIntArray()
    }

    /** How often (a mask: every 1,024 songs or comparisons) an arrangement looks at whether
     *  it has been superseded. */
    private const val CHECK_EVERY = 1023

    /** The start of the day a time falls on, here (seconds; Windows' `day_start`): songs
     *  that joined the library on the same day count as equally old, so they keep the
     *  order the list has them in. */
    fun dayStart(seconds: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        if (seconds <= 0) return 0
        return Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate().atStartOfDay(zone).toEpochSecond()
    }

    /** When a song was added, as a list sorted by it shows it in place of the song's length
     *  (Windows' `date_label`): `today` or `yesterday`, else "3 Mar 2024"; nothing if not
     *  known. */
    fun dateLabel(seconds: Long, today: String, yesterday: String, now: Long = System.currentTimeMillis() / 1000, zone: ZoneId = ZoneId.systemDefault(), locale: java.util.Locale = java.util.Locale.getDefault()): String {
        if (seconds <= 0) return ""
        val day = Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate()
        return when (java.time.temporal.ChronoUnit.DAYS.between(day, Instant.ofEpochSecond(now).atZone(zone).toLocalDate())) {
            0L -> today
            1L -> yesterday
            else -> day.format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", locale))
        }
    }

    /** The month and year of a time, for a list's fast-scroll bubble ("Mar 2024"). */
    fun monthOf(seconds: Long, zone: ZoneId = ZoneId.systemDefault(), locale: java.util.Locale = java.util.Locale.getDefault()): String? =
        if (seconds <= 0) null else Instant.ofEpochSecond(seconds).atZone(zone).format(java.time.format.DateTimeFormatter.ofPattern("MMM yyyy", locale))

    /** A time as the server writes it ("2024-03-09T10:15:00Z"), in seconds; 0 if it isn't one
     *  (Windows' `parse_time`). */
    fun parseTime(text: String?): Long = text?.takeIf { it.isNotEmpty() }?.let { SongTable.millisOf(it) }?.let { Math.floorDiv(it, 1000L) } ?: 0
}
