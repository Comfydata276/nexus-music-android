package org.medianexus.music.ui.shell

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.medianexus.music.R

/**
 * A page the app can show. A page for one thing carries what the card or row it was opened
 * from already said about it (a name, a cover), so its header is drawn the moment it opens,
 * before anything is read, as Windows does (`pages::hint`).
 */
@Serializable
sealed interface Route {
    @Serializable data object Home : Route
    @Serializable data object Search : Route
    @Serializable data object Library : Route
    @Serializable data object Settings : Route
    @Serializable data object Diagnostics : Route
    @Serializable data object ControlApps : Route
    @Serializable data class Album(val id: String, val title: String = "", val artist: String = "", val cover: String = "") : Route
    @Serializable data class Artist(val id: String, val name: String = "", val cover: String = "") : Route
    @Serializable data class ArtistSongs(val id: String, val name: String = "", val cover: String = "") : Route
    @Serializable data class Playlist(val id: String, val name: String = "", val cover: String = "") : Route
    @Serializable data object Liked : Route
    @Serializable data class Genre(val name: String) : Route
    /** Every album, in one of the Albums sorts (a place in `ALBUM_SORTS`). */
    @Serializable data class Albums(val sort: Int) : Route
    /** What is downloaded and on its way (reached from Library). */
    @Serializable data object Downloads : Route
    /** An album, playlist or Liked songs as the downloads have it (`DownloadedViews`), with
     *  no server and no kept page needed: `key` is the list's ("album:<id>", "playlist:<id>",
     *  "liked"). */
    @Serializable data class Downloaded(val list: String, val title: String = "") : Route
    /** The licences of what comes with the app (Settings, About). */
    @Serializable data object Licences : Route
    /** Every song in the library, newest first (Library's Songs, on a page of its own). */
    @Serializable data object Songs : Route
    /** The last hundred songs played (from Home and Library). */
    @Serializable data object RecentlyPlayed : Route
    /** The internet radio stations set up on the server (Library). */
    @Serializable data object Radio : Route
    /** One of the "Made for you" mixes, by its id ("on-repeat", "genre:Rock", "rule:<id>"). */
    @Serializable data class Mix(val id: String, val title: String = "", val cover: String = "") : Route
    /** "Your stats", for a period (a core period or a calendar year). */
    @Serializable data class Stats(val period: Int = 0) : Route
    /** "Your December 2026": child route opened from Your stats. */
    @Serializable data object December : Route
    /** A Jam somebody else hosts: joining it, being in it (`ui/jam/JamPage`). Reached only where
     *  there is a Jam machine. */
    @Serializable data object Jam : Route
    /** Requests: an artist as the wider world knows them (Lidarr's name for them), with what
     *  the card or row it was opened from said of them. */
    @Serializable data class OutsideArtist(val id: String, val name: String = "", val cover: String = "") : Route
    /** Requests: an album that isn't in the library, by Lidarr's name for it. */
    @Serializable data class OutsideAlbum(val id: String, val title: String = "", val artist: String = "", val cover: String = "") : Route
    /** Requests: what has arrived lately and what is on its way (from Library, and from the
     *  news of an arrival). */
    @Serializable data object Requests : Route

    /** The key the Windows app files the page under ("album:<id>"): where its list's
     *  choices are remembered, and what a queue started from it is said to come from. */
    val key: String
        get() = when (this) {
            is Album -> "album:$id"
            is Artist -> "artist:$id"
            is ArtistSongs -> "${org.medianexus.music.library.Library.ARTIST_SONGS_PREFIX}$id"
            is Playlist -> "playlist:$id"
            Liked -> "liked"
            is Genre -> "genre:$name"
            Downloads -> "downloads"
            is Downloaded -> "downloads:$list"
            Songs -> org.medianexus.music.library.Library.SONGS
            // (Windows' keys: what a queue started there is said to come from.)
            is Mix -> "mix:$id"
            is Stats -> "stats"
            December -> "december-2026"
            else -> ""
        }
}

