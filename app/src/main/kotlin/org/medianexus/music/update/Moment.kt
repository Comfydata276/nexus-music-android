package org.medianexus.music.update

/**
 * **When it is a good moment to install an update** that has been downloaded and checked.
 * Android stops the app to replace it, so the music, the car, a song being downloaded and a
 * write being made must never be cut by it. Pure: what is true now goes in, what to do comes
 * out; the updater gathers the facts and does it (update/Updater.kt).
 *
 * - Never while music is sounding or buffering (or a Play is on its way), while Android Auto is
 *   connected, or while a song download or a write of the person's things is in flight.
 *   An unreadable car state also blocks automatic installs.
 * - **By itself** when the app is not on screen, nothing of the above holds, and the music
 *   (if any played) stopped at least [QUIET_MS] ago: a pause to take a call is not taken as
 *   the moment. He opens the app later and it is the new build.
 * - **By him**: "Update now" in Settings installs at once when nothing above holds.
 * - Without Android's "install unknown apps" for this app: asked in the app's own words, on
 *   screen, once by itself and then only when he presses "Update now"; refused, nothing nags.
 * - If Android has said the person must confirm the install: only on screen, never over
 *   whatever else he is doing or the lock screen.
 * - After an install that failed or that he declined: not again by itself until the app's next
 *   start or a press of "Update now" (review of P41, M3: no nagging).
 *
 * The decision is taken again, from live facts, after the file is checked and immediately
 * before it is handed to Android (`Updater.install`, `Installer.commit`): seconds pass between.
 */
object Moment {
    /** How long after the music stops the app waits before installing by itself. */
    const val QUIET_MS = 60_000L

    data class Now(
        /** A downloaded and verified update is waiting to be installed. */
        val ready: Boolean,
        /** Music is sounding, or buffering to sound; or this person is in a Jam ([Updates.music]). */
        val sounding: Boolean,
        /** Android Auto is connected. */
        val car: Boolean,
        /** A song download is in flight. */
        val downloading: Boolean,
        /** A write of the person's things (a held change, a saved queue) is in flight. */
        val writing: Boolean,
        /** The app's screens are in front. */
        val onScreen: Boolean,
        /** He pressed "Update now", and that press has not been answered yet. */
        val asked: Boolean,
        /** The app may install apps (Android's "install unknown apps" for it). */
        val mayInstall: Boolean,
        /** The app's own question about that permission has already been put once. */
        val permissionAsked: Boolean,
        /** Android answered an earlier attempt that the person must confirm it. */
        val needsConfirming: Boolean,
        /** Since the music last stopped, or null if none has played since the app started. */
        val quietForMs: Long?,
        /** An install failed or was declined since the app started. */
        val blocked: Boolean = false,
        /** Android Auto could not be asked (its provider failed or did not answer in time):
         *  not "not connected" (review of P41, round 2, M2). */
        val carUnknown: Boolean = false,
        /** The phone remains startable by the device that paused it. */
        val peerPaused: Boolean = false,
    )

    /** What to do now. */
    sealed interface Decision {
        /** Hand the update to Android. `byHand`: "Update now". */
        data class Install(val byHand: Boolean) : Decision
        /** Put the app's own question about the permission, then Android's screen. */
        data object AskPermission : Decision
        /** Show Android's own confirmation of the install that is waiting for it. */
        data object Confirm : Decision
        /** Not now, and why. */
        data class Wait(val why: Why) : Decision
    }

    enum class Why { NOTHING_READY, SOUNDING, PEER_PAUSE, IN_CAR, CAR_UNKNOWN, DOWNLOADING, WRITING, NO_PERMISSION, ON_SCREEN, JUST_STOPPED, NEEDS_CONFIRMING, DECLINED, SESSION_HELD, SESSIONS_UNKNOWN }

    fun decide(now: Now): Decision = with(now) {
        when {
            !ready -> Decision.Wait(Why.NOTHING_READY)
            blocked && !asked -> Decision.Wait(Why.DECLINED)
            sounding -> Decision.Wait(Why.SOUNDING)
            peerPaused -> Decision.Wait(Why.PEER_PAUSE)
            car -> Decision.Wait(Why.IN_CAR)
            carUnknown && !(asked && onScreen) && !needsConfirming -> Decision.Wait(Why.CAR_UNKNOWN)
            downloading -> Decision.Wait(Why.DOWNLOADING)
            writing -> Decision.Wait(Why.WRITING)
            !mayInstall -> if (onScreen && (asked || !permissionAsked)) Decision.AskPermission else Decision.Wait(Why.NO_PERMISSION)
            needsConfirming -> if (onScreen) Decision.Confirm else Decision.Wait(Why.NEEDS_CONFIRMING)
            asked && onScreen -> Decision.Install(byHand = true)
            onScreen -> Decision.Wait(Why.ON_SCREEN)
            quietForMs != null && quietForMs < QUIET_MS -> Decision.Wait(Why.JUST_STOPPED)
            else -> Decision.Install(byHand = false)
        }
    }
}
