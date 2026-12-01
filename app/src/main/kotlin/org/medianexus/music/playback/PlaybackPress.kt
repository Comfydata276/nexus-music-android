package org.medianexus.music.playback

/** What took the person's place in the queue, and which route brought it here. */
data class PlaybackPress(val kind: Kind, val origin: Origin) {
    sealed interface Kind {
        data object Start : Kind
        data class Transport(val command: Int) : Kind
        data class QueueEdit(val action: String) : Kind
        data object Pickup : Kind
    }

    enum class Origin(val local: Boolean = true) {
        APP, NOTIFICATION, MEDIA_KEY, CAR, CONTROLLER, STEERED(false), HANDOFF(false),
    }

    /** A press that can set the music going (a start, a pickup, Play/Pause, a song chosen):
     *  one-host mode times an activation only from one of these, never from Next, a seek or
     *  a queue edit (design D2 4.1; review of P28, MUST 1). */
    val mayStart: Boolean get() = when (val kind = kind) {
        Kind.Start, Kind.Pickup -> true
        is Kind.Transport -> kind.command == androidx.media3.common.Player.COMMAND_PLAY_PAUSE
        is Kind.QueueEdit -> kind.action == AppActions.PLAY
    }

    companion object {
        val AppStart = PlaybackPress(Kind.Start, Origin.APP)
        val ContinueHere = PlaybackPress(Kind.Pickup, Origin.APP)

        internal fun origin(caller: Caller, car: Boolean, mediaKey: Boolean): Origin = when {
            car -> Origin.CAR
            mediaKey -> Origin.MEDIA_KEY
            caller == Caller.OWN_INTERFACE -> Origin.APP
            caller == Caller.NOTIFICATION -> Origin.NOTIFICATION
            else -> Origin.CONTROLLER
        }
    }
}
