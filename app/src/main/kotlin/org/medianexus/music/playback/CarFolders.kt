package org.medianexus.music.playback

import org.medianexus.music.BuildConfig
import org.medianexus.music.store.CoverProvider
import org.medianexus.music.store.CoverStore

/**
 * Keeps every folder the car can open small enough to arrive whole.
 *
 * A car asks for a folder the old way, with no paging, and Media3 answers by asking the app
 * for everything and then keeping only as many items as fit in 256 KiB once written out for
 * the journey to another app (`MediaUtils.truncateListBySize`). What doesn't fit is dropped
 * without a word: a long playlist shows a plausible first few hundred songs and no way to
 * the rest (a 3,000-song playlist showed its first 417 on the emulator). So nothing longer
 * than fits is ever handed over. A list that is too long is shown as numbered ranges
 * ("1–260", "261–500"), each a folder that does fit, and when there are too many ranges for
 * one folder, as ranges of ranges. That is the only limit: there is no count of items of its
 * own (it was 200 until P29, a choice, not Android Auto's), and "Play all" and "Shuffle" at
 * the top of every list of songs play the whole of it, however it is shown.
 *
 * How big an item is on that journey is worked out here ([bytes]), from how Android writes a
 * media item into a parcel, erring on the large side (by about two fifths for the test
 * library's songs: its estimate of about 900 bytes against the emulator's 417 in 256 KiB,
 * about 630 each); and the budget leaves a tenth of the limit spare on top of that.
 */
object CarFolders {
    /** Media3's limit for a list of items sent to a MediaBrowserService client. */
    const val LIMIT = 256 * 1024

    /** What a folder's items may come to by this file's reckoning: the limit, less a tenth for
     *  whatever the reckoning has missed (on top of its own overcount). Two hundred and
     *  twenty-three ordinary songs, with "Play all" and "Shuffle" over them, make one folder.
     *  (196,000, a quarter spare, with a cap of 200 items, until P29.) */
    const val BUDGET = 235_000

    /** One stretch of a list too long for a folder: the entries from `from` up to `to`. */
    data class Range(val from: Int, val to: Int)

    /** Whether these can all be handed over in one folder. */
    fun fits(entries: List<CarEntry>, budget: Int = BUDGET): Boolean {
        var total = 0
        for (entry in entries) {
            total += bytes(entry)
            if (total > budget) return false
        }
        return true
    }

    /** The longest run from the start of these that fits in one folder. (If the first is
     *  too big for a folder by itself, it alone, cut down: see [shortened].) */
    fun first(entries: List<CarEntry>, budget: Int = BUDGET): List<CarEntry> {
        var total = 0
        var count = 0
        for (entry in entries) {
            total += bytes(entry)
            if (total > budget) break
            count++
        }
        if (count == 0 && entries.isNotEmpty()) return listOf(shortened(entries[0], budget))
        return if (count == entries.size) entries else entries.subList(0, count)
    }

    /**
     * How the entries from `from` up to `to` of a list are shown in one folder: null if they
     * all fit as they are; otherwise the ranges to show in their place, each of which fits,
     * or (when even the ranges are too many) is itself split the same way when opened. The
     * same list always splits the same way, so a range named in an id means the same songs
     * when the car comes back to open it.
     */
    fun ranges(entries: List<CarEntry>, from: Int = 0, to: Int = entries.size, budget: Int = BUDGET): List<Range>? {
        val start = from.coerceIn(0, entries.size)
        val end = to.coerceIn(start, entries.size)
        // The runs that fit a folder each.
        val leaves = mutableListOf<Range>()
        var at = start
        while (at < end) {
            var total = 0
            var next = at
            while (next < end) {
                total += bytes(entries[next])
                // Always at least one, however large it is.
                if (total > budget && next > at) break
                next++
            }
            leaves += Range(at, next)
            at = next
        }
        if (leaves.size <= 1) return null
        // Too many runs to list in one folder: runs of runs.
        var parts: List<Range> = leaves
        while (parts.size > MOST_RANGES) {
            val each = (parts.size + MOST_RANGES - 1) / MOST_RANGES
            parts = parts.chunked(each.coerceAtLeast(2)) { Range(it.first().from, it.last().to) }
        }
        return parts
    }

    /**
     * An entry with its words cut down until it comes to no more than `budget` bytes: for the
     * one entry that is too big for any folder on its own (a title of a hundred thousand
     * characters; nothing real, but a server's to send). What it is stays as it was (its id,
     * its cover, whether it plays); the title keeps the most, and ends in "…". One that
     * fits is returned as it is.
     */
    fun shortened(entry: CarEntry, budget: Int = BUDGET): CarEntry {
        if (bytes(entry) <= budget) return entry
        var cut = entry
        for (most in SHORTER) {
            cut = entry.copy(
                title = clip(entry.title, most),
                subtitle = clip(entry.subtitle, most / 2),
                group = clip(entry.group, most / 4),
                song = entry.song?.let { it.copy(title = clip(it.title, most), artist = clip(it.artist, most / 2), displayArtist = clip(it.displayArtist, most / 2), album = clip(it.album, most / 2)) },
            )
            if (bytes(cut) <= budget) return cut
        }
        return cut
    }

