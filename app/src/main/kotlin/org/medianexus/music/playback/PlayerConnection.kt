package org.medianexus.music.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import org.medianexus.music.AccountGraph
import org.medianexus.music.Accounts
import org.medianexus.music.R
import org.medianexus.music.jam.JamLink
import org.medianexus.music.jam.JamSide
import org.medianexus.music.jam.JamWord
import org.medianexus.music.jam.Press
import org.medianexus.music.jam.SongId
import org.medianexus.music.jam.When
import org.medianexus.music.nexus.PhoneLink
import org.medianexus.music.net.Song
import org.medianexus.music.store.SettingsStore

/**
 * What's in the queue, as the screens show it: the songs to come, the first `queuedAhead` of
 * which are "Next in queue". `songs` is the next few hundred (as Windows shows 400 rows),
 * not a queue of thousands; `total` is how many are to come in all. `uids` is each song's
 * entry in the queue, by its own number: what a command about that row names it by, so a
 * song ending between the tap and the command can't shift it onto another (and the same
 * song twice is two entries).
 */
@Immutable
data class UpNext(
    val songs: List<Song> = emptyList(),
    val queuedAhead: Int = 0,
    val context: String = "",
    val total: Int = songs.size,
    val uids: List<Long> = List(songs.size) { AppCommands.NONE },
    /** In a jam: who queued each row ("you", a guest's name, or empty). */
    val by: List<String> = emptyList(),
    /** The full manual segment, including entries outside the controller's window. */
    val totalQueuedAhead: Int? = queuedAhead,
    /** Revision and current occurrence from the same local service snapshot. */
    val revision: Long = 0L,
    val currentEntry: Long = AppCommands.NONE,
)

/** The player shown by the control at the tap, with its queue or captured device view. */
@Immutable
internal sealed interface PlayerAim {
    data class Here(val queue: UpNext, val source: String? = null, val song: String? = null) : PlayerAim
    /** `list`: the source list a collection page painted as playing on that player (C48). */
    /** `summary`: the handle of core's summary the surface painted (no view), quoted by the
     *  press as it was when the gesture began (P64 closing round, rule A). */
    data class Host(val device: JsonPrimitive?, val view: Long?, val list: String? = null, val summary: Long? = null) : PlayerAim
    /** `summary`: as for [Host]; in steer mode the press acts only through a Full of that
     *  summary's entry, never as a bare row (P64 second closing round, rule A). */
    data class Steered(val row: Long?, val view: Long?, val list: String? = null, val summary: Long? = null) : PlayerAim
    /** The Jam this person joined, whatever this phone or a device it follows is doing. `song`: the
     *  one shown, which a seek is of. */
    data class Jam(val song: SongId?) : PlayerAim
}

/**
 * Where what's playing came from: the list's route key ("album:<id>"), and the place in that
 * list of the song playing (-1 if it isn't from a list, or isn't known). A row is marked as
 * playing only if it is that place in that list, so the same song elsewhere on the page, or
 * in another list, isn't.
 */
@Immutable
data class PlayingFrom(val source: String = "", val origin: Int = -1, val songId: String = "", val paused: Boolean = false, val hostSong: String = "") {
    /** That row of that list is what's playing: its place, and the song in it too. (A list
     *  refreshed with a song added above can shift the places before the player has heard;
     *  the song keeps the mark from falling on its neighbour meanwhile.) */
    fun isRow(key: String, index: Int, id: String): Boolean = source.isNotEmpty() && source == key && origin == index && songId == id

    /** This list is what's playing (its play button pauses and resumes). */
    fun isList(key: String): Boolean = songId.isNotEmpty() && source.isNotEmpty() && source == key

    /** With another device the host ([hostSong], the song its mini player shows): on the page
     *  of the list it plays from, that song's row, by its id, only when the id is in the list
     *  once (the host's state cannot say which of two places). [placeOf] turns a song's place
     *  in [idAt] into the place the page gives [isRow]. With this phone the host, a queue moved
     *  here with its list ([BY_ID]) is found the same way; one started from a page keeps its place. */
    fun placedOnPage(key: String, size: Int, placeOf: (Int) -> Int = { it }, idAt: (Int) -> String): PlayingFrom {
        val id = hostSong.ifEmpty { songId.takeIf { origin == BY_ID }.orEmpty() }
        if (id.isEmpty() || source != key) return this
        var at = -1
        for (i in 0 until size) if (idAt(i) == id) { if (at >= 0) return copy(origin = -1); at = i }
        return if (at < 0) copy(origin = -1) else copy(origin = placeOf(at), songId = id)
    }

    companion object {
        /** PIN-L: a queue moved here with its list and no places (a take from the host, or a
         *  start by another device): the page finds its row by the song's id, as for a host. */
        const val BY_ID = -2
    }
}

/**
 * Everything the screens need to show and drive playback, and nothing else: it connects to
 * the playback service's session the way the car does, with a `MediaController`, and gives
 * the player's state as `StateFlow`s and its commands as plain calls. There is no other way
 * for a screen to reach the player.
 *
 * Connect with [connect] when the app comes to the front and [release] when it goes; the
 * service carries on playing either way. Commands sent while not connected connect first.
 *
 * The position is a flow of its own, moved four times a second only while playing, so the
 * few things that show it are all that redraw; the rest change only when the player does.
 */
