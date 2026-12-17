package org.medianexus.music.ui.requests

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.medianexus.music.AccountGraph
import org.medianexus.music.R
import org.medianexus.music.core.Asking
import org.medianexus.music.requests.QueueView
import org.medianexus.music.requests.RequestsPages
import org.medianexus.music.requests.Said
import org.medianexus.music.ui.shell.LocalUi
import org.medianexus.music.ui.shell.Route
import org.medianexus.music.ui.shell.Sheet

@Immutable
class RequestsHere(
    val account: AccountGraph,
    val pages: RequestsPages,
    val connected: Boolean,
    val offline: Boolean,
    val key: Long,
)

@Composable
fun requestsHere(): RequestsHere? {
    val ui = LocalUi.current
    val account = ui.account ?: return null
    val access by ui.graph.requestsRouter.access.collectAsStateWithLifecycle()
    val front by ui.graph.resumed.collectAsStateWithLifecycle()
    val reach by ui.graph.watch.state.collectAsStateWithLifecycle()
    val endpoint = access.endpoint ?: return null
    if (access.scope?.person != account.account.nexusPerson || !access.showsRequests) return null
    val pages = account.requestsPages ?: return null
    return remember(account, access, reach.manual, front) {
        RequestsHere(account, pages, front && !reach.manual && access.reachable, reach.manual, endpoint.identity)
    }
}

/**
 * The Requests entry kept without a connection (P43, C34 point 5): this account's verified
 * session found Requests available on an earlier run, and this one is not yet verified, or its
 * status is not yet answered; not while Offline. See `requests/RequestsKept.kt`.
 */
@Composable
fun requestsKept(): Boolean {
    val ui = LocalUi.current
    val account = ui.account ?: return false
    val nexus = ui.graph.nexus ?: return false
    val whole = nexus.appSession.collectAsStateWithLifecycle()
    val session by remember(whole) { derivedStateOf { whole.value?.copy(checking = false) } }
    val access by ui.graph.requestsRouter.access.collectAsStateWithLifecycle()
    val settings by ui.graph.settings.state.collectAsStateWithLifecycle()
    return org.medianexus.music.requests.RequestsKept.kept(session, account.account.nexusPerson, account.account.key,
        settings.offline, access, settings.requestsAccount)
}

/**
 * Something has been asked of Lidarr for an account (an album, an artist, one taken off the
 * list, an arrival): pages that show music beyond the library ask again, to say "Requested"
 * (Windows' `refresh_outside`), and the search's kept look is let go. **The account's, not an
 * activity's**: an ask outlives the page that started it, and its end reaches whichever
 * screen is alive then (a recreated activity included).
 */
class AskedChanges {
    private val lock = Any()
    private val count = MutableStateFlow(0)

    /** How many times; what a page watches. */
    val asked: StateFlow<Int> = count.asStateFlow()

    /** The last look beyond the library under a search that finished, and the connection it
     *  was made under: shown again, not asked again, when the search comes back with the
     *  same words. In memory only. */
    private var kept: Pair<Any, OutsideSearch.State>? = null
    private var revision = 0L
    private var acceptedConnection = 0L
    private val accepted = ArrayDeque<Pair<Long, String>>()

    internal data class KeptSnapshot(val state: OutsideSearch.State?, val revision: Long)

    var outsideKept: Pair<Any, OutsideSearch.State>?
        get() = synchronized(lock) { kept }
        set(value) {
            synchronized(lock) {
                kept = value?.let { (key, state) -> key to applyAcceptedSinceLocked(state, sinceRevision = state.revision) }
            }
        }

    internal fun currentRevision(): Long = synchronized(lock) { revision }

    internal fun snapshotKept(key: Any): KeptSnapshot = synchronized(lock) {
        KeptSnapshot(kept?.takeIf { it.first == key }?.second?.copy(revision = revision), revision)
    }

    internal fun keepOutside(key: Any, state: OutsideSearch.State?, baselineRevision: Long = 0L) = synchronized(lock) {
        kept = state?.let { key to applyAcceptedSinceLocked(it, maxOf(baselineRevision, it.revision)) }
    }

    private fun applyAcceptedSinceLocked(state: OutsideSearch.State, sinceRevision: Long): OutsideSearch.State {
        if (accepted.isEmpty() || state.connection != acceptedConnection) return state
        var next = state
        for ((rev, album) in accepted) {
            if (rev > sinceRevision) next = next.requested(album, acceptedConnection, rev)
        }
        return next
    }

    // Bound only while the page is in composition. A confirmed album can
    // update its own marks without repeating the search.
    private val searches = mutableSetOf<OutsideSearch>()

