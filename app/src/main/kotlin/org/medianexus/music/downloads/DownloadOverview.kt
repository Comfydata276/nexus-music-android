package org.medianexus.music.downloads

import java.util.TreeMap
import org.medianexus.music.net.Song

/** The album and playlist rows shown on the Downloads page. */
data class DownloadedGroup(
    val list: String,
    val title: String,
    val by: String,
    val cover: String,
    val songs: Int,
    val bytes: Long,
    val liked: Boolean = false,
)

/** Built with the catalogue snapshot, so the page's rows and counts have one revision. */
data class DownloadOverview internal constructor(
    val songs: List<Song>,
    val albums: List<DownloadedGroup>,
    val playlists: List<DownloadedGroup>,
    val songBytes: Long,
)

/** Only the catalogue writer uses this. Readers get the immutable ranked lists. */
internal class DownloadOverviewIndex {
    private data class Newest(val at: Long, val placed: Long) : Comparable<Newest> {
        override fun compareTo(other: Newest): Int {
            val byDate = other.at.compareTo(at)
            return if (byDate != 0) byDate else placed.compareTo(other.placed)
        }
    }

    private data class Track(val disc: Int, val track: Int, val title: String, val placed: Long) : Comparable<Track> {
        override fun compareTo(other: Track): Int = compareValuesBy(this, other, Track::disc, Track::track, Track::title, Track::placed)
    }

    private data class GroupOrder(val liked: Boolean, val name: String, val placed: Long) : Comparable<GroupOrder> {
        override fun compareTo(other: GroupOrder): Int {
            if (liked != other.liked) return if (liked) -1 else 1
            val byName = name.compareTo(other.name)
            return if (byName != 0) byName else placed.compareTo(other.placed)
        }
    }

    private class AlbumRows(val id: String) {
        private val byTrack = TreeMap<Track, Downloaded>()
        private val byPlace = TreeMap<Long, Downloaded>()
        private var ranks = emptyMap<String, Int>()
        private var occurrences = emptyMap<String, Int>()
        private var extraCount = 0
        private var extraBytes = 0L
        private val byWish = TreeMap<Int, Downloaded>()
        var wish: DownloadedList? = null
            private set
        private var bytes = 0L

        fun changeWish(wish: DownloadedList?) {
            this.wish = wish
            // An album uses the first occurrence of a repeated ID as its first track.
            ranks = buildMap { wish?.songs?.forEachIndexed { rank, id -> if (id !in this) put(id, rank) } }
            occurrences = wish?.songs.orEmpty().groupingBy { it }.eachCount()
            byWish.clear()
            extraCount = 0
            extraBytes = 0L
            for (song in byPlace.values) {
                ranks[song.song.id]?.let { byWish[it] = song }
                val extra = extrasFor(song)
                extraCount += extra
                extraBytes += extra * song.bytes
            }
        }

        private fun track(entry: Downloaded, placed: Long): Track =
            entry.song.let { Track(it.discNumber, it.track, it.title.lowercase(), placed) }

        private fun extrasFor(entry: Downloaded): Int = (occurrences[entry.song.id] ?: 1) - 1

        fun remove(entry: Downloaded, placed: Long) {
            byTrack.remove(track(entry, placed))
            byPlace.remove(placed)
            ranks[entry.song.id]?.let(byWish::remove)
            bytes -= entry.bytes
            val extra = extrasFor(entry)
            extraCount -= extra
            extraBytes -= extra * entry.bytes
        }

        fun put(entry: Downloaded, placed: Long) {
            byTrack[track(entry, placed)] = entry
            byPlace[placed] = entry
            ranks[entry.song.id]?.let { byWish[it] = entry }
            bytes += entry.bytes
            val extra = extrasFor(entry)
            extraCount += extra
            extraBytes += extra * entry.bytes
        }

        fun group(): Pair<GroupOrder, DownloadedGroup>? {
            if (byPlace.isEmpty()) return null
            val list = wish
            val first = if (list == null) byTrack.firstEntry().value.song
                else (byWish.firstEntry() ?: byPlace.firstEntry()).value.song
            val title = list?.name?.ifEmpty { null } ?: first.album
            val artist = list?.by?.ifEmpty { null } ?: first.artistLabel
            val cover = list?.coverArt?.ifEmpty { null } ?: first.coverArt
            return GroupOrder(false, title.lowercase(), byPlace.firstKey()) to
                DownloadedGroup("album:$id", title, artist, cover, byPlace.size + extraCount, bytes + extraBytes)
        }
    }

    private class PlaylistRows(val list: DownloadedList, placed: Int) {
        private val liked = list.key == "liked"
        val order = GroupOrder(liked, list.name.lowercase(), placed.toLong())
        private val covers = TreeMap<Int, String>()
        private var count = 0
        private var bytes = 0L

