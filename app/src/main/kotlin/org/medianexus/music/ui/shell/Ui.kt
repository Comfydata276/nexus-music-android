package org.medianexus.music.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.medianexus.music.ui.player.ListPlayback
import org.medianexus.music.playback.PlayerAim
import org.medianexus.music.AccountGraph
import org.medianexus.music.Graph
import org.medianexus.music.net.Song
import org.medianexus.music.store.Page
import org.medianexus.music.store.PageCache
import org.medianexus.music.store.PageSpec

/** A song whose menu is open. A menu opened from the queue carries its captured removal. */
data class SongMenu(
    val song: Song, val remove: (() -> Unit)? = null, val inPlaylist: InPlaylist? = null,
    val queueSong: ((Boolean) -> Unit)? = null,
)

/** A song's row in a playlist the account can change: the playlist as shown, and the row's
 *  place in it (what "Remove from this playlist" takes out, by the song and which copy). */
data class InPlaylist(val playlist: org.medianexus.music.net.Playlist, val index: Int)

/**
 * What every screen shares while someone is signed in: the app's objects, the account's,
 * the pages' history, and the few things that sit over every page (Now Playing, the queue,
 * a song's menu). Screens reach it through [LocalUi].
 */
@Stable
class Ui(val graph: Graph, val navigator: Navigator) {
    init {
        navigator.pressed = ::waitingForServer
    }

    /** The signed-in account's objects; null for a moment while signing out. */
    var account: AccountGraph? by mutableStateOf(null)
        internal set

    var nowPlaying by mutableStateOf(false)
    /** What another device's player showed as the screens were left, until the link has said who
     *  plays now (see [Shell]'s rule for closing Now Playing); null if none was followed. */
    internal var leftFollowing: LeftFollowing? by mutableStateOf(null)
    var queueOpen by mutableStateOf(false)
    var menu: SongMenu? by mutableStateOf(null)

    /** A sheet over everything (see [Sheet]); null for none. */
    var sheet: Sheet? by mutableStateOf(null)
    internal val confirmations = Confirmations()

    /**
     * Runs a download the person asked for, having first asked (once, on Android 13 and
     * later) for the notifications permission its progress notification needs. The asking
     * belongs to the shell, which outlives whatever asked (a song's menu closes as it is
     * used, and the answer must still find its way back).
     */
    var askToDownload: (() -> Unit) -> Unit = { it() }
        internal set

    val player get() = graph.player


    /** Opens a page, closing Now Playing if it's over it (its artist, say). (Every page the
     *  person opens, goes back to or switches tab to is the person waiting for the server:
     *  `Navigator.pressed`, set below.) */
    fun open(route: Route) {
        queueOpen = false
        nowPlaying = false
        navigator.open(route)
    }

    /** The Jam's page, over whatever is open: once, however often it is asked for. */
    fun openJam() {
        queueOpen = false
        nowPlaying = false
        if (navigator.visible.lastOrNull()?.route != Route.Jam) navigator.open(Route.Jam, waits = false)
    }

    /**
     * The person is waiting for the Nexus server (core C32, `Press::WaitingForServer`): said
     * at a press that needs it, before the call the press makes. ONLY from a person's press
     * (a tap, a pull, Try again, a key): never from a timer, a poll, a recomposition or a
     * worker (P39; its report lists every caller). Core asks nothing when the session is
     * verified, signed out or Offline, and at most once in 15 s otherwise.
     */
    fun waitingForServer() {
        graph.nexus?.waitingForServer()
    }

    fun toast(text: String) = graph.toasts.show(text)

    internal fun queueSongs(songs: List<Song>, next: Boolean, aim: PlayerAim) {
        player.queueSongs(songs, next, aim) {
            toast(graph.resources.getString(if (next) org.medianexus.music.R.string.playing_next else org.medianexus.music.R.string.added_to_queue))
        }
    }

    internal fun playerSongMenu(
        song: Song, aim: PlayerAim, remove: (() -> Unit)? = null,
    ): SongMenu = SongMenu(song, remove, queueSong = { next -> queueSongs(listOf(song), next, aim) })

    /** Plays a list from one of its songs (see `PlayerConnection.play`). */
    fun play(songs: List<Song>, start: Int, context: String, source: String = "", shuffle: Boolean? = null, anyStart: Boolean = false, view: org.medianexus.music.library.ListView? = null, shown: IntArray? = null) {
        if (songs.isEmpty()) return
        val downloads = org.medianexus.music.downloads.DownloadedViews.SOURCE
        if (!anyStart && (source == downloads || source.startsWith("$downloads:"))) {
            val availability = account?.availability ?: return
            if (songs.getOrNull(start)?.let(availability::plays) != true) {
                val message = if (graph.watch.offline) org.medianexus.music.R.string.cant_play_offline else org.medianexus.music.R.string.download_removed
                toast(graph.resources.getString(message))
                return
            }
        }
        player.play(songs, start, context, source, shuffle, anyStart, view, shown)
    }

    /** Remembers the order a list is shown in, for the next visit (Windows'
     *  `remember_track_sort`), with when it was chosen. */
    fun rememberSort(key: String, view: org.medianexus.music.library.ListView) {
        if (key.isEmpty()) return
        // (Kept as the change, for other devices: see sync/Chosen.kt.)
        graph.choose(org.medianexus.music.sync.Chosen.Did.Sort(key, view.sort, view.descending))
    }