    internal fun addSearch(search: OutsideSearch, connection: Long = 0L, sinceRevision: Long = 0L) {
        search.bindRevision(::currentRevision)
        val replay = synchronized(lock) {
            searches.add(search)
            val floor = maxOf(sinceRevision, search.state.value.revision)
            if (accepted.isNotEmpty() && (connection == 0L || connection == acceptedConnection)) {
                acceptedConnection to accepted.filter { it.first > floor }
            } else null
        }
        if (replay != null) {
            val (under, entries) = replay
            for ((rev, album) in entries) search.requested(album, under, rev)
        }
    }

    internal fun removeSearch(search: OutsideSearch) = synchronized(lock) { searches.remove(search) }

    internal fun requested(album: String, connection: Long) {
        val (rev, active) = synchronized(lock) {
            if (album.isNotEmpty() && connection != 0L) {
                if (acceptedConnection != connection) {
                    acceptedConnection = connection
                    accepted.clear()
                }
                revision++
                accepted.removeAll { it.second == album }
                accepted.addLast(revision to album)
                while (accepted.size > MAX_ACCEPTED) accepted.removeFirst()
            }
            kept = kept?.let { (key, state) -> key to state.requested(album, connection, revision) }
            revision to searches.toList()
        }
        active.forEach { it.requested(album, connection, rev) }
        count.update { it + 1 }
    }

    internal fun unrequested(album: String, connection: Long) {
        val active = synchronized(lock) {
            if (acceptedConnection == connection) accepted.removeAll { it.second == album }
            kept = kept?.let { (key, state) -> key to state.unrequested(album, connection) }
            searches.toList()
        }
        active.forEach { it.unrequested(album, connection) }
    }

    fun changed() {
        val active = synchronized(lock) {
            kept = null
            searches.toList()
        }
        active.forEach { it.again() }
        count.update { it + 1 }
    }

    companion object {
        private const val MAX_ACCEPTED = 256
        private val all = java.util.WeakHashMap<Any, AskedChanges>()

        /** The account's own (`account`: its graph). */
        fun of(account: Any): AskedChanges = synchronized(all) { all.getOrPut(account) { AskedChanges() } }
    }
}

/** How many times something has been asked of Lidarr for this account (see [AskedChanges]). */
@Composable
fun askedCount(here: RequestsHere): Int = AskedChanges.of(here.account).asked.collectAsStateWithLifecycle().value

/**
 * What asking needs of requests (in the app, `RequestsPages`' own calls: [askOps]).
 * `connection` is the number of the connection to Lidarr that the row or page that was
 * pressed was found under (`Found.Got.connection`): what was shown under one Lidarr is
 * never acted on once the app is pointed at another.
 */
interface AskOps {
    suspend fun asking(album: String, title: String, by: String, song: String, kind: String, connection: Long): Asking
    fun askingFor(title: String): String
    suspend fun request(album: String, title: String, song: String, connection: Long): Said
    suspend fun adding(name: String, open: Int): Pair<String, String>
    fun addingNow(name: String): String
    suspend fun addArtist(id: String, name: String, connection: Long): Said
    /** `entry`: the row as it was shown, with `connection` the one its list was found under then. */
    suspend fun cancel(entry: org.medianexus.music.core.Pending, connection: Long): Said
    fun alreadyRequested(album: String, connection: Long): String? = null
}

/** [AskOps] as the app has them: each is the account's `RequestsPages`' own call. */
fun askOps(pages: RequestsPages): AskOps = object : AskOps {
    override suspend fun asking(album: String, title: String, by: String, song: String, kind: String, connection: Long) = pages.asking(album, title, by, song, kind, connection)
    override fun askingFor(title: String) = pages.askingFor(title)
    override suspend fun request(album: String, title: String, song: String, connection: Long) = pages.request(album, title, connection)
    override suspend fun adding(name: String, open: Int) = pages.adding(name, open)
    override fun addingNow(name: String) = pages.addingNow(name)
    override suspend fun addArtist(id: String, name: String, connection: Long) = pages.addArtist(id, name, connection)
    override suspend fun cancel(entry: org.medianexus.music.core.Pending, connection: Long) = pages.cancel(entry, connection)
    override fun alreadyRequested(album: String, connection: Long) = pages.alreadyRequested(album, connection)
}

/** What asking shows (in the app, the shell's sheet and passing notes). */
interface AskShow {
    /** Show the album progress note and return its dismissal. */
    fun asking(words: String): () -> Unit

    /** A passing note; `wayIn`: with "Requests" on it, where the Windows app points there. */
    fun say(words: String, wayIn: Boolean = false)

    /** The question, with its heading, its text and what its button says. */
    fun confirm(heading: String, text: String, button: Button, onYes: () -> Unit)

    /** Something was asked of Lidarr: pages that show music beyond the library ask again. */
    fun changed()
    fun requested(album: String, connection: Long) = changed()
    fun unrequested(album: String, connection: Long) {}

