package org.medianexus.music

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.medianexus.music.downloads.Catalogue
import org.medianexus.music.downloads.Downloads
import org.medianexus.music.downloads.Held
import org.medianexus.music.library.Availability
import org.medianexus.music.library.Library
import org.medianexus.music.library.Likes
import org.medianexus.music.net.StarTarget
import org.medianexus.music.net.Subsonic
import org.medianexus.music.playback.QueueFiles
import org.medianexus.music.store.Account
import org.medianexus.music.store.CoverStore
import org.medianexus.music.store.HeldChanges
import org.medianexus.music.store.KeptIndex
import org.medianexus.music.store.PageCache
import org.medianexus.music.store.Pending
import org.medianexus.music.store.Settings

internal data class SharingWiring(
    val nexus: org.medianexus.music.nexus.Nexus,
    val recording: org.medianexus.music.nexus.NexusRecording,
    val saver: org.medianexus.music.playback.QueueSaver,
    val current: () -> Boolean,
    val mayPublish: () -> Boolean = { true },
)

/**
 * What the app around an account gives it: the settings, where the app stands with the
 * server, and what downloads need of Android. Null in tests that need none of it.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AccountWiring(
    val settings: StateFlow<Settings>,
    val reach: StateFlow<Reach>,
    /** A request couldn't reach the server: worth asking whether it is there at all. */
    val suspect: () -> Unit,
    /** Makes the account's downloads (they need Android: Media3's manager, the network). */
    val downloads: ((AccountGraph) -> Downloads)? = null,
    /** Something for the Diagnostics page (no names, no addresses). */
    val note: (String) -> Unit = {},
    /** The phone's network: the library copy's daily refresh waits for one that isn't metered. */
    val network: StateFlow<org.medianexus.music.net.NetworkNow>? = null,
    /** Whether anyone is using the app now (its screens in front, or something playing): the
     *  copy of the library is checked against the server only then. */
    val inUse: () -> Boolean = { true },
    /** Waits this many milliseconds before something is tried again (a test's own clock). */
    val pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    /** The settings themselves, to change: keeping in step with the person's other devices
     *  takes in what they chose (pins, each list's choices, the theme). Null: nothing is
     *  shared (tests of other things). */
    val settingsStore: org.medianexus.music.store.SettingsStore? = null,
    /** Whether the app's screens are in front: only then is the server looked at each
     *  minute for what other devices have changed. */
    val front: StateFlow<Boolean> = MutableStateFlow(false),
    internal val requests: org.medianexus.music.requests.RequestsRouter? = null,
    /** What songs are streamed as (the app's one place for it). Null: by these settings
     *  alone (tests). */
    val quality: org.medianexus.music.playback.StreamQuality? = null,
    val cacheDatabase: androidx.media3.database.DatabaseProvider? = null,
    /** The person's actions for the yearly recap (likes, playlists, downloads). */
    val recap: org.medianexus.music.nexus.ActionRecorder = org.medianexus.music.nexus.ActionRecorder.NONE,
    /** P84: called only after the music server confirms a song like or unlike made here. */
    val onLikeSettled: (String) -> Unit = {},
    /** P85: called only after the music server confirms a playlist write made here. */
    val onPlaylistSettled: (String?) -> Unit = {},
    /** P85: current playing playlist route key ("playlist:<id>"), if any. */
    val playingPlaylist: () -> String? = { null },
) {
    internal var sharing: SharingWiring? = null
}