    /** The shuffle button on a list's page: sets whether that list plays shuffled, without
     *  starting it; if it's the list playing, the queue follows. A tap aimed at the list
     *  another device plays, which that device no longer plays when the tap is taken (P64 read
     *  round, ruling 4), settles once as the button does for a list not playing: the list's
     *  own remembered option changes, and the other device's list is not touched. */
    internal fun toggleListShuffle(key: String, playback: ListPlayback, shown: Boolean) {
        if (key.isEmpty()) return
        val remember = { on: Boolean -> graph.choose(org.medianexus.music.sync.Chosen.Did.Shuffle(key, on)) }
        if (playback.from.isList(key)) player.setShuffle(!shown, playback.aim) {
            remember(!(graph.settings.state.value.lists[key]?.shuffle ?: false))
        }
        else remember(!shown)
    }
}

val LocalUi = staticCompositionLocalOf<Ui> { error("Not inside the shell") }

/**
 * One page's content as a screen shows it: the kept copy at once, then the server's, then any
 * change made here meanwhile ([org.medianexus.music.library.Library.live]). Refreshing asks the
 * server again while what's shown stays, and a failure never takes away what's shown.
 */
@Stable
class PageFeed<T> {
    var page: Page<T> by mutableStateOf(Page())
        internal set
    var refreshing by mutableStateOf(false)
        internal set
    internal var asked by mutableIntStateOf(0)

    val value: T? get() = page.value

    /** How many times it has been refreshed. */
    val refreshCount: Int get() = asked

    /** Pulling down, or "Try again". */
    fun refresh() {
        refreshing = true
        asked++
    }
}

/**
 * The feed for one page of the signed-in account; `spec` is made once per `key`. It is
 * collected only while the page is on screen and the app is in front: a page under another,
 * or the app in the background, asks nothing and follows nothing. Coming back shows what it
 * had and checks again (unless it was checked moments ago).
 *
 * A page whose check failed tries again by itself when the connection comes back (see
 * `Graph.reconnects`).
 */
@Composable
fun <T> rememberPageFeed(
    key: String,
    /** Given for one of the person's own lists (Liked songs, a playlist, the playlists): other
     *  devices change it, so while it is on screen and the app in front it is looked at again by
     *  itself, at core's pace (P76 R3, `KeepingUp.look`), as long as this says it is (a playlist:
     *  once known to be the account's own) and Now Playing is not over it (F4). Uncovered, it
     *  catches up as coming to the front does. */
    own: (() -> Boolean)? = null,
    spec: (org.medianexus.music.library.Library) -> PageSpec<T>,
): PageFeed<T> {
    val ui = LocalUi.current
    val account = ui.account
    val feed = remember(key, account) { PageFeed<T>() }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(feed, feed.asked, lifecycle) {
        val library = account?.library ?: return@LaunchedEffect
        val asked = feed.asked
        val pageSpec = spec(library)
        var moment = if (asked > 0) "forced" else "opened"
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            if (own != null) launch {
                androidx.compose.runtime.snapshotFlow { own() && !ui.nowPlaying }.collectLatest { looks ->
                    if (looks) {
                        val first = moment
                        moment = "front"
                        account.keepingUp.look(pageSpec, first)
                    }
                }
            }
            library.live(pageSpec, if (asked > 0) 0 else PageCache.FRESH_FOR_MILLIS).collect { page ->
                // A copy that's nothing yet (none kept) doesn't take away what's shown.
                feed.page = if (page.value == null && feed.page.value != null) page.copy(value = feed.page.value) else page
                if (!page.checking) feed.refreshing = false
            }
        }
    }
    val reconnects by ui.graph.reconnects.collectAsStateWithLifecycle()
    LaunchedEffect(feed, reconnects) {
        if (reconnects > 0 && feed.page.error != null && !feed.refreshing) feed.refresh()
    }
    return feed
}

private val NOTHING_LIKED = kotlinx.coroutines.flow.MutableStateFlow(emptySet<String>())

/** The ids of the songs liked, as they change. */
@Composable
fun likedSongs(): Set<String> {
    val flow = LocalUi.current.account?.likes?.liked ?: NOTHING_LIKED
    return flow.collectAsStateWithLifecycle().value
}

private val NOTHING = kotlinx.coroutines.flow.MutableStateFlow(org.medianexus.music.library.Liked())

/** The ids of the albums liked, as they change. */
@Composable
fun likedAlbums(): Set<String> {
    val flow = LocalUi.current.account?.likes?.state ?: NOTHING
    return flow.collectAsStateWithLifecycle().value.albums
}

/** Opens what a card stands for. */
fun Ui.open(card: org.medianexus.music.ui.parts.CardData) {
    val kind = card.kind
    open(
        when (kind) {
            org.medianexus.music.ui.parts.CardKind.ALBUM -> Route.Album(card.id, card.title, card.subtitle, card.cover)
            org.medianexus.music.ui.parts.CardKind.ARTIST -> Route.Artist(card.id, card.title, card.cover)
            org.medianexus.music.ui.parts.CardKind.PLAYLIST -> Route.Playlist(card.id, card.title, card.cover)
            org.medianexus.music.ui.parts.CardKind.MIX -> Route.Mix(card.id, card.title, card.cover)
            org.medianexus.music.ui.parts.CardKind.GENRE -> Route.Genre(card.id)
        },
    )
}