    enum class Button { REQUEST, ADD_ARTIST }
}

internal data class SendingAlbum(val album: String, val title: String, val artist: String, val connection: Long)

/**
 * What an account has under way that the person asked for (an album, an artist, one taken
 * off the list), by what it is: so that a second press of the same thing while the first is
 * under way does nothing, wherever it is pressed, and a page can show what is going.
 *
 * **What it is includes the connection it was shown under**: after the account has been
 * pointed at another Lidarr, the album, the artist or the number by the same name there is
 * another thing, and pressing it is not swallowed for the first one's sake.
 */
class UnderWay {
    private val now = MutableStateFlow<Set<String>>(emptySet())
    val going: StateFlow<Set<String>> = now.asStateFlow()

    // A removal belongs to the account and can finish after Back. Tell the
    // pages composed now, before ending the in-progress marker. Main thread.
    private val removed = mutableSetOf<(String) -> Unit>()

    internal fun onRemoved(notify: (String) -> Unit): () -> Unit {
        removed += notify
        return { removed -= notify }
    }

    internal fun removed(what: String) = removed.forEach { it(what) }

    /** Begins `what`; false if it is under way already. */
    fun begin(what: String): Boolean {
        while (true) {
            val was = now.value
            if (what in was) return false
            if (now.compareAndSet(was, was + what)) return true
        }
    }

    private val albums = MutableStateFlow<Map<String, SendingAlbum>>(emptyMap())
    internal val sending = albums.asStateFlow()

    internal fun showAlbum(what: String, album: SendingAlbum) = albums.update { it + (what to album) }

    fun end(what: String) {
        albums.update { it - what }
        now.update { it - what }
    }

    companion object {
        fun album(id: String, under: Long) = "album:$under:$id"
        fun artist(id: String, under: Long) = "artist:$under:$id"
        fun offList(number: Long, under: Long) = "off:$under:$number"
        // The same release has no Lidarr number yet in the history preview.
        fun offList(entry: org.medianexus.music.core.Pending, under: Long) =
            if (entry.album.isEmpty()) offList(entry.id, under) else "off:$under:release:${entry.album}"

        private val all = java.util.WeakHashMap<AccountGraph, UnderWay>()

        /** The account's own. */
        fun of(account: AccountGraph): UnderWay = synchronized(all) { all.getOrPut(account) { UnderWay() } }
    }
}

/**
 * Asking Lidarr for something, as every screen of requests does it (Windows'
 * `prompt_request` and `request_album`, `prompt_add_artist` and `add_artist`,
 * `cancel_request`): the question first, in the library's words; then the line said
 * meanwhile; then how it went.
 *
 * **Asking is not a look.** The question is the page's (`page`: leaving it before answering
 * asks nothing). What the person confirmed runs in the account's own scope (`account`), so
 * leaving the page neither cancels it nor loses its sentence: that is said as a note
 * wherever the person is, with "Requests" on it where the Windows app points there ("already
 * asked for", "Added …"). It ends only with the account. A second press of the same thing
 * while the first is under way does nothing ([UnderWay]).
 */