    /** Lengths, in characters, tried in turn for the title of an entry that is too big. */
    private val SHORTER = listOf(8_000, 2_000, 500, 120, 40, 12, 1)

    private fun clip(text: String, most: Int): String = if (text.length <= most) text else text.take((most - 1).coerceAtLeast(0)).trimEnd() + "…"

    /** Ranges listed in one folder at most. (That a folder of ranges fits is not taken on
     *  trust either: see [gathered].) */
    const val MOST_RANGES = 100

    /**
     * Ranges gathered into fewer, wider ones until their own entries, with whatever heads
     * the folder (`head`: "Shuffle"), fit in one folder. `entry` makes the entry a range is
     * shown as. A range's entry is small, but it is made of two titles from the list, and a
     * folder is only known to fit when it has been weighed.
     */
    fun gathered(ranges: List<Range>, head: List<CarEntry>, entry: (Range) -> CarEntry): List<Range> {
        var parts = ranges
        while (parts.size > 1 && !fits(head + parts.map(entry))) {
            parts = parts.chunked(2) { Range(it.first().from, it.last().to) }
        }
        return parts
    }


    /**
     * The bytes an entry comes to when Media3 hands it to a MediaBrowserService client:
     * `Parcel.writeParcelable` of a `MediaBrowserCompat.MediaItem`, which is the class's name,
     * its flags, and the platform's `MediaDescription` (id, title, subtitle, description,
     * icon, icon address, extras, media address). Strings are counted at whichever of
     * Android's two encodings is longer, and a tenth is added on top.
     */
    fun bytes(entry: CarEntry): Int {
        var total = CLASS_NAME + 4
        total += utf16(entry.id)
        // Title, then (in Media3's order of preference) up to two more of these.
        total += text(entry.title) + text(entry.subtitle)
        entry.song?.let { total += text(it.artistLabel) + text(it.album) }
        if (entry.song == null && entry.subtitle.isEmpty()) total += text("")
        total += text("")
        total += 4 // no icon bitmap
        val art = artChars(entry)
        total += if (art > 0) URI_CLASS_NAME + 4 + utf8(art) else 4
        // The extras: always the kind of thing it is (Media3 adds that), then what CarMedia
        // adds for the car's layout.
        var extras = 12 + key(52) + 4 + 8
        if (entry.group.isNotEmpty()) extras += key(51) + 4 + utf16(entry.group)
        if (entry.inside != null && entry.browsable) extras += key(49) + 8 + key(48) + 8
        if (entry.style != null) extras += key(51) + 8
        // The car's own actions on it (custom browse actions): Media3 writes their ids once,
        // as a list of strings under this key (LegacyConversions.convertToMediaDescription-
        // Compat), for every car. A folder that does not fit arrives cut short with no way to
        // the rest (P37 round 2, the car check).
        if (entry.actions.isNotEmpty()) extras += key(ACTIONS_KEY.length) + 8 + entry.actions.sumOf { 4 + utf16(it) }
        total += extras
        total += 4 // no media address
        return total + total / 10
    }

    /** The key a car reads an item's actions under. */
    private const val ACTIONS_KEY = "androidx.media.utils.extras.CUSTOM_BROWSER_ACTION_ID_LIST"

    /** `androidx.media3.session.legacy.MediaBrowserCompat$MediaItem`, as a parcel names it. */
    private val CLASS_NAME = utf16Chars(59)

    /** `android.net.Uri$StringUri`. */
    private val URI_CLASS_NAME = utf16Chars(25)

    private fun artChars(entry: CarEntry): Int = when {
        // (With the account's artwork id in it: see CoverProvider.uriFor.)
        CoverStore.fileName(entry.cover) != null -> "content://".length + CoverProvider.AUTHORITY.length + 1 + CoverProvider.KEY_CHARS + 1 + entry.cover.length +
            if (':' in entry.cover) 2 else 0
        entry.icon != 0 -> "android.resource://".length + BuildConfig.APPLICATION_ID.length + 1 + 10
        else -> 0
    }

    /** A string as Parcel.writeString writes it: its length, two bytes a character and a
     *  terminator, rounded up to four. */
    private fun utf16Chars(chars: Int): Int = 4 + ((2 * (chars + 1) + 3) / 4) * 4

    private fun utf16(text: String): Int = utf16Chars(text.length)

    /** A string as Parcel.writeString8 writes it, given its length in bytes. */
    private fun utf8(bytes: Int): Int = 4 + ((bytes + 1 + 3) / 4) * 4

    /** A piece of text as TextUtils.writeToParcel writes it: a marker, then the string, in
     *  UTF-8 on newer versions of Android and UTF-16 on older; whichever is longer. */
    private fun text(text: String): Int = 4 + maxOf(utf16(text), utf8(text.toByteArray(Charsets.UTF_8).size))

    /** An extras key of this many characters. */
    private fun key(chars: Int): Int = utf16Chars(chars)
}
