package org.medianexus.music.update

import android.content.Intent
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * **The phone's updater**: looks for a newer build when the app starts and when it comes to
 * the front after [RECHECK_MS], downloads it by itself on an unmetered network, checks it is
 * the real file ([Verdict]), and installs it at a good moment ([Moment]). Which release is
 * offered, which addresses may be fetched and whether a finished download may still be
 * installed are the shared core's ([UpdateRules], [Offers]); the download, the checks of
 * the file, the installer and the moment are the phone's, here.
 *
 * Everything it does is noted in Diagnostics with its reason ("Update: ..."): no address
 * (signed download addresses carry tokens), nothing personal.
 *
 * Its state is changed on one thread of its own ([confined]); the screens read [view].
 * Nothing here wakes the phone: no job, no alarm; it acts while the app is running.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Updater(
    private val rules: UpdateRules,
    private val offers: Offers,
    private val source: Source,
    private val store: UpdateStore,
    /** Where downloads go: the updater's own folder, nobody else's files in it. */
    private val folder: File,
    private val app: AppSide,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = System::nanoTime,
    private val note: (String) -> Unit,
    /** As [note], written to the phone at once: for what may be the last thing the app does
     *  before Android stops it to replace it. */
    private val noteNow: (String) -> Unit = note,
    private val io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    /** The updater's own thread: every change of its state is made on it. */
    private val confined: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    /** The lock between the last look and whatever makes it the wrong moment ([InstallGate]). */
    private val gate: InstallGate = InstallGate(),
) {
    /** What the updater needs of the app and of Android. */
    interface AppSide {
        /** This build's version (three numbers) and whether it is itself a pre-release. */
        val installed: String
        val builtAsBeta: Boolean
        val packageName: String
        fun installedCode(): Long
        fun signers(): Set<String>
        fun read(file: File): Apk.Read
        /** "Install unknown apps" is allowed for this app. */
        fun mayInstall(): Boolean
        /**
         * Hands the file to Android (update/Installer.kt): copies it into a new session, hashing
         * it as it goes, telling `opened` the session's number as soon as there is one; reads
         * the [Slow] facts; then, under the [InstallGate], `lastLook` and the commit with
         * nothing between. If the bytes are not `sha256`, or `lastLook` says no, the session is
         * abandoned and nothing is committed.
         */
        fun commit(file: File, sha256: String, opened: (Int) -> Unit, lastLook: (Slow) -> String?): Committed
        /** The facts that take Android a while to give: read before the last look, never under
         *  the gate, never on the updater's thread. */
        fun slow(): Slow
        /** The facts held in memory: read inside the last look, under the gate. */
        fun quick(): Quick
        /** Debug builds only, for walks: a pause after the check, to widen the window (0). */
        fun windowDelayMs(): Long = 0
        /** This app's sessions Android holds (their numbers). */
        fun sessions(): List<Int>
        /** Abandons a session where Android allows it; whether Android still holds it. */
        fun abandon(session: Int): Boolean
        /** A song download is in flight. */
        fun downloading(): Boolean
        /** A write of the person's things (a held change being sent, a queue being saved). */
        fun writing(): Boolean
        /** Bytes that can be had for a file in `folder` (cleared cache counted). */
        fun spaceFor(folder: File): Long
        /** "Nexus Music was updated to <version>. Tap to open.", on the updates' own quiet
         *  channel; false if it could not be posted (notifications not allowed). */
        fun tellUpdated(version: String): Boolean
        /** That notification is no longer wanted: the app is open. */
        fun clearUpdated()
    }

    /** Read before the last look: Android Auto, asked now with a deadline ([CarAsk]), and the
     *  permission to install. */
    data class Slow(val car: Car, val mayInstall: Boolean)

    /** Read in the last look, under the gate: the player (sounding, or a Play asked for and not
     *  yet sounding: [InstallGate]), song downloads and writes in flight, the screens in front. */
    data class Quick(val sounding: Boolean, val downloading: Boolean, val writing: Boolean, val onScreen: Boolean)

    /** What became of handing the file to Android. */
    sealed interface Committed {
        /** Android has it: `session`; the gate was held `heldMs` for the last look and commit. */
        data class Done(val session: Int, val heldMs: Long) : Committed
        /** The last look said no: why. */
        data class NotNow(val why: String) : Committed
        /** The bytes copied were not the bytes checked. */
        data object NotTheBytes : Committed
    }

    /** What decides the moment, as it stands ([Moment.Now]'s facts from the app). */
    data class Around(
        val sounding: Boolean = false,
        val car: Boolean = false,
        val onScreen: Boolean = false,
        /** The phone's network: connected, and unmetered (Wi-Fi not marked metered). */
        val connected: Boolean = true,
        val unmetered: Boolean = true,
        /** Offline mode: no check goes out by itself. */
        val offline: Boolean = false,
    )

    /** Where the update stands, for Settings, About. */
    sealed interface Status {
        /** Nothing on offer. `upToDateAt`: when a check last found nothing newer (0: never). */
        data class Idle(val upToDateAt: Long) : Status
        data object Checking : Status
        /** On offer, not downloading: waiting for Wi-Fi, or for any network. */
        data class Found(val version: Version, val beta: Boolean, val waitingFor: Waiting) : Status
        data class Downloading(val version: Version, val beta: Boolean, val percent: Int) : Status
        /** Downloaded and verified; why it is not installing yet, if it is known. */
        data class Ready(val version: Version, val beta: Boolean, val why: Moment.Why?) : Status
        data class Installing(val version: Version) : Status
    }

    enum class Waiting { WIFI, NETWORK, REFUSED_BEFORE, NOTHING }

    /** Why the last try failed: a check, a download, a refusal of the file, an install. */
    sealed interface Trouble {
        data class Check(val why: Failure, val status: Int) : Trouble
        data class Download(val why: Failure, val status: Int) : Trouble
        data class Refused(val why: Verdict.Refusal) : Trouble
        data class Install(val status: Int) : Trouble
        /** GitHub is limiting requests from this network until `until` (ms). */
        data class Limited(val until: Long) : Trouble
    }

    data class View(
        val beta: Boolean,
        val installed: String,
        val status: Status,
        val trouble: Trouble? = null,
        /** A press of "Update now" waits for this (the music, the car...). */
        val heldBy: Moment.Why? = null,
    )

    /** What the screens must put to the person: the app's question about the permission, or
     *  Android's own confirmation of an install. Taken (set back to null) when shown. */
    sealed interface Question {
        data object Permission : Question
        /** Android's confirmation for the attempt's `session`: the screens ask [confirmation]
         *  for it as they are about to show it. */
        data class Confirm(val session: Int) : Question
    }

    /** The channel: chosen here, or the build's own (a pre-release starts on Beta, else it
     *  could never be updated; a stable build on Stable). */
    val beta: Boolean get() = when (store.kept.channel) {
        "beta" -> true
        "stable" -> false
        else -> app.builtAsBeta
    }

    private val shown = MutableStateFlow(View(beta, app.installed, Status.Idle(store.kept.upToDateAt)))
    val view: StateFlow<View> = shown.asStateFlow()

    private val asking = MutableStateFlow<Question?>(null)
    val questions: StateFlow<Question?> = asking.asStateFlow()

    /** The offer the core made and the APK the chosen release lists. */
    private class Current(val offer: Offer, val asset: Asset)

    /** (Read by the last look on the installer's thread; set under the gate.) */
    @Volatile private var current: Current? = null
    private var download: Job? = null
    /** Null until the app has said how things stand: nothing is decided before. */
    @Volatile private var around: Around? = null
    private var asked = false
    /** The permission was asked for by a press of "Update now": granted, it installs at once. */
    private var permissionByHand = false
    /** The app's question about the permission was put, and not yet seen answered. */
    private var permissionAsking = false
    /** When the music last stopped (elapsed ns), or null if none has played. */
    @Volatile private var quietSince: Long? = null
    private var quietCheck: Job? = null
    /** The one install attempt, from the decision to Android's last word ([Attempt]). */
    @Volatile private var attempt: Attempt? = null
    /** Android Auto as last asked (for the hand-over to Android's confirmation, which may not
     *  wait on the provider). */
    @Volatile private var lastCar: Car = Car.UNKNOWN
    private var overdue: Job? = null
    private var limitCheck: Job? = null
    private var confirmAgain: Job? = null
    /** The last check failed: it is tried again when the network returns or the app comes to
     *  the front, not six hours later. */
    private var checkFailed = false
    /** Downloads of the offer that failed in a row (for want of the network or the like). */
    private var downloadFailures = 0
    /** The notification after "Update now" is up. */
    private var told = false
    /** An install failed or was declined: not tried again by itself until the next start or
     *  an "Update now" (review of P41, M3). */
    private var blocked = false
    private var downloadRetry: Job? = null

    private fun set(status: Status, trouble: Trouble? = shown.value.trouble, heldBy: Moment.Why? = shown.value.heldBy) {
        shown.value = View(beta, app.installed, status, trouble, heldBy)
    }

    private fun on(work: suspend () -> Unit) = scope.launch(confined) { work() }

    // ---- what the app tells it -------------------------------------------------------------

    /** The app has started: what an install before this start did is noted, what a process
     *  that died left behind is cleared (Android's sessions of this app among it), and a check
     *  goes out. */
    fun start() = on {
        val kept = store.kept
        kept.installing?.let { was ->
            if (was.version == app.installed) {
                note("Update: installed ${was.version} (was ${was.from}; ${if (was.byHand) "asked for" else "by itself"}${if (was.session >= 0) ", session ${was.session}" else ""})")
                // After "Update now" Android stops the app; on some versions it opens it again
                // by itself (Android 17), on others he finds it closed. Told then, once, only if
                // the app has not come back meanwhile. Not after an install made by itself with
                // the app off screen: he asked for nothing then.
                if (was.byHand) scope.launch(confined) {
                    delay(CAME_BACK_MS)
                    if (around?.onScreen == true) {
                        note("Update: the app came back by itself after the install")
                    } else if (app.tellUpdated(was.version)) {
                        told = true
                        note("Update: told by a notification that ${was.version} is in place")
                    } else {
                        note("Update: not told that ${was.version} is in place (notifications are not allowed)")
                    }
                }
            } else note("Update: the install of ${was.version} did not go in (still ${app.installed})")
            store.change { it.copy(installing = null) }
        }
        // A kept update that is now the installed version (or older) is done with.
        kept.ready?.let { ready ->
            val version = Version.of(ready.version)
            val mine = Version.of(app.installed)
            if (version == null || mine == null || version <= mine) dropReady()
        }
        // This process has no attempt: every session Android holds of this app's is a past
        // one's (a process killed with it open). Abandoned where Android allows; one it keeps
        // is waited for, and no new one is made while it is held (install()).
        leftOvers("at start")
        withContext(io) {
            // Nothing but the verified file is ever installed: whatever else a killed process
            // left is deleted, except a download cut short and what was kept of it, which the
            // next download of the same file carries on from (it is checked whole at the end).
            folder.mkdirs()
            val keep = store.kept.ready?.file
            folder.listFiles()?.filter { it.name != keep && !it.name.endsWith(".apk.part") && !it.name.endsWith(".apk.part.meta") }?.forEach { it.delete() }
        }
        check(manual = false)
    }

    /** The app's screens came to the front: a check if the last was [RECHECK_MS] ago; an
     *  attempt waiting for the person's tap is put to Android's list of sessions. */
    fun inFront() = on {
        attempt?.takeIf { it.state == Attempt.State.AWAITING_CONFIRMATION }?.let { mine ->
            if (withContext(io) { runCatching { mine.session !in app.sessions() }.getOrDefault(false) } && attempt === mine) {
                end(mine, "Update: Android no longer holds session ${mine.session}, which waited for a tap; the attempt ended")
                again()
            }
        }
        if (checkFailed || clock() - store.kept.lastCheckAt >= RECHECK_MS) check(manual = false)
        else if (downloadFailures > 0 && download == null && store.kept.ready == null) fetch(force = false)
    }

    /** "Check for updates". */
    fun checkNow() = on { check(manual = true) }

    /** "Update channel": Stable takes back a beta on offer at once (even one downloading,
     *  downloaded, being installed or waiting for Android's confirmation); either drops checks
     *  already under way, and a check goes out at once. The change is made under the gate: the
     *  last look before a commit sees it, or the commit came first. */
    fun choose(beta: Boolean) = on {
        val withdrawn = gate.locked {
            store.change { it.copy(channel = if (beta) "beta" else "stable") }
            offers.channelChanged(beta)
        }
        note("Update: channel ${if (beta) "Beta" else "Stable"}")
        if (withdrawn) {
            note("Update: the beta on offer was taken back")
            withdraw()
        }
        attempt?.let { mine ->
            if (!offers.allowed(mine.offer, beta)) end(mine, "Update: ${mine.version} is no longer allowed on ${channel(beta)}; the attempt ended")
        }
        set(shown.value.status)
        check(manual = true)
    }

    /** "Download now": on mobile data too, or a refused release again. */
    fun downloadNow() = on { fetch(force = true) }

    /** "Update now". */
    fun updateNow() = on {
        asked = true
        blocked = false
        decide()
    }

    /** What decides the moment changed (music, car, downloads, writes, the screens, the
     *  network). */
    fun around(now: Around) = on {
        val was = around ?: now
        around = now
        if (now.onScreen && told) {
            told = false
            app.clearUpdated()
        }
        if (was.sounding && !now.sounding) quietSince = elapsed()
        if (now.sounding) quietSince = null
        attempt?.takeIf { it.state == Attempt.State.AWAITING_CONFIRMATION }?.let { mine ->
            // Android's confirmation is up and the music starts, or the car connects: the
            // session is abandoned where Android allows (a tap on it then installs nothing).
            if (mine.confirmShown && (now.sounding || now.car)) {
                end(mine, "Update: ${if (now.sounding) "music started" else "Android Auto connected"} while Android's confirmation was up; session ${mine.session} abandoned")
                return@on again()
            }
            // Back on screen with the confirmation not answered (he went elsewhere): shown
            // again, once it is clear no answer is on its way.
            if (mine.confirmShown && now.onScreen && !was.onScreen) {
                confirmAgain?.cancel()
                confirmAgain = scope.launch(confined) {
                    delay(CONFIRM_AGAIN_MS)
                    if (attempt === mine && mine.state == Attempt.State.AWAITING_CONFIRMATION && around?.onScreen == true) {
                        mine.confirmShown = false
                        on { decide() }
                    }
                }
            }
        }
        if (now.connected && !was.connected && checkFailed) check(manual = false)
        if (now.connected && (!was.connected || (now.unmetered && !was.unmetered))) {
            // The network is back, or is Wi-Fi now: a download waiting for it goes.
            if (current != null && download == null && store.kept.ready == null) fetch(force = false)
        }
        decide()
    }

    /** The person came back from Android's permission screen, or answered our question. */
    fun permissionMaybeChanged() = on {
        if (permissionAsking) {
            permissionAsking = false
            note(if (app.mayInstall()) "Update: permission to install given" else "Update: permission to install not given")
        }
        if (permissionByHand && app.mayInstall()) asked = true
        permissionByHand = false
        decide()
    }

    /** The screens showed (or dropped) a question. */
    fun questionTaken() {
        asking.value = null
    }

    /**
     * The screens are about to show Android's confirmation for `session`, with the app resumed
     * and in front: its screen, if it may be shown now. **The moment and the channel are looked
     * at again here** (the music, a Play on its way, the car, downloads and writes, Stable
     * chosen meanwhile, another file offered), and the phone must be unlocked. Null: not now
     * (asked again when it may be). Any thread.
     */
    fun confirmation(session: Int, unlocked: Boolean): Intent? {
        val mine = attempt ?: return null
        if (mine.session != session || mine.state != Attempt.State.AWAITING_CONFIRMATION || mine.confirmShown) return null
        val intent = mine.confirm ?: return null
        val why = if (!unlocked) "the phone is locked" else gate.locked { handOver(mine) }
        if (why != null) {
            on { note("Update: Android's confirmation not shown: $why") }
            return null
        }
        mine.confirmShown = true
        on {
            note("Update: showing Android's confirmation (session $session)")
            // (Tapped, it is the person's install: told after, as after "Update now".)
            store.change { kept -> kept.copy(installing = kept.installing?.takeIf { it.session == session }?.copy(byHand = true) ?: kept.installing) }
        }
        return intent
    }

    /** Why Android's confirmation may not be shown now, from what is held in memory. */
    private fun handOver(mine: Attempt): String? {
        if (attempt !== mine) return "the attempt ended"
        val now = current ?: return "no longer offered"
        if (now.offer != mine.offer || !mine.authorises(now.asset.digest, now.asset.size)) return "a different file is now offered for ${mine.version}"
        if (!offers.allowed(mine.offer, beta)) return "no longer allowed on ${channel(beta)}"
        val quick = app.quick()
        return when {
            quick.sounding -> "music is playing or about to"
            lastCar != Car.NOT_CONNECTED || around?.car == true -> if (lastCar == Car.UNKNOWN) "Android Auto could not be asked" else "Android Auto is connected"
            quick.downloading -> "a song is downloading"
            quick.writing -> "a write is under way"
            !quick.onScreen -> "the app is not on screen"
            else -> null
        }
    }

    /** Android's answer to an install, for `session`. Acted on only if it is the attempt's
     *  session: a late or foreign answer touches nothing (review of P41, round 2, M3). */
    fun installAnswered(session: Int, status: Int, confirm: Intent?) = on {
        val mine = attempt
        if (mine == null || mine.session != session || mine.state == Attempt.State.ENDED) {
            note("Update: Android's answer for session $session is not the attempt's${mine?.let { " ($it)" } ?: ""}; nothing done")
            // (A confirmation nobody will show: abandoned where Android allows.)
            if (status == STATUS_PENDING_USER_ACTION && session >= 0) withContext(io) { runCatching { app.abandon(session) } }
            return@on
        }
        overdue?.cancel()
        when (status) {
            STATUS_SUCCESS -> {
                // (Android replaces the app now; the new build's start notes it.)
                note("Update: Android installed it")
                gate.locked {
                    mine.state = Attempt.State.ENDED
                    attempt = null
                }
            }
            STATUS_PENDING_USER_ACTION -> {
                if (confirm == null) {
                    end(mine, "Update: Android asks for a tap but gave no screen for it; session $session abandoned")
                    blocked = true
                    set(Status.Ready(mine.offer.version, mine.offer.beta, Moment.Why.DECLINED), Trouble.Install(status))
                    return@on
                }
                note("Update: Android asks for a tap to install (session $session); shown only on the app's screen, unlocked")
                mine.confirm = confirm
                mine.confirmShown = false
                mine.state = Attempt.State.AWAITING_CONFIRMATION
                set(Status.Ready(mine.offer.version, mine.offer.beta, Moment.Why.NEEDS_CONFIRMING), heldBy = null)
                decide()
            }
            else -> {
                end(mine, "Update: the install ${if (status == STATUS_FAILURE_ABORTED) "was declined" else "failed (Android's status $status)"} (session $session); not tried again by itself until the app's next start or Update now")
                blocked = true
                set(Status.Ready(mine.offer.version, mine.offer.beta, Moment.Why.DECLINED), Trouble.Install(status))
            }
        }
    }

    /** The new build was put in place (it runs this; [start] notes it). */
    fun replaced() = Unit

    // ---- checking ---------------------------------------------------------------------------

    private suspend fun check(manual: Boolean, afterLimit: Boolean = false) {
        if (!manual && around?.offline == true) return
        // (Not while a download runs, nor while the file is being checked, copied or handed
        // to Android; while Android waits for the person's tap it is: an answer then can end
        // the attempt, M4.)
        if (download != null) return
        if (attempt?.let { it.state != Attempt.State.AWAITING_CONFIRMATION } == true) return
        // GitHub's rate limit: nothing is asked before the time it gave, by itself or by
        // "Check for updates", which then answers from what is known (RateLimit: the seam).
        val limitedUntil = store.kept.limitedUntil
        if (!RateLimit.mayAsk(limitedUntil, clock())) {
            if (manual) {
                note("Update: Check for updates answered without asking: GitHub is limiting requests from this network until ${clockTime(limitedUntil)}")
                set(shown.value.status, Trouble.Limited(limitedUntil))
            }
            return
        }
        val beta = beta
        val ticket = offers.ticket()
        val before = shown.value.status
        if (manual || before is Status.Idle) set(Status.Checking)
        val answer = withContext(io) { source.details(beta) }
        when (answer) {
            is Fetched.Failed -> {
                // Errors change no offer; a check begun before a change of channel says nothing.
                if (offers.ticket() != ticket) return
                if (answer.why == Failure.RATE_LIMITED) {
                    store.change { it.copy(limitedUntil = answer.until) }
                    // Not a failure to try again: asked again only after the time GitHub gave.
                    checkFailed = true
                    note("Update: GitHub is limiting requests from this network (${answer.status}); not asked again before ${clockTime(answer.until)}")
                    // Asked once by itself just after that time, while the app runs (once: if
                    // that check meets the limit again, the next is the app's usual occasion).
                    if (!afterLimit) limitCheck?.cancel()
                    if (!afterLimit) limitCheck = scope.launch(confined) {
                        delay((answer.until - clock()).coerceAtLeast(0) + LIMIT_MARGIN_MS)
                        check(manual = false, afterLimit = true)
                    }
                    set(if (before is Status.Checking) Status.Idle(store.kept.upToDateAt) else restore(before), Trouble.Limited(answer.until))
                    return
                }
                checkFailed = true
                note("Update: the check failed (${answer.why.noted}${if (answer.status != 0) " ${answer.status}" else ""}${if (answer.detail.isNotEmpty()) ", ${answer.detail}" else ""})")
                set(if (before is Status.Checking) Status.Idle(store.kept.upToDateAt) else restore(before), Trouble.Check(answer.why, answer.status))
            }
            is Fetched.Ok -> {
                checkFailed = false
                // What can never be installed is taken out before the core chooses, so that it
                // cannot hide a lower release that can (review of P41, round 2): a release whose
                // version code Android cannot hold, one whose APK is larger than any build.
                val listed = eligible(answer.value.orEmpty())
                val chosen = rules.choose(listed, app.installed, beta)
                val asset = chosen?.asset?.let { listed.getOrNull(chosen.index)?.assets?.getOrNull(it) }
                val found = if (chosen != null && asset != null) chosen.version to chosen.beta else null
                when (val answered = offers.answered(ticket, found)) {
                    Answered.Stale -> {
                        if (shown.value.status is Status.Checking) set(restore(before))
                    }
                    Answered.Latest -> {
                        store.change { it.copy(lastCheckAt = clock(), upToDateAt = clock()) }
                        note("Update: checked ${channel(beta)}: up to date (${app.installed})")
                        withdraw()
                        set(Status.Idle(store.kept.upToDateAt), trouble = null)
                    }
                    is Answered.Offered -> {
                        store.change { it.copy(lastCheckAt = clock()) }
                        val offer = answered.offer
                        val file = asset!!
                        if (answered.new) note("Update: checked ${channel(beta)}: ${if (offer.beta) "beta " else ""}${offer.version} found")
                        val was = current
                        if (was?.offer != offer) {
                            withdraw(keepReadyFor = offer.version to file.digest)
                        } else if (was.asset.digest != file.digest || was.asset.size != file.size) {
                            // The same version, another file (a release corrected in place):
                            // whatever was authorised for the old one ends, its file goes, and
                            // the new one is downloaded and checked before anything is
                            // installed (review of P41, round 2, M4).
                            note("Update: ${offer.version} is now another file; the one kept is dropped")
                            attempt?.let { end(it, "Update: the attempt for ${it.version} ended: GitHub now gives another file for it") }
                            download?.cancel()
                            download = null
                            dropReady()
                            if (shown.value.status is Status.Ready || shown.value.status is Status.Installing) set(Status.Found(offer.version, offer.beta, Waiting.NOTHING), heldBy = null)
                        }
                        // (Under the gate: the last look before a commit sees the file now
                        // offered, or the commit came first.)
                        gate.locked { current = Current(offer, file) }
                        attempt?.let { mine ->
                            if (mine.offer != offer || !mine.authorises(file.digest, file.size)) end(mine, "Update: the attempt for ${mine.version} ended: it is no longer the file offered")
                        }
                        if (shown.value.trouble is Trouble.Check) set(shown.value.status, trouble = null)
                        if (download == null) fetch(force = false) else set(shown.value.status)
                    }
                }
            }
        }
    }

    private fun restore(before: Status): Status = if (before is Status.Checking) Status.Idle(store.kept.upToDateAt) else before

    /** The releases that could ever be installed here: a version code Android can hold
     *  ([MAX_VERSION_CODE]), no APK larger than [MAX_APK_BYTES]. (The core is to own both when
     *  the pin moves: its version-code ceiling is in, W33.) */
    private fun eligible(listed: List<Listed>): List<Listed> = listed.filter { release ->
        val version = Version.of(release.tag.removePrefix("v"))
        val code = version?.let { rules.versionCode(it) }
        val codeOk = version == null || (code != null && code <= MAX_VERSION_CODE)
        val sizeOk = release.assets.none { it.name.endsWith(".apk") && it.size > MAX_APK_BYTES }
        if (!codeOk) note("Update: ${release.tag} passed over: no version code Android can hold")
        if (!sizeOk) note("Update: ${release.tag} passed over: its APK is larger than any build")
        codeOk && sizeOk
    }

    /** No offer any more (or another): a download for it is stopped, a file for it deleted,
     *  an attempt for it ended. */
    private suspend fun withdraw(keepReadyFor: Pair<Version, String?>? = null) {
        gate.locked { current = null }
        attempt?.let { end(it, "Update: the attempt for ${it.version} ended: it is no longer on offer") }
        download?.cancel()
        download = null
        val ready = store.kept.ready
        if (ready != null && (keepReadyFor == null || ready.version != keepReadyFor.first.toString() || ready.sha256 != keepReadyFor.second?.removePrefix("sha256:")?.lowercase())) dropReady()
        asked = false
    }

    private fun dropReady() {
        store.kept.ready?.let { File(folder, it.file).delete() }
        store.change { it.copy(ready = null) }
    }

    // ---- downloading ------------------------------------------------------------------------

    private suspend fun fetch(force: Boolean) {
        val now = current ?: return
        if (download != null || attempt != null) return
        val digest = now.asset.digest?.removePrefix("sha256:")?.lowercase()
        // Downloaded and verified before (this start or an earlier one): the same file stands.
        store.kept.ready?.let { ready ->
            if (ready.version == now.offer.version.toString() && ready.sha256 == digest && File(folder, ready.file).isFile) {
                val started = offers.startDownload(beta) ?: return
                val file = File(folder, ready.file)
                val refusal = withContext(io) { verify(file, now, started) }
                if (refusal != null) {
                    dropReady()
                    refused(started, refusal)
                    return
                }
                finished(started, file)
                return
            }
        }
        if (now.asset.size > MAX_APK_BYTES) {
            val started = offers.startDownload(beta) ?: return
            offers.downloadDone(started, beta)
            return refused(started, Verdict.Refusal.TOO_LARGE)
        }
        val refusedBefore = store.kept.refused?.let { it.version == now.offer.version.toString() && it.sha256 == digest } == true
        // (Not yet told how the network stands: taken as mobile data, so nothing is spent on it.)
        val network = around ?: Around(unmetered = false)
        val waiting = when {
            !network.connected -> Waiting.NETWORK
            refusedBefore && !force -> Waiting.REFUSED_BEFORE
            !network.unmetered && !force -> Waiting.WIFI
            else -> Waiting.NOTHING
        }
        if (waiting != Waiting.NOTHING) {
            if (waiting == Waiting.WIFI && shown.value.status !is Status.Found) note("Update: ${now.offer.version} waits for Wi-Fi to download")
            set(Status.Found(now.offer.version, now.offer.beta, waiting))
            return
        }
        val started = offers.startDownload(beta) ?: return
        val asset = now.asset
        if (withContext(io) { folder.mkdirs(); app.spaceFor(folder) } < asset.size + SPACE_MARGIN) {
            note("Update: no space to download ${started.version} (${asset.size / 1_000_000} MB)")
            offers.downloadDone(started, beta)
            set(Status.Found(started.version, started.beta, Waiting.NOTHING), Trouble.Download(Failure.NO_SPACE, 0))
            return
        }
        note("Update: downloading ${started.version}${if (!network.unmetered) " (on mobile data, asked)" else ""}")
        set(Status.Downloading(started.version, started.beta, 0), trouble = null)
        download = scope.launch(confined) {
            val part = File(folder, "NexusMusic-Android-${started.version}.apk.part")
            var lastPercent = -1
            val got = try {
                withContext(io) {
                    // (A part of another version is no use.)
                    folder.listFiles()?.filter { (it.name.endsWith(".apk.part") || it.name.endsWith(".apk.part.meta")) && !it.name.startsWith(part.name) }?.forEach { it.delete() }
                    source.download(asset, part) { bytes ->
                        val percent = if (asset.size > 0) (bytes * 100 / asset.size).toInt() else 0
                        if (percent != lastPercent) {
                            lastPercent = percent
                            scope.launch(confined) { if (shown.value.status is Status.Downloading && current?.offer == started) set(Status.Downloading(started.version, started.beta, percent)) }
                        }
                    }
                }
            } catch (stopped: kotlinx.coroutines.CancellationException) {
                // Withdrawn: the core is told the download ended, the part file goes.
                dropPart(part)
                offers.downloadDone(started, beta)
                throw stopped
            }
            download = null
            when (got) {
                is Fetched.Failed -> {
                    // Cut short (the network, a timeout, the server): the bytes so far are kept,
                    // and the next try carries on from them (GitHubSource.download). Anything
                    // else, they go.
                    if (got.refusal != null || got.why !in RESUMABLE) dropPart(part)
                    offers.downloadDone(started, beta)
                    if (got.refusal != null) return@launch refused(started, got.refusal)
                    note("Update: the download of ${started.version} failed (${got.why.noted}${if (got.status != 0) " ${got.status}" else ""}${if (got.detail.isNotEmpty()) ", ${got.detail}" else ""})")
                    // Tried again while the app runs, after 30 s and then 2 min (a network just
                    // back is often not ready yet); after that when the network returns or the
                    // app comes to the front. Nothing wakes the phone for it.
                    downloadFailures++
                    if (got.why != Failure.NO_SPACE && downloadFailures <= RETRIES_MS.size) {
                        val wait = RETRIES_MS[downloadFailures - 1]
                        downloadRetry?.cancel()
                        downloadRetry = scope.launch(confined) {
                            delay(wait)
                            if (current?.offer?.version == started.version && download == null && store.kept.ready == null) fetch(force = false)
                        }
                    }
                    if (current?.offer == started) set(Status.Found(started.version, started.beta, if (around?.connected != false) Waiting.NOTHING else Waiting.NETWORK), Trouble.Download(got.why, got.status))
                }
                is Fetched.Ok -> {
                    val refusal = withContext(io) { verify(part, Current(started, asset), started, sha256 = got.value) }
                    if (refusal != null) {
                        dropPart(part)
                        offers.downloadDone(started, beta)
                        return@launch refused(started, refusal)
                    }
                    val file = File(folder, "NexusMusic-Android-${started.version}.apk")
                    file.delete()
                    File(part.path + ".meta").delete()
                    if (!part.renameTo(file)) {
                        dropPart(part)
                        offers.downloadDone(started, beta)
                        note("Update: the download of ${started.version} couldn't be kept")
                        return@launch set(Status.Found(started.version, started.beta, Waiting.NOTHING), Trouble.Download(Failure.WRITE, 0))
                    }
                    downloadFailures = 0
                    store.change { it.copy(ready = UpdateStore.Ready(started.version.toString(), got.value, asset.size, file.name), refused = null) }
                    note("Update: ${started.version} downloaded and verified")
                    finished(started, file)
                }
            }
        }
    }

    private fun dropPart(part: File) {
        part.delete()
        File(part.path + ".meta").delete()
    }

    /** A verified file for `started`: still the offer, on this channel? Then it is ready. */
    private suspend fun finished(started: Offer, file: File) {
        when (val done = offers.downloadDone(started, beta)) {
            Downloaded.Install -> {
                set(Status.Ready(started.version, started.beta, null), trouble = null)
                decide()
            }
            is Downloaded.Superseded -> {
                file.delete()
                if (store.kept.ready?.file == file.name) store.change { it.copy(ready = null) }
                note("Update: ${started.version} was no longer the offer; its file was deleted")
                if (done.heldBusy && current == null) set(Status.Idle(store.kept.upToDateAt))
            }
        }
    }

    private fun refused(started: Offer, refusal: Verdict.Refusal) {
        note("Update: ${started.version} refused: ${refusal.noted}; the file was deleted")
        store.change { it.copy(refused = UpdateStore.Refused(started.version.toString(), current?.asset?.digest?.removePrefix("sha256:")?.lowercase().orEmpty())) }
        if (current?.offer == started) set(Status.Found(started.version, started.beta, Waiting.REFUSED_BEFORE), Trouble.Refused(refusal))
    }

    /** [Verdict] on `file`, downloaded for `offer`. `sha256` when the download measured it. */
    private fun verify(file: File, now: Current, offer: Offer, sha256: String? = null): Verdict.Refusal? {
        val code = rules.versionCode(offer.version) ?: return Verdict.Refusal.NOT_THE_OFFER
        val read = app.read(file)
        val facts = Verdict.Facts(
            statedSize = now.asset.size,
            statedSha256 = now.asset.digest?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
            size = file.length(),
            sha256 = sha256 ?: hash(file),
            packageName = read.packageName,
            versionCode = read.versionCode,
            versionName = read.versionName,
            signers = read.signers,
        )
        return Verdict.judge(facts, Verdict.Expected(app.packageName, app.installedCode(), app.signers(), offer.version, code))
    }

    // ---- installing -------------------------------------------------------------------------

    private suspend fun decide() {
        val status = shown.value.status as? Status.Ready
        val around = around ?: return
        val mine = attempt
        // An attempt being checked, copied or committed decides for itself; one waiting for the
        // person's tap is shown when it may be, and is otherwise left to the person.
        if (mine != null && (mine.state != Attempt.State.AWAITING_CONFIRMATION || mine.confirmShown)) return
        val ready = status != null && store.kept.ready != null
        if (!ready && mine == null) return
        // (Android Auto asked now, with its deadline, off this thread: M2.)
        val slow = withContext(io) { app.slow() }
        lastCar = slow.car
        val quick = app.quick()
        val awaiting = mine != null
        val now = Moment.Now(
            ready = ready || awaiting,
            sounding = around.sounding || quick.sounding,
            car = around.car || slow.car == Car.CONNECTED,
            carUnknown = slow.car == Car.UNKNOWN,
            downloading = quick.downloading,
            writing = quick.writing,
            // (As the last look reads it too: the two never disagree for long.)
            onScreen = around.onScreen || quick.onScreen,
            asked = asked,
            // (Waiting for the tap, the permission was had when it was committed.)
            mayInstall = awaiting || slow.mayInstall,
            permissionAsked = store.kept.permissionAsked,
            needsConfirming = awaiting,
            quietForMs = quietSince?.let { (elapsed() - it) / 1_000_000 },
            blocked = blocked && !awaiting,
        )
        when (val decision = Moment.decide(now)) {
            is Moment.Decision.Install -> install(decision.byHand)
            Moment.Decision.AskPermission -> {
                permissionByHand = asked
                asked = false
                store.change { it.copy(permissionAsked = true) }
                note("Update: asking for permission to install")
                permissionAsking = true
                asking.value = Question.Permission
            }
            Moment.Decision.Confirm -> {
                val waiting = mine ?: return
                asked = false
                asking.value = Question.Confirm(waiting.session)
            }
            is Moment.Decision.Wait -> {
                val shownVersion = status ?: return
                val held = if (asked) decision.why else null
                if (asked && decision.why != Moment.Why.ON_SCREEN) note("Update now: waits (${decision.why.name.lowercase().replace('_', ' ')})")
                asked = false
                set(Status.Ready(shownVersion.version, shownVersion.beta, if (awaiting && decision.why != Moment.Why.SOUNDING && decision.why != Moment.Why.IN_CAR) Moment.Why.NEEDS_CONFIRMING else decision.why), heldBy = held)
                // Asked again when what holds it back may have gone, while the app runs. What
                // the app is told of by itself (the music as the player reports it, the car's
                // broadcast, the screens) asks again when it changes; the rest is looked at
                // again on a timer: the quiet after the music, a download or a write, a Play
                // on its way, a car that could not be asked or whose broadcast has not come.
                val again = when (decision.why) {
                    Moment.Why.JUST_STOPPED -> (Moment.QUIET_MS - (now.quietForMs ?: 0)).coerceAtLeast(1_000)
                    Moment.Why.DOWNLOADING, Moment.Why.WRITING, Moment.Why.CAR_UNKNOWN -> BUSY_RECHECK_MS
                    Moment.Why.SOUNDING -> if (around.sounding) null else BUSY_RECHECK_MS
                    Moment.Why.IN_CAR -> if (around.car) null else BUSY_RECHECK_MS
                    else -> null
                }
                later(again)
            }
        }
    }

    /** [decide] again after `ms` (none if null); a later call replaces an earlier one. */
    private fun later(ms: Long?) {
        quietCheck?.cancel()
        // (The timer only waits; the decision runs on its own, so that a later timer never
        // cancels a decision, or an install, under way.)
        quietCheck = ms?.let { wait ->
            scope.launch(confined) {
                delay(wait)
                on { decide() }
            }
        }
    }

    /**
     * Ends `mine`: its session is abandoned where Android allows (one it keeps is waited for:
     * no new session is made while Android holds one, [install]), and its record cleared.
     * Under the gate, so that a last look in flight sees it ended. Nothing outside this ends an
     * attempt.
     */
    private suspend fun end(mine: Attempt, why: String) {
        val had = mine.state
        val session = mine.session
        gate.locked {
            mine.state = Attempt.State.ENDED
            if (attempt === mine) attempt = null
        }
        // (Not the job ending it, if it is one of them: it goes on to decide again.)
        val me = currentCoroutineContext()[Job]
        if (overdue !== me) overdue?.cancel()
        if (confirmAgain !== me) confirmAgain?.cancel()
        // (A session being copied is the installer's to abandon, and it does.)
        val kept = if (session >= 0 && (had == Attempt.State.COMMITTED || had == Attempt.State.AWAITING_CONFIRMATION)) {
            withContext(io) { runCatching { app.abandon(session) }.getOrDefault(true) }
        } else false
        store.change { it.copy(installing = it.installing?.takeIf { was -> session < 0 || was.session != session }) }
        noteNow(why + if (kept) " (Android keeps session $session: no new install until it ends)" else "")
        if (shown.value.status is Status.Installing) store.kept.ready?.let { set(Status.Ready(Version.of(it.version) ?: mine.offer.version, mine.offer.beta, null), heldBy = null) }
    }

    /**
     * After an attempt ended without installing, **the decision is taken again with the offer as
     * it is now** (review of P41, round 2: a veto never strands an update): the new file is
     * fetched if the old one went, otherwise the moment is looked at again shortly (a write or a
     * download finishing is seen without anything else happening).
     */
    private suspend fun again() {
        val now = current ?: return
        if (store.kept.ready == null) {
            if (download == null) fetch(force = false)
            return
        }
        if (shown.value.status !is Status.Ready) set(Status.Ready(now.offer.version, now.offer.beta, null), heldBy = null)
        later(BUSY_RECHECK_MS)
    }

    /** Android's sessions of this app that are not the attempt's: abandoned where Android
     *  allows. The ones it keeps. */
    private suspend fun leftOvers(why: String): List<Int> {
        val mine = attempt
        val held = withContext(io) { runCatching { app.sessions() }.getOrDefault(emptyList()) }
        val others = held.filter { mine == null || it != mine.session }
        if (others.isEmpty()) return emptyList()
        val kept = withContext(io) { others.filter { runCatching { app.abandon(it) }.getOrDefault(true) } }
        note("Update: Android held ${others.size} session(s) of this app's from before ($why): ${if (kept.isEmpty()) "abandoned" else "Android keeps ${kept.joinToString()}"}")
        return kept
    }

    /**
     * **The attempt**: decided on, the file checked again, the moment looked at again, then the
     * copy into Android's session and, under the gate, the last look and the commit with nothing
     * between (update/Installer.kt). Only one at a time, and none while Android holds a session
     * of this app's from before.
     */
    private suspend fun install(byHand: Boolean) {
        if (attempt != null) return
        val now = current ?: return
        val ready = store.kept.ready ?: return
        val mine = Attempt(now.offer, ready.sha256, ready.size, ready.file, byHand)
        // The file kept is the one now offered (its digest and size), or it is not installed.
        if (now.offer.version.toString() != ready.version || !mine.authorises(now.asset.digest, now.asset.size)) {
            note("Update: the file kept for ${ready.version} is not the one now offered; dropped")
            dropReady()
            return fetch(force = false)
        }
        // The attempt from here, before anything waits: a second decision meanwhile finds it.
        gate.locked { attempt = mine }
        asked = false
        val file = File(folder, ready.file)
        try {
            // At most one session: Android holds no other of this app's.
            if (leftOvers("before an install").isNotEmpty()) {
                end(mine, "Update: not installed yet: Android still holds a session of this app's")
                later(OVERDUE_MS)
                return
            }
            // The core's word: still the offer, and a beta only while Beta is chosen.
            if (!offers.allowed(now.offer, beta)) {
                end(mine, "Update: ${now.offer.version} is no longer allowed on ${channel(beta)}; not installed")
                withdraw()
                set(Status.Idle(store.kept.upToDateAt))
                return
            }
            // The file is still the one verified.
            val refusal = withContext(io) {
                (if (file.isFile) verify(file, now, now.offer) else Verdict.Refusal.SIZE).also { app.windowDelayMs().takeIf { it > 0 }?.let { Thread.sleep(it) } }
            }
            if (attempt !== mine) return
            if (refusal != null) {
                end(mine, "Update: ${now.offer.version} failed its check again before the install")
                dropReady()
                refused(now.offer, refusal)
                return
            }
            // The moment again, as things are now (and once more under the gate, at the end).
            val facts = withContext(io) { app.slow() }
            lastLook(mine, facts)?.let { why ->
                end(mine, "Update: not installed after all: $why (looked again after the check)")
                return again()
            }
            noteNow("Update: installing ${now.offer.version} (${if (byHand) "Update now" else "by itself"})")
            set(Status.Installing(now.offer.version), trouble = null, heldBy = null)
            mine.state = Attempt.State.COPYING
            val outcome = withContext(io) {
                runCatching {
                    app.commit(file, ready.sha256, opened = { session ->
                        // (Known to the attempt before anything can be answered for it, and kept
                        // in case the process dies with it open.)
                        mine.session = session
                        store.change { it.copy(installing = UpdateStore.Installing(now.offer.version.toString(), app.installed, clock(), byHand, session, ready.sha256)) }
                    }) { slow ->
                        lastCar = slow.car
                        lastLook(mine, slow)
                    }
                }
            }
            if (attempt !== mine) return
            outcome.exceptionOrNull()?.let { failed ->
                end(mine, "Update: the install couldn't be started (${failed.javaClass.simpleName}); not tried again by itself until the app's next start or Update now")
                blocked = true
                set(Status.Ready(now.offer.version, now.offer.beta, Moment.Why.DECLINED), Trouble.Install(-1))
                return
            }
            when (val done = outcome.getOrThrow()) {
                is Committed.Done -> {
                    // (Android's answer may already have moved it on.)
                    if (mine.state == Attempt.State.COPYING) mine.state = Attempt.State.COMMITTED
                    mine.committedAt = elapsed() / 1_000_000
                    noteNow("Update: handed to Android (session ${done.session}; the last look and the commit held the gate ${done.heldMs} ms)")
                    if (gate.playWaited) note("Update: a Play arrived while the gate was held; it was carried out after")
                    watchOverdue(mine)
                }
                is Committed.NotNow -> {
                    end(mine, "Update: not installed after all: ${done.why} (looked again before handing it to Android)")
                    again()
                }
                Committed.NotTheBytes -> {
                    end(mine, "Update: ${now.offer.version} refused: the bytes handed to Android were not the bytes checked; the file was deleted")
                    dropReady()
                    store.change { it.copy(refused = UpdateStore.Refused(now.offer.version.toString(), ready.sha256)) }
                    set(Status.Found(now.offer.version, now.offer.beta, Waiting.REFUSED_BEFORE), Trouble.Refused(Verdict.Refusal.CHECKSUM))
                }
            }
        } finally {
            // (Cancelled while checking or copying: over, with nothing committed.)
            if (attempt === mine && (mine.state == Attempt.State.VERIFYING || mine.state == Attempt.State.COPYING)) {
                gate.locked {
                    mine.state = Attempt.State.ENDED
                    attempt = null
                }
                store.change { it.copy(installing = it.installing?.takeIf { was -> was.session != mine.session }) }
            }
        }
    }

    /** Committed and not answered: after [OVERDUE_MS], put to Android's list of sessions. Gone
     *  without an answer (and the app not replaced), the attempt is over and the decision is
     *  taken again; still held, it is looked at again later. */
    private fun watchOverdue(mine: Attempt) {
        overdue?.cancel()
        overdue = scope.launch(confined) {
            // (A few times; after that the next start or front, and the next install, ask.)
            repeat(OVERDUE_ROUNDS) {
                if (attempt !== mine || mine.state != Attempt.State.COMMITTED) return@launch
                delay(OVERDUE_MS)
                if (attempt !== mine || mine.state != Attempt.State.COMMITTED) return@launch
                val held = withContext(io) { runCatching { app.sessions() }.getOrNull() } ?: return@repeat
                if (mine.session !in held) {
                    end(mine, "Update: Android gave no answer for session ${mine.session} and no longer holds it; the attempt ended")
                    again()
                    return@launch
                }
                note("Update: Android has not answered for session ${mine.session} yet; still waiting")
            }
        }
    }

    /**
     * The moment decided again from facts read now, and the core's word on the offer for the
     * channel as it is now, for `mine`: still the attempt, still the offer and the very file it
     * authorises. Null: install. Otherwise why not, in words for Diagnostics. Called on the
     * installer's thread, the last time under the gate ([InstallGate]): it reads only what is
     * held in memory, and `slow`, read before.
     */
    private fun lastLook(mine: Attempt, slow: Slow): String? {
        if (attempt !== mine || mine.state == Attempt.State.ENDED) return "the attempt was ended"
        val now = current ?: return "no longer offered"
        if (now.offer != mine.offer || !mine.authorises(now.asset.digest, now.asset.size)) return "a different file is now offered for ${mine.version}"
        if (!offers.allowed(mine.offer, beta)) return "no longer allowed on ${channel(beta)}"
        val quick = app.quick()
        val reported = around
        val car = slow.car == Car.CONNECTED || reported?.car == true
        val decided = Moment.decide(Moment.Now(
            ready = true, sounding = quick.sounding, car = car, carUnknown = slow.car == Car.UNKNOWN,
            downloading = quick.downloading, writing = quick.writing,
            onScreen = quick.onScreen || reported?.onScreen == true, asked = mine.byHand, mayInstall = slow.mayInstall, permissionAsked = true,
            needsConfirming = false, quietForMs = if (quick.sounding) 0 else quietSince?.let { (elapsed() - it) / 1_000_000 },
        ))
        // (Either kind: "Update now" pressed and then the app left is still an install.)
        if (decided is Moment.Decision.Install) return null
        val why = (decided as? Moment.Decision.Wait)?.why?.name?.lowercase()?.replace('_', ' ') ?: decided.toString()
        // (Whether Android Auto's own word had reached the app before this look: P41's question.)
        return if (slow.car == Car.CONNECTED) "$why (Android Auto's broadcast had ${if (reported?.car == true) "" else "not "}reached the app)" else why
    }

    private fun channel(beta: Boolean) = if (beta) "Beta" else "Stable"

    /** A time as Diagnostics writes it: hours and minutes, UTC (nothing personal). */
    private fun clockTime(ms: Long): String = java.time.Instant.ofEpochMilli(ms).toString().substring(11, 16) + " UTC"

    companion object {
        /** A check when the app comes to the front this long after the last. */
        const val RECHECK_MS = 6 * 60 * 60_000L
        /** Room left on the phone beyond the file itself. */
        const val SPACE_MARGIN = 32L * 1024 * 1024
        /** While a song download or a write holds an install back, asked again this often. */
        const val BUSY_RECHECK_MS = 5_000L
        /** After an "Update now" install, how long the app waits to see whether Android opened
         *  it again by itself before it posts its notification. */
        const val CAME_BACK_MS = 5_000L
        /** Android's answer to a commit not come after this long: its list of sessions is
         *  asked whether it still holds it. */
        const val OVERDUE_MS = 90_000L
        const val OVERDUE_ROUNDS = 4
        /** After GitHub's limit runs out, the check by itself comes this much later. */
        const val LIMIT_MARGIN_MS = 5_000L
        /** A download that failed so is carried on from its bytes so far. */
        private val RESUMABLE = setOf(Failure.INTERRUPTED, Failure.TIMED_OUT, Failure.NETWORK, Failure.STATUS)
        /** Back on screen with Android's confirmation unanswered, it is shown again after this
         *  (an answer on its way comes first). */
        const val CONFIRM_AGAIN_MS = 3_000L
        /** A failed download is tried again after these, while the app runs. */
        val RETRIES_MS = longArrayOf(30_000L, 120_000L)
        // (android.content.pm.PackageInstaller's statuses, here so the tests need no Android.)
        const val STATUS_SUCCESS = 0
        const val STATUS_PENDING_USER_ACTION = -1
        const val STATUS_FAILURE_ABORTED = 3
        /** No build is near this: a release stating more is refused before a byte is fetched. */
        const val MAX_APK_BYTES = 200L * 1024 * 1024
        /** Android's largest versionCode. */
        const val MAX_VERSION_CODE = 2_100_000_000L

        fun hash(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
