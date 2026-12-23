package org.medianexus.music.downloads

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.medianexus.music.net.Song
import org.medianexus.music.store.syncDirOrFail
import org.medianexus.music.store.temporaryFor
import org.medianexus.music.store.writeAtomically

/**
 * One downloaded song, as Windows lists it (`Entry` in src/downloads.rs): the song with
 * everything needed to show and play it with the server gone, its file, and what it was
 * saved as.
 */
@Serializable
data class Downloaded(
    val song: Song,
    /** The file's name in the downloads folder. */
    val file: String,
    val bytes: Long,
    /** When it arrived, in seconds since 1970. */
    val at: Long,
    /** What it was saved as: the file's kind ("flac", "mp3"), and the bit rate the server was
     *  asked to convert it to (0 for the file as it is on the server). */
    val suffix: String,
    val bitrate: Int = 0,
    /** The file's modification time when it was marked whole (milliseconds since 1970; 0 for
     *  one marked before this was kept): with its name, which file this entry is of. */
    val modified: Long = 0,
    /** **It needs a fresh copy**: it failed when it was played, for a reason that is the
     *  file's own. It is still a download, still on the phone and still played with no
     *  server (as far as it plays); a new copy is fetched, and takes its place only once it
     *  has been verified. Until then the server's copy is preferred when it can be had. */
    val stale: Boolean = false,
    /** What is wrong with it, in plain words, if it was kept knowing something is: the
     *  server's own copy has the flaw (see `SongFetch`). Empty otherwise. */
    val flaw: String = "",
) {
    /** Its bit rate in kbps, as near as its size and the song's length say (Windows'
     *  `saved_as`). */
    val kbps: Int get() = if (song.duration > 0) (bytes * 8 / song.duration / 1000).toInt() else 0
}

/**
 * An album, a playlist or Liked songs downloaded as a whole: it stays downloaded, so songs it
 * gains are fetched too (Windows' `collections`), and with it what is needed to show it with
 * no signal: its name, who it is by, its cover and its songs in order.
 */
@Serializable
data class DownloadedList(
    /** The list's route key: "album:<id>", "playlist:<id>" or "liked". */
    val key: String,
    val name: String = "",
    /** The artist, for an album; the owner, for a playlist. */
    val by: String = "",
    val coverArt: String = "",
    val year: Int = 0,
    /** Its songs' ids, in the list's own order. */
    val songs: List<String> = emptyList(),
    /** When it was asked for, in seconds since 1970. */
    val at: Long = 0,
) {
    val isAlbum: Boolean get() = key.startsWith("album:")
    val isPlaylist: Boolean get() = key.startsWith("playlist:") || key == "liked"
}

/** A song that couldn't be downloaded, and why, in plain words. */
@Serializable
data class Failed(val song: Song, val reason: String, val network: Boolean = false)

/**
 * What one account has downloaded: the songs (each with its file), the lists downloaded as
 * a whole, and the songs that failed and why. Each in its own small file in the account's
 * downloads folder, and all of it held in memory: whether a song is downloaded is asked of
 * every row on every page, and of every song the car shows offline, and is never a look at
 * the disk (nor a wait for whoever is writing: [has] and [entry] read the last state
 * published, and take no lock).
 *
 * **An entry here is the mark that a download is whole.** It is written only after the file
 * has arrived in full, been verified, reached the disk and been moved to its own name (see
 * [SongFetch]). A file in the folder without an entry is not a download: it is cleared away.
 *
 * **The mark must survive being interrupted**, so:
 *
 * - A mark is one line added to a log (`downloads.log`) and synced, not the whole list
 *   written again. The log is only ever added to at the end of its last *whole* line: a line
 *   cut short (the app killed, or a write that failed, part-way through it) is cut off, when
 *   the log is read and again before every line added, so no mark is ever joined to a
 *   fragment and lost with it.
 * - Now and then the list is written whole (`downloads.json`) and the log emptied. The list
 *   before it is kept (`downloads.backup.json`), and stands in if the list can't be read.
 *   The order is such that whichever step the power goes at, the list on the disk and the log
 *   beside it together still say everything: the new list to a file of its own and synced,
 *   the old list renamed to the backup, the new one renamed into place, the folder synced,
 *   and only then the log emptied (in place, and synced: it is never deleted and made again,
 *   which would put its name at the mercy of the folder).
 * - If the list can't be written whole, that is said (`note`, to Diagnostics) and tried again
 *   later; the log goes on being added to meanwhile, and nothing is lost.
 * - Unmarking comes before deleting: a download is removed only once the line that says so
 *   is on the disk. If that can't be written, it stays a download.
 */