class Asker internal constructor(
    private val page: CoroutineScope,
    private val account: CoroutineScope,
    private val ops: AskOps,
    private val show: AskShow,
    private val underWay: UnderWay,
    private val queue: StateFlow<QueueView> = MutableStateFlow(QueueView()),
) {
    @Composable
    internal fun sending(under: Long): Set<String> {
        val albums by underWay.sending.collectAsStateWithLifecycle()
        val server by queue.collectAsStateWithLifecycle()
        return remember(albums, server, under) {
            server.liveAlbums(under) + albums.values.filter { it.connection == under }.map { it.album }
        }
    }

    /** Runs what the person confirmed, once, in the account's scope. It is no longer under
     *  way however that ends: finished, failed, or never begun (the account gone first). */
    private fun confirmed(what: String, album: SendingAlbum? = null, work: suspend () -> Unit) {
        if (!underWay.begin(what)) return
        if (album != null) underWay.showAlbum(what, album)
        account.launch { work() }.invokeOnCompletion { underWay.end(what) }
    }

    /**
     * Asks for an album, by Lidarr's name for it. `by` is who it is by, `song` the song that
     * led here (if one did), `kind` "EP", "Single" or empty, from the offer in hand: the
     * question is put by them. `under` is the connection the row or page it was pressed on
     * was found under: if that has changed by the time it is asked, it is refused, said,
     * and the pages ask again.
     */
    fun album(album: String, title: String, by: String, song: String = "", kind: String = "", under: Long, already: Boolean = false) {
        if (album.isEmpty() || UnderWay.album(album, under) in underWay.going.value || album in queue.value.liveAlbums(under)) return
        page.launch {
            val asking = ops.asking(album, title, by, song, kind, under).let {
                if (already && it is Asking.Ask) Asking.Already(org.medianexus.music.requests.ALREADY_ASKED) else it
            }
            when (asking) {
                // (Not from this page any more: said, and if the page is stale, asked again.)
                is Asking.Refused -> {
                    show.say(asking.said)
                    if (asking.stale) show.changed()
                }
                is Asking.Already -> show.say(asking.said, wayIn = true)
                is Asking.Ask -> show.confirm(asking.heading, asking.text, AskShow.Button.REQUEST) {
                    if (album in queue.value.liveAlbums(under)) return@confirm
                    ops.alreadyRequested(album, under)?.let { words ->
                        show.say(words, wayIn = true)
                        return@confirm
                    }
                    confirmed(UnderWay.album(album, under), SendingAlbum(album, title, by, under)) {
                        val dismiss = show.asking(ops.askingFor(title))
                        val said = try {
                            ops.request(album, title, song, under)
                        } finally {
                            dismiss()
                        }
                        show.say(said.words)
                        if (said.done) show.requested(album, under) else if (said.stale) show.changed()
                    }
                }
            }
        }
    }

    /** "Add artist": has Lidarr get everything by them. `open` is the page's own count of
     *  what could be asked for; `under` the connection their page was found under. */
    fun artist(id: String, name: String, open: Int, under: Long) {
        if (id.isEmpty() || open <= 0 || UnderWay.artist(id, under) in underWay.going.value) return
        page.launch {
            val (heading, text) = ops.adding(name, open)
            show.confirm(heading, text, AskShow.Button.ADD_ARTIST) {
                confirmed(UnderWay.artist(id, under)) {
                    show.say(ops.addingNow(name))
                    val said = ops.addArtist(id, name, under)
                    // The library's sentence stops before where to see them; the note's
                    // "Requests" says that, so the sentence is only ended.
                    show.say(if (said.done) ended(said.words) else said.words, wayIn = said.done)
                    if (said.done || said.stale) show.changed()
                }
            }
        }
    }

    /** Takes an album off Lidarr's list: `entry` is the page's row **as it was shown**, and
     *  `under` the connection its list was found under then (both fixed when the row's menu
     *  is opened, not read when the choice is made). `done` is told how it went, if anyone
     *  is still there to hear. */
    fun takeOff(entry: org.medianexus.music.core.Pending, under: Long, done: (Boolean) -> Unit = {}) {
        val removal = UnderWay.offList(entry, under)
        confirmed(removal) {
            val said = ops.cancel(entry, under)
            if (said.done) {
                underWay.removed(removal)
                if (entry.album.isNotEmpty()) show.unrequested(entry.album, under)
            }
            show.say(said.words)
            done(said.done)
            if (said.done || said.stale) show.changed()
        }
    }

    companion object {
        /** A sentence of the library's that stops short, ended. */
        fun ended(words: String): String = words.trimEnd().let { if (it.isEmpty() || it.endsWith('.')) it else "$it." }
    }
}

/** The way a screen asks for things: its questions in its own scope, what was confirmed in
 *  the account's. */
@Composable
fun rememberAsker(here: RequestsHere): Asker {
    val ui = LocalUi.current
    val scope = rememberCoroutineScope()
    val res = LocalResources.current
    return remember(here.key, scope, res) {
        val pages = here.pages
        Asker(
            scope,
            // (On the main thread: what it says goes to the notes and the pages.)
            CoroutineScope(here.account.scope.coroutineContext + kotlinx.coroutines.Dispatchers.Main.immediate),
            askOps(pages),
            object : AskShow {
                override fun asking(words: String) = ui.graph.toasts.whileAsking(words)

                override fun say(words: String, wayIn: Boolean) {
                    if (wayIn) ui.graph.toasts.show(words, res.getString(R.string.requests)) { org.medianexus.music.ui.shell.LiveScreen.act { it.open(Route.Requests) } } else ui.toast(words)
                }

                override fun confirm(heading: String, text: String, button: AskShow.Button, onYes: () -> Unit) {
                    val word = res.getString(if (button == AskShow.Button.REQUEST) R.string.request else R.string.add_artist)
                    ui.sheet = Sheet.Confirm(heading, text, word, danger = false, onConfirm = onYes)
                }

                override fun changed() = AskedChanges.of(here.account).changed()
                override fun requested(album: String, connection: Long) = AskedChanges.of(here.account).requested(album, connection)
                override fun unrequested(album: String, connection: Long) = AskedChanges.of(here.account).unrequested(album, connection)
            },
            UnderWay.of(here.account), pages.queue.state,
        )
    }
}
