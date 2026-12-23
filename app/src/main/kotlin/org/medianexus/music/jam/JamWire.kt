package org.medianexus.music.jam

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * What crosses to core's Jam machine and back (`native/src/jam_guest.rs`), beside [Shown] and
 * [Press]. All of it can hold a link, a name or a title: never write any of it to a log.
 */

/** What the machine says after anything that happened. */
@Serializable
internal class JamAnswer(
    /** The machine's number: whatever is said to an earlier one is said to nobody. */
    val turn: Long,
    /** To be done now, in this order. */
    val todo: List<JamDo>,
    /** When it is to be called next, if nothing happens before. */
    val due: Long?,
    /** Null: what was shown last still stands. */
    val shown: Shown?,
    /** The song's picture is the one last handed over, and is not in [shown]. */
    val samePicture: Boolean,
    /** This phone's own player is to pause now. */
    val pause: Boolean,
)

@Serializable
internal sealed interface JamDo {
    /** `address`: the socket's, as `https`. `most`: the longest message read to its end. */
    @Serializable @SerialName("open")
    class Open(val line: Long, val origin: String, val address: String, val most: Long) : JamDo
    @Serializable @SerialName("send")
    class Send(val line: Long, val text: String) : JamDo
    @Serializable @SerialName("close")
    class Close(val line: Long) : JamDo
}

/** What happened. */
@Serializable
internal sealed interface JamWhat {
    @Serializable @SerialName("press")
    class Pressed(val press: Press) : JamWhat
    @Serializable @SerialName("line")
    class Line(val line: Long, val heard: JamHeard) : JamWhat
    @Serializable @SerialName("sight")
    class Sight(val seen: Boolean) : JamWhat
    @Serializable @SerialName("network")
    class Network(val up: Boolean) : JamWhat
    @Serializable @SerialName("sounds")
    class Sounds(val on: Boolean) : JamWhat
    /** Out at once: another account, or nobody, is next. */
    @Serializable @SerialName("part")
    data object Part : JamWhat
    @Serializable @SerialName("tick")
    data object Tick : JamWhat
}

/** What came of a line: [Refused] or [Closed] last of all, once, and never both. */
@Serializable
internal sealed interface JamHeard {
    @Serializable @SerialName("opened")
    data object Opened : JamHeard
    /** The server answered with this status, and there is no socket. */
    @Serializable @SerialName("refused")
    data class Refused(val status: Int) : JamHeard
    /** A whole text message; empty for one that is no text or is too long. */
    @Serializable @SerialName("message")
    class Message(val text: String) : JamHeard
    @Serializable @SerialName("closed")
    data object Closed : JamHeard
}