class Catalogue(
    val dir: File,
    /** Something went wrong that a person looking at Diagnostics should be able to see. */
    private val note: (String) -> Unit = {},
    /** How many changes the log holds before the list is written whole (fewer in a test). */
    private val compactAfter: Int = COMPACT_AFTER,
    /** The version of Android the phone runs: what it says it can't decode holds for that. */
    private val androidVersion: Int = android.os.Build.VERSION.SDK_INT,
) {
    private val lock = Any()
    private var songs = SongMap<Downloaded>()
    private val editedSongs = HashSet<String>()
    private val lists = LinkedHashMap<String, DownloadedList>()
    private var failures = SongMap<Failed>()
    private val converts = java.util.concurrent.ConcurrentHashMap<String, Convert>()

    /** Changes in the log since the list was last written whole. */
    private var logged = 0

    /** Writing the list whole last failed, and the number of logged changes at which it is
     *  tried again. */
    private var compactionFailing = false
    private var retryAt = 0

    private val now = MutableStateFlow(Snapshot())
    private val overview = DownloadOverviewIndex()
    private var wishesChanged = true

    // This monitor protects only the publication handoff, never a catalogue write. A
    // reader gets the snapshot and the union of changed IDs even if StateFlow conflates.
    private val publicationLock = Any()
    private val observers = HashSet<Changes>()

    internal class Changes(var snapshot: Snapshot) {
        var dirty = HashSet<String>()
    }

    internal data class Publication(val snapshot: Snapshot, val changed: Set<String>)

    internal fun observeChanges(): Changes = synchronized(publicationLock) {
        Changes(now.value).also { observers.add(it) }
    }

    internal fun takeChanges(reader: Changes): Publication = synchronized(publicationLock) {
        val changed = if (reader.dirty.isEmpty()) emptySet() else reader.dirty.also { reader.dirty = HashSet() }
        Publication(reader.snapshot, changed)
    }

    internal fun stopObserving(reader: Changes) = synchronized(publicationLock) {
        observers.remove(reader)
        Unit
    }

    /** What is downloaded, as it stands, for whoever follows it. */
    val state: StateFlow<Snapshot> = now.asStateFlow()

    /** Start of this catalogue's lifetime, for a sweep while an earlier fetch may still be writing. */
    val opened: Long = System.currentTimeMillis()

    /** The songs (oldest first), the lists, and the failures, at one moment. */
    data class Snapshot(
        val songs: Map<String, Downloaded> = emptyMap(),
        val collections: List<DownloadedList> = emptyList(),
        val failed: Map<String, Failed> = emptyMap(),
        /** Songs asked for by themselves (a song's own Download), which keep their files
         *  whatever becomes of any list they are also in. */
        val singles: Set<String> = emptySet(),
        /** Browse changes are observable even when the contents return to their old value. */
        val browseRevision: Long = 0,
        val lyricsChange: LyricsChange = LyricsChange(),
        val overview: DownloadOverview? = null,
    ) {
        val ids: Set<String> get() = songs.keys
    }

    /** Adjacent additions are actionable by ID. Skipped updates can use [Snapshot.ids]. */
    data class LyricsChange(val revision: Long = 0, val removedAt: Long = 0, val added: String? = null)

    /** Downloads that were marked whole and whose files were found, when the catalogue was
     *  read, to be missing or not the length recorded: no longer downloads, and to be fetched
     *  again. */
    val wanting: List<Downloaded>

    init {
        dir.mkdirs()
        org.medianexus.music.store.sweepTemporaries(dir)
        songs = SongMap.from(readList().associateBy { it.song.id })
        // Then what has happened since that was written, in order.
        replayLog()
        // Trust the folder over the list: a file that has gone, or is not the length that was
        // recorded when it was verified, is not a download. It is fetched again (see
        // Downloads), and what is left of it is cleared away by the sweep.
        val found = songs.values.filter { File(dir, it.file).length() != it.bytes || it.bytes <= 0 }
        found.forEach { songs = songs.remove(it.song.id) }
        wanting = found
        read(LISTS_FILE, ListSerializer(DownloadedList.serializer()))?.forEach { lists[it.key] = it }
        failures = SongMap.from(read(FAILED_FILE, ListSerializer(Failed.serializer())).orEmpty().associateBy { it.song.id })
        // (Only what was said on this version of Android: after a system update, asked again.)
        read(CONVERT_FILE, ListSerializer(Convert.serializer()))?.forEach { if (it.android == androidVersion) converts[it.id] = it }
        publish()
    }

    // ---- Songs whose own file this phone can't play ------------------------------------------

    /** A song whose file, as it is on the server, this phone was found not to decode: the
     *  song's id and that file's size (so that another file under the same id has a fresh
     *  chance), and the version of Android that said so (0: one from before that was kept,
     *  which is asked again). */
    @Serializable
    private data class Convert(val id: String, val size: Long = 0, val android: Int = 0)

    /**
     * This phone can't decode the song's file as it is (the phone's definite answer, asked
     * before it was marked, or found by the player when it was played): **remembered, on the
     * disk**, so that it is downloaded, and streamed, as the server converts it, and the same
     * file is never fetched again to fail again, **on this version of Android**: after a
     * system update the question is asked again. It outlives "Remove all": it is a fact
     * about the phone and the file, not a download. (A question that could not be put is
     * not an answer, and is never written here.)
     */
    fun mustConvert(song: Song) {
        synchronized(lock) {
            val now = Convert(song.id, song.size, androidVersion)
            if (converts.put(song.id, now) == now) return
            write(CONVERT_FILE, ListSerializer(Convert.serializer()), converts.values.toList(), durable = true)
        }
    }

    /** Whether the song's file as it is has been found not to play on this phone (in memory:
     *  asked as songs are opened). */
    fun convertsFor(song: Song): Boolean = convertsFor(song.id, song.size)

    fun convertsFor(id: String, size: Long): Boolean {
        val of = converts[id]?.size ?: return false
        return of <= 0 || size <= 0 || of == size
    }

    /** The list as last written whole; the one before it if that can't be read, or isn't
     *  there (the app stopped between the old list being moved aside and the new one put in
     *  its place: the log still holds everything since the old one). */
    private fun readList(): List<Downloaded> {
        val serializer = ListSerializer(Downloaded.serializer())
        val main = File(dir, SONGS_FILE)
        read(SONGS_FILE, serializer)?.let { return it }
        if (main.exists()) note("downloads: the list of downloads couldn't be read; the copy before it is used")
        return read(BACKUP_FILE, serializer) ?: emptyList()
    }

    /** What a file holds; null if it isn't there or can't be read. */
    private fun <T> read(name: String, serializer: kotlinx.serialization.KSerializer<List<T>>): List<T>? = try {
        val file = File(dir, name)
        if (file.isFile) json.decodeFromString(serializer, file.readText()) else null
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * Applies the log's whole lines, in order, and cuts off anything after the last of them:
     * a line cut short is no mark (that download is fetched again), and must not be there
     * for the next mark to be written onto the end of.
     */
    private fun replayLog() {
        val log = File(dir, LOG_FILE)
        if (!log.isFile) return
        try {
            RandomAccessFile(log, "rw").use { file ->
                val whole = wholeLength(file)
                val bytes = ByteArray(whole.toInt())
                file.seek(0)
                file.readFully(bytes)
                var skipped = 0
                for (line in String(bytes).split('\n')) {
                    if (line.isEmpty()) continue
                    val change = runCatching { json.decodeFromString(Change.serializer(), line) }.getOrNull()
                    if (change == null) {
                        skipped++
                        continue
                    }
                    change.add?.let { songs = songs.remove(it.song.id).put(it.song.id, it) }
                    change.remove?.let { songs = songs.remove(it) }
                    logged++
                }
                if (skipped > 0) note("downloads: $skipped records in the list's log couldn't be read")
            }
        } catch (_: IOException) {
            note("downloads: the list's log couldn't be read")
        }
    }

    /**
     * How much of the log is whole lines, having cut off (and synced) anything after the
     * last of them.
     */
    private fun wholeLength(log: RandomAccessFile): Long {
        val length = log.length()
        if (length == 0L) return 0
        var end = length
        // Back from the end to the last line break.
        val chunk = ByteArray(4_096)
        var whole = 0L
        search@ while (end > 0) {
            val start = maxOf(0, end - chunk.size)
            log.seek(start)
            log.readFully(chunk, 0, (end - start).toInt())
            for (i in (end - start).toInt() - 1 downTo 0) {
                if (chunk[i] == '\n'.code.toByte()) {
                    whole = start + i + 1
                    break@search
                }
            }
            end = start
        }
        if (whole != length) {
            log.setLength(whole)
            log.fd.sync()
            note("downloads: a record cut short was taken out of the list's log")
        }
        return whole
    }

    fun has(id: String): Boolean = now.value.songs.containsKey(id)

    fun entry(id: String): Downloaded? = now.value.songs[id]

    /** Decides what Cancel can withdraw and records that decision under the song commit lock. */
    internal fun <T> withdrawPending(ids: List<String>, withdraw: (List<String>) -> T): T = synchronized(lock) {
        val pending = ids.filter { songs[it]?.stale != false }
        CrashPoints.reached("cancel-checked")
        withdraw(pending)
    }

    /** The downloaded copy of a song, if there is one. */
    fun fileOf(id: String): File? = entry(id)?.let { File(dir, it.file) }

    /** The downloaded copy of a song, if it is there and as long as it was when it was
     *  marked whole: anything else is not the download that was verified. */
    fun wholeFileOf(id: String): File? = entry(id)?.let { entry -> File(dir, entry.file).takeIf { entry.bytes > 0 && it.length() == entry.bytes } }

    fun collection(key: String): DownloadedList? = synchronized(lock) { lists[key]?.takeIf { key != SINGLES } }

    /**
     * When each song was liked (`starred`, by song id, as Liked songs has it now), onto the
     * downloads' own records of those songs: with no signal, "newest first" orders Liked
     * songs by it, and a song downloaded before it was liked had none (P37). **Only that
     * field**, of each entry as it stands under the lock (a fresh copy of the song saved
     * meanwhile is the entry changed, its file untouched; nothing is replaced or deleted),
     * **written and published once** for them all: one line for one song, else the list
     * written whole. If that can't be written, nothing changes (the dates are had again the
     * next time Liked songs changes). Returns how many changed.
     */
    fun reliked(starred: Map<String, String>): Int = synchronized(lock) {
        val changed = starred.mapNotNull { (id, date) ->
            val entry = songs[id] ?: return@mapNotNull null
            if (date.isEmpty() || entry.song.starred == date) null else entry to entry.copy(song = entry.song.copy(starred = date))
        }
        if (changed.isEmpty()) return@synchronized 0
        val before = songs
        try {
            if (changed.size == 1) {
                append(Change(add = changed[0].second))
                editSong(changed[0].second.song.id, songs.put(changed[0].second.song.id, changed[0].second))
                compactIfDue()
            } else {
                for ((_, now) in changed) editSong(now.song.id, songs.put(now.song.id, now))
                compact()
            }
        } catch (e: IOException) {
            songs = before
            editedSongs.clear()
            note("downloads: liked dates couldn't be written (${e.javaClass.simpleName}); had again later")
            return@synchronized 0
        }
        publish()
        changed.size
    }

    /** These songs were asked for by themselves: each keeps its file while that stands,
     *  whatever list it is also in. */
    fun single(ids: Collection<String>): Boolean = synchronized(lock) {
        val was = lists[SINGLES]?.songs.orEmpty()
        val now = (was + ids).distinct()
        if (now.size == was.size) return@synchronized true
        val next = LinkedHashMap(lists).apply { put(SINGLES, DownloadedList(SINGLES, songs = now)) }
        if (!writeWishes(next, "the songs were not saved")) return@synchronized false
        publish(browseChanged = false)
        true
    }

    /**
     * These songs are no longer wanted for themselves. **On the disk first** (see [forget]):
     * false, and nothing changed, if that could not be written.
     */
    fun unsingle(ids: Collection<String>): Boolean = synchronized(lock) {
        val was = lists[SINGLES]?.songs ?: return@synchronized true
        val gone = ids.toSet()
        val now = was.filter { it !in gone }
        if (now.size == was.size) return@synchronized true
        val next = LinkedHashMap(lists)
        if (now.isEmpty()) next.remove(SINGLES) else next[SINGLES] = DownloadedList(SINGLES, songs = now)
        if (!writeWishes(next)) return@synchronized false
        publish(browseChanged = false)
        true
    }

    /** Writes what is wanted, as it is to be from now on, durably; only then is it so in
     *  memory. False if it could not be written: then nothing has changed, here or on the
     *  disk. */
    private fun writeWishes(next: LinkedHashMap<String, DownloadedList>, failure: String = "nothing was removed"): Boolean {
        try {
            writeAtomically(File(dir, LISTS_FILE), wishBytes(next), durable = true)
        } catch (e: IOException) {
            note("downloads: what is wanted downloaded couldn't be changed on the phone (${e.javaClass.simpleName}): $failure")
            return false
        }
        replaceWishes(next)
        return true
    }

    private fun wishBytes(next: Map<String, DownloadedList>): ByteArray =
        json.encodeToString(ListSerializer(DownloadedList.serializer()), next.values.toList()).toByteArray()

    private fun replaceWishes(next: Map<String, DownloadedList>) {
        lists.clear()
        lists.putAll(next)
        wishesChanged = true
    }

    /**
     * The songs something wants kept, other than the list `except`: those asked for by
     * themselves, and those of every other list downloaded whole. A song's file stays while
     * it is one of these.
     */
    fun wantedBesides(except: String?, withoutSingles: Set<String> = emptySet()): Set<String> = synchronized(lock) {
        val out = HashSet<String>()
        for ((key, list) in lists) {
            if (key == except) continue
            if (key == SINGLES) list.songs.filterNotTo(out) { it in withoutSingles } else out += list.songs
        }
        out
    }

    /** A song downloaded for the first time (not a fresh copy of one already here), once its
     *  mark is on the disk: the yearly recap's "download completed", as Windows records it. */
    @Volatile var firstAdded: ((String) -> Unit)? = null

    /** Adds a whole download. Only to be called once the file is in place (see the class).
     *  Not if `calledOff` says so, asked in the same step as the mark (under the lock every
     *  removal takes): then nothing is marked, and false is returned. */
    @Throws(IOException::class)
    fun add(entry: Downloaded, calledOff: () -> Boolean = { false }): Boolean {
        val first = addMarked(entry, calledOff) ?: return false
        if (first) firstAdded?.invoke(entry.song.id)
        return true
    }

    /** Null if called off; otherwise whether the song was not downloaded before. */
    private fun addMarked(entry: Downloaded, calledOff: () -> Boolean): Boolean? {
        synchronized(lock) {
            if (calledOff()) return null
            // The mark, on the disk before it is in memory: one line, synced.
            append(Change(add = entry))
            val id = entry.song.id
            val before = songs[id]
            editSong(id, songs.remove(id).put(id, entry))
            compactIfDue()
            if (dropFailures(listOf(id))) writeFailures()
            publish(addedSong = id.takeIf { before == null })
            // A copy this one replaces (always under another name: see `SongFetch`): gone
            // only now, the new one marked, and shown, in its place.
            if (before != null && before.file != entry.file) File(dir, before.file).delete()
            return before == null
        }
    }

    /** Forgets downloads, and deletes their files. Returns the ones that went: one whose
     *  unmarking couldn't be written stays a download, file and all. */
    fun remove(ids: Collection<String>): Set<String> {
        synchronized(lock) {
            val went = LinkedHashSet<String>()
            for (id in ids) {
                val gone = songs[id] ?: continue
                // Unmarked first, on the disk, then the file goes: never a mark without its
                // file, and never a file deleted that the list still calls a download.
                try {
                    append(Change(remove = id))
                } catch (_: IOException) {
                    note("downloads: a download couldn't be removed (the list couldn't be written)")
                    continue
                }
                editSong(id, songs.remove(id))
                File(dir, gone.file).delete()
                went += id
            }
            compactIfDue()
            val clearedFailures = dropFailures(ids)
            if (clearedFailures) writeFailures()
            if (went.isNotEmpty() || clearedFailures) {
                publish(
                    browseChanged = went.isNotEmpty(),
                    removedSongs = went.isNotEmpty(),
                    changedFailures = if (clearedFailures) ids else emptyList(),
                )
            }
            return went
        }
    }

    internal enum class SelectedResult { DONE, WISH_UNCHANGED, FILES_INCOMPLETE }

    internal class SelectedWishes(
        val next: Map<String, DownloadedList>,
        val replacement: org.medianexus.music.store.AtomicReplacement?,
    ) {
        fun discard() { replacement?.discard() }
    }

    /** Stage the wish record before stopping live downloads. Held under the engine's request lock. */
    internal fun prepareSelected(key: String?, members: Set<String>): SelectedWishes? = synchronized(lock) {
        val next = LinkedHashMap(lists)
        if (key == null) next.values.removeAll { it.key != SINGLES && it.songs.any(members::contains) }
        if (key == null || next.remove(key) == null) {
            next[SINGLES]?.let { own ->
                val kept = own.songs.filterNot(members::contains)
                if (kept.isEmpty()) next.remove(SINGLES)
                else if (kept != own.songs) next[SINGLES] = own.copy(songs = kept)
            }
        }
        stageWishes(next)
    }

    private fun prepareSinglesRemoval(ids: Set<String>): SelectedWishes? {
        val next = LinkedHashMap(lists)
        next[SINGLES]?.let { own ->
            val kept = own.songs.filterNot(ids::contains)
            if (kept.isEmpty()) next.remove(SINGLES)
            else if (kept != own.songs) next[SINGLES] = own.copy(songs = kept)
        }
        return stageWishes(next)
    }

    private fun stageWishes(next: LinkedHashMap<String, DownloadedList>): SelectedWishes? =
        try {
            val prepared = if (next == lists) null else org.medianexus.music.store.stageAtomicWrite(File(dir, LISTS_FILE)) {
                it.write(wishBytes(next))
            }
            SelectedWishes(next, prepared)
        } catch (e: IOException) {
            note("downloads: what is wanted downloaded couldn't be changed on the phone (${e.javaClass.simpleName}): nothing was removed")
            null
        }

    /** A prepared wish is placed only after the selected files and offline lyrics are gone. */
    internal fun removeSelected(
        wishes: SelectedWishes,
        ids: Set<String>,
        compact: Boolean,
        removeIndex: () -> Unit,
        removeLyrics: () -> Boolean,
    ): SelectedResult = synchronized(lock) {
        try {
            removeIndex()
            val entries = ids.mapNotNull(songs::get)
            val went = if (compact) removeMany(ids) else {
                val removed = remove(ids)
                entries.all { it.song.id in removed && !File(dir, it.file).exists() }
            }
            if (!went || !removeParts(ids) || !removeLyrics()) throw IOException("The selected files could not all be removed")
            wishes.replacement?.install(durable = true)
        } catch (e: IOException) {
            note("downloads: the selected files could not all be removed (${e.javaClass.simpleName})")
            return@synchronized SelectedResult.FILES_INCOMPLETE
        }
        if (wishes.replacement != null) replaceWishes(wishes.next)
        publish()
        SelectedResult.DONE
    }

    /** Work still owned by this removal, even if a previous run already unmarked a song. */
    internal fun selectedBy(removal: SavedPlaylistRemoval, keep: Set<String> = emptySet()): Set<String> = synchronized(lock) {
        val kept = wantedBesides(removal.playlist.takeIf { removal.registered }, removal.singles)
        removal.ids.filterTo(LinkedHashSet()) { id ->
            id !in kept && id !in keep && (songs[id] == null || songs[id]?.file == removal.files[id])
        }
    }

    /** Snapshot and fence writers under the same hold as their final mark. */
    internal fun prepareGroup(
        account: String, key: String, ids: Set<String>, members: Set<String>,
        registered: Boolean, compact: Boolean, record: (SavedPlaylistRemoval) -> Unit,
    ): Pair<SavedPlaylistRemoval, SelectedWishes>? = synchronized(lock) {
        val files = ids.mapNotNull(songs::get)
        val cover = lists[key]?.coverArt.orEmpty()
        val singles = if (registered) emptySet() else members.intersect(lists[SINGLES]?.songs.orEmpty().toSet())
        val removal = SavedPlaylistRemoval(account, key, files.associate { it.song.id to it.file },
            files.mapTo(HashSet()) { it.song.coverArt } + cover, ids, singles, registered, compact)
        val wishes = prepareGroupWishes(removal) ?: return@synchronized null
        try {
            record(removal)
        } catch (failure: Throwable) {
            wishes.discard()
            throw failure
        }
        removal to wishes
    }

    private fun prepareGroupWishes(removal: SavedPlaylistRemoval): SelectedWishes? =
        if (removal.registered) prepareSelected(removal.playlist, emptySet()) else prepareSinglesRemoval(removal.singles)

    /** Resume the same selection even if the song marks or the list wish have already
     *  been written. Other wishes are checked again before touching any of its files. */
    internal fun removeSavedPlaylist(
        removal: SavedPlaylistRemoval,
        begin: (() -> Unit)?,
        prepared: SelectedWishes?,
        keep: Set<String>,
        discardUnstarted: Boolean,
        deferredRows: Set<String>,
        removeIndex: (Set<String>) -> Unit,
        removeLyrics: (Set<String>) -> Boolean,
        removeCovers: () -> Boolean,
    ): SelectedResult = synchronized(lock) {
        val ids = selectedBy(removal, keep)
        val files = ids.mapNotNull(removal.files::get)
        val wishes = prepared ?: prepareGroupWishes(removal) ?: return@synchronized SelectedResult.WISH_UNCHANGED
        val before = now.value
        try {
            if (!removeMany(ids, files, begin, compactMarks = removal.compact, discardUnstarted = discardUnstarted)) {
                throw IOException("The selected files could not all be removed")
            }
            val retired = ids - deferredRows
            removeIndex(retired)
            CrashPoints.reached("playlist-index-removed")
            if (!removeParts(retired) || !removeLyrics(ids)) throw IOException("The selected files could not all be removed")
            CrashPoints.reached("playlist-files-removed")
            wishes.replacement?.install(durable = true)
            if (wishes.replacement != null) replaceWishes(wishes.next)
            if (wishes.replacement != null || now.value.songs !== before.songs) publish()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // If this stopped after unmarking, what is left of the request can be retried
            // from its record. Tell the car about any change already made.
            if (now.value.browseRevision == before.browseRevision && now.value.songs !== before.songs) publish()
            note("downloads: the saved playlist's removal could not be finished")
            return@synchronized SelectedResult.FILES_INCOMPLETE
        } finally {
            wishes.discard()
        }
        // The playlist is gone. Startup can sweep any pin that would not unlink.
        CrashPoints.reached("playlist-wish-removed")
        try {
            if (!removeCovers()) note("downloads: leftover playlist covers will be swept at startup")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            note("downloads: leftover playlist covers will be swept at startup")
        }
        if (deferredRows.isNotEmpty()) return@synchronized SelectedResult.DONE
        CrashPoints.reached("playlist-removal-finishing")
        try {
            SavedPlaylistRemoval.finish(dir)
        } catch (_: IOException) {
            note("downloads: the completed playlist removal record could not be cleared")
        }
        SelectedResult.DONE
    }

    /** A large group changes the existing snapshot once, then gives back its files.
     *  With a saved-playlist record, advance the browse revision at the wish commit. */
    private fun removeMany(
        ids: Set<String>,
        recordedFiles: Collection<String>? = null,
        begin: (() -> Unit)? = null,
        compactMarks: Boolean = true,
        discardUnstarted: Boolean = false,
    ): Boolean = synchronized(lock) {
        val entries = ids.mapNotNull(songs::get)
        if (entries.isNotEmpty()) {
            val was = songs
            for (id in ids) editSong(id, songs.remove(id))
            var placed = false
            try {
                if (compactMarks) compact(beforeReplacing = { begin?.invoke() }, onPlaced = { placed = true })
                else append(entries.map { Change(remove = it.song.id) }) { placed = it }
                if (recordedFiles != null) CrashPoints.reached("playlist-catalogue-kept")
            } catch (_: IOException) {
                songs = was
                editedSongs.clear()
                if (discardUnstarted && !placed) {
                    // No Media3 withdrawal was issued, and the snapshot or log still
                    // names every file. Withdraw the intent before admitting work.
                    SavedPlaylistRemoval.finish(dir, durable = true)
                }
                note("downloads: the group's removal could not be written")
                return@synchronized false
            }
        }
        val failed = dropFailures(ids)
        if (failed) writeFailures()
        if (entries.isNotEmpty() || failed) {
            publish(browseChanged = recordedFiles == null, removedSongs = entries.isNotEmpty(),
                changedFailures = if (failed) ids else emptyList())
        }
        var gone = true
        for ((position, name) in (recordedFiles ?: entries.map { it.file }).withIndex()) {
            val file = File(dir, name)
            if (!file.delete() && file.exists()) gone = false
            if (position == 0 && recordedFiles != null) CrashPoints.reached("playlist-first-audio-removed")
        }
        gone
    }

    private fun removeParts(ids: Set<String>): Boolean = synchronized(lock) {
        if (ids.isEmpty()) return@synchronized true
        val stems = ids.mapTo(HashSet(), SongFetch::stem).apply { remove("") }
        val files = dir.listFiles() ?: return@synchronized false
        var gone = true
        for (file in files) {
            if (SongFetch.stemOfPart(file.name) in stems && !file.delete() && file.exists()) gone = false
        }
        gone
    }

    /**
     * This download needs a fresh copy (see [Downloaded.stale]): said on the disk, so that it
     * is still so after the app is next started. Only if it is still the download that failed
     * (`was`). Returns the entry as it now stands; null if it is no longer that download, or
     * the phone would not take the write (then it stays as it was).
     */
    fun stale(was: Downloaded): Downloaded? {
        synchronized(lock) {
            val entry = songs[was.song.id] ?: return null
            if (entry.file != was.file || entry.modified != was.modified) return null
            if (entry.stale) return entry
            val now = entry.copy(stale = true)
            try {
                append(Change(add = now))
            } catch (_: IOException) {
                note("downloads: a download that needs a fresh copy couldn't be marked so (the list couldn't be written)")
                return null
            }
            editSong(was.song.id, songs.put(was.song.id, now))
            compactIfDue()
            publish()
            return now
        }
    }

    /**
     * A download's file is no longer the length that was recorded when it was verified: it
     * is not that download, in the run as at the start of one (see the class's `init`). It is
     * unmarked, what is left of it goes, and the entry that was is returned for it to be
     * fetched again; null if the file is the right length after all (it has been replaced
     * since by a fresh copy), or its unmarking couldn't be written.
     */
    fun dropIfNotWhole(id: String): Downloaded? {
        synchronized(lock) {
            val entry = songs[id] ?: return null
            if (entry.bytes > 0 && File(dir, entry.file).length() == entry.bytes) return null
            return entry.takeIf { remove(listOf(id)).isNotEmpty() }
        }
    }

    /**
     * **Everything goes** (Settings, "Remove all"): every download, every list downloaded
     * whole, every failure, and every file in the folder that is not this record itself
     * (parts of downloads cut short, their records, the covers kept with the downloads,
     * anything left lying), so that the room given back is all the room that was taken.
     *
     * Unmarked first, as ever: the empty list is written whole and the log emptied before a
     * file is deleted. If that can't be written, nothing is deleted, and false is returned.
     */
    fun clear(
        keptIds: Set<String> = emptySet(),
        keptLists: Set<String> = emptySet(),
        keptSingles: Set<String> = emptySet(),
        pendingIds: Set<String> = emptySet(),
        committed: () -> Unit = {},
    ): Boolean = synchronized(lock) {
        val wishes = LinkedHashMap<String, DownloadedList>()
        for ((key, list) in lists) {
            if (key in keptLists && key != SINGLES) wishes[key] = list
            if (key == SINGLES) {
                val wanted = list.songs.filter { it in keptSingles }
                if (wanted.isNotEmpty()) wishes[key] = list.copy(songs = wanted)
            }
        }
        if (wishes != lists && !writeWishes(wishes)) return@synchronized false
        val was = songs
        songs = SongMap()
        if (keptIds.isNotEmpty()) {
            for ((id, entry) in was) if (id in keptIds) songs = songs.put(id, entry)
        }
        try {
            compact()
        } catch (_: IOException) {
            songs = was
            publish()
            note("downloads: they couldn't all be removed (the list couldn't be written)")
            return@synchronized false
        }
        committed()
        was.keys.filterTo(editedSongs) { it !in songs }
        val clearedFailures = failures.keys
        failures = SongMap()
        val names = songs.values.mapTo(HashSet<String>()) { it.file } + KEPT_THROUGH_A_CLEAR +
            if (lists.isEmpty()) emptySet() else setOf(LISTS_FILE)
        val parts = pendingIds.mapTo(HashSet(), SongFetch::stem)
        val covers = namedCovers()
        fun extras(): List<File>? {
            val files = dir.listFiles() ?: return null
            return buildList {
                for (file in files) {
                    when {
                        (file.name in names || SongFetch.stemOfPart(file.name) in parts) && file.isFile -> Unit
                        file.name == "covers" && covers.isNotEmpty() && file.isDirectory -> {
                            val pinned = file.listFiles() ?: return null
                            pinned.filterTo(this) { it.name !in covers }
                        }
                        else -> add(file)
                    }
                }
            }
        }
        // The old snapshot may still name these files. The new one and its empty log are
        // durable before any unlink, so an interrupted sweep leaves only unmarked extras.
        var left = extras()
        repeat(2) {
            if (left?.isEmpty() != true) {
                left?.forEach { if (!it.delete() && it.isDirectory) it.deleteRecursively() }
                left = extras()
            }
        }
        val done = left?.isEmpty() == true && org.medianexus.music.store.syncDir(dir)
        publish(removedSongs = was.size != songs.size, changedFailures = clearedFailures)
        if (!done) note("downloads: some files in the downloads' folder could not be removed")
        done
    }

    /** Basenames of the pinned covers used by the catalogue now. */
    private fun namedCovers(): Set<String> = buildSet {
        songs.values.mapNotNullTo(this) { org.medianexus.music.store.CoverStore.fileName(it.song.coverArt) }
        lists.values.mapNotNullTo(this) { org.medianexus.music.store.CoverStore.fileName(it.coverArt) }
    }

    internal fun hasRemovableFiles(): Boolean = synchronized(lock) {
        leftAfterClear().any { it.isFile || it.walkTopDown().any(File::isFile) }
    }

    /** What is in the folder that a clear should have taken. */
    private fun leftAfterClear(): List<File> = dir.listFiles().orEmpty().filter { file ->
        file.isDirectory || (file.name !in KEPT_THROUGH_A_CLEAR && !(file.name.startsWith(".") && file.name.endsWith(".tmp")))
    }

    /** Remembers a list as downloaded after its wish has been written. */
    fun keep(collection: DownloadedList): Boolean = synchronized(lock) {
        if (lists[collection.key] == collection) return@synchronized true
        val next = LinkedHashMap(lists).apply { put(collection.key, collection) }
        if (!writeWishes(next, "the list was not saved")) return@synchronized false
        publish()
        true
    }

    /**
     * A list is no longer wanted downloaded whole. **On the disk first, and only then so**:
     * false, and it is still wanted, if that could not be written. (It used to be forgotten
     * in memory whatever became of the write: the removal was reported done, and the list
     * came back, and fetched itself again, the next time the app was started.)
     */
    fun forget(key: String): Boolean = synchronized(lock) {
        if (key !in lists) return@synchronized true
        if (!writeWishes(LinkedHashMap(lists).apply { remove(key) })) return@synchronized false
        publish()
        true
    }

    fun failed(failure: Failed) = synchronized(lock) {
        val id = failure.song.id
        failures = failures.remove(id).put(id, failure)
        writeFailures()
        publish(browseChanged = false, changedFailures = listOf(id))
    }

    fun clearFailures(ids: Collection<String>) = synchronized(lock) {
        if (dropFailures(ids)) {
            writeFailures()
            publish(browseChanged = false, changedFailures = ids)
        }
    }

    private fun dropFailures(ids: Collection<String>): Boolean {
        val before = failures
        for (id in ids) failures = failures.remove(id)
        return before !== failures
    }

    /** One change to the list of downloads. */
    @Serializable
    private class Change(val add: Downloaded? = null, val remove: String? = null)

    /**
     * Writes one change after the log's last whole line and syncs it: a whole download is
     * marked with a line of its own, not the whole list written again (5,000 downloads are a
     * few megabytes of list, and a batch would have written it once a song). Now and then,
     * the list is written whole and the log emptied.
     */
    @Throws(IOException::class)
    private fun append(change: Change) = append(listOf(change))

    private fun append(changes: List<Change>, mayHaveWritten: (Boolean) -> Unit = {}) {
        val file = File(dir, LOG_FILE)
        if (!file.exists()) {
            // A log that has only just come to be: its name must reach the disk before
            // anything is written in it. A line in a log a power cut could take away whole
            // is no mark, and no unmarking. If the folder can't be synced, nothing is written.
            RandomAccessFile(file, "rw").close()
            try {
                syncDirOrFail(dir)
            } catch (e: IOException) {
                file.delete()
                throw e
            }
        }
        RandomAccessFile(file, "rw").use { log ->
            // Never onto the end of a fragment (one left by an earlier run is cut off when
            // the log is read; one left by a write that failed in this run, here).
            val whole = wholeLength(log)
            log.seek(whole)
            mayHaveWritten(true)
            try {
                for (change in changes) {
                    val line = (json.encodeToString(Change.serializer(), change) + "\n").toByteArray()
                    if (CrashPoints.at != null) {
                        // (The rig's kill tests: the line in two halves, to be stopped between.)
                        log.write(line, 0, line.size / 2)
                        CrashPoints.reached("append-half")
                        log.write(line, line.size / 2, line.size - line.size / 2)
                    } else {
                        log.write(line)
                    }
                }
                log.fd.sync()
                CrashPoints.reached("appended")
            } catch (e: IOException) {
                // Part of the line may have gone in: taken out again.
                runCatching {
                    log.setLength(whole)
                    log.fd.sync()
                }.onSuccess { mayHaveWritten(false) }
                throw e
            }
        }
        logged += changes.size
    }

    /** Once what is held in memory includes every change logged (never between the two: the
     *  list written then would lack the change just logged, and the log goes with it). */
    private fun compactIfDue() {
        if (logged < maxOf(compactAfter, songs.size / 2) || logged < retryAt) return
        try {
            compact()
            if (compactionFailing) note("downloads: the list of downloads is being written whole again")
            compactionFailing = false
            retryAt = 0
        } catch (e: IOException) {
            // Said once, and tried again after some more changes: the log goes on being added
            // to, so nothing is lost, but it must not grow for ever with nobody knowing.
            if (!compactionFailing) note("downloads: the list of downloads couldn't be written whole (${e.javaClass.simpleName}); its log goes on growing until it can")
            compactionFailing = true
            retryAt = logged + maxOf(compactAfter / 4, 1)
        }
    }

    /** The list written whole, and then the log emptied: in the order the class describes,
     *  so that a stop at any step leaves a list and a log that together say everything. */
    @Throws(IOException::class)
    private fun compact(beforeReplacing: () -> Unit = {}, onPlaced: () -> Unit = {}) {
        val main = File(dir, SONGS_FILE)
        val temp = temporaryFor(main)
        try {
            java.io.FileOutputStream(temp).use { out ->
                out.write(json.encodeToString(ListSerializer(Downloaded.serializer()), songs.values.toList()).toByteArray())
                out.fd.sync()
            }
            CrashPoints.reached("compact-written")
            beforeReplacing()
            if (main.isFile) Files.move(main.toPath(), File(dir, BACKUP_FILE).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            CrashPoints.reached("compact-aside")
            Files.move(temp.toPath(), main.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            onPlaced()
            CrashPoints.reached("compact-placed")
        } catch (e: IOException) {
            temp.delete()
            throw e
        } catch (e: RuntimeException) {
            temp.delete()
            throw IOException(e)
        }
        // The new list's name on the disk before the log that it replaces is emptied: **if
        // the folder can't be synced, the log is not emptied** (a power cut could then give
        // back the list before, with nothing left to say what had happened since). The new
        // list and the whole log together still say everything; it is tried again later.
        syncDirOrFail(dir)
        RandomAccessFile(File(dir, LOG_FILE), "rw").use { log ->
            log.setLength(0)
            CrashPoints.reached("compact-emptied")
            log.fd.sync()
        }
        logged = 0
    }

    private fun writeFailures() = write(FAILED_FILE, ListSerializer(Failed.serializer()), failures.values.toList(), durable = false)

    private fun <T> write(name: String, serializer: kotlinx.serialization.KSerializer<List<T>>, value: List<T>, durable: Boolean) {
        try {
            writeAtomically(File(dir, name), json.encodeToString(serializer, value).toByteArray(), durable)
        } catch (e: IOException) {
            // Held in memory meanwhile, and written at the next change.
            note("downloads: $name couldn't be written (${e.javaClass.simpleName})")
        }
    }

    private fun editSong(id: String, next: SongMap<Downloaded>) {
        if (songs === next) return
        songs = next
        editedSongs += id
    }

    private fun publish(
        browseChanged: Boolean = true,
        addedSong: String? = null,
        removedSongs: Boolean = false,
        changedFailures: Collection<String> = emptyList(),
    ) {
        val before = now.value
        val revision = before.browseRevision + if (browseChanged) 1 else 0
        val lyrics = before.lyricsChange.let {
            when {
                removedSongs -> LyricsChange(it.revision + 1, it.revision + 1)
                addedSong != null -> LyricsChange(it.revision + 1, it.removedAt, addedSong)
                else -> it
            }
        }
        val collections = if (wishesChanged) lists.values.filter { it.key != SINGLES } else before.collections
        val singles = if (wishesChanged) lists[SINGLES]?.songs?.toSet().orEmpty() else before.singles
        wishesChanged = false
        val groups = overview.update(songs, collections, editedSongs)
        val next = Snapshot(songs, collections, failures, singles, revision, lyrics, groups)
        if (next != before) synchronized(publicationLock) {
            for (reader in observers) {
                reader.snapshot = next
                reader.dirty.addAll(editedSongs)
                reader.dirty.addAll(changedFailures)
            }
            now.value = next
        }
        editedSongs.clear()
    }

    /**
     * Clears away the files in the folder that are nobody's: what a download cut short left,
     * or a file whose mark was never written. **Only at start-up, before the downloads accept
     * any work** (see `Downloads`), and under the catalogue's lock, so no mark can be written
     * while it looks. Never deleted:
     *
     * - a file an entry names;
     * - a file, or part, of a song the queue still wants (`busy`, their song ids);
     * - the part of a song listed as failed, if it can be carried on from (it has a record that
     *   fits: a conversion's never has): its next try does. It goes when the song comes or its
     *   download is removed;
     * - a recent file if an earlier fetch could still be writing into this folder (`began`).
     *   With the folder quiescent, modification times have no bearing on ownership.
     */
    fun sweep(busy: Set<String>, began: Long? = null) = synchronized(lock) {
        val named = songs.values.mapTo(HashSet()) { it.file }
        val wanted = busy.mapTo(HashSet()) { SongFetch.stem(it) }
        val failed = failures.keys.mapTo(HashSet()) { SongFetch.stem(it) }
        val pins = namedCovers()
        dir.listFiles()?.forEach { file ->
            if (file.name in OWN_FILES || file.name in named) return@forEach
            if (file.isDirectory) {
                if (file.name == "covers") {
                    file.listFiles()?.forEach { pin ->
                        if (pin.name !in pins || !pin.isFile) pin.deleteRecursively()
                    }
                    file.delete() // An empty cover folder no longer holds anything.
                } else {
                    file.deleteRecursively()
                }
                return@forEach
            }
            // (An atomic write's own temporary file: swept by sweepTemporaries, never here.)
            if (file.name.startsWith(".") && file.name.endsWith(".tmp")) return@forEach
            val partOf = SongFetch.stemOfPart(file.name)
            if (partOf != null && partOf in failed && SongFetch.canBeCarriedOn(file)) return@forEach
            val stem = partOf ?: file.name.substringBeforeLast('.')
            if (stem in wanted || (began != null && file.lastModified() >= began)) return@forEach
            file.delete()
        }
    }

    companion object {
        const val SONGS_FILE = "downloads.json"
        const val BACKUP_FILE = "downloads.backup.json"
        const val LOG_FILE = "downloads.log"
        private const val COMPACT_AFTER = 200
        const val LISTS_FILE = "collections.json"
        const val FAILED_FILE = "failed.json"
        const val CONVERT_FILE = "convert.json"

        /** The key the songs asked for by themselves are kept under, among the lists (it is
         *  not one, and is never shown as one). */
        const val SINGLES = "songs"
        private val OWN_FILES = setOf(SONGS_FILE, BACKUP_FILE, LOG_FILE, LISTS_FILE, FAILED_FILE, CONVERT_FILE,
            SavedPlaylistRemoval.NAME)

        /** What "Remove all" leaves in the folder: the (now empty) list and its log, and
         *  what is known of the phone's decoders. */
        private val KEPT_THROUGH_A_CLEAR = setOf(SONGS_FILE, LOG_FILE, CONVERT_FILE)
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    }
}