/** The bottom bar's tabs, each with its own history of pages. */
enum class Tab(val root: Route, @param:StringRes val label: Int, @param:DrawableRes val icon: Int) {
    HOME(Route.Home, R.string.tab_home, R.drawable.ic_house),
    SEARCH(Route.Search, R.string.tab_search, R.drawable.ic_search),
    LIBRARY(Route.Library, R.string.tab_library, R.drawable.ic_library),
}

/** One visit to a page. The number tells two visits to the same page apart, so each keeps
 *  its own scroll position and the like. */
@Serializable
data class Place(val route: Route, val id: Long)

/** What one visit to a page keeps while another page covers it, when it is no part of the saved
 *  history: in memory only, gone when the visit ends ([Navigator.memory]). */
class PlaceMemory {
    private val kept = HashMap<String, Any>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> keep(name: String, make: () -> T): T = kept.getOrPut(name, make) as T
}

/** The [PlaceMemory] of the page being drawn; null for one drawn on its own (a test). */
val LocalPlaceMemory = staticCompositionLocalOf<PlaceMemory?> { null }

/** How the last change of page came about, so it can be animated to suit. */
enum class Motion { PUSH, POP, SWITCH }

@Serializable
private data class Saved(val tab: Tab, val stacks: Map<Tab, List<Place>>, val next: Long)

/**
 * The app's own back stack: one history per tab. Back goes back through the tab's history;
 * from the first page of Search or Library it goes to Home, as it would on most phones; from
 * Home's first page it leaves the app.
 */
@Stable
class Navigator private constructor(saved: Saved?, keepDecember: Boolean = false) {
    var tab: Tab by mutableStateOf(saved?.tab ?: Tab.HOME)
        private set
    var motion: Motion = Motion.SWITCH
        private set
    @Volatile private var next = saved?.next ?: 0L
    val nextPlaceId: Long get() = next
    private val stacks: Map<Tab, SnapshotStateList<Place>> = Tab.entries.associateWith { tab ->
        mutableStateListOf<Place>().apply {
            // (A history saved by a build with pages this one doesn't have, requests' or jams',
            // comes back without them: never a blank page in their place. A fresh start also leaves
            // December out, so it never wakes on a page that may have been withdrawn; a screen made
            // anew in a running app keeps it, and the page asks for its right to be shown again.)
            addAll(
                saved?.stacks?.get(tab)?.filterNot { it.route == Route.December && !keepDecember }?.takeIf { it.isNotEmpty() }
                    ?: listOf(Place(tab.root, next++))
            )
        }
    }

    fun stack(tab: Tab): List<Place> = stacks.getValue(tab)

    /** The [PlaceMemory] of a place in the history; a place no longer in it has none to find. */
    fun memory(id: Long): PlaceMemory = Snapshot.withoutReadObservation {
        if (stacks.values.any { stack -> stack.any { it.id == id } }) memories.getOrPut(id, ::PlaceMemory) else PlaceMemory()
    }

    private val memories = HashMap<Long, PlaceMemory>()

    /** Places have left the history: what they kept goes with them. */
    private fun forget() {
        memories.keys.retainAll(stacks.values.flatMapTo(HashSet()) { stack -> stack.map { it.id } })
    }

    /** What's shown, bottom to top: Home's history under the current tab's, so that Back
     *  (and its preview) leads from a tab's first page to Home. */
    val visible: List<Place>
        get() = if (tab == Tab.HOME) stack(Tab.HOME) else stack(Tab.HOME) + stack(tab)

    val canGoBack: Boolean get() = visible.size > 1

    /** Said at each of the person's own moves between pages (opened, Back, a tab): the person
     *  waiting for the server (core C32/C34; `Ui` sets it). Never for a page left
     *  programmatically ([back] alone). */
    var pressed: () -> Unit = {}