        fun replace(rank: Int, was: Downloaded?, now: Downloaded?) {
            if (was != null) {
                count--
                bytes -= was.bytes
                covers.remove(rank)
            }
            if (now != null) {
                count++
                bytes += now.bytes
                if (now.song.coverArt.isNotEmpty()) covers[rank] = now.song.coverArt
            }
        }

        fun group(): DownloadedGroup? = if (count == 0) null else DownloadedGroup(
            list.key, list.name, list.by, list.coverArt.ifEmpty { covers.firstEntry()?.value.orEmpty() }, count, bytes, liked,
        )
    }

    private class Membership(val playlist: PlaylistRows, val rank: Int)
    private var members = HashMap<String, MutableList<Membership>>()
    private var albums = HashMap<String, AlbumRows>()
    private var wishes = emptyMap<String, DownloadedList>()
    private var newest = RankedTree<Newest, Song>()
    private var albumCards = RankedTree<GroupOrder, DownloadedGroup>()
    private var playlistCards = RankedTree<GroupOrder, DownloadedGroup>()
    private var bytes = 0L

    private var indexedSongs: SongMap<Downloaded>? = null
    private var indexedLists = emptyList<DownloadedList>()
    private var projection = DownloadOverview(emptyList(), emptyList(), emptyList(), 0L)

    fun update(
        songs: SongMap<Downloaded>,
        lists: List<DownloadedList>,
        changed: Collection<String>,
    ): DownloadOverview {
        val prior = indexedSongs
        val newWishes = indexedLists !== lists
        if (prior === songs && !newWishes) return projection

        if (prior == null || !songs.sharesPositionsWith(prior) || (songs.isEmpty() && prior.isNotEmpty())) {
            // A new map may assign different positions even to songs whose entries survived.
            // All the ranked keys and their counts need to come from that same map.
            rebuild(songs, lists)
        } else {
            if (newWishes) replaceWishes(lists, songs)
            for (id in changed) {
                val was = prior[id]
                val now = songs[id]
                val oldPlace = prior.orderOf(id)
                val place = songs.orderOf(id)
                if (was === now && oldPlace == place) continue
                if (was != null && oldPlace != null) remove(was, oldPlace)
                if (now != null && place != null) put(now, place)
                if (!newWishes) {
                    for (membership in members[id].orEmpty()) {
                        val playlist = membership.playlist
                        playlist.replace(membership.rank, was, now)
                        val row = playlist.group()
                        playlistCards = if (row == null) playlistCards.remove(playlist.order) else playlistCards.put(playlist.order, row)
                    }
                }
            }
        }
        indexedSongs = songs
        indexedLists = lists
        projection = DownloadOverview(newest.asList(), albumCards.asList(), playlistCards.asList(), bytes)
        return projection
    }

    private fun rebuild(songs: SongMap<Downloaded>, lists: List<DownloadedList>) {
        albums = HashMap()
        wishes = emptyMap()
        newest = RankedTree()
        albumCards = RankedTree()
        bytes = 0L
        replaceWishes(lists, songs)
        for ((id, song) in songs) put(song, checkNotNull(songs.orderOf(id)))
    }

    private fun put(entry: Downloaded, placed: Long) {
        newest = newest.put(Newest(entry.at, placed), entry.song)
        bytes += entry.bytes
        changeAlbum(entry.song.albumId) { put(entry, placed) }
    }

    private fun remove(entry: Downloaded, placed: Long) {
        newest = newest.remove(Newest(entry.at, placed))
        bytes -= entry.bytes
        changeAlbum(entry.song.albumId) { remove(entry, placed) }
    }

    private fun changeAlbum(id: String, update: AlbumRows.() -> Unit) {
        if (id.isEmpty()) return
        val album = albums.getOrPut(id) { AlbumRows(id).also { it.changeWish(wishes[id]) } }
        album.group()?.let { (key, _) -> albumCards = albumCards.remove(key) }
        album.update()
        val group = album.group()
        if (group == null) albums.remove(id)
        else albumCards = albumCards.put(group.first, group.second)
    }

    private fun replaceWishes(lists: List<DownloadedList>, songs: Map<String, Downloaded>) {
        val oldWishes = wishes
        wishes = lists.filter { it.isAlbum }.associateBy { it.key.removePrefix("album:") }
        for (id in oldWishes.keys + wishes.keys) {
            if (oldWishes[id] == wishes[id] || id !in albums) continue
            changeAlbum(id) { changeWish(wishes[id]) }
        }
        members = HashMap()
        playlistCards = RankedTree()
        lists.forEachIndexed { placed, list ->
            if (!list.isPlaylist || list.name == org.medianexus.music.sync.PLAYLIST_NAME) return@forEachIndexed
            val playlist = PlaylistRows(list, placed)
            list.songs.forEachIndexed { rank, id ->
                members.getOrPut(id, ::ArrayList).add(Membership(playlist, rank))
                playlist.replace(rank, null, songs[id])
            }
            playlist.group()?.let { playlistCards = playlistCards.put(playlist.order, it) }
        }
    }
}
