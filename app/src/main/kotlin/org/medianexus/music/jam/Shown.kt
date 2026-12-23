package org.medianexus.music.jam

import androidx.compose.runtime.Immutable
import java.util.Base64
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/*
 * What the screens show of a Jam this person joins, is in, or was in, and every press they can
 * make: core's `nexus/jam/joined/shown.rs`, field for field (JAM-C1, frozen at 9e6bbcc8). The app
 * paints one `Shown` as it stands and hands presses back; it decides nothing, and nothing on the
 * screen moves by itself after a press (`working` says what is on its way).
 *
 * Titles, artists and names were typed by strangers: they are text, never markup, and never go in
 * a log. Nothing here shows them in `toString`.
 *
 * Written and read as `native/src/jam_guest.rs` does (`JamBridgeTest` holds both to the same two
 * files): each kind by the name in its `@SerialName`.
 */

/** Everything there is to show. */
@Immutable
@Serializable
data class Shown(
    val stage: Stage = Stage.DOOR,
    /** The join page: what its two boxes start with, and what is wrong with either. */
    val door: Door = Door(),
    /** There while, and only while, [stage] is [Stage.IN]. */
    val jam: Jam? = null,
    /** There while, and only while, [stage] is [Stage.OVER]. */
    val ended: Ended? = null,
    /** The last thing to say about what was pressed. It goes by itself after nine seconds. */
    val message: Message? = null,
) {
    override fun toString() = "Shown($stage, ${jam ?: ""}, ${ended?.why ?: ""})"
}

enum class Stage {
    /** In no Jam, and nothing on its way: the join page, whenever it is opened. */
    DOOR,
    /** Join was pressed and there is no answer yet. The own music is not touched. */
    JOINING,
    /** In the Jam, through a lost line too: the player and the queue are the Jam's. The own music
     *  is paused as this begins, and not before. */
    IN,
    /** Out of it: the own player is back, still paused, and `ended` says why. */
    OVER,
}

@Immutable
@Serializable
data class Door(
    val link: String = "",
    val name: String = "",
    val linkWrong: String? = null,
    val nameWrong: String? = null,
    /** Beside Join: what is wrong with neither box. */
    val wrong: String? = null,
    /** "Open in browser" stands beside `wrong`, and opens this address. */
    val browser: String? = null,
) {
    override fun toString() = "Door(..)"
}

/** How it ended, for somebody who was in. */
@Immutable
@Serializable
data class Ended(val why: End, val words: String, val again: Boolean = false, val browser: String? = null) {
    override fun toString() = "Ended($why)"
}

enum class End { LEFT, ENDED, LINK_REPLACED, ENDED_OR_REPLACED, REMOVED, PLACE_GONE, LOST, UNREADABLE }

@Immutable
@Serializable
data class Jam(
    /** The one line that says there is a Jam: "In a Jam · 3 people here", "Reconnecting…". */
    val strip: String,
    val line: Line,
    val steering: Boolean,
    /** What guests may do, as a sentence. */
    val rule: String,
    val me: Name,
    /** "Here now", the host first. */
    val people: List<Person>,
    /** None while nothing plays, and during a station. */
    val song: JamSong?,
    /** What stands in the song's place where there is none. */
    val instead: String,
    val controls: Controls,
    /** What plays next, in order: at most a hundred. */
    val queue: List<Row>,
    /** How many more come after these. */
    val more: Long,
    /** Guests' songs among those more, in order: no place number, and they cannot be dragged. */
    val later: List<Row>,
    /** What was pressed and has no answer yet: "Skipping…". Empty: nothing. */
    val working: String,
    /** "2 of your 5 songs waiting.", or why no more can be added. */
    val room: String,
    val find: Find,
    /** The last song pressed on one of the person's own pages ([Press.Own]). */
    val own: Own? = null,
) {
    override fun toString() = "Jam($line, steering=$steering)"
}

enum class Line {
    STEADY,
    /** What is shown is the last there was: dim it. Nothing can be pressed but Leave. */
    RECONNECTING,
    /** The line is there and the host's player is not. Nothing can be pressed but Leave. */
    HOST_AWAY,
}

