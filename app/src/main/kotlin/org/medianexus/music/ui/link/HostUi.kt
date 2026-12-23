package org.medianexus.music.ui.link

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonPrimitive
import org.medianexus.music.BuildConfig

/**
 * The one switch for one-host linking (design D2 5.6): `-PnexusOneHost=true` at build time.
 * Off by default, and off means test7's screens and behaviour exactly.
 */
internal val oneHost: Boolean get() = BuildConfig.NEXUS_ONE_HOST

/**
 * What the phone's screens read in one-host mode (design D2 3.1). The link fills it from
 * core's `HostView`; the screens decide nothing core has decided. The host's song, place
 * and queue are not here: they stay where a follower's view is today.
 */
@Immutable
data class HostUi(
    val shown: Shown,
    /** The shown host's name and kind, while another device is the host (THERE or HELD). */
    val hostName: String = "",
    val hostPhone: Boolean = false,
    /** Core's device line ("Playing on …"); empty unless another device is the host. */
    val line: String = "",
    /** C48: the followed host's sound in words (Starting…, Buffering…, Playback stalled), shown
     *  after its name; empty when playing, paused, held or unknown. */
    val sound: String = "",
    /** C50: [sound] is core's "Waiting for the device…" for a press still owed its outcome; it
     *  takes one line where the words already are, so nothing moves when it comes or goes. */
    val cue: Boolean = false,
    /** Transport and device line dimmed and not pressable (the host away, or this phone's line down). */
    val dim: Boolean = false,
    /** "Playing on": the host's row when another device is the host. */
    val playingOn: Row? = null,
    /** With nobody the host: "Nothing is playing" and "Music you start plays on this phone." */
    val nothingPlaying: String = "",
    val playsHere: String = "",
    /** "Play on": this phone's own row first (key [HERE]), then the others. */
    val thisPhone: Row = Row(HERE, ""),
    val playOn: List<Row> = emptyList(),
    /** "Not here just now": never tappable. */
    val notHere: List<Row> = emptyList(),
    /** The row whose move or start is under way (a spinner on it), or null. */
    val moving: Long? = null,
    /** Words for the list, shown until replaced: e.g. why a move did not happen. */
    /** A press that did not get through, its words and the offer. */
    val trouble: Trouble? = null,
    /** The muted Settings line when the server has linking off or cannot judge; else empty. */
    val settings: String = "",
    val transportDevice: JsonPrimitive? = null,
    /** PH1: with nobody the host, the device whose music was left here, which "This phone"
     *  takes from (core's `take_from`; not sent while a host is shown). */
    val takeFrom: JsonPrimitive? = null,
    val transportView: Long? = null,
    val heldUntilMs: Long? = null,
    /** The server's word on who plays has come on the line now up, or it is one that gives none.
     *  Until then NOBODY means only that it is not known. */
    val judged: Boolean = false,
) {
    val reconnecting: Boolean get() = shown == Shown.HELD

    /** What "This phone" is aimed at. */
    val takeAim: JsonPrimitive? get() = transportDevice ?: takeFrom

    enum class Shown { NOBODY, HERE, THERE, HELD }

    @Immutable
    data class Row(
        /** The link's handle for the row; [HERE] for this phone. */
        val key: Long,
        val name: String,
        val phone: Boolean = false,
        /** What it is playing, or how long since it was seen. */
        val about: String = "",
        val tappable: Boolean = false,
        /** The update words, for a device on another version. */
        val update: String = "",
    )

    @Immutable
    data class Trouble(
        /** "STUDY-LAPTOP isn't answering." and the like. */
        val words: String,
        /** "Play on this phone", or empty while the host holds the car's lease. */
        val offer: String,
        /** The press the offer belongs to, handed back by [HostLink.takeOffer]. */
        val press: String?,
    )

    companion object {
        const val HERE = -1L
    }
}

/** What the screens send in one-host mode, and where they read [HostUi] from. */
interface HostLink {
    /** Null until the line has said who this device is, and always with the switch off. */
    val host: StateFlow<HostUi?>

    /** [HostUi.HERE] takes from the painted [from]; another row moves or starts music there. */
    fun choose(row: Long, from: JsonPrimitive?)

    /** "Play on this phone" taken, for that press. */
    fun takeOffer(press: String)

    /** The list was opened (a chance to ask the others how they stand). */
    fun devicesOpened() {}

    /** Settings' muted line (linking off at the server, or a server that cannot judge), kept
     *  while there is no line too; empty otherwise. */
    val settingsLine: StateFlow<String> get() = NO_SETTINGS_LINE
}

private val NO_SETTINGS_LINE: StateFlow<String> = kotlinx.coroutines.flow.MutableStateFlow("")

/** The link the screens use; provided by the shell, null with the switch off. */
val LocalHostLink = staticCompositionLocalOf<HostLink?> { null }