@OptIn(UnstableApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlayerConnection(
    private val context: Context,
    private val accounts: Accounts,
    settings: SettingsStore,
    private val scope: CoroutineScope,
    /** The words for a radio station's format line. */
    private val liveStream: String = "Live stream",
    /** The words for a lost connection: the player says it shortly, for a car's screen. */
    private val lostConnection: String = "Lost the connection to the server.",
    /** What songs are streamed as (the app's one place for it): the format line's, before
     *  the player has opened the song. */
    private val quality: StreamQuality = StreamQuality(settings.state),
    private val screenWords: (String) -> Unit,
) {
    internal var phoneLink: PhoneLink? = null
    /** The Jam this person may be in: while in one, what the screens show is the Jam's. */
    internal var jams = JamSide()

    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val main = Handler(Looper.getMainLooper())

    private val currentSong = MutableStateFlow<Song?>(null)
    private val playingNow = MutableStateFlow(false)
    private val bufferingNow = MutableStateFlow(false)
    private val positionNow = MutableStateFlow(0L)
    private val durationNow = MutableStateFlow(0L)
    private val queueNow = MutableStateFlow(UpNext())
    private val shuffleNow = MutableStateFlow(false)
    private val repeatNow = MutableStateFlow(Repeat.OFF)
    private val errorNow = MutableStateFlow<String?>(null)
    private val previousNow = MutableStateFlow(true)
    private val fromNow = MutableStateFlow(PlayingFrom())
    private val convertedNow = MutableStateFlow(false)

    /** The copy the player is playing a song from: the bit rate it was converted to (0: the
     *  file as it is; -1: not opened yet). */
    private data class Copy(val songId: String = "", val kbps: Int = -1, val entry: Long = -1)

    private val copyNow = MutableStateFlow(Copy())

    private val reportedNow = MutableStateFlow(false)
    private val entryNow = MutableStateFlow(AppCommands.NONE)

    /** A failed or dropped connection is tried again by itself, with a pause between tries,
     *  for as long as the screens want the player. */
    private val again = Reconnect(
        post = { run, delay -> main.postDelayed(run, delay) },
        cancel = { run -> main.removeCallbacks(run) },
        connect = { connect() },
    )

    /** The song playing (or paused on); null with an empty queue. */
    val song: StateFlow<Song?> = currentSong
    /** The queue entry playing, by its own number: the same song twice in a row is two. */
    val entry: StateFlow<Long> = entryNow
    val playing: StateFlow<Boolean> = playingNow
    /** Waiting for the stream. */
    val buffering: StateFlow<Boolean> = bufferingNow
    /** Milliseconds into the song; moves about four times a second while it plays. */
    val position: StateFlow<Long> = positionNow
    /** The song's length in milliseconds, 0 if not known yet. */
    val duration: StateFlow<Long> = durationNow
    val queue: StateFlow<UpNext> = queueNow
    val shuffle: StateFlow<Boolean> = shuffleNow
    /** [Repeat.OFF], [Repeat.ALL] or [Repeat.ONE]. */
    val repeat: StateFlow<Int> = repeatNow
    /** Whether Previous is there to press: the player's own word (it is not on a radio
     *  station with nothing before it in the queue, which has nowhere to go back to). A
     *  button the player would not carry out is shown dimmed, not left looking live. */
    val canPrevious: StateFlow<Boolean> = previousNow
    /** Why the song isn't playing, in words, when something went wrong ("Lost the
     *  connection to the server…", in the service's words). */
    val error: StateFlow<String?> = errorNow
    /** The list what's playing came from, and its place in it. */
    val from: StateFlow<PlayingFrom> = fromNow

    /** The player has said what it's doing since the screens connected. Until then "nothing
     *  playing" means only "not heard yet" (as when the app has just come back after Android
     *  stopped it, and the service hasn't answered). */
    val reported: StateFlow<Boolean> = reportedNow


    /** The songs liked, by ID (as liked here at once, then on the server). */
    val likedSongs: StateFlow<Set<String>> = accounts.state
        .flatMapLatest { account -> account?.likes?.liked ?: flowOf(emptySet()) }
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** Whether the song playing here is liked. (A surface showing another player's song reads
     *  [likedSongs] for that song: P79, X18 fault 4.) */
    val liked: StateFlow<Boolean> = combine(likedSongs, song) { set, song -> song != null && song.id in set }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** What's being played, as the line under the song says it. */
    val format: StateFlow<FormatLine> = combine(
        currentSong, convertedNow, quality.limits,
        // A song played from its download plays as it was saved, whatever the streaming
        // quality is (unless the download needs a fresh copy: then the server's is preferred).
        accounts.state.flatMapLatest { account -> account?.catalogue?.state ?: flowOf(null) },
        copyNow,
    ) { song, converted, cap, downloads, playing ->
        if (song == null) return@combine FormatLine("", false)
        // What the player says it is playing this song from, once it has opened it: a song
        // goes on from the copy it started on, whatever has been downloaded or changed since.
        // (Of this queue entry, where the entry is known: the same song twice in a row is two
        // entries, and the extras can arrive a moment before or after the player's word.)
        val entry = entryNow.value
        if (playing.songId == song.id && playing.kbps >= 0 && (entry == AppCommands.NONE || playing.entry == entry)) return@combine formatLineOf(song, playing.kbps, liveStream)
        // Until then (it is still being made ready), what it would be opened from now.
        val saved = downloads?.songs?.get(song.id)?.takeIf { !it.stale }
        when {
            saved == null -> formatLine(song, cap, converted, liveStream)
            saved.bitrate > 0 -> FormatLine("MP3 · ${saved.bitrate} kbps", false)
            else -> formatLine(song, 0, false, liveStream)
        }
    }.stateIn(scope, SharingStarted.Eagerly, FormatLine("", false))

    private val listener = object : Player.Listener, MediaController.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            // The list of what's to come is rebuilt only when it can have changed.
            val queueToo = events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAYLIST_METADATA_CHANGED)
            read(queueToo)
        }

        override fun onExtrasChanged(controller: MediaController, extras: Bundle) = read(queueToo = true)

        override fun onDisconnected(controller: MediaController) {
            // The service went (the system stopped it): the next command connects again.
            // Everything it said goes with it: a song, a queue or an error left on show
            // would be about a player that isn't there.
            main.removeCallbacks(ticker)
            this@PlayerConnection.controller = null
            future = null
            forget()
            again.lost()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val c = controller ?: return
            positionNow.value = c.currentPosition.coerceAtLeast(0)
            if (c.isPlaying) main.postDelayed(this, TICK_MILLIS)
        }
    }

    fun connect() {
        again.wanted()
        if (future != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val builder = MediaController.Builder(context, token).setListener(listener)
        if (phoneLink?.oneHost == true) builder.setConnectionHints(Bundle().apply {
            putBoolean(AppCommands.SCREEN_TRANSPORT, true)
        })
        val pending = builder.buildAsync()
        future = pending
        pending.addListener({
            val connected = runCatching { pending.get() }.getOrNull()
            if (connected == null) {
                if (future === pending) {
                    future = null
                    again.lost()
                }
                return@addListener
            }
            if (future !== pending) {
                // Released while connecting.
                connected.release()
                return@addListener
            }
            controller = connected
            again.connected()
            connected.addListener(listener)
            read(queueToo = true)
        }, ContextCompat.getMainExecutor(context))
    }

    fun release() {
        again.stop()
        main.removeCallbacks(ticker)
        controller?.removeListener(listener)
        controller = null
        future?.let { MediaController.releaseFuture(it) }
        future = null
        // Kept on show (it is what the player was doing a moment ago, and will be read again
        // on connecting), but no longer the player's word.
        reportedNow.value = false
    }

    /** Clears everything the player reported. */
    private fun forget() {
        currentSong.value = null
        entryNow.value = AppCommands.NONE
        playingNow.value = false
        bufferingNow.value = false
        positionNow.value = 0
        durationNow.value = 0
        queueNow.value = UpNext()
        errorNow.value = null
        fromNow.value = PlayingFrom()
        convertedNow.value = false
        copyNow.value = Copy()
        reportedNow.value = false
    }

    private fun read(queueToo: Boolean) {
        val c = controller ?: return
        val index = c.currentMediaItemIndex
        // A station: what it announces it is playing goes where the artist would.
        val song = c.currentMediaItem?.let(::songOf)?.let { it.takeIf { it.radioUrl.isEmpty() } ?: it.copy(artist = c.mediaMetadata.artist?.toString()?.ifEmpty { null } ?: it.artist) }
        currentSong.value = song
        entryNow.value = (c.currentMediaItem?.localConfiguration?.tag as? QueuePlayer.SongTag)?.uid ?: AppCommands.NONE
        val playing = c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING)
        playingNow.value = playing
        bufferingNow.value = c.playWhenReady && c.playbackState == Player.STATE_BUFFERING
        positionNow.value = c.currentPosition.coerceAtLeast(0)
        durationNow.value = c.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: ((song?.duration ?: 0) * 1000L)
        val extras = c.sessionExtras
        if (queueToo) {
            val ahead = extras.getInt(PlaybackService.EXTRA_QUEUED_AHEAD)
            val items = (index + 1 until c.mediaItemCount).map { c.getMediaItemAt(it) }
            val songs = items.map(::songOf)
            queueNow.value = UpNext(
                songs, ahead.coerceAtMost(songs.size), c.playlistMetadata.title?.toString().orEmpty(),
                total = extras.getInt(PlaybackService.EXTRA_AHEAD, songs.size).coerceAtLeast(songs.size),
                uids = items.map { (it.localConfiguration?.tag as? QueuePlayer.SongTag)?.uid ?: AppCommands.NONE },
                totalQueuedAhead = ahead,
                revision = extras.getLong(PlaybackService.EXTRA_QUEUE_REVISION),
                currentEntry = extras.getLong(PlaybackService.EXTRA_ENTRY, AppCommands.NONE),
            )
        }
        shuffleNow.value = c.shuffleModeEnabled
        previousNow.value = c.currentMediaItem == null || c.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS)
        repeatNow.value = QueuePlayer.ourRepeat(c.repeatMode)
        errorNow.value = c.playerError?.let { error -> if (error.extras.getBoolean(PlaybackService.EXTRA_LOST)) lostConnection else error.message }
        fromNow.value = PlayingFrom(
            source = extras.getString(PlaybackService.EXTRA_SOURCE).orEmpty(),
            origin = extras.getInt(PlaybackService.EXTRA_ORIGIN, -1),
            songId = song?.id.orEmpty(),
            paused = !playing,
        )
        convertedNow.value = extras.getBoolean(PlaybackService.EXTRA_CONVERTED)
        copyNow.value = Copy(extras.getString(PlaybackService.EXTRA_SONG).orEmpty(), extras.getInt(PlaybackService.EXTRA_PLAYING_KBPS, -1), extras.getLong(PlaybackService.EXTRA_ENTRY, -1))
        // Only once the service has put back the saved queue: before that, after Android has
        // stopped the app and it is starting again, it says "nothing" for a moment.
        // And only when the player's word on the song and the extras' agree: the two travel
        // separately, and "settled" can arrive a moment before the song it was settled on.
        reportedNow.value = extras.getBoolean(PlaybackService.EXTRA_SETTLED) && extras.getString(PlaybackService.EXTRA_SONG).orEmpty() == song?.id.orEmpty()
        main.removeCallbacks(ticker)
        if (c.isPlaying) main.postDelayed(ticker, TICK_MILLIS)
    }

    private fun songOf(item: MediaItem): Song =
        (item.localConfiguration?.tag as? QueuePlayer.SongTag)?.song
            ?: Song(id = item.mediaId, title = item.mediaMetadata.title?.toString().orEmpty(), artist = item.mediaMetadata.artist?.toString().orEmpty())

    // ---- Commands -------------------------------------------------------------------------

    /**
     * Plays a list from one of its songs. `context` is what it is, in words ("Slow Rivers");
     * `source` the route key of the page it came from ("album:<id>"), so the list's shuffle
     * is remembered and its playing row marked; a list with a source is the page's whole
     * list, in its order. `shuffle` null plays it as it was last played. `view` is how the
     * list was arranged on the screen the tap was made on (sorted, narrowed to what was
     * typed), and `shown` the rows that arrangement drew (places in `songs`, in the order
     * drawn; null: all of them as they are): the player plays exactly those rows, from the
     * song at `start`. `anyStart`: no song was chosen (the play button).
     */
    fun play(
        songs: List<Song>,
        start: Int,
        context: String,
        source: String = "",
        shuffle: Boolean? = null,
        anyStart: Boolean = false,
        view: org.medianexus.music.library.ListView? = null,
        shown: IntArray? = null,
    ) = play(playArgs(songs, start, context, source, shuffle, anyStart, view, shown))

    /**
     * A song's radio (Windows' `play_radio`): the song now, in order, and songs like it lined
     * up after it by autoplay as soon as it starts, whatever the autoplay setting (see
     * [AutoplayRunner]). The song doesn't wait for the others to be found. `tapped`: the song
     * itself was tapped (Search), not "Start radio": in a Jam it is that song that is asked for.
     */
    fun playRadio(song: Song, context: String, tapped: Boolean = false) =
        play(playArgs(listOf(song), 0, context, Autoplay.RADIO_SOURCE, shuffle = false).apply { putBoolean(TAPPED, tapped) })

    /** Sends a PLAY made by [playArgs] or [pageArgs]. */
    fun play(args: Bundle) {
        jams.joined?.let { return playInJam(it, args) }
        val link = phoneLink
        val target = link?.startTarget()
        if (link != null && target != null) {
            val asked = Choices.take()
            val account = accounts.state.value
            val drawn = Drawn.take(AppCommands.drawnOf(args))
            scope.launch {
                val (rows, start) = rowsOf(args, drawn, account)
                if (!Choices.stands(asked) || accounts.state.value !== account) return@launch
                link.post(PhoneLink.effect("play") {
                    put("row", target)
                    // C48: the list these songs are, by its route key (core keeps it only for a
                    // player that confirmed list identity).
                    args.getString("source")?.takeIf(String::isNotEmpty)?.let { put("list", it) }
                    put("start", start.coerceAtLeast(0))
                    put("context", args.getString("context").orEmpty())
                    put("songs", buildJsonArray {
                        if (start >= 0) rows.forEach { song -> add(JsonPrimitive(song.id.takeIf { song.radioUrl.isEmpty() }.orEmpty())) }
                    })
                })
            }
            return
        }
        playArgsHere(args, tappedAt)
    }

    /** That PLAY on this phone's own player. */
    private fun playArgsHere(args: Bundle, tapped: Long?) {
        // Its place in the order of choices is taken here, at the tap, and goes with it: the
        // service plays it only if nothing has taken a later place by the time it lands. So
        // does the tap's time (a menu's Play: before its lookup, see [afterLookup]).
        args.putLong(AppCommands.PLACE, Choices.take())
        args.putLong(AppCommands.TAPPED_AT, tapped ?: android.os.SystemClock.elapsedRealtime())
        sendPlay(args)
    }

    /** The rows a PLAY asks for as they were drawn, and the place in them of the song chosen (0 for
     *  a list started by its button; -1 if it is not there). */
    private suspend fun rowsOf(args: Bundle, drawn: DrawnList?, account: AccountGraph?): Pair<List<Song>, Int> {
        val list = drawn?.songs ?: if (args.getBoolean("byPage")) {
            account?.library?.keptSongs(args.getString("source").orEmpty()).orEmpty()
        } else AppCommands.songsOf(args)
        val order = drawn?.shown
        val rows = order?.map { list.getOrNull(it) }?.filterNotNull() ?: list
        val chosen = args.getString("startId")?.takeUnless { args.getBoolean("anyStart") } ?: return rows to 0
        val position = args.getInt("start")
        val at = order?.indexOf(position) ?: position
        return rows to if (rows.getOrNull(at)?.id == chosen) at else rows.indexOfFirst { it.id == chosen }
    }

    /**
     * Something of the person's own played while in a Jam. A song they chose is asked of the Jam,
     * by its title and artist: that song only, never the rest of its list. A list started by its
     * button, a station or a song's radio cannot be: they are asked whether to leave the Jam and
     * play it here. (A song tapped in Search starts its radio too, but it is the song they chose.)
     */
    private fun playInJam(joined: JamLink, args: Bundle) {
        val source = args.getString("source").orEmpty()
        if (args.getBoolean("anyStart") || args.getString("startId") == null || source == RADIO_STATIONS ||
            source == Autoplay.RADIO_SOURCE && !args.getBoolean(TAPPED)
        ) {
            jams.askToLeave { playArgsHere(args, null) }
            return
        }
        val asked = Choices.take()
        val account = accounts.state.value
        val drawn = Drawn.take(AppCommands.drawnOf(args))
        scope.launch {
            val (rows, start) = rowsOf(args, drawn, account)
            withContext(Dispatchers.Main.immediate) {
                if (!Choices.stands(asked) || accounts.state.value !== account) return@withContext
                val song = rows.getOrNull(start)
                if (song == null || jams.joined !== joined) screenWords(context.getString(R.string.host_transport_changed))
                else joined.press(Press.Own(song.title, song.artist, When.NOW))
            }
        }
    }

    /**
     * A press on a player or a queue, with a Jam on or painted: `press` hands it to the Jam if its
     * surface showed the Jam and it is still on. Otherwise nothing is done, on no player, and it is
     * said: the surface showed something else. False: no Jam is concerned.
     */
    private fun forJam(aim: PlayerAim?, press: (JamLink, PlayerAim.Jam) -> Unit = { _, _ -> }): Boolean {
        val joined = jams.joined
        if (aim !is PlayerAim.Jam && joined == null) return false
        if (aim is PlayerAim.Jam && joined != null) press(joined, aim)
        else screenWords(context.getString(R.string.host_transport_changed))
        return true
    }

    /** The tap whose lookup's `act` is running now (main thread only): what a PLAY it makes
     *  carries as its tap. */
    private var tappedAt: Long? = null

    /**
     * Does `act` with what `lookup` finds (a collection's songs, which may take a while), on the
     * main thread, where the controller must be called: and only if, by then, nothing has taken
     * a later place in the order of choices than this tap (another choice, a pause, a stop: see
     * [Choices]) and the same account is signed in. Of two taps whose lookups are both out,
     * the later wins, whichever finishes first.
     */
    fun afterLookup(scope: kotlinx.coroutines.CoroutineScope, lookup: suspend () -> List<Song>?, moved: () -> Unit = {}, act: (List<Song>) -> Unit) {
        val asked = Choices.take()
        val tapped = android.os.SystemClock.elapsedRealtime()
        val who = accounts.state.value
        val gate = org.medianexus.music.update.InstallGate.app
        val play = gate.playAsked()
        val preparation = afterLookup(scope, kotlinx.coroutines.Dispatchers.Main.immediate, lookup, stands = { Choices.stands(asked) && accounts.state.value === who }, act = { songs ->
            tappedAt = tapped
            try {
                act(songs)
            } finally {
                tappedAt = null
            }
        }, moved = moved)
        gate.preparingPlay(play) { preparation.isActive }
        preparation.invokeOnCompletion { gate.playSettled(play) }
    }

    /** Queues these songs on the player the menu or row showed. */
    internal fun queueSongs(songs: List<Song>, next: Boolean, aim: PlayerAim, applied: () -> Unit) {
        // (The Jam says itself what became of it: never "Added to queue" at the press.)
        if (forJam(aim) { joined, _ ->
                val song = songs.singleOrNull()
                if (song != null) joined.press(Press.Own(song.title, song.artist, if (next) When.NEXT else When.LATER))
                else if (songs.isNotEmpty()) screenWords(joined.words[JamWord.ONE_AT_A_TIME])
            }
        ) return
        if (aim !is PlayerAim.Here) {
            phoneLink?.queueSongs(songs, next, aim)
            return
        }
        val args = AppCommands.enqueueArgs(songs, next)
        if (editOwn(AppCommands.ENQUEUE, args, aim.queue, applied = applied)) return
        Choices.take()
        send(AppCommands.ENQUEUE, args)
        applied()
    }

    /** Settle one-host routing before looking up a collection. The edit checks the full
     * painted aim after the read, since the player, queue or song can change meanwhile. */
    internal fun findQueueSongs(
        aim: PlayerAim, lookup: suspend () -> List<Song>?, moved: () -> Unit, act: (List<Song>) -> Unit,
    ) {
        val account = accounts.state.value
        val read: () -> Unit = {
            scope.launch(Dispatchers.Main.immediate) {
                if (accounts.state.value !== account) return@launch moved()
                val songs = lookup() ?: return@launch
                if (accounts.state.value === account) act(songs) else moved()
            }
        }
        when (aim) {
            is PlayerAim.Host -> phoneLink?.checkQueueLookup(aim, read)
                ?: screenWords(context.getString(R.string.host_transport_changed))
            is PlayerAim.Here -> phoneLink?.takeIf { it.oneHost }?.checkQueueLookup(aim, read) ?: read()
            is PlayerAim.Steered, is PlayerAim.Jam -> read()
        }
    }

    // Each of these names the queue entry it means by the entry's own number (`UpNext.uids`),
    // as the screen that calls them had it when the person tapped: if a song ends while the
    // command is on its way, it still means the song that was tapped.

    /** Moves the entry `uid` to straight after the entry `after` (null: straight after the
     *  song playing), into "Next in queue" (`queued`) or out of it. */
    fun move(uid: Long, after: Long?, queued: Boolean, painted: UpNext) {
        if (uid == AppCommands.NONE || forJam(null)) return
        // A change to the queue is the person's choice, at the tap (order of choices): a
        // queue from another device that was on its way into the player ("Continue here",
        // or one taken up unasked) gives way to it, and does not replace what was changed.
        val args = Bundle().apply { putLong("uid", uid); putLong("after", after ?: AppCommands.NONE); putBoolean("queued", queued) }
        if (editOwn(AppCommands.MOVE, args, painted)) return
        Choices.take()
        send(AppCommands.MOVE, args)
    }

    /** Takes the entry `uid` out of the queue. */
    fun remove(uid: Long, painted: UpNext) {
        if (uid == AppCommands.NONE || forJam(null)) return
        // (A choice, at the tap: see [move].)
        val args = Bundle().apply { putLong("uid", uid) }
        if (editOwn(AppCommands.REMOVE, args, painted)) return
        Choices.take()
        send(AppCommands.REMOVE, args)
    }

    /** Empties "Next in queue" (`queued`), or the rest of the list after it. */
    fun clear(queued: Boolean, expected: UpNext, changed: (() -> Unit)? = null) {
        if (forJam(null)) return
        val args = Bundle().apply {
            putBoolean("queued", queued)
            putLong(AppCommands.CLEAR_REVISION, expected.revision)
            putLong(AppCommands.CLEAR_ENTRY, expected.currentEntry)
        }
        if (editOwn(AppCommands.CLEAR, args, expected, changed = changed)) return
        Choices.take()
        withController { controller ->
            val sent = controller.sendCustomCommand(AppCommands.CLEAR, args)
            sent.addListener({
                if (runCatching { sent.get().resultCode }.getOrNull() != androidx.media3.session.SessionResult.RESULT_SUCCESS) changed?.invoke()
            }, ContextCompat.getMainExecutor(context))
        }
    }

    /** Plays the entry `uid` now. */
    fun jump(uid: Long, painted: UpNext) {
        if (uid == AppCommands.NONE || forJam(null)) return
        // A choice, at the tap (order of choices): a lookup still out for something older gives way.
        val args = Bundle().apply { putLong("uid", uid) }
        if (editOwn(AppCommands.JUMP, args, painted, reservesStart = true)) return
        Choices.take()
        withReservedPlay { it.sendCustomCommand(AppCommands.JUMP, args) }
    }

    private fun editOwn(
        command: SessionCommand, args: Bundle, painted: UpNext, reservesStart: Boolean = false,
        changed: (() -> Unit)? = null, applied: (() -> Unit)? = null,
    ): Boolean {
        if (phoneLink?.oneHost != true) return false
        AppCommands.aim(args, painted)
        dispatchOwn(command, args, reservesStart, changed, applied)
        return true
    }

    internal fun playPause(aim: PlayerAim, wasPlaying: Boolean, lapsed: (() -> Unit)? = null) {
        if (forJam(aim) { joined, _ -> joined.press(if (wasPlaying) Press.Pause else Press.Play) }) return
        if (aim !is PlayerAim.Here) {
            phoneLink?.control(PhoneLink.press("play", JsonPrimitive(!wasPlaying)), aim, lapsed)
            return
        }
        if (phoneLink?.oneHost == true) {
            controlHere(if (wasPlaying) AppCommands.Control.PAUSE else AppCommands.Control.PLAY, aim)
            return
        }
        // Resuming (or pausing) takes its place at the tap (order of choices): a lookup still
        // out for something chosen before it gives way to it. Arriving, it takes no other.
        Choices.tapPlayPause()
        ownPlayPause(wasPlaying)
    }

    /** One-host mode's offer taken for a tapped song or list: those songs start here, past
     *  the link's routing (core has already made the deliberate start this is). Out of a Jam
     *  first: it means "on this phone". */
    fun playHere(songs: List<Song>, start: Int, context: String) {
        jams.joined?.press(Press.Leave)
        val args = playArgs(songs, start, context)
        args.putLong(AppCommands.PLACE, Choices.take())
        sendPlay(args)
    }

    /** One-host mode's "Play on this phone": this phone's own player starts here, whatever
     *  the screens are showing (the link has already been told it is this person's choice). Out
     *  of a Jam first. */
    fun ownPlay() {
        jams.joined?.press(Press.Leave)
        Choices.tapPlayPause()
        withReservedPlay { c -> if (c.isPlaying) null else dispatchPlay(c) }
    }

    /** This person's Jam has begun: this phone's own player pauses, whatever the screens are
     *  showing, and anything chosen before and still on its way to it gives way (see [Choices]).
     *  The app never starts it again by itself. `done`: the player has done all it was asked up to
     *  here, or could not be reached. */
    fun pauseOwn(done: () -> Unit = {}) {
        Choices.take()
        withController(unavailable = done) {
            if (it.playWhenReady) it.pause()
            // (Media3 hands on what a controller asked of the player once this message of the main
            // thread is over, and a command of the app's own at once: asked now, it would come first.)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                it.sendCustomCommand(AppCommands.PLAY_SENT, Bundle.EMPTY).addListener(done, java.util.concurrent.Executor { run -> run.run() })
            }
        }
    }

    /** Play or pause on this phone's own player, whatever the screens are showing. */
    private fun ownPlayPause(wasPlaying: Boolean) = withReservedPlay { c ->
        if (wasPlaying) {
            c.pause()
            null
        } else {
            dispatchPlay(c)
        }
    }

    /** Keep Media3's cold resumption and collect an acknowledgement after dispatch. */
    private fun dispatchPlay(controller: MediaController): com.google.common.util.concurrent.ListenableFuture<*> {
        if (controller.playerError != null || controller.playbackState == Player.STATE_IDLE) controller.prepare()
        controller.play()
        return controller.sendCustomCommand(AppCommands.PLAY_SENT, Bundle.EMPTY)
    }

    internal fun next(aim: PlayerAim) =
        transport(JsonPrimitive("next"), aim, AppCommands.Control.NEXT, Press.Skip) { withController { it.seekToNext() } }

    internal fun previous(aim: PlayerAim) =
        transport(JsonPrimitive("previous"), aim, AppCommands.Control.PREVIOUS, Press.Back) { withController { it.seekToPrevious() } }

    internal fun seek(positionMs: Long, aim: PlayerAim, songId: String? = null) {
        // (In the Jam's song as it was painted when the finger went down: core knows if it has gone.)
        if (forJam(aim) { joined, at -> at.song?.let { joined.press(Press.Seek(it, positionMs)) } }) return
        val press = PhoneLink.press("seek", JsonPrimitive(positionMs / 1_000.0))
        if (aim !is PlayerAim.Here) {
            phoneLink?.control(press, aim)
        } else if (songId != null || phoneLink?.oneHost == true) {
            controlHere(AppCommands.Control.SEEK, aim, songId) { putLong("position", positionMs) }
        } else seekHere(positionMs)
    }

    private fun seekHere(positionMs: Long) {
        withController {
            it.seekTo(positionMs)
            // The place the player holds, never the place that was asked for.
            positionNow.value = it.currentPosition.coerceAtLeast(0)
        }
    }

    internal fun setShuffle(on: Boolean, aim: PlayerAim, lapsed: (() -> Unit)? = null) {
        if (forJam(aim) { joined, _ -> joined.press(Press.Shuffle(on)) }) return
        if (aim !is PlayerAim.Here) {
            phoneLink?.control(JsonPrimitive("shuffle"), aim, lapsed)
        } else if (phoneLink?.oneHost == true) {
            controlHere(AppCommands.Control.SHUFFLE, aim) { putBoolean("shuffle", on) }
        } else withController { it.shuffleModeEnabled = on }
    }

    internal fun setRepeat(mode: Int, aim: PlayerAim) {
        if (forJam(aim) { joined, _ -> joined.press(Press.Repeat(mode)) }) return
        if (aim !is PlayerAim.Here) {
            phoneLink?.control(JsonPrimitive("repeat"), aim)
        } else if (phoneLink?.oneHost == true) {
            controlHere(AppCommands.Control.REPEAT, aim) { putInt("repeat", mode) }
        } else withController { it.repeatMode = QueuePlayer.exoRepeat(mode) }
    }

    private fun transport(press: JsonElement, aim: PlayerAim, control: AppCommands.Control, inJam: Press, here: () -> Unit) {
        if (forJam(aim) { joined, _ -> joined.press(inJam) }) return
        if (aim !is PlayerAim.Here) phoneLink?.control(press, aim)
        else if (phoneLink?.oneHost == true) controlHere(control, aim) else here()
    }

    private fun controlHere(control: AppCommands.Control, aim: PlayerAim.Here, song: String? = null, fields: Bundle.() -> Unit = {}) {
        val args = Bundle().apply {
            putString("control", control.name)
            AppCommands.aim(this, aim.queue, song ?: aim.song, aim.source)
            fields()
        }
        dispatchOwn(AppCommands.CONTROL_HERE, args, reservesStart = control == AppCommands.Control.PLAY)
    }

    private fun dispatchOwn(
        command: SessionCommand, args: Bundle, reservesStart: Boolean = false,
        changed: (() -> Unit)? = null, applied: (() -> Unit)? = null,
    ) {
        val failed = changed ?: { screenWords(context.getString(R.string.host_transport_changed)) }
        val dispatch = { controller: MediaController ->
            val sent = controller.sendCustomCommand(command, args)
            sent.addListener({
                val result = runCatching { sent.get() }.getOrNull()
                if (result?.resultCode != androidx.media3.session.SessionResult.RESULT_SUCCESS) {
                    val words = result?.sessionError?.message
                    if (words == null || changed != null) failed() else screenWords(words)
                } else applied?.invoke()
                if (command == AppCommands.CONTROL_HERE) positionNow.value = controller.currentPosition.coerceAtLeast(0)
            }, ContextCompat.getMainExecutor(context))
            sent
        }
        if (reservesStart) withReservedPlay(unavailable = failed, send = dispatch)
        else withController(unavailable = failed) { dispatch(it) }
    }

    /** Off, the whole queue, one song, and round again. */
    internal fun cycleRepeat(aim: PlayerAim, wasRepeat: Int) {
        setRepeat((wasRepeat + 1) % 3, aim)
    }

    /** Likes or unlikes the song playing. */
    internal fun toggleLike(song: Song) {
        accounts.state.value?.likes?.toggle(song)
    }

    /** Likes or unlikes `song`, as the heart pressed showed it. */
    internal fun setLike(song: Song, liked: Boolean) {
        accounts.state.value?.likes?.set(song, liked)
    }

    internal fun linkedControl(press: JsonElement, aim: PlayerAim) {
        if (forJam(aim)) return
        phoneLink?.control(press, aim)
    }

    private fun withController(unavailable: () -> Unit = {}, block: (MediaController) -> Unit) {
        val c = controller
        if (c != null) {
            block(c)
        } else {
            // Not connected yet (the app has just opened, or the service was stopped):
            // connect, then do it.
            connect()
            val connecting = future
            if (connecting == null) unavailable()
            else connecting.addListener({ controller?.let(block) ?: unavailable() }, ContextCompat.getMainExecutor(context))
        }
    }

    private fun sendPlay(args: Bundle) = withReservedPlay { it.sendCustomCommand(AppCommands.PLAY, args) }

    private fun withReservedPlay(unavailable: () -> Unit = {}, send: (MediaController) -> com.google.common.util.concurrent.ListenableFuture<*>?) {
        val gate = org.medianexus.music.update.InstallGate.app
        val play = gate.playAsked()
        val settle = { gate.playSettled(play) }
        try {
            withController(unavailable = { settle(); unavailable() }) { controller ->
                try {
                    val request = send(controller)
                    if (request == null) settle()
                    else {
                        gate.preparingPlay(play) { !request.isDone }
                        request.addListener({ settle() }, java.util.concurrent.Executor { it.run() })
                    }
                } catch (failed: RuntimeException) {
                    settle()
                    throw failed
                }
            }
        } catch (failed: RuntimeException) {
            settle()
            throw failed
        }
    }

    private fun send(command: SessionCommand, args: Bundle) = withController { it.sendCustomCommand(command, args) }

    companion object {
        private const val TICK_MILLIS = 250L
        /** In a PLAY of [playRadio]'s: the song itself was tapped. */
        private const val TAPPED = "songTapped"

        /**
         * A look-up, then `act` with what it found, on `on`: only if `stands` still holds then
         * (nothing chosen since, the same account).
         */
        fun afterLookup(
            scope: kotlinx.coroutines.CoroutineScope,
            on: kotlin.coroutines.CoroutineContext,
            lookup: suspend () -> List<Song>?,
            stands: () -> Boolean,
            act: (List<Song>) -> Unit,
            @Suppress("UNUSED_PARAMETER") moved: () -> Unit = {},
        ) = scope.launch(on) {
            val songs = lookup() ?: return@launch
            if (!stands()) return@launch
            act(songs)
        }

        /**
         * What a PLAY from a screen carries (see [play]). The list itself, as drawn, is left
         * for the player (see [Drawn]), and the command says which it is; besides, as before,
         * a short list's songs, or for a long list that is a page the phone keeps (an album,
         * a playlist, Liked songs), its name: what the player falls back on if the list left
         * for it isn't there (the app's process was started again in between).
         */
        fun playArgs(
            songs: List<Song>,
            start: Int,
            context: String,
            source: String = "",
            shuffle: Boolean? = null,
            anyStart: Boolean = false,
            view: org.medianexus.music.library.ListView? = null,
            shown: IntArray? = null,
        ): Bundle {
            val drawn = DrawnList(songs, shown)
            // A long list named rather than written out: 20,000 songs written here and read
            // back there would hold the main thread for both.
            if (songs.size > AppCommands.MOST_SENT && keptPage(source)) {
                return pageArgs(source, start, songs.getOrNull(start)?.id, context, shuffle, anyStart, view, drawn)
            }
            return Bundle().apply {
                putLong("drawn", Drawn.leave(drawn))
                putString("songs", AppCommands.songsArg(songs))
                putInt("start", start)
                songs.getOrNull(start)?.id?.let { putString("startId", it) }
                putString("context", context)
                putString("source", source)
                putInt("shuffle", when (shuffle) { null -> -1; true -> 1; false -> 0 })
                putBoolean("anyStart", anyStart)
                AppCommands.putView(this, view)
            }
        }

        /**
         * A PLAY of a list the phone keeps, named (`source`) rather than written out, with the
         * list as drawn left for the player (`drawn`). `start` is the place of the song tapped
         * in the list's own order and `startId` that song; `view` how the screen arranged the
         * list (see [play]). For the Songs page, whose 50,000 songs the screen never holds as
         * songs, this is the only way.
         */
        fun pageArgs(
            source: String,
            start: Int,
            startId: String?,
            context: String,
            shuffle: Boolean? = null,
            anyStart: Boolean = false,
            view: org.medianexus.music.library.ListView? = null,
            drawn: DrawnList? = null,
        ): Bundle = Bundle().apply {
            putBoolean("byPage", true)
            drawn?.let { putLong("drawn", Drawn.leave(it)) }
            startId?.let { putString("startId", it) }
            putInt("start", start)
            putString("context", context)
            putString("source", source)
            putInt("shuffle", when (shuffle) { null -> -1; true -> 1; false -> 0 })
            putBoolean("anyStart", anyStart)
            AppCommands.putView(this, view)
        }

        /** Whether a list's route key names a page the library keeps whole (see
         *  `Library.keptSongs`). */
        private fun keptPage(source: String): Boolean =
            source == "liked" || source.startsWith("album:") || source.startsWith("playlist:") || source == org.medianexus.music.library.Library.SONGS ||
                source.startsWith(org.medianexus.music.library.Library.ARTIST_SONGS_PREFIX) ||
                source == org.medianexus.music.downloads.DownloadedViews.SOURCE || source.startsWith("${org.medianexus.music.downloads.DownloadedViews.SOURCE}:")
    }
}

/**
 * When to try connecting to the player again: after a failure or a drop, once after a pause
 * that doubles each time (1, 2, 4, 8, 16 seconds, then every 30), for as long as the screens
 * want the player; a connection that holds starts the count again. Plain Kotlin, with the
 * waiting handed in, so it can be tested on its own.
 */
internal class Reconnect(
    private val post: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val connect: () -> Unit,
) {
    private var wanted = false
    private var tries = 0
    private val attempt = Runnable { if (wanted) connect() }

    /** The screens want the player (they are in front). */
    fun wanted() {
        wanted = true
    }

    fun connected() {
        tries = 0
        cancel(attempt)
    }

    /** It failed to connect, or the connection dropped. */
    fun lost() {
        if (!wanted) return
        cancel(attempt)
        post(attempt, pauseBefore(tries++))
    }

    /** The screens have let the player go: no more tries. */
    fun stop() {
        wanted = false
        tries = 0
        cancel(attempt)
    }

    companion object {
        fun pauseBefore(attempt: Int): Long = (1_000L shl attempt.coerceAtMost(5)).coerceAtMost(30_000L)
    }
}