/** A name in two parts: the number that tells one Sam from another is never cut off with the end
 *  of a long name. */
@Immutable
@Serializable
data class Name(val start: String, val number: String = "") {
    val whole: String get() = start + number
    override fun toString() = "Name(..)"
}

@Immutable
@Serializable
sealed interface Person {
    @Serializable @SerialName("host") data object Host : Person
    @Serializable @SerialName("you") data class You(val name: Name) : Person
    @Serializable @SerialName("guest") data class Guest(val name: Name) : Person
}

/** Whose request a song is: "Picked by …". */
@Immutable
@Serializable
sealed interface By {
    @Serializable @SerialName("you") data object You : By
    @Serializable @SerialName("gone") data object Gone : By
    @Serializable @SerialName("guest") data class Guest(val name: Name) : By
}

/** A song, or an entry of the queue, as the Jam names it: opaque. Kept for as long as the finger,
 *  drag or menu it belongs to, and never longer; core answers for one that has gone meanwhile. */
@Serializable
@JvmInline
value class SongId(val hex: String)

/** A search result, the same. */
@Serializable
@JvmInline
value class Handle(val hex: String)

@Immutable
@Serializable
data class JamSong(
    val song: SongId,
    val title: String,
    val artist: String,
    /** Whose request it was. None: the host's own. */
    val by: By?,
    /** 0: not known, and there is no seek bar. */
    val durationMs: Long,
    val position: Position,
    /** None: not come yet, or there is none. */
    val picture: Picture?,
) {
    override fun toString() = "JamSong(..)"
}

/** The song's picture: 64 by 64, three bytes a dot (red, green, blue), row by row. Two are equal
 *  when their dots are: whether the bridge hands the same one over again or a copy of it, nothing
 *  is painted anew. */
@Serializable(PictureInBase64::class)
class Picture(val rgb: ByteArray) {
    private val hash = rgb.contentHashCode()
    override fun equals(other: Any?) =
        this === other || (other is Picture && hash == other.hash && rgb.contentEquals(other.rgb))
    override fun hashCode() = hash
    override fun toString() = "Picture"

    companion object {
        const val SIDE = 64
    }
}

internal object PictureInBase64 : KSerializer<Picture> {
    override val descriptor = PrimitiveSerialDescriptor("Picture", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Picture) = encoder.encodeString(Base64.getEncoder().withoutPadding().encodeToString(value.rgb))
    override fun deserialize(decoder: Decoder) = Picture(Base64.getDecoder().decode(decoder.decodeString()))
}

/** Where the song is, kept so that the view is the same from one second to the next: the app
 *  counts on by itself. */
@Immutable
@Serializable
data class Position(val ms: Long = 0, val at: Long = 0, val runs: Boolean = false) {
    /** Where it is now. Never past the end, where the length is known. */
    fun now(now: Long, durationMs: Long): Long {
        val on = if (runs) (now - at).coerceAtLeast(0) else 0
        return (ms + on).coerceAtMost(if (durationMs == 0L) Long.MAX_VALUE else durationMs)
    }
}

/** How a control stands. A press on a [GREY] one is still handed over, and `message` says why it
 *  does nothing. */
enum class Can { HIDDEN, GREY, YES }

@Immutable
@Serializable
data class Controls(
    val playPause: Can,
    /** Which of the two the button is: true, Pause. */
    val sounding: Boolean,
    val skip: Can,
    val back: Can,
    /** [Can.GREY]: the bar shows the position and cannot be moved. [Can.HIDDEN]: no bar. */
    val seek: Can,
    val shuffle: Can,
    val shuffleOn: Boolean,
    val repeat: Can,
    /** [org.medianexus.music.playback.Repeat]'s numbers. */
    val repeatIs: Int,
    val clear: Can,
    /** On every row: a tap plays it now, and Remove (but see [Row.takeBack]). On the rows of
     *  `queue` a drag moves it. */
    val rows: Can,
    val add: Can,
    /** "Play next" and "Play now". With this hidden a tap on a result adds it. */
    val next: Can,
)