/**
 * What belongs to the account that's signed in: its client for the server, its kept pages
 * and covers, its library, its likes, its downloads, the changes it holds for the server and
 * its saved queue. Made when someone signs in (or the saved sign-in is read at start-up) and
 * closed when they sign out, so nothing of one account is ever shown to another.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AccountGraph(
    val account: Account,
    val api: Subsonic,
    io: CoroutineDispatcher = Dispatchers.IO,
    private val wiring: AccountWiring? = null,
    /** Where its work runs (a test holds it at a gate). */
    work: CoroutineDispatcher = Dispatchers.Default,
) {
    /** Work for this account; cancelled when it signs out. */
    val scope = CoroutineScope(SupervisorJob() + work)

    private val settings: StateFlow<Settings> = wiring?.settings ?: MutableStateFlow(Settings())
    private val reach: StateFlow<Reach> = wiring?.reach ?: MutableStateFlow(Reach())
    private val suspect: () -> Unit = wiring?.suspect ?: {}
    private val inUse: () -> Boolean = wiring?.inUse ?: { true }
    private val pause: suspend (Long) -> Unit = wiring?.pause ?: { kotlinx.coroutines.delay(it) }
    /** The person's actions for the yearly recap. */
    internal val recap: org.medianexus.music.nexus.ActionRecorder = wiring?.recap ?: org.medianexus.music.nexus.ActionRecorder.NONE

    /** The account's name in its covers' addresses (see [artworkIdOf]). */
    val artwork: String = org.medianexus.music.store.artworkIdOf(account.dirs.data)

    val pages = PageCache(File(account.dirs.cache, "pages"), scope, io)

    /** Where downloads live: the account's own data, which the system never clears. */
    val downloadsDir = File(account.dirs.data, "downloads")

    val covers = CoverStore(
        File(account.dirs.cache, "covers"), scope, io,
        // No cover is asked of a server known to be out of reach: the fetch fails here, at
        // once, and is tried again when the server is back (CoverStore.retryFailed).
        fetch = { id, size ->
            if (reach.value.offline) throw org.medianexus.music.net.ApiError.Network("The server is out of reach.")
            api.fetchBytes(api.coverUrl(id, size), MOST_COVER_BYTES)
        },
        // Covers of downloaded music, kept with the downloads.
        pinned = File(downloadsDir, "covers"),
        // Covers of the songs kept (fetched ahead or played) stay as long as the songs do.
        keep = { keptIndex.songs().mapNotNullTo(HashSet()) { it.coverArt.ifEmpty { null } } },
    )

    /** The copy of the whole library kept on the phone (see [LibraryCopy]): search and the
     *  Songs page. In the cache, as the pages are: it can always be fetched again. */
    val copy = org.medianexus.music.library.LibraryCopy(
        File(account.dirs.cache, "library"),
        object : org.medianexus.music.library.LibraryServer {
            override suspend fun scanStatus() = api.scanStatus()
            override suspend fun page(artists: Int, albums: Int, songs: Int, offset: Int) = api.libraryPage(artists, albums, songs, offset)
        },
        io,
        unmetered = { wiring?.network?.value?.unmetered ?: true },
        note = wiring?.note ?: {},
        pageKept = { org.medianexus.music.downloads.CrashPoints.reached("library-page-$it") },
    )

    val library: Library = Library(api, pages, org.medianexus.music.library.PhoneSearch(copy, org.medianexus.music.library.ServerSearch(api)) { id -> likes.isLiked(id) }, copy)

    /** Likes, ratings and plays on their way to the server, and the one sender they all go
     *  through, in order (see [HeldChanges] and [submit]). */
    val held: HeldChanges = HeldChanges(
        File(account.dirs.data, "held.json"), io,
        send = { send(it) },
        offline = { reach.value.offline },
        // It stopped answering part-way, or something answered in its place: worth asking
        // whether it is there at all. If it has gone, its coming back sends what is held. If
        // it is there after all (one request lost as the phone changed network, a proxy's
        // page for one answer) the app was never offline and nothing comes back: so what is
        // held is also tried again in a while, whatever the answer. (It used to wait for the
        // next change to be made, or the next time the server was lost and found.)
        lostTouch = {
            suspect()
            heldAgainLater()
        },
        note = wiring?.note ?: {},
        // The phone wouldn't take a write the sender depends on, or the server answered a
        // change with an error that says nothing about it: tried again in a while.
        tryLater = { heldAgainLater() },
        // A change that had been held has had its answer, however long after it was made:
        // whoever made it is told, as a change sent straight away tells its maker on return.
        answered = { change, refusal ->
            if (refusal == null) {
                recordLike(change)
                if (change is Pending.Star && change.kind.equals("song", ignoreCase = true) && !reach.value.offline) {
                    wiring?.onLikeSettled?.invoke(change.id)
                }
            }
            likes.answered(change, refusal == null)
            freshest.settled(change, refusal == null)
            ratings.answered(change, refusal)
        },
        moved = {
            likes.heldChanged()
            freshest.heldChanged()
        },
    )

    private var heldRetry: kotlinx.coroutines.Job? = null

    /** How long the next wait before what is held is tried again: half a minute, and twice
     *  as long each time nothing comes of it, up to half an hour. */
    private var heldPause = HELD_RETRY_MILLIS

    /** Sends what is held again in a while (once, however many ask meanwhile). */
    private fun heldAgainLater() {
        synchronized(this) {
            if (heldRetry?.isActive == true) return
            val wait = heldPause
            heldPause = minOf(heldPause * 2, HELD_RETRY_MOST_MILLIS)
            heldRetry = scope.launch {
                pause(wait)
                synchronized(this@AccountGraph) { heldRetry = null }
                flush()
            }
        }
    }

    val likes: Likes = Likes(
        pages, library.liked(),
        send = { target, id, liked, song, press -> submit(Pending.Star(target.name.lowercase(), id, liked, at = System.currentTimeMillis(), song = song, recap = press)) },
        scope, held = held.queued,
        press = recap::press,
    )

    /** P76: the shown song's heart and the open own lists kept up with the server by
     *  themselves, at core's pace. */
    val keepingUp = org.medianexus.music.library.KeepingUp(
        pages, likes, readSong = { api.song(it) },
        offline = reach.map { it.offline }.stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, reach.value.offline),
        scope = scope, likedSpec = library.liked(), hintIo = io.limitedParallelism(2),
        playlistsSpec = { library.playlists() }, playlistSpec = { library.playlist(it) },
        playingPlaylist = wiring?.playingPlaylist ?: { null },
    )

    /** A like takes effect once the server has it or it is held on the phone for sending; a
     *  replay of a held one offers the same press again, and the claim keeps it to one row. */
    private fun recordLike(change: Pending) {
        if (change !is Pending.Star) return
        val target = StarTarget.entries.firstOrNull { it.name.equals(change.kind, ignoreCase = true) } ?: return
        recap.record(change.recap, listOf(org.medianexus.music.nexus.RecapAction.Like(target.param, change.id, change.starred)), claim = true)
    }

    /** When songs were added to playlists, as far as this phone has seen (Windows'
     *  `playlist-added.json`, the name it has there; kept as `added.json` before): "Date
     *  added" sorts by it. */
    internal val sharingProfile = wiring?.settingsStore?.takeIf { org.medianexus.music.sync.InStepBuild.on }?.let {
        org.medianexus.music.sync.SharingProfile.of(account.dirs.data)
    }

    val added = org.medianexus.music.store.Added(File(account.dirs.data, "playlist-added.json"), scope, io, formerly = File(account.dirs.data, "added.json"), note = wiring?.note ?: {}, sharing = { sharingProfile?.capturesDates == true })

    /** Changes to the account's playlists, and how a playlist is shown while they are on
     *  their way (see [org.medianexus.music.library.Playlists]). */
    val playlists: org.medianexus.music.library.Playlists = org.medianexus.music.library.Playlists(
        // Reads by the ordinary way; every change by the way that never sends one twice.
        api.once().let { once ->
            object : org.medianexus.music.library.PlaylistServer {
                override suspend fun playlist(id: String) = api.playlistCounted(id)
                override suspend fun createPlaylist(name: String, songIds: List<String>) = once.createPlaylist(name, songIds)
                override suspend fun renamePlaylist(id: String, name: String) = once.renamePlaylist(id, name)
                override suspend fun addToPlaylist(id: String, songIds: List<String>) = once.addToPlaylist(id, songIds)
                override suspend fun replacePlaylist(id: String, songIds: List<String>) = once.replacePlaylist(id, songIds)
                override suspend fun removeManyFromPlaylist(id: String, positions: List<Int>) = once.removeManyFromPlaylist(id, positions)
                override suspend fun deletePlaylist(id: String) = once.deletePlaylist(id)
            }
        },
        pages, listSpec = { library.playlists() }, playlistSpec = { library.playlist(it) },
        reachable = { reach.value.let { !it.offline && it.sure } }, username = account.username, scope = scope,
        added = added,
        prepareDates = sharingProfile?.let { profile -> profile::open },
        recap = recap,
        onSettled = { id -> if (!reach.value.offline) wiring?.onPlaylistSettled?.invoke(id) },
        onEditing = keepingUp::playlistChanging,
        refreshList = keepingUp::playlistsChanged,
    )

    /** The newest the app has seen of each song's plays and rating (a song's details). */
    val freshest: org.medianexus.music.library.Freshest = org.medianexus.music.library.Freshest(held = held.queued)

    /** Star ratings: shown at once, sent in turn, held offline (see [org.medianexus.music.library.Ratings]). */
    val ratings: org.medianexus.music.library.Ratings = org.medianexus.music.library.Ratings(freshest, submit = { change, written -> submit(change, written) }, scope)

    /** The last hundred songs played (Windows' `history.json`). */
    val recentlyPlayed = org.medianexus.music.store.RecentlyPlayed(File(account.dirs.data, "history.json"), scope, io, note = wiring?.note ?: {})
    // The local history keeps its existing player-facing writer. The shared view is combined off the player.
    private val recentProjection = if (wiring?.sharing != null && sharingProfile != null)
        MutableStateFlow<List<org.medianexus.music.store.Played>?>(
            if (BuildConfig.NEXUS_LIVE && org.medianexus.music.sync.InStepBuild.forTests != true) emptyList() else null,
        ) else null
    val recent = recentProjection?.let { projection ->
        kotlinx.coroutines.flow.combine(recentlyPlayed.state, projection) { local, checked -> checked ?: local }
            .stateIn(CoroutineScope(scope.coroutineContext + Dispatchers.Default), SharingStarted.Eagerly, recentlyPlayed.state.value)
    } ?: recentlyPlayed.state

    /** Every play that counted, and when, for "Your stats" and the mixes (Windows'
     *  `plays.log`; see [org.medianexus.music.store.PlayLog]). */
    val playLog = org.medianexus.music.store.PlayLog(File(account.dirs.data, "plays.log"), io, note = wiring?.note ?: {})

    /** Recently played and the log of plays have been read from the phone for this account:
     *  until then they are not shared with other devices, nor theirs taken in (see [step]). */
    private val historyRead = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Sharing between devices is switched on, and the server may be asked now. */
    private fun mayShare(): Boolean {
        if (sharingProfile?.mayScheduleLegacy == false || !settings.value.sync ||
            !account.ownsSharedRecord || reach.value.offline || closed) return false
        // Turning sharing on for an old profile must not start its legacy workers
        // against a Nexus server that has not offered sharing for this account.
        val nexus = wiring?.sharing?.nexus ?: return true
        return org.medianexus.music.sync.legacySharingAllowed(
            account.nexusPerson, nexus.sharingSession.value,
            needsLive = BuildConfig.NEXUS_LIVE && org.medianexus.music.sync.InStepBuild.forTests != true,
        )
    }

    /** The account has gone ([close]): nothing more is exchanged for it. */
    @Volatile private var closed = false

    private val front: StateFlow<Boolean> = wiring?.front ?: MutableStateFlow(false)
    private val network: StateFlow<org.medianexus.music.net.NetworkNow>? = wiring?.network

    /** Songs the server has said it doesn't have, so they aren't asked for at every exchange
     *  (a song in another device's history that has since been deleted). */
    private val songsGone = java.util.Collections.synchronizedSet(HashSet<String>())

    /** The songs with these ids, for Recently played as other devices have it: from the
     *  phone's copy of the library where it has them, else asked of the server one by one,
     *  as Windows asks. */
    private suspend fun songsById(ids: List<String>): Map<String, org.medianexus.music.net.Song> = sharingSongs(ids, true, includeDownloads = false)

    /** C48: the account's list of playlists, as held in memory now, has this one (a list a
     *  peer's start named). Never read from disk and never waited for: with no list in memory
     *  the list is unknown, and the start goes on without it (P64 audit, MUST 5). */
    internal fun knowsPlaylist(id: String): Boolean = pages.held(library.playlists())?.any { it.id == id } == true

    internal suspend fun linkedSongs(ids: List<String>): Map<String, org.medianexus.music.net.Song> =
        sharingSongs(ids, online = !reach.value.offline).filterValues { it.radioUrl.isEmpty() }

    private fun knownSharingSongs(ids: List<String>, includeDownloads: Boolean = true): Map<String, org.medianexus.music.net.Song> {
        val found = HashMap<String, org.medianexus.music.net.Song>()
        if (includeDownloads) for (id in ids) catalogue.entry(id)?.song?.let { found[id] = it }
        val wanted = ids.toHashSet()
        copy.state.value?.songs?.let { table ->
            for (i in 0 until table.size) {
                val id = table.id(i)
                if (id in wanted && id !in found) found[id] = table.song(i)
            }
        }
        return found
    }

    private suspend fun sharingSong(id: String): org.medianexus.music.net.Song? {
        if (id in songsGone) return null
        return try {
            api.song(id).takeIf { it.id == id }
        } catch (e: org.medianexus.music.net.ApiError.Server) {
            if (e.code == 70L) songsGone += id
            null
        } catch (_: org.medianexus.music.net.ApiError) {
            null
        }
    }

    private suspend fun sharingSongs(ids: List<String>, online: Boolean, includeDownloads: Boolean = true): Map<String, org.medianexus.music.net.Song> {
        val found = knownSharingSongs(ids, includeDownloads)
        if (!online) return found
        val resolved = found.toMutableMap()
        for (id in ids) if (id !in resolved) sharingSong(id)?.let { resolved[id] = it }
        return resolved
    }

    /** This phone's side of what is shared between devices (see [step]). None in a build
     *  where keeping in step doesn't exist ([org.medianexus.music.sync.InStepBuild]). */
    private val shared: org.medianexus.music.sync.PhoneShared? = wiring?.settingsStore?.takeIf { org.medianexus.music.sync.InStepBuild.on }?.let { store ->
        org.medianexus.music.sync.PhoneShared(
            store, account.key, account.username, added, recentlyPlayed, playLog,
            read = { historyRead.isCompleted },
            playlists = { pages.kept(library.playlists())?.mapTo(HashSet()) { it.id } },
            songs = ::songsById,
            // The record as this version first finds it, kept before its first write: with
            // the account's own data, so there is one for each account, and named for the
            // version, so there is one for each version that writes.
            keptFirst = File(account.dirs.data, "shared-record-kept-${org.medianexus.music.BuildConfig.VERSION_NAME}.json"),
            note = wiring?.note ?: {},
        )
    }

    /**
     * Keeping in step with the person's other devices (Windows' src/sync.rs): the pins, each
     * list's shuffle and sort, the theme, when songs were added to playlists, Recently played
     * and the latest plays, kept as text in the comment of a playlist on the server. Null
     * where nothing is shared: in a build where it doesn't exist
     * ([org.medianexus.music.sync.InStepBuild], this one), and in tests of other things.
     * Null, nothing starts an exchange or schedules a look for one.
     *
     * The record is written by the account's client directly, beside the playlists' own way
     * of changing a playlist ([playlists]) and not through it: that way is for what the
     * person does to a playlist (it waits its turn behind their other changes, is shown on
     * the page, is refused with words, and is sent once and never again), and none of that
     * is wanted here. This write is the app's own, of the whole value, and safe to make
     * again: if it gets no answer, the next exchange reads what the server has and writes
     * only if it still adds something.
     */
    val step: org.medianexus.music.sync.InStep? = shared?.let { phone ->
        org.medianexus.music.sync.InStep(
            object : org.medianexus.music.sync.StepServer {
                override suspend fun playlists() = api.playlistsStated()
                override suspend fun playlist(id: String) = api.playlistStated(id)
                // Made once: a request sent twice would make two.
                override suspend fun create(name: String) = api.once().createPlaylist(name, emptyList()).id
                override suspend fun setComment(id: String, comment: String) = api.setPlaylistComment(id, comment)
            },
            // (Asked again before each request that changes the server: still this account,
            // not let go, with sharing on.)
            // And not while this account's Recently played is on the phone and can't be
            // read: what is in memory then is not its history, and an exchange would publish
            // the little there is and call itself done.
            phone, account.username, account.key, { scope.isActive && mayShare() && !recentlyPlayed.unreadable }, scope, pause = pause, note = wiring?.note ?: {},
            admit = sharingProfile?.let { profile -> profile::admitLegacy },
        )
    }

    /** The play queue shared with the person's other devices through the server's saved
     *  queue, and "Continue here" (see [org.medianexus.music.sync.QueueStep]). Null where
     *  [step] is: the queue is then neither saved on the server nor read from it. */
    val queueStep: org.medianexus.music.sync.QueueStep? = wiring?.settingsStore?.takeIf { org.medianexus.music.sync.InStepBuild.on }?.let { store ->
        org.medianexus.music.sync.QueueStep(
            save = { device, upload -> api.savePlayQueue(device, upload.ids, upload.current, upload.position) },
            saved = { api.playQueueTimed() },
            deviceId = {
                // A made-up name for this device, made the first time it is wanted.
                if (store.value.deviceId.isEmpty()) store.update { if (it.deviceId.isEmpty()) it.copy(deviceId = org.medianexus.music.sync.newDeviceId()) else it }
                store.value.deviceId
            },
            account = account.key,
            // (Not while this phone's clock is wrong: a queue saved then would be told to
            // other devices as changed at a time that never was.)
            may = { scope.isActive && mayShare() && step?.clockIs?.value != org.medianexus.music.sync.InStep.ClockIs.WRONG }, on = { settings.value.sync && sharingProfile?.mayScheduleLegacy != false }, standing = { settings.value.syncOffs }, scope = scope, pause = pause, note = wiring?.note ?: {},
            admit = sharingProfile?.let { profile -> profile::admitLegacy },
        )
    }

    private val requestsPagesDelegate = lazy {
        val router = wiring?.requests ?: return@lazy null
        val underWay = org.medianexus.music.ui.requests.UnderWay.of(this)
        val changes = org.medianexus.music.ui.requests.AskedChanges.of(this)
        org.medianexus.music.requests.RequestsPages(
            router, account.nexusPerson, org.medianexus.music.core.CoreHttp.originOf(account.server), scope, account.dirs.data,
            library = copy.state.filterNotNull().filter { it.complete }.map { snapshot ->
                org.medianexus.music.core.LibraryLists(
                    albums = snapshot.albums.map { org.medianexus.music.core.LibraryAlbum(it.id, it.name, it.artistLabel, it.coverArt) },
                    songs = List(snapshot.songs.size) { listOf(snapshot.songs.title(it), snapshot.songs.artistLabel(it)) },
                    artists = snapshot.artists.map { it.name },
                )
            },
            played = {
                val songs = copy.state.value?.songs
                if (songs == null) emptyList() else List(songs.size) {
                    org.medianexus.music.core.Core.Played(songs.artistId(it), songs.artistLabel(it), songs.playCount(it))
                }
            },
            similar = api::similarOutside,
            note = wiring.note,
            underWayGoing = underWay.going,
            ownAlbumsNow = { under -> underWay.sending.value.values.filter { it.connection == under }.mapTo(hashSetOf()) { it.album } },
            onAlbumRequested = { album, under -> changes.requested(album, under) },
            onAlbumUnrequested = { album, under -> changes.unrequested(album, under) },
        )
    }

    internal fun requestsReachable() = wiring?.requests?.forPerson(account.nexusPerson) != null

    val requestsPages get() = requestsPagesDelegate.value

    private var lookedAt = 0L

    /** Picks up whatever other devices have changed, and passes on what changed here
     *  (Windows' `look_elsewhere`): the shared record, then the saved queue. `queue` false:
     *  the record alone (see [queueDue]). */
    suspend fun look(queue: Boolean = true) {
        if (!mayShare()) return
        synchronized(this) { lookedAt = System.currentTimeMillis() }
        // (Not while a change made here is settling: its own exchange is seconds away and
        // reads as this would. A look that came round first would pass on half a burst of
        // changes, which the settling is there to send as one.)
        if (step?.settling() != true) step?.exchange()
        if (queue) queueStep?.check()
    }

    /** The account's mixes of its own, made to rules (Windows' `rule_mixes`). */
    val ruleMixes = org.medianexus.music.store.RuleMixes(File(account.dirs.data, "rule-mixes.json"), io)

    /** The "Made for you" mixes, kept up to date off the main thread (see [org.medianexus.music.library.MixBook]). */
    val mixes = org.medianexus.music.library.MixBook(
        scope, copy.state, likes.liked, likes.known, recent, ruleMixes.state,
        took = { mixes, songs, millis -> if (org.medianexus.music.BuildConfig.DEBUG) android.util.Log.d("NexusMixes", "$mixes mixes from $songs songs in ${"%.1f".format(millis)} ms") },
    )

    /**
     * When each of a list's songs was added to it, in seconds (0 where that isn't known), for
     * "Date added" (Windows' `added_dates`): a playlist's own notes, else the day the song
     * joined the library, the nearest thing the server knows; Liked songs, when each was
     * liked; the Songs page, the day each joined the library.
     */
    fun addedDates(key: String, songs: List<org.medianexus.music.net.Song>): LongArray =
        org.medianexus.music.library.ListOrder.dates(key, songs) { id, list -> added.dates(id, list) }

    /** The files the play queue is saved in, with the account's own data. What the player
     *  does with them belongs to the playback service, each time one is made (`KeptQueue`):
     *  nothing here remembers whether a saved queue has been put back. */
    val queueFiles = QueueFiles.of(account.dirs.data)

    private val sharing = wiring?.sharing
    private val recordSync = sharing?.let { side ->
        val profile = sharingProfile ?: return@let null
        val store = wiring?.settingsStore ?: return@let null
        org.medianexus.music.sync.NexusRecord(account, profile, store, added, side.nexus, scope,
            current = { !closed && side.current() }, note = wiring?.note ?: {})
    }
    private val recentSync = sharing?.let { side ->
        val record = recordSync ?: return@let null
        val projection = recentProjection ?: return@let null
        org.medianexus.music.sync.NexusRecent(
            record, side.recording, recentlyPlayed, { knownSharingSongs(it) }, ::sharingSong, account.nexusPerson,
            historyLife = org.medianexus.music.sync.HistoryLife(
                File(account.dirs.data, "history.life"),
                initiallyEmpty = account.dirs.data.list()?.none { it.startsWith("history.json") || it.startsWith("plays.log") } == true,
                erase = ::eraseLocalHistory,
            ),
            currentScope = { side.nexus.appSession.value?.scope },
            checkedAllowed = { side.nexus.sharingSession.value?.scope?.let(record::turn) != null },
            publish = { projection.value = it },
        )
    }
    internal val sharingQueue = sharing?.let { side ->
        if (!BuildConfig.NEXUS_LIVE || recordSync == null || sharingProfile == null || queueStep == null) return@let null
        org.medianexus.music.sync.NexusQueue(
            recordSync, sharingProfile, queueStep, side.nexus, scope, queueFiles, side.saver, { ids, online -> sharingSongs(ids, online) },
            playable = { song -> !reach.value.offline || availability.plays(song) },
            sharingGeneration = { settings.value.syncOffs },
            enabled = { !closed && side.current() && settings.value.sync && !sharingProfile.blocked.value },
            mayPublish = side.mayPublish,
        )
    }

    internal enum class SharingMode { LEGACY, NEXUS, OFFLINE, BUILD, HELLO, UNAVAILABLE, BLOCKED }
    internal val sharingMode = MutableStateFlow(SharingMode.LEGACY)
    internal val sharingRecordNotice get() = recordSync?.notice

    internal fun sharingEnabled(scope: org.medianexus.music.nexus.AppScope): Boolean = recordSync?.active(scope) == true

    internal fun sharingWaiting(scope: org.medianexus.music.nexus.AppScope): Boolean =
        !closed && sharingProfile?.cutOver == true && !sharingProfile.blocked.value && settings.value.sync &&
            sharing?.let { side ->
                side.current() && side.nexus.sharingSession.value?.let { it.scope == scope && it.person == account.nexusPerson } == true
            } == true &&
            (recordSync?.hasWaiting?.value == true || sharingQueue?.hasWaiting?.value == true)

    internal suspend fun chooseShared(did: org.medianexus.music.sync.Chosen.Did): Boolean = recordSync?.choose(did) == true

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun fetchSharing(fetch: org.medianexus.music.nexus.SharingFetch): Boolean {
        val side = sharing ?: return false
        if (!sharingEnabled(fetch.scope)) return false
        scope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            var cursor: kotlinx.serialization.json.JsonPrimitive? = null
            try {
                cursor = when (fetch.kind) {
                    "record" -> recordSync?.fetch(fetch)
                    "queue" -> sharingQueue?.fetch(fetch)
                    "recent" -> recentSync?.fetch(fetch.scope)
                    else -> null
                }
            } finally {
                side.nexus.sharingFetched(fetch, cursor)
            }
        }
        return true
    }

    /** Recent can read as soon as the incoming login is usable, while record cutover settles. */
    private fun watchRecent() {
        val side = sharing ?: return
        val record = recordSync ?: return
        val recent = recentSync ?: return
        if (!BuildConfig.NEXUS_LIVE) return
        scope.launch(Dispatchers.IO) {
            side.nexus.appSession.map { it?.scope }.distinctUntilChanged().collect { scope ->
                if (scope != null && recent.scopeChanged(scope)) recent.refreshLocal()
            }
        }
        scope.launch(Dispatchers.IO) {
            var checked: org.medianexus.music.nexus.AppScope? = null
            combine(
                side.nexus.sharingSession, front, settings.map { it.sync }.distinctUntilChanged(),
            ) { turn, visible, on ->
                turn?.scope?.takeIf { visible && on && record.turn(it) != null }
            }.distinctUntilChanged().collectLatest { choice ->
                if (choice != null && choice != checked && recent.fetch(choice) != null) checked = choice
            }
        }
    }

    /** A done delete's history cleared here; false if it could not be (P80 closing round C1:
     *  said on its own). Not this account's, or closed: nothing to clear here. */
    internal suspend fun clearRecentlyPlayed(now: org.medianexus.music.nexus.AppScope): Boolean {
        if (closed || now.person != account.nexusPerson) return true
        eraseFailed = false
        if (BuildConfig.NEXUS_LIVE && recentSync != null) recentSync.scopeChanged(now, confirmed = true)
        else if (!eraseLocalHistory()) return false
        return !eraseFailed
    }

    /** Whether the last erase of the local history files failed (the live path erases through
     *  its life label, which asks for it only when the life moved). */
    @Volatile private var eraseFailed = false

    private suspend fun eraseLocalHistory(): Boolean {
        val history = recentlyPlayed.erase()
        val log = playLog.erase()
        return (history && log).also { if (!it) eraseFailed = true }
    }

    private fun watchSharing() {
        val side = sharing ?: return
        val profile = sharingProfile ?: return
        val record = recordSync ?: return
        val queue = sharingQueue
        if (queue != null) scope.launch {
            combine(record.hasWaiting, queue.hasWaiting, profile.blocked) { record, queue, blocked ->
                !blocked && (record || queue)
            }.distinctUntilChanged().collect { side.nexus.sharingWaitingChanged() }
        }
        scope.launch(Dispatchers.IO) {
            profile.open()
            val attempts = org.medianexus.music.sync.SharingAttempts()
            side.nexus.sharingSession.combine(
                settings.map { Triple(it.sync, it.syncOffs, it.offline) }.distinctUntilChanged(),
            ) { turn, setting -> turn to setting }.collect { (turn, setting) ->
                val (on, offs, offline) = setting
                val scopeNow = turn?.scope
                sharingQueue?.scopeChanged(scopeNow.takeUnless { turn?.app?.verified == true && !turn.capable })
                if (BuildConfig.NEXUS_LIVE && on && turn != null && sharingQueue != null) {
                    if (attempts.changed(turn, on, offs, offline)) record.working {
                        record.start(turn, resumedLegacy = { step?.shareSoon() }) { step?.drain(); queueStep?.drain() }
                    }
                } else {
                    attempts.changed(null, on, offs, offline)
                }
                sharingMode.value = when {
                    !BuildConfig.NEXUS_LIVE -> SharingMode.BUILD
                    offline -> SharingMode.OFFLINE
                    !on -> SharingMode.NEXUS
                    turn?.app?.verified != true -> SharingMode.HELLO
                    !turn.capable -> SharingMode.UNAVAILABLE
                    !profile.cutOver -> SharingMode.LEGACY
                    else -> SharingMode.NEXUS
                }
                if (profile.cutOver) {
                    record.refreshNotice()
                    record.changed()
                    recentSync?.refreshLocal()
                    sharingQueue?.changed()
                    side.nexus.liveUseChanged()
                }
            }
        }
    }

    /** Where kept songs go, shared between playback and Storage. */
    val keptSongsDir = File(account.dirs.cache, "songs")

    /** Which kept songs are kept whole (see [KeptIndex]): beside them, not inside. */
    val keptIndex = KeptIndex(File(account.dirs.cache, "kept.json"), scope, io)

    internal val keptSongs = wiring?.cacheDatabase?.let { database ->
        org.medianexus.music.store.KeptSongs(
            keptSongsDir, database,
            limitBytes = { settings.value.cacheLimitMb * 1024L * 1024L },
            opened = { cache -> keptIndex.reconcile(org.medianexus.music.store.WholeMark.wholeKeys(cache)) { key ->
                org.medianexus.music.net.Song(id = org.medianexus.music.playback.PlaybackService.songIdOfKey(key))
            } },
            removed = keptIndex::gone,
        )
    }

    internal suspend fun browsingCacheBytes(): Long? {
        val pages = pages.bytes() ?: return null
        return covers.bytes()?.let { pages + it }
    }

    internal suspend fun clearBrowsingCache(): Boolean {
        val pagesCleared = pages.clearPages()
        return covers.clearCovers() && pagesCleared
    }

    /** Each kept song's cover, kept with it (P36). */
    val keptCovers = org.medianexus.music.store.KeptCovers(keptIndex, covers, scope)

    /** What is downloaded: the songs, the lists downloaded whole, the failures. */
    val catalogue = Catalogue(downloadsDir, note = wiring?.note ?: {}).also { catalogue ->
        // The download's own completion: when it took effect, under this account.
        catalogue.firstAdded = { id -> recap.record(recap.press(), listOf(org.medianexus.music.nexus.RecapAction.Download(true, id))) }
    }

    /** Which songs play with the server gone. */
    /** The songs the playback service has found this phone can't play as they are, in its
     *  turn at this account (it puts its own here while it has one: see `PlaybackService`). */
    @Volatile var undecodable: (String) -> Boolean = { false }

    val availability = Availability(
        catalogue, keptIndex, wiring?.quality ?: org.medianexus.music.playback.StreamQuality(settings), keeping = { settings.value.cacheLimitMb > 0 },
        mustConvert = { song -> undecodable(song.id) || catalogue.convertsFor(song.id, song.size) },
    )

    /** Lyrics kept on the phone, fetched ahead, and kept with the downloads (see LyricsBook). */
    val lyrics = org.medianexus.music.lyrics.LyricsBook(File(account.dirs.cache, "lyrics"), File(account.dirs.data, "lyrics"), { api.lyrics(it) }, scope, io,
        offline = { reach.value.offline }, isDownloaded = catalogue::has)

    /** The account's downloads; null where nothing of Android is to hand (tests). */
    val downloads: Downloads? = wiring?.downloads?.invoke(this)

    init {
        library.likedShown = likes::songsOf
        library.playlistShown = playlists::fetched
        likes.load()
        keepingUp.start()
        // Cold start may restore a screen that never asks for RequestsPages. Only
        // wake that lazy owner for this account's saved work, never just to poll.
        wiring?.requests?.let { router ->
            scope.launch(Dispatchers.IO) {
                router.liveEndpoint.filterNotNull().first { endpoint ->
                    endpoint.scope.person == account.nexusPerson &&
                        org.medianexus.music.requests.hasSavedBatch(account.dirs.data, endpoint.scope)
                }
                if (isActive) requestsPages
            }
        }
        watchRecent()
        watchSharing()
        scope.launch {
            recentlyPlayed.open()
            // With no log yet it starts empty: Recently played is not taken for plays that
            // counted (see PlayLog).
            playLog.open()
            if (recentlyPlayed.unreadable && step != null) {
                (wiring?.note ?: {})("in step: Recently played on this phone couldn't be read, so nothing is exchanged with your other devices for this account until it can be (it is tried again when the app next starts)")
            }
            historyRead.complete(Unit)
            if (BuildConfig.NEXUS_LIVE) recentSync?.refreshLocal()
            // In step with the person's other devices: now (Windows' `start_sync`); when
            // the app's screens come to the front (unless a look was made a moment ago); and
            // every quarter of a minute from then on while they stay there. **The timer
            // itself runs only while the screens are in front**: with them gone, nothing
            // here wakes to find it has nothing to do. In the background what changes here
            // still goes out a few seconds after it does (each song that starts, each play
            // that counts), and nobody is looking at what changed elsewhere.
            if (step != null) {
                look()
                front.collectLatest { inFront ->
                    if (!inFront) return@collectLatest
                    // (Not within ten seconds of the last look. A last look that is in the
                    // future is one made before the phone's clock was put back: that is no
                    // reason to wait, and after a clock that was wrong is exactly when a
                    // look is wanted.)
                    val since = System.currentTimeMillis() - synchronized(this@AccountGraph) { lookedAt }
                    if (since < 0 || since >= LOOK_FLOOR_MILLIS) look()
                    // The record is a few small requests, and is looked at every time. The
                    // saved queue is not small (the server sends every song of it in full),
                    // so it is looked at as often only where that costs nobody anything:
                    // see [queueDue].
                    var sinceQueue = 0L
                    while (true) {
                        pause(org.medianexus.music.sync.InStep.LOOK_MILLIS)
                        sinceQueue += org.medianexus.music.sync.InStep.LOOK_MILLIS
                        val queue = queueDue(sinceQueue, unmetered = network?.value?.unmetered != false, playing = queueStep?.playingHere() == true)
                        if (queue) sinceQueue = 0
                        look(queue)
                    }
                }
            }
        }
        if (step != null) {
            // Something shared changed here: passed on once things have settled. (What an
            // exchange itself brought in is not a change made here.)
            added.changedHere = {
                if (sharingProfile?.capturesDates == true) recordSync?.changed() else step.shareSoon()
            }
            recentlyPlayed.changedHere = {
                if (BuildConfig.NEXUS_LIVE && recentSync != null) scope.launch(Dispatchers.IO) {
                    kotlinx.coroutines.delay(350)
                    recentSync.refreshLocal()
                }
                if (sharingProfile?.cutOver != true) step.shareSoon()
            }
            scope.launch {
                // (The shared core's choices as the settings hold them: when they are not as
                // the last exchange left them, the person has changed something here.)
                settings.map { if (org.medianexus.music.sync.Belongs.ready(it, account.key)) it.choices else null }
                    .distinctUntilChanged().drop(1)
                    .collect { now -> if (now != null && now != shared?.settled) step.shareSoon() }
            }
            // The server back, or sharing switched on: a look at once. Switched off, what
            // another device was playing is no longer offered.
            scope.launch {
                kotlinx.coroutines.flow.combine(reach.map { it.offline }, settings.map { it.sync }) { offline, on -> !offline && on }
                    .distinctUntilChanged().drop(1)
                    .collect { may -> if (may) { if (historyRead.isCompleted) launch { look() } } else if (!settings.value.sync) queueStep?.forget() }
            }
        }
        scope.launch { ruleMixes.open() }
        // Every copy of a playlist read from the server (or the phone) is looked at, so a song
        // that turns up in it later can be dated (Windows' `observe_playlist`).
        scope.launch {
            pages.changes.collect { (key, value) ->
                // (Noticed, for this phone's own "Date added"; not put on record for other
                // devices: see Added.sawCopy.)
                if (key.startsWith("playlist:") && value is org.medianexus.music.net.Playlist) {
                    added.sawCopy(key.removePrefix("playlist:"), value.songs, System.currentTimeMillis() / 1000)
                }
            }
        }
        // Every page from the server says how often its songs have been played, and how
        // they are rated, now: newer than the copy of the library a song may be shown from.
        // (When each was asked for: the later reading wins; and a newer copy of the library
        // is newer than what was read before it.)
        scope.launch { pages.heard.collect { freshest.sawPage(it.value, it.askedAt) } }
        scope.launch { copy.state.collect { snap -> snap?.let { freshest.copyArrived(it.stamp.fetched * 1000) } } }
        // Covers past their limit go, oldest first, once a start: it reads the whole folder.
        scope.launch { covers.trim() }
        // Changes held from an earlier run are read at once (they are part of what is liked,
        // and of what wants to know whether the server is there), and go as soon as the
        // server can be asked: now, and
        // whenever the app stops being offline (the server back, or offline mode switched off
        // by hand, which starts the sender just as the server returning does).
        // A downloaded song has its lyrics with no signal: fetched as it arrives, and for one
        // already on the phone, when the server can next be asked (as sparingly as downloads:
        // with Wi-Fi only on, on Wi-Fi).
        downloads?.let { engine ->
            scope.launch {
                val connection = combine(
                    reach.map { it.offline }.distinctUntilChanged(),
                    wiring?.network ?: kotlinx.coroutines.flow.flowOf(null),
                    settings.map { it.downloadWifiOnly }.distinctUntilChanged(),
                ) { offline, network, wifiOnly -> Triple(offline, network, wifiOnly) }
                val songs = catalogue.state.map { it.lyricsChange to it.ids }.distinctUntilChangedBy { it.first.revision }
                combine(songs, connection) { downloaded, network -> downloaded to network }
                    .collect { (downloaded, network) ->
                        lyrics.downloaded(downloaded.second, downloaded.first, network, busy = {
                            engine.state.value.let { it.busy && it.held == Held.NOTHING }
                        }) {
                            !settings.value.downloadWifiOnly || wiring?.network?.value?.unmetered != false
                        }
                    }
            }
        }
        scope.launch {
            held.open()
            reach.map { it.offline }.distinctUntilChanged().collect { offline -> if (!offline) flush() }
        }
        // The copy of the library: read from the phone at once, then checked with the server
        // (Windows' `load_library`): now, every five minutes while the app is in use (Windows'
        // timer), and whenever the server can be asked again.
        scope.launch {
            copy.open()
            var first = true
            while (true) {
                if (first || inUse()) checkCopy()
                first = false
                kotlinx.coroutines.delay(COPY_CHECK_MILLIS)
            }
        }
        scope.launch {
            reach.map { it.offline }.distinctUntilChanged().drop(1).collect { offline -> if (!offline) launch { checkCopy() } }
        }
        // And once when a music sign-in is accepted after a refusal (Search asks the server until
        // the copy is whole), unless a check is running already.
        scope.launch { api.login.renewals.drop(1).collect { if (!copy.checking) checkCopy() } }
        // A list downloaded whole follows its kept page: its order, and the songs it gains.
        downloads?.let { downloads ->
            scope.launch {
                pages.changes.collect { page ->
                    val (key, value, beganAtNanos) = page
                    val list = catalogue.collection(key) ?: return@collect
                    val (now, songs) = org.medianexus.music.downloads.DownloadedViews.listOf(key, value, list) ?: return@collect
                    kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                        downloads.follow(now, songs, beganAtNanos) { pages.isCurrent(page) }
                    }
                }
            }
        }
    }

    /**
     * Makes a change (a like, a rating, a play): written to the phone, then sent in its turn
     * by the account's one sender (Windows' `submit`, but with no way round the queue).
     * Returns when the server has it or it is safely held for later. The server refusing it
     * (it is there, and said no) is thrown, for whoever asked to say so and put it back; so
     * is a change that could be neither kept nor sent.
     */
    suspend fun submit(change: Pending, written: () -> Unit = {}) {
        freshest.reported(change)
        // Settled when the server has it, or has refused it: what is shown follows the server
        // again. (Held for later, it settles in a later pass, which tells `answered` above.)
        val outcome = try {
            held.submit(change, written)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            freshest.settled(change, taken = false)
            throw e
        }
        if (outcome == org.medianexus.music.store.HeldChanges.Outcome.TAKEN) {
            freshest.settled(change, taken = true)
            if (change is Pending.Star && change.kind.equals("song", ignoreCase = true) && !reach.value.offline) {
                wiring?.onLikeSettled?.invoke(change.id)
            }
        }
        recordLike(change)
    }

    private suspend fun send(change: Pending) = when (change) {
        is Pending.Star -> api.setStarred(StarTarget.entries.firstOrNull { it.name.equals(change.kind, ignoreCase = true) } ?: StarTarget.SONG, change.id, change.starred)
        is Pending.Rating -> api.setRating(change.id, change.rating)
        is Pending.Played -> api.scrobbleAt(change.id, change.at)
    }

    /** Sends what is waiting (Windows' `flush_pending`), if the server may be asked. */
    suspend fun flush() {
        val before = held.accepted.value
        val dealtWith = held.flush()
        // Nothing left waiting: the next thing held starts from half a minute again.
        if (held.waiting.value == 0) synchronized(this) { heldPause = HELD_RETRY_MILLIS }
        // What the server now has (likes made offline), or has turned down, is asked for again.
        if (dealtWith > 0 || held.accepted.value != before) likes.refresh()
    }

    /** How many held changes the server has accepted that nobody has yet been told of. */
    private var saidUpTo = held.accepted.value

    /**
     * How many changes that had been held the server has accepted since this was last
     * asked: what "the changes you made offline have been sent" counts. Accepted, not
     * merely dealt with (one the server turned down for good was not sent in any sense the
     * person means); and each counted once, whichever pass sent it and however many things
     * ask for a pass at the same moment (two do, when the server comes back).
     */
    @Synchronized
    fun acceptedToSay(): Int {
        val now = held.accepted.value
        val more = (now - saidUpTo).toInt()
        saidUpTo = now
        return more
    }

    /** Asks whether the copy of the library is out of date, and fetches it if it is. Not
     *  offline; a server that can't be reached is tried again at the next check. */
    private suspend fun checkCopy() {
        if (reach.value.offline) return
        try {
            // A fresh copy: which songs are liked is asked again too, as Windows does (search
            // ranks liked songs first).
            if (copy.check()) likes.refresh()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: org.medianexus.music.net.ApiError) {
            // Out of reach, or refused: what had arrived is kept, and asked for again later.
        } catch (_: java.io.IOException) {
            // The phone's storage wouldn't take a page: tried again at the next check.
        }
    }

    /** Taken by [played] and [close]: the account's going can't come between a play's two
     *  halves. */
    private val going = Any()
    private var gone = false

    /**
     * A play counted (decided by `PlayReporter`): noted in the log of plays, and, if plays are
     * reported (`report`), the server's held change made, **from here, one straight after the
     * other**, so that the account going (signing out) can't come between them: both happen,
     * or, once it has gone, neither. The log's line is written by the log (its closing writes
     * what it holds); the change is put on the disk by the one sender, a write that is not
     * cancelled once begun. (What a kill of the process between the two leaves is accepted:
     * see DESIGN, "The log of plays".) `atMillis` is when it counted.
     */
    fun played(songId: String, atMillis: Long, from: String, report: Boolean) = synchronized(going) {
        if (gone || songId.isEmpty()) return@synchronized
        playLog.add(songId, atMillis / 1000, from)
        // (One of the latest plays the person's other devices are told of: passed on soon,
        // not left for whatever next sets an exchange off.)
        step?.shareSoon()
        if (report) scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { runCatching { submit(Pending.Played(songId, atMillis)) } }
    }

    fun close(): kotlinx.coroutines.Job {
        closed = true
        synchronized(going) { gone = true }
        if (requestsPagesDelegate.isInitialized()) requestsPages?.close()
        downloads?.release()
        keptSongs?.close()
        // Everything it holds written, then the file let go for whoever opens it next.
        val closing = playLog.close()
        keepingUp.close()
        scope.cancel()
        return closing
    }

    private companion object {
        const val MOST_COVER_BYTES = 16L * 1024 * 1024

        /** How often the copy of the library is checked against the server while the app is
         *  in use (Windows' five minutes). */
        const val COPY_CHECK_MILLIS = 5 * 60 * 1000L

        /** How long after the phone refused a write to the held changes, or the server
         *  couldn't be asked for one of them while it was taken to be there, they are tried
         *  again. */
        const val HELD_RETRY_MILLIS = 30_000L
        const val HELD_RETRY_MOST_MILLIS = 30 * 60_000L

        /** The app coming to the front doesn't look at the server again within this long of
         *  the last look. */
        const val LOOK_FLOOR_MILLIS = 10_000L
    }
}

/** How often the server's saved queue is looked at where it is not looked at with
 *  every look: once a minute, as it was before 0.5.1. */
internal const val QUEUE_SPARING_MILLIS = 60_000L

/**
 * Whether a look, made `since` milliseconds after the saved queue was last looked
 * at, looks at it too. With every look (every quarter of a minute) only on a
 * network Android says is not metered, and only while nothing is playing here:
 *
 * - the saved queue is the heavy part of a look: about 120 bytes a song once
 *   squeezed, so 60 KB for a queue of 500, four times a minute, is 15 MB an hour
 *   of mobile data spent on a screen that is merely open;
 * - a phone that is playing keeps its own queue whatever the server holds, and what
 *   another device played is offered for half an hour: nothing there is worth
 *   seconds.
 *
 * Otherwise once a minute, as before. Coming to the front looks at it at once
 * either way.
 */
internal fun queueDue(since: Long, unmetered: Boolean, playing: Boolean): Boolean = since >= QUEUE_SPARING_MILLIS || (unmetered && !playing)