    /** `waits`: false for a page that is not this person's server's (a Jam). */
    fun open(route: Route, waits: Boolean = true) {
        if (waits) pressed()
        // No way to requests in a build where they don't exist.
        motion = Motion.PUSH
        stacks.getValue(tab) += Place(route, next++)
    }

    /** Choosing the tab that's showing goes back to its first page. */
    fun select(chosen: Tab) {
        pressed()
        val stack = stacks.getValue(chosen)
        if (chosen == tab) {
            if (stack.size > 1) {
                motion = Motion.POP
                stack.removeRange(1, stack.size)
                forget()
            }
        } else {
            motion = Motion.SWITCH
            tab = chosen
        }
    }

    /** The person's Back (the system's gesture, a title bar's arrow): a move of theirs. */
    fun backPressed() {
        pressed()
        back()
    }

    /** Back by the app itself (a page whose list was deleted): no press. */
    fun back() {
        val stack = stacks.getValue(tab)
        motion = Motion.POP
        when {
            stack.size > 1 -> stack.removeAt(stack.lastIndex)
            tab != Tab.HOME -> tab = Tab.HOME
        }
        forget()
    }

    /** Clear revoked Requests routes from every tab. Returns whether the current page moved. */
    fun removeRequests(): Boolean {
        val moved = visible.lastOrNull()?.route?.let(::isRequests) == true
        if (moved) motion = Motion.POP
        stacks.values.forEach { stack -> stack.removeAll { isRequests(it.route) } }
        forget()
        return moved
    }

    /** Pop withdrawn December routes from every tab (optionally only places created before [beforeId]) without calling [pressed]. */
    fun removeDecember(beforeId: Long = Long.MAX_VALUE): Boolean {
        val top = visible.lastOrNull()
        val moved = top?.route == Route.December && top.id < beforeId
        if (moved) motion = Motion.POP
        stacks.values.forEach { stack -> stack.removeAll { it.route == Route.December && it.id < beforeId } }
        forget()
        return moved
    }

    private fun isRequests(route: Route): Boolean =
        route == Route.Requests || route is Route.OutsideAlbum || route is Route.OutsideArtist

    /** What a screen put away in this run of the app left behind, for the one made in its place
     *  (a change of text size makes the screen anew). In memory only, so a fresh start has none:
     *  that is how the two are told apart. */
    class PutAway {
        private var history: String? = null
        private var withdrawals = 0L

        internal fun keep(history: String, withdrawals: Long) {
            this.history = history
            this.withdrawals = withdrawals
        }

        /** Whether [history] is what this run put away last, with December not withdrawn since. */
        internal fun stands(history: String, withdrawals: Long): Boolean = this.history == history && this.withdrawals == withdrawals
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Kept through the activity being rebuilt and the process being stopped. A saved
         *  history that no longer reads is dropped for a fresh one. */
        val saver: Saver<Navigator, String> = Saver(save = { it.written() }, restore = { read(it) })

        /** [saver], for a screen that leaves [putAway] behind. [withdrawals]: how many times
         *  December has been withdrawn, as far as this screen has acted on it. */
        fun saver(putAway: PutAway, withdrawals: () -> Long): Saver<Navigator, String> = Saver(
            save = { navigator -> navigator.written().also { putAway.keep(it, withdrawals()) } },
            restore = { text -> read(text, keepDecember = putAway.stands(text, withdrawals())) },
        )

        private fun Navigator.written(): String =
            json.encodeToString(Saved.serializer(), Saved(tab, stacks.mapValues { it.value.toList() }, next))

        private fun read(text: String, keepDecember: Boolean = false) =
            Navigator(runCatching { json.decodeFromString(Saved.serializer(), text) }.getOrNull(), keepDecember)

        fun fresh() = Navigator(null)
    }
}

@Composable
fun rememberNavigator(putAway: Navigator.PutAway, withdrawals: () -> Long): Navigator {
    val now by rememberUpdatedState(withdrawals)
    return rememberSaveable(saver = remember(putAway) { Navigator.saver(putAway) { now() } }) { Navigator.fresh() }
}