@Immutable
@Serializable
data class Row(
    val entry: SongId,
    val title: String,
    val artist: String,
    val by: By?,
    /** "Take back", on one's own: there in place of Remove wherever it is not [Can.HIDDEN]. */
    val takeBack: Can = Can.HIDDEN,
    /** It is on its way out: "Taking back…". */
    val going: Boolean = false,
) {
    override fun toString() = "Row(..)"
}

@Immutable
@Serializable
data class Find(
    /** What the box holds, as typed. Written into it when the box is made, and after that only
     *  when `set` rises. */
    val text: String = "",
    /** Rises when the machine itself puts `text` in the box. */
    val set: Long = 0,
    /** "Searching…", "No song like that here." and so on; empty: nothing to say. */
    val note: String = "",
    /** "Try again" stands beside the note: [Press.SearchAgain]. */
    val again: Boolean = false,
    val results: List<Found> = emptyList(),
) {
    override fun toString() = "Find(..)"
}

@Immutable
@Serializable
data class Found(val handle: Handle, val title: String, val artist: String, val stands: Stands = Stands.READY) {
    override fun toString() = "Found($stands)"
}

enum class Stands {
    READY,
    /** "Adding…": nothing more of this row can be pressed until it is answered. */
    ADDING,
    /** "Added". A tap plays it now where that may be. */
    ADDED,
}

/** What became of the last song pressed on the person's own pages. `n` rises with each. */
@Immutable
@Serializable
data class Own(val n: Long, val looked: Looked)

enum class Looked {
    LOOKING,
    SETTLED,
    /** Open "Find a song", once for each `n`. It can come after [SETTLED] for the same one. */
    OPEN_FIND,
}

/** Something to say, once. `n` rises with each, so that the same words said twice are two. */
@Immutable
@Serializable
data class Message(val n: Long, val words: String) {
    override fun toString() = "Message($n)"
}

/**
 * Every press there is, **only ever from a person**: a sleep timer, a restored session, the car or
 * another device's wish is none of these. The one exception is [Leave], which the app also says
 * when the own music starts here, on signing out, and when offline mode goes on.
 */
@Serializable
sealed interface Press {
    @Serializable @SerialName("join") class Join(val link: String, val name: String) : Press
    @Serializable @SerialName("leave") data object Leave : Press
    @Serializable @SerialName("dismiss") data object Dismiss : Press

    @Serializable @SerialName("play") data object Play : Press
    @Serializable @SerialName("pause") data object Pause : Press
    @Serializable @SerialName("skip") data object Skip : Press
    @Serializable @SerialName("back") data object Back : Press
    /** On release of the bar. `song`: the one shown when the finger went down. */
    @Serializable @SerialName("seek") data class Seek(val song: SongId, val toMs: Long) : Press
    @Serializable @SerialName("shuffle") data class Shuffle(val on: Boolean) : Press
    @Serializable @SerialName("repeat") data class Repeat(val mode: Int) : Press

    @Serializable @SerialName("jump") data class Jump(val entry: SongId) : Press
    /** Behind `after`, or before everything ahead. */
    @Serializable @SerialName("move") data class Move(val entry: SongId, val after: SongId?) : Press
    @Serializable @SerialName("remove") data class Remove(val entry: SongId) : Press
    @Serializable @SerialName("take_back") data class TakeBack(val entry: SongId) : Press
    @Serializable @SerialName("clear") data object Clear : Press

    /** The search box holds this now, at every change of it. */
    @Serializable @SerialName("type") class Type(val text: String) : Press
    @Serializable @SerialName("search") data object Search : Press
    @Serializable @SerialName("search_again") data object SearchAgain : Press
    @Serializable @SerialName("choose") data class Choose(val handle: Handle) : Press
    @Serializable @SerialName("add") data class Add(val handle: Handle, val at: When) : Press
    /** A song on one of the person's own pages. */
    @Serializable @SerialName("own") class Own(val title: String, val artist: String, val at: When) : Press
}

enum class When { LATER, NEXT, NOW }
